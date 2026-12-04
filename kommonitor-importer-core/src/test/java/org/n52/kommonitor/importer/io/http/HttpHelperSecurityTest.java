package org.n52.kommonitor.importer.io.http;

import java.io.*;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.http.*;
import org.apache.hc.core5.http.io.HttpClientResponseHandler;
import org.apache.hc.core5.http.io.entity.*;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HttpHelperSecurityTest {
    @Test void analysisNeverFollowsRedirectEvenWhenOperatorAllowsSeveral() throws Exception {
        CloseableHttpClient client=mock(CloseableHttpClient.class);AtomicInteger calls=new AtomicInteger();HttpSourcePolicy p=policy();p.setMaxRedirects(10);
        answer(client,request->{calls.incrementAndGet();BasicClassicHttpResponse r=response(302,new byte[0]);r.setHeader("Location","/redirected");return r;});
        try(var budget=new org.n52.kommonitor.importer.analysis.AnalysisBudget(120000)) {
            assertThrows(IOException.class,()->new HttpHelper(client,p).executeHttpGetRequest(SOURCE));
        }
        assertEquals(1,calls.get());
    }
    private static final String SOURCE = "http://93.184.216.34/source";
    private HttpSourcePolicy policy() { HttpSourcePolicy p = new HttpSourcePolicy(); p.setAllowedHosts(List.of("93.184.216.34", "127.0.0.1")); return p; }
    private BasicClassicHttpResponse response(int status, byte[] bytes) {
        BasicClassicHttpResponse r = new BasicClassicHttpResponse(status);
        r.setEntity(new ByteArrayEntity(bytes, ContentType.APPLICATION_OCTET_STREAM)); return r;
    }
    @SuppressWarnings("unchecked")
    private void answer(CloseableHttpClient client, java.util.function.Function<ClassicHttpRequest, ClassicHttpResponse> responses) throws IOException {
        doAnswer(call -> ((HttpClientResponseHandler<Object>) call.getArgument(1)).handleResponse(responses.apply(call.getArgument(0))))
                .when(client).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class));
    }
    @Test void rejectsNonHttpBeforeTransport() {
        CloseableHttpClient client = mock(CloseableHttpClient.class);
        assertThrows(IOException.class, () -> new HttpHelper(client).executeHttpGetRequest("file:///etc/passwd")); verifyNoInteractions(client);
    }
    @Test void rejectsPrivateHostBeforeTransport() {
        CloseableHttpClient client = mock(CloseableHttpClient.class);
        assertThrows(IOException.class, () -> new HttpHelper(client, policy()).executeHttpGetRequest("http://127.0.0.1/private")); verifyNoInteractions(client);
    }
    @Test void rejectsCredentialsAndUnlistedHosts() {
        HttpSourcePolicy p = policy();
        assertThrows(IOException.class, () -> p.validate(URI.create("http://user:password@93.184.216.34/")));
        assertThrows(IOException.class, () -> p.validate(URI.create("http://8.8.8.8/")));
    }
    @Test void explicitLocalExceptionIsRequired() throws Exception {
        HttpSourcePolicy p = policy(); p.setAllowPrivateHosts(List.of("127.0.0.1"));
        p.validate(URI.create("http://127.0.0.1/test"));
    }
    @Test void preservesBytesAndDropsCredentials() throws Exception {
        CloseableHttpClient client = mock(CloseableHttpClient.class);
        answer(client, request -> { assertNull(request.getFirstHeader("Authorization")); assertNull(request.getFirstHeader("Cookie")); assertNull(request.getFirstHeader("Proxy-Authorization")); return response(200,new byte[]{1,2}); });
        HttpGet request = new HttpGet(SOURCE); request.setHeader("Authorization","Bearer test"); request.setHeader("Cookie","test"); request.setHeader("Proxy-Authorization","test");
        assertArrayEquals(new byte[]{1,2},new HttpHelper(client,policy()).executeHttpGetRequest(request));
    }
    @Test void revalidatesRedirectTargets() throws Exception {
        CloseableHttpClient client = mock(CloseableHttpClient.class); AtomicInteger calls = new AtomicInteger();
        answer(client, request -> { calls.incrementAndGet(); BasicClassicHttpResponse r=response(302,new byte[0]);r.setHeader("Location","http://127.0.0.1/private");return r; });
        assertThrows(IOException.class,()->new HttpHelper(client,policy()).executeHttpGetRequest(SOURCE)); assertEquals(1,calls.get());
    }
    @Test void boundsRedirects() throws Exception {
        CloseableHttpClient client = mock(CloseableHttpClient.class); AtomicInteger calls = new AtomicInteger(); HttpSourcePolicy p=policy();p.setMaxRedirects(1);
        answer(client, request -> { calls.incrementAndGet(); BasicClassicHttpResponse r=response(302,new byte[0]);r.setHeader("Location","/again");return r; });
        assertThrows(IOException.class,()->new HttpHelper(client,p).executeHttpGetRequest(SOURCE)); assertEquals(2,calls.get());
    }
    @Test void sharesByteBudgetAcrossRedirects() throws Exception {
        CloseableHttpClient client=mock(CloseableHttpClient.class); AtomicInteger calls=new AtomicInteger();HttpSourcePolicy p=policy();p.setMaxBytes(3);
        answer(client,request->{BasicClassicHttpResponse r=response(calls.incrementAndGet()==1 ? 302 : 200,new byte[]{1,2});if(calls.get()==1)r.setHeader("Location","/final");return r;});
        assertThrows(IOException.class,()->new HttpHelper(client,p).executeHttpGetRequest(SOURCE));assertEquals(2,calls.get());
    }
    @Test void boundsUnknownLengthBody() throws Exception {
        CloseableHttpClient client=mock(CloseableHttpClient.class);HttpSourcePolicy p=policy();p.setMaxBytes(2);
        answer(client,request->{BasicClassicHttpResponse r=new BasicClassicHttpResponse(200);r.setEntity(new InputStreamEntity(new ByteArrayInputStream(new byte[]{1,2,3}),-1,ContentType.APPLICATION_OCTET_STREAM));return r;});
        assertThrows(IOException.class,()->new HttpHelper(client,p).executeHttpGetRequest(SOURCE));
    }
    @Test void sharesBudgetAcrossPages() throws Exception {
        CloseableHttpClient client=mock(CloseableHttpClient.class);HttpSourcePolicy p=policy();p.setMaxBytes(3);
        answer(client,request->response(200,new byte[]{1,2}));HttpHelper h=new HttpHelper(client,p);HttpSourcePolicy.RequestBudget budget=p.newBudget();
        budget.nextPage();h.executeHttpGetRequest(new HttpGet(SOURCE),budget);budget.nextPage();
        assertThrows(IOException.class,()->h.executeHttpGetRequest(new HttpGet(SOURCE),budget));
    }
    @Test void analysisHonoursOperatorLimitForUnknownLengthHttpBody() throws Exception {
        try (var analysis = new org.n52.kommonitor.importer.analysis.AnalysisBudget(120000)) {
            boundsUnknownLengthBody();
        }
    }

    @Test void analysisHonoursOperatorLimitAcrossPages() throws Exception {
        try (var analysis = new org.n52.kommonitor.importer.analysis.AnalysisBudget(120000)) {
            sharesBudgetAcrossPages();
        }
    }
    @Test void smallerAnalysisLimitStopsUnknownLengthStreamAtFirstExcessByte() throws Exception {
        var client = mock(CloseableHttpClient.class);
        var input = new ByteArrayInputStream(new byte[100]);
        answer(client, request -> {
            var response = new BasicClassicHttpResponse(200);
            response.setEntity(new InputStreamEntity(input, -1, ContentType.APPLICATION_OCTET_STREAM));
            return response;
        });
        try (var analysis = new org.n52.kommonitor.importer.analysis.AnalysisBudget(120000, 4)) {
            var error = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> new HttpHelper(client, policy()).executeHttpGetRequest(SOURCE));
            assertEquals(413, error.getStatusCode().value());
            assertEquals(95, input.available());
        }
    }

    @Test void existingHttpImportUsesConfiguredHostOutsideAnalysis() throws Exception {
        var client = mock(CloseableHttpClient.class);
        answer(client, request -> response(200, new byte[]{1, 2}));
        var retriever = new org.n52.kommonitor.importer.io.datasource.HttpRetriever();
        org.springframework.test.util.ReflectionTestUtils.setField(retriever, "httpHelper", new HttpHelper(client, policy()));
        var source = new org.n52.kommonitor.models.DataSourceDefinitionType()
                .type(org.n52.kommonitor.models.DataSourceDefinitionType.TypeEnum.HTTP)
                .parameters(List.of(new org.n52.kommonitor.models.ParameterValueType("URL", SOURCE)));
        try (var stream = retriever.retrieveDataset(source).getData()) {
            assertArrayEquals(new byte[]{1, 2}, stream.readAllBytes());
        }
    }

    @Test void ogcRetrieverSharesConfiguredLimitAcrossActualNextLink() throws Exception {
        var first = "{\"type\":\"FeatureCollection\",\"features\":[],\"links\":[{\"rel\":\"next\",\"type\":\"application/geo+json\",\"href\":\"/next\"}]}".getBytes();
        var last = "{\"type\":\"FeatureCollection\",\"features\":[],\"links\":[]}".getBytes();
        var client = mock(CloseableHttpClient.class);
        var pages = new AtomicInteger();
        answer(client, request -> {
            pages.incrementAndGet();
            return response(200, request.getPath().equals("/next") ? last : first);
        });
        var policy = policy();
        var retriever = new org.n52.kommonitor.importer.io.datasource.APIFeaturesRetriever(new HttpHelper(client, policy));
        org.springframework.test.util.ReflectionTestUtils.setField(retriever, "sourcePolicy", policy);
        var source = new org.n52.kommonitor.models.DataSourceDefinitionType()
                .type(org.n52.kommonitor.models.DataSourceDefinitionType.TypeEnum.OGCAPI_FEATURES)
                .parameters(List.of(new org.n52.kommonitor.models.ParameterValueType("url", SOURCE),
                        new org.n52.kommonitor.models.ParameterValueType("bboxType", "literal"),
                        new org.n52.kommonitor.models.ParameterValueType("bbox", "6,50,8,52")));
        policy.setMaxBytes(first.length + last.length);
        assertNotNull(retriever.retrieveDataset(source).getData());
        policy.setMaxBytes(first.length + last.length - 1);
        try (var analysis = new org.n52.kommonitor.importer.analysis.AnalysisBudget(120000)) {
            assertThrows(org.n52.kommonitor.importer.exceptions.WebSourceFetchException.class,
                    () -> retriever.retrieveDataset(source));
        }
        assertEquals(4, pages.get());
    }

    @Test void rejectsExpiredDeadlineBeforeTransport() {
        CloseableHttpClient client=mock(CloseableHttpClient.class);
        assertThrows(IOException.class,()->new HttpHelper(client,policy()).executeHttpGetRequest(new HttpGet(SOURCE),new HttpSourcePolicy.RequestBudget(20,0,10)));verifyNoInteractions(client);
    }
}
