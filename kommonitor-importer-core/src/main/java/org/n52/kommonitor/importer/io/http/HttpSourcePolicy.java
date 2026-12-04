package org.n52.kommonitor.importer.io.http;

import jakarta.annotation.PostConstruct;
import org.n52.kommonitor.importer.analysis.AnalysisBudget;
import org.slf4j.LoggerFactory;
import org.apache.hc.client5.http.DnsResolver;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** One policy for source requests, redirects, paging and the connection manager's DNS lookup. */
@Component
@ConfigurationProperties("kommonitor.importer.sources")
public class HttpSourcePolicy implements DnsResolver {
    private static final ExecutorService DNS = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> { Thread thread = new Thread(task, "source-dns"); thread.setDaemon(true); return thread; });
    private List<String> allowedHosts = new ArrayList<>();
    private List<String> allowPrivateHosts = new ArrayList<>();
    private long maxBytes = 20L * 1024 * 1024;
    private long timeoutSeconds = 30;
    private int maxPages = 10;
    private int maxRedirects = 3;
    public List<String> getAllowedHosts() { return allowedHosts; }
    public void setAllowedHosts(List<String> value) { allowedHosts = value; }
    public List<String> getAllowPrivateHosts() { return allowPrivateHosts; }
    public void setAllowPrivateHosts(List<String> value) { allowPrivateHosts = value; }
    public long getMaxBytes() { return maxBytes; }
    public void setMaxBytes(long value) { if(value <= 0 || value > Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid source byte limit."); maxBytes = value; }
    public long getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(long value) { if(value <= 0 || value > 3600) throw new IllegalArgumentException("Invalid source timeout."); timeoutSeconds = value; }
    public int getMaxPages() { return maxPages; }
    public void setMaxPages(int value) { if(value <= 0) throw new IllegalArgumentException("Invalid source page limit."); maxPages = value; }
    public int getMaxRedirects() { return maxRedirects; }
    public void setMaxRedirects(int value) { if(value < 0) throw new IllegalArgumentException("Invalid source redirect limit."); maxRedirects = value; }

    @PostConstruct
    void warnIfNoHostsAllowed() {
        if (allowedHosts.stream().allMatch(String::isBlank)) {
            LoggerFactory.getLogger(HttpSourcePolicy.class).warn(
                    "kommonitor.importer.sources.allowed-hosts is empty. HTTP and OGC API Features sources "
                    + "are disabled, including existing import definitions. Configure the required source hosts.");
        }
    }

    public void validate(URI target) throws IOException {
        if (target == null || !("http".equalsIgnoreCase(target.getScheme()) || "https".equalsIgnoreCase(target.getScheme()))
                || target.getRawUserInfo() != null || target.getHost() == null || target.getFragment() != null) {
            throw new IOException("Only configured HTTP(S) source targets without credentials are allowed.");
        }
        resolve(target.getHost());
    }
    private boolean contains(List<String> values, String host) {
        return values.stream().anyMatch(value -> value.trim().equalsIgnoreCase(host));
    }
    @Override public InetAddress[] resolve(String host) throws UnknownHostException {
        if (!contains(allowedHosts, host)) throw new UnknownHostException("Source host is not allowed.");
        InetAddress[] addresses;
        Future<InetAddress[]> lookup;
        try {
            lookup = DNS.submit(() -> InetAddress.getAllByName(host));
        } catch (RejectedExecutionException ex) { throw new UnknownHostException("Source DNS lookup capacity exceeded."); }
        try {
            addresses = lookup.get(Math.min(5, timeoutSeconds), TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt(); lookup.cancel(true);
            throw new UnknownHostException("Source DNS lookup interrupted.");
        } catch (ExecutionException | TimeoutException ex) {
            lookup.cancel(true);
            throw new UnknownHostException("Source DNS lookup failed or timed out.");
        }
        if (!contains(allowPrivateHosts, host)) {
            for (InetAddress address : addresses) {
                if (!isPublicAddress(address)) throw new UnknownHostException("Source resolves to a prohibited address.");
            }
        }
        return addresses;
    }
    @Override public String resolveCanonicalHostname(String host) throws UnknownHostException {
        resolve(host);
        return host;
    }
    static boolean isPublicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 255;
        if (bytes.length == 16) return (first & 0xe0) == 0x20;
        int second = bytes[1] & 255;
        return first != 0 && first != 10 && first != 127 && first < 224
                && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 169 && second == 254)
                && !(first == 172 && second >= 16 && second <= 31)
                && !(first == 192 && (second == 168 || second == 0))
                && !(first == 198 && (second == 18 || second == 19));
    }

    public RequestBudget newBudget() {
        return new RequestBudget(maxBytes, timeoutSeconds, maxPages);
    }

    /** A retrieval shares one byte/deadline/page budget across all of its HTTP pages and redirects. */
    public static final class RequestBudget {
        private long remainingBytes;
        private final boolean limitedByAnalysis;
        private final long deadline;
        private final int maxPages;
        private int pages;
        public RequestBudget(long maxBytes, long timeoutSeconds, int maxPages) {
            long analysisLimit = AnalysisBudget.maxSourceBytes();
            this.limitedByAnalysis = analysisLimit < maxBytes;
            this.remainingBytes = Math.min(maxBytes, analysisLimit);
            this.deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
            this.maxPages = maxPages;
        }
        public void nextPage() throws IOException {
            if (++pages > maxPages) throw new IOException("Source page limit exceeded.");
            remainingMillis();
        }
        public long remainingMillis() throws IOException {
            long nanos = deadline - System.nanoTime();
            if (nanos <= 0) throw new IOException("Source retrieval deadline exceeded.");
            return Math.max(1L, nanos / 1_000_000L);
        }
        public void consume(int count) throws IOException {
            remainingMillis();
            checkLength(count);
            remainingBytes -= count;
        }
        void checkLength(long count) throws IOException {
            if (count > remainingBytes) {
                if (limitedByAnalysis) {
                    throw new org.springframework.web.server.ResponseStatusException(
                            org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE, "Die Quelle überschreitet die konfigurierte Dateigrenze.");
                }
                throw new IOException("Source byte limit exceeded.");
            }
        }
        public long remainingBytes() { return remainingBytes; }
    }
}
