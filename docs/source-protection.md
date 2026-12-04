# Source retrieval and upload protection

## Components and responsibilities

`HttpSourcePolicy` defines the host allowlist and retrieval limits. `HttpHelper` enforces them for HTTP files and OGC API Features. The production client checks DNS addresses before each request and again in the DNS resolver used to establish the connection. It follows redirects manually and checks each destination. All pages of an OGC request share byte, page and time limits. The client rejects repeated page destinations. A failed request or a limit reached during retrieval cannot yield a successful partial dataset.

The source client connects directly. A remote proxy could resolve an allowed host to a different, private address, so the global proxy configuration does not apply to this client. The primary `RestTemplate` still supports a proxy for KomMonitor requests. Networks where sources are reachable only through a proxy require a separate solution that enforces the destination restrictions. The source client provides no security guarantee for that setup.

The primary `RestTemplate` forwards the authenticated user's bearer token only under the configured Data Management base URL. The scheme, host, effective port and normalized base path must match. External geocoders do not receive the token. This client disables automatic redirects and supplies proxy credentials only in response to an authentication challenge from the configured proxy. It never writes those credentials to a header sent to the destination server.

The importer takes the owner from the servlet request principal. It stores ordinary uploads and released analysis files in separate per-owner directories under the configured storage root. The directory name is the SHA-256 hash of the UTF-8 encoded principal name. Upload listings, FILE reads for dry runs and imports, target-bound analysis and deletion all use the same owner. A reference owned by someone else is treated like a missing filename. A target-bound analysis request returns HTTP 404 in either case. Outside a request, an internal caller must explicitly supply the authenticated owner to access that owner's files.

Requests reaching an ordinary upload or import endpoint without a principal share the `anonymous` store. It has a separate namespace from every authenticated principal. When Keycloak security is enabled, the HTTP filter requires authentication. Analysis requires a principal even when Keycloak is disabled and otherwise returns HTTP 401.

`ShapeConverter` limits the entry count, total expanded bytes and decompression ratio. Data in ZIP entries marked as directories also counts toward the limit. The converter normalizes ZIP paths, checks them against the new extraction directory and never overwrites duplicate destinations. It retains the existing renaming of a single shapefile set to files named `input` with their respective extensions. If multiple files in the top-level directory share a recognized shapefile extension, it rejects the archive. Selecting among multiple sets is the responsibility of the analysis path. On failure, extraction cleans up recursively and throws an `IOException` in place of a fatal `Error`. Conversion cleanup runs after the feature iterator finishes and also if obtaining the collection fails.

## Default limits

These retrieval, upload and archive settings protect technical resources. Domain checks use separate thresholds. All configuration keys below use the prefix `kommonitor.importer.`.

- `sources.allowed-hosts` defaults to an empty list. Remote sources require explicit operator approval. Wildcards are unsupported.
- `sources.allow-private-hosts` defaults to an empty list. A host must appear by its exact name in both lists to use private, local or special-purpose destination addresses. This exception is intended for explicitly trusted local tests.
- `sources.max-bytes` defaults to 20971520. The limit counts response bytes delivered after HTTP decompression by the Apache client, including redirect bodies and all OGC pages. There is no separate count of compressed bytes on the wire.
- `sources.timeout-seconds` defaults to 30. Requests are cancelled at the shared deadline. Individual DNS queries wait at most 5 seconds in an executor limited to four threads. An operating system DNS call may still occupy its thread after cancellation. Operating system and JVM cancellation latency preclude a hard real-time guarantee.
- `sources.max-pages` defaults to 10 and `sources.max-redirects` to 3 per page. Each OGC page still requests `limit=200`. The external service may return a different number of features.
- `release-ttl` defaults to `24h`, starting when the file is released. If a still-active session passes validation again after expiry, it releases the same bytes under the same reference.
- `max-released-files` defaults to `128`. This global limit counts completed analysis files across all owners, writes in progress and expired files still needed by running imports.
- `archive.max-entries` defaults to 100, `archive.max-expanded-bytes` to 20971520 and `archive.max-expansion-ratio` to 100.

Both host lists are required for the private-address exception. HTTP and HTTPS are allowed. The client rejects credentials and fragments in URLs and never forwards incoming Authorization, Cookie or Proxy-Authorization headers to sources. The existing 500 MB multipart setting does not guarantee that files of that size can be processed. For HTTP and OGC, the smaller of `sources.max-bytes` and the analysis file limit applies while reading the response.

## File lifecycle and compatibility

An ordinary upload returns the supplied filename or the original name as the FILE NAME. Uploading the same name again overwrites that owner's file. Preview files use the reserved format `analysis-<UUID>.<format-extension>` and are immutable. After an analysis session is deleted or expires, its released file remains available for dry runs and final imports by the same owner.

If a new release would exceed capacity, the importer returns HTTP 429 with `RELEASE_QUOTA_EXCEEDED`. The message advises waiting for released files to expire. Closing a session does not free a file slot. When the per-owner or per-instance session limit is reached, the importer returns HTTP 429 with `ANALYSIS_REJECTED` and the message `Analysegrenze erreicht. Alte Analysen schließen.`. Cleanup scans the local release store before admitting new files and every 60 seconds. Expired files disappear from listings and cannot be opened for new reads. Imports already in progress keep their files until completion. Writes publish files by atomic rename. After a process restart, the next cleanup also removes abandoned partial writes and expired releases. The store supports one importer instance per storage root.

Ordinary uploads are subject to the server's multipart limit and do not expire automatically. On upgrade, legacy files remain at the storage root. At startup the importer moves regular files named `uploads` or `releases` to `legacy-<timestamp>/<original-name>`. The API can no longer access these or any other legacy files stored directly at the root. Owners must upload any files they still need. [Upgrade notes](../README.md#upgrade-source-hosts-and-stored-files-breaking-change)

## Test coverage

Storage and session tests cover two request identities, visibility in upload listings, FILE reads after session deletion, expiry, capacity and cleanup after restart. HTTP and OGC tests use simulated responses to check read limits. The operating limits apply to local storage for a single instance.
