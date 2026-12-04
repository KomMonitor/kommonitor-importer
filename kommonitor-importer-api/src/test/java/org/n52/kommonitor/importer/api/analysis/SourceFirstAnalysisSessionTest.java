package org.n52.kommonitor.importer.api.analysis;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.n52.kommonitor.importer.analysis.*;
import org.n52.kommonitor.importer.analysis.AnalysisModels.*;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.api.AnalysisApiController;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.io.datasource.APIFeaturesRetriever;
import org.n52.kommonitor.importer.io.datasource.DataSourceRetrieverRepository;
import org.n52.kommonitor.importer.io.datasource.FileRetriever;
import org.n52.kommonitor.importer.io.datasource.HttpRetriever;
import org.n52.kommonitor.importer.entities.Dataset;
import org.n52.kommonitor.importer.io.file.FileStorageService;
import org.n52.kommonitor.importer.io.http.HttpHelper;
import org.n52.kommonitor.importer.io.http.HttpSourcePolicy;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SourceFirstAnalysisSessionTest {
    @TempDir Path directory;
    private FileStorageService storage;
    private AnalysisSessionService sessions;
    private AnalysisTargetAccess access;
    private DataSourceRetrieverRepository retrievers;
    private final ObjectMapper mapper=tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
    private final MutableClock clock=new MutableClock();
    private static final String CSV="id;datum;wert\n001;2020-01-01;1\n";
    private static final Target TARGET=new Target("INDICATOR","indicator","spatial");
    static class MutableClock extends Clock {
        Instant now=Instant.parse("2026-11-12T10:00:00Z");
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return now;}
    }

    @BeforeEach void authenticate() {
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setUserPrincipal(() -> "alice");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
    }
    @AfterEach void clearPrincipal() { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }

    @BeforeEach void setup() throws Exception {
        storage=spy(new FileStorageService());storage.setFileStorageLocation(directory.toString());storage.afterPropertiesSet();
        retrievers=mock(DataSourceRetrieverRepository.class);var converters=mock(ConverterRepository.class);
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var monitor=new ImportMonitor();
        var decoder=new FeatureDecoder(geometry,monitor);
        var converter=new TableConverter_indicator(decoder);converter.afterPropertiesSet();
        when(converters.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        var shape=new ShapeConverter(decoder);shape.afterPropertiesSet();when(converters.getConverter(shape.getName())).thenReturn(Optional.of(shape));
        var wfs=new WFSv1Converter(decoder);wfs.afterPropertiesSet();when(converters.getConverter(wfs.getName())).thenReturn(Optional.of(wfs));
        var inspector=new SourceInspector(converters);access=mock(AnalysisTargetAccess.class);
        when(access.reference(any())).thenReturn(new Reference());
        when(access.referenceWithGeometry(any())).thenReturn(new Reference());
        sessions=new AnalysisSessionService(storage,retrievers,inspector,new PreviewService(converters,inspector,monitor,mapper),mapper,clock,access);
        clearInvocations(storage,access);
    }
    private Request request() {
        var request=new Request();
        request.converter=new ConverterDefinitionType().name("Tabelle_Zeitreihe_zu_Indikator").mimeType("text/csv")
                .encoding("UTF-8").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL)
                .parameters(new ArrayList<>(List.of(new ParameterValueType().name("Trennzeichen").value(";"),new ParameterValueType().name("Datumsformat").value("yyyy-MM-dd"))));
        return request;
    }
    private PreviewRequest preview(Target target) {
        var preview=new PreviewRequest();preview.target=target;preview.converter=request().converter;
        preview.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("id").keepMissingOrNullValueIndicator(false)
                .timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("wert").timestampProperty("datum")));
        return preview;
    }
    private Map<String,Object> analyze() throws Exception {
        return sessions.analyze("alice",request(),new MockMultipartFile("file","source.csv","text/csv",CSV.getBytes(StandardCharsets.UTF_8)));
    }
    private String id(Map<String,Object> response) {return (String)response.get("analysisId");}

    @Test void distinguishesFailedWfsRetrievalFromAnUnsuitableResponse() throws Exception {
        var request = new Request();
        request.converter = new ConverterDefinitionType().name("WFS_v1").mimeType("application/xml")
                .schema("http://schemas.opengis.net/wfs/1.1.0/wfs.xsd");
        request.dataSource = new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.HTTP)
                .parameters(List.of(new ParameterValueType().name("URL").value("https://example.invalid/wfs")));
        var httpHelper = mock(HttpHelper.class);
        var retriever = new HttpRetriever();
        ReflectionTestUtils.setField(retriever, "httpHelper", httpHelper);
        when(retrievers.getDataSourceRetriever("HTTP")).thenReturn(Optional.of(retriever));
        when(httpHelper.executeHttpGetRequest(anyString()))
                .thenThrow(new ConnectException("synthetic transport detail"))
                .thenReturn("<html><body>unexpected response</body></html>".getBytes(StandardCharsets.UTF_8));

        assertDistinctWebSourceFailures(request);
    }

    @Test void distinguishesFailedOgcRetrievalFromAnUnsuitableResponse() throws Exception {
        var request = new Request();
        request.converter = new ConverterDefinitionType().name("OGC API - Features").mimeType("application/geo+json");
        request.dataSource = new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.OGCAPI_FEATURES)
                .parameters(List.of(
                        new ParameterValueType().name("url").value("https://example.invalid/collections/areas"),
                        new ParameterValueType().name("bboxType").value("literal"),
                        new ParameterValueType().name("bbox").value("6,50,8,52")));
        var httpHelper = mock(HttpHelper.class);
        when(retrievers.getDataSourceRetriever("OGCAPI_FEATURES"))
                .thenReturn(Optional.of(new APIFeaturesRetriever(httpHelper)));
        when(httpHelper.executeHttpGetRequest(any(org.apache.hc.client5.http.classic.methods.HttpGet.class),
                any(HttpSourcePolicy.RequestBudget.class)))
                .thenThrow(new ConnectException("synthetic transport detail"))
                .thenReturn("<html><body>unexpected response</body></html>".getBytes(StandardCharsets.UTF_8));

        assertDistinctWebSourceFailures(request);
    }

    private void assertDistinctWebSourceFailures(Request request) {
        var controller = new AnalysisApiController(sessions);
        var transport = controller.failure(assertThrows(Exception.class, () -> sessions.analyze("alice", request, null)));
        var content = controller.failure(assertThrows(Exception.class, () -> sessions.analyze("alice", request, null)));
        assertEquals(400, transport.getStatusCode().value());
        assertEquals(400, content.getStatusCode().value());
        assertEquals("WEB_SOURCE_FETCH_FAILED", transport.getBody().get("code"));
        assertNotEquals("WEB_SOURCE_FETCH_FAILED", content.getBody().get("code"));
        assertFalse(transport.getBody().toString().contains("synthetic transport detail"));
        verifyNoInteractions(storage, access);
    }

    @Test void lindenfeldHttpAnalysisMapsAndReleasesTheSameSnapshotForFinalImport() throws Exception {
        byte[] bytes;try(var input=getClass().getResourceAsStream("/b2/lindenfeld-wfs11-utm.gml")){bytes=input.readAllBytes();}
        var request=new Request();request.converter=new ConverterDefinitionType().name("WFS_v1").mimeType("application/xml")
                .encoding("UTF-8").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL)
                .schema("http://schemas.opengis.net/wfs/1.1.0/wfs.xsd")
                .parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:25832"))));
        request.dataSource=new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.HTTP)
                .parameters(List.of(new ParameterValueType().name("URL").value("https://lindenfeld.example/wfs?service=WFS&version=1.1.0&request=GetFeature&typeName=lf%3ATestgebiet&maxFeatures=3")));
        var http=mock(HttpRetriever.class);when(retrievers.getDataSourceRetriever("HTTP")).thenReturn(Optional.of(http));
        when(http.retrieveDataset(request.dataSource)).thenAnswer(i->new Dataset<>(new java.io.ByteArrayInputStream(bytes)));
        var response=sessions.analyze("alice",request,null);
        assertEquals(3,mapper.valueToTree(response).path("sampleRows").size());verifyNoInteractions(access);
        var preview=new PreviewRequest();preview.target=new Target("GEORESOURCE","lindenfeld",null);preview.converter=request.converter;
        preview.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("planid").nameProperty("name")
                .keepAttributes(true).keepMissingOrNullValueAttributes(false);
        var result=sessions.preview("alice",id(response),preview);
        assertEquals(3,result.rows.size());assertEquals(3,result.checkedRows);
        assertTrue(result.findings.stream().noneMatch(f->f.severity().equals("ERROR")),()->result.findings.toString());
        assertNotNull(result.source);assertEquals(DataSourceDefinitionType.TypeEnum.FILE,result.source.dataSource().getType());
        assertDoesNotThrow(()->mapper.writeValueAsString(result));
        var file=new FileRetriever(storage).retrieveDataset(result.source.dataSource()).getData().toPath();
        assertArrayEquals(bytes,Files.readAllBytes(file));
        var repeated=sessions.preview("alice",id(response),preview);
        assertEquals(result.configurationFingerprint,repeated.configurationFingerprint);assertEquals(result.source,repeated.source);
        verify(http,times(1)).retrieveDataset(request.dataSource);
        sessions.delete("alice",id(response));assertArrayEquals(bytes,Files.readAllBytes(file));
    }

    @Test void releasedSourceIsOnlyListedAndConsumedByItsOwnerEvenAfterSessionDelete() throws Exception {
        String session = id(analyze());
        var source = sessions.preview("alice", session, preview(TARGET)).source.dataSource();
        String name = source.getParameters().get(0).getValue();
        sessions.delete("alice", session);
        var uploads = new org.n52.kommonitor.importer.api.UploadApiController(mapper, new org.springframework.mock.web.MockHttpServletRequest());
        ReflectionTestUtils.setField(uploads, "storageService", storage);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(uploads).build();
        var list = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/importer/upload");
        mvc.perform(list.principal(() -> "alice")).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].name").value(name));
        mvc.perform(list.principal(() -> "bob")).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$").isEmpty());
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setUserPrincipal(() -> "bob");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
        var retriever = new FileRetriever(storage);
        var denied = assertThrows(org.n52.kommonitor.importer.exceptions.DataSourceRetrieverException.class,
                () -> retriever.retrieveDataset(source));
        assertEquals("No stored file with name: " + name, denied.getMessage());
        assertThrows(java.nio.file.NoSuchFileException.class, () -> storage.delete(name));
        var bound = request();
        bound.target = TARGET;
        bound.dataSource = source;
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> sessions.analyze("bob", bound, null)).getStatusCode().value());
        authenticate();
        try (var file = retriever.retrieveDataset(source)) {
            assertEquals(CSV, Files.readString(file.getData().toPath()));
        }
    }

    @Test void globalReleaseQuotaDistinguishesBothReleasePathsAndAllowsPreviewRetry() throws Exception {
        storage.setMaxReleasedFiles(1);
        String first = id(analyze());
        var released = sessions.preview("alice", first, preview(TARGET)).source;
        sessions.delete("alice", first);
        String second = id(analyze());
        var mvc = MockMvcBuilders.standaloneSetup(new AnalysisApiController(sessions)).build();
        var expected = content().json("""
                {"code":"RELEASE_QUOTA_EXCEEDED","message":"Die Freigabequote ist voll. Versuchen Sie es erneut, sobald bereitgestellte Dateien abgelaufen sind."}
                """, JsonCompareMode.STRICT);
        mvc.perform(post("/importer/analysis/{id}/preview", second).principal(() -> "alice")
                        .contentType("application/json").content(mapper.writeValueAsBytes(preview(TARGET))))
                .andExpect(status().isTooManyRequests()).andExpect(expected);

        var bound = request();
        bound.target = TARGET;
        mvc.perform(multipart("/importer/analysis").principal(() -> "alice")
                        .file(new MockMultipartFile("request", "", "application/json", mapper.writeValueAsBytes(bound)))
                        .file(new MockMultipartFile("file", "table.csv", "text/csv", CSV.getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isTooManyRequests()).andExpect(expected);
        storage.deleteOwned(released.dataSource().getParameters().get(0).getValue(), "alice");
        assertNotNull(sessions.preview("alice", second, preview(TARGET)).source);
    }

    @Test void sameNamedUploadsKeepTheirOwnBytesUntilFileRetrieval() throws Exception {assertSnapshotIsolation(false,false);}
    @Test void httpSourcesKeepTheirOwnBytesUntilFileRetrieval() throws Exception {assertSnapshotIsolation(false,true);}
    @Test void legacySameNamedUploadsKeepTheirOwnBytesUntilFileRetrieval() throws Exception {assertSnapshotIsolation(true,false);}
    @Test void legacyHttpSourcesKeepTheirOwnBytesUntilFileRetrieval() throws Exception {assertSnapshotIsolation(true,true);}
    private void assertSnapshotIsolation(boolean legacy,boolean http) throws Exception {
        String other="id;datum;wert\n002;2021-02-03;99\n";
        var firstRequest=request();var secondRequest=request();
        if(legacy){firstRequest.target=TARGET;secondRequest.target=TARGET;}
        Map<String,Object> firstAnalysis,secondAnalysis;
        if(http) {
            firstRequest.dataSource=new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.HTTP)
                    .parameters(List.of(new ParameterValueType().name("URL").value("https://first.invalid/data.csv")));
            secondRequest.dataSource=new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.HTTP)
                    .parameters(List.of(new ParameterValueType().name("URL").value("https://second.invalid/data.csv")));
            var httpRetriever=mock(HttpRetriever.class);
            when(retrievers.getDataSourceRetriever("HTTP")).thenReturn(Optional.of(httpRetriever));
            when(httpRetriever.retrieveDataset(firstRequest.dataSource)).thenAnswer(i->new Dataset<>(new java.io.ByteArrayInputStream(CSV.getBytes(StandardCharsets.UTF_8))));
            when(httpRetriever.retrieveDataset(secondRequest.dataSource)).thenAnswer(i->new Dataset<>(new java.io.ByteArrayInputStream(other.getBytes(StandardCharsets.UTF_8))));
            firstAnalysis=sessions.analyze("alice",firstRequest,null);
            secondAnalysis=sessions.analyze("alice",secondRequest,null);
        } else {
            firstAnalysis=sessions.analyze("alice",firstRequest,new MockMultipartFile("file","source.csv","text/csv",CSV.getBytes(StandardCharsets.UTF_8)));
            secondAnalysis=sessions.analyze("alice",secondRequest,new MockMultipartFile("file","source.csv","text/csv",other.getBytes(StandardCharsets.UTF_8)));
        }
        assertEquals("001",mapper.valueToTree(firstAnalysis).path("sampleRows").get(0).path("values").path("id").asText());
        assertEquals("002",mapper.valueToTree(secondAnalysis).path("sampleRows").get(0).path("values").path("id").asText());
        var first=sessions.preview("alice",id(firstAnalysis),preview(TARGET));
        var second=sessions.preview("alice",id(secondAnalysis),preview(TARGET));
        assertNotNull(first.source);assertNotNull(second.source);
        assertEquals("source.csv",first.source.filename());assertEquals(first.source.filename(),second.source.filename());
        assertNotEquals(first.configurationFingerprint,second.configurationFingerprint);
        assertTrue(mapper.valueToTree(first).path("rows").toString().contains("001"));
        assertTrue(mapper.valueToTree(second).path("rows").toString().contains("002"));
        // Exercise the actual downstream FILE retriever after BOTH previews released their source.
        var fileRetriever=new FileRetriever(storage);
        assertEquals(CSV,Files.readString(fileRetriever.retrieveDataset(first.source.dataSource()).getData().toPath()));
        assertEquals(other,Files.readString(fileRetriever.retrieveDataset(second.source.dataSource()).getData().toPath()));
        assertNotEquals(first.source.dataSource(),second.source.dataSource());
        var repeated=sessions.preview("alice",id(firstAnalysis),preview(TARGET));
        assertEquals(first.source.dataSource(),repeated.source.dataSource());
        assertEquals(first.configurationFingerprint,repeated.configurationFingerprint);
        sessions.delete("alice",id(firstAnalysis));sessions.delete("alice",id(secondAnalysis));
        // Deleting the temporary analysis must preserve released files for the existing import lifecycle.
        assertEquals(CSV,Files.readString(fileRetriever.retrieveDataset(first.source.dataSource()).getData().toPath()));
        assertEquals(other,Files.readString(fileRetriever.retrieveDataset(second.source.dataSource()).getData().toPath()));
    }

    @Test void ownUploadIsInspectedWithoutTargetLookupOrLegacyStaging() throws Exception {
        var response=analyze();var source=(Source)response.get("source");
        assertEquals("source.csv",source.filename());assertNull(source.dataSource());
        assertEquals(0,storage.getAll().size());verifyNoInteractions(access);
        verify(storage,never()).release(any(),any(),any());
        assertNotNull(response.get("structures"));sessions.delete("alice",id(response));
    }
    @Test void sourceOnlyCannotReadUnownedLegacyFile() throws Exception {
        Files.writeString(directory.resolve("other.csv"),CSV);
        var request=request();request.dataSource=new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.FILE)
                .parameters(List.of(new ParameterValueType().name("NAME").value("other.csv")));
        assertEquals(400,assertThrows(AnalysisRejectedException.class,()->sessions.analyze("alice",request,null)).getStatus());
        verify(storage,never()).openOwned(any(),any());verifyNoInteractions(access);
    }
    @Test void finalTargetAndPermissionAreRequiredBeforeStaging() throws Exception {
        String id=id(analyze());
        assertEquals(400,assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,preview(null))).getStatus());
        doThrow(new AnalysisRejectedException(403,"TARGET_FORBIDDEN","Not writable")).when(access).requireWrite(TARGET);
        assertEquals(403,assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,preview(TARGET))).getStatus());
        verify(storage,never()).release(any(),any(),any());verify(access,never()).reference(any());
        verify(access,never()).referenceWithGeometry(any());
        sessions.delete("alice",id);
    }
    @Test void successfulFinalPreviewStagesSnapshotAndAllowsTargetChangeWithoutReanalysis() throws Exception {
        String id=id(analyze());
        storage.store(new MockMultipartFile("file","source.csv","text/csv","existing bytes stay until final check".getBytes()),null);
        var first=sessions.preview("alice",id,preview(TARGET));
        assertTrue(first.findings.stream().noneMatch(f->f.severity().equals("ERROR")));
        assertNotNull(first.source);assertEquals("source.csv",first.source.filename());
        assertEquals(DataSourceDefinitionType.TypeEnum.FILE,first.source.dataSource().getType());
        assertEquals("existing bytes stay until final check",Files.readString(storage.get("source.csv").toPath()));
        assertEquals(CSV,Files.readString(new FileRetriever(storage).retrieveDataset(first.source.dataSource()).getData().toPath()));
        Target secondTarget=new Target("INDICATOR","other-indicator","other-spatial");
        var second=sessions.preview("alice",id,preview(secondTarget));
        assertEquals(first.source.dataSource(),second.source.dataSource());
        assertEquals(2,storage.getAll().size());
        assertNotEquals(first.configurationFingerprint,second.configurationFingerprint);
        verify(access).requireWrite(TARGET);verify(access).requireWrite(secondTarget);
        verify(access).referenceWithGeometry(TARGET);verify(access).referenceWithGeometry(secondTarget);
        sessions.delete("alice",id);
    }
    @Test void blockingPreviewDoesNotStageAnyLegacyUpload() throws Exception {
        String id=id(analyze());var request=preview(TARGET);request.indicatorPropertyMapping.spatialReferenceKeyProperty("missing");
        var result=sessions.preview("alice",id,request);
        assertTrue(result.findings.stream().anyMatch(f->f.severity().equals("ERROR")));
        assertNull(result.source);verify(storage,never()).release(any(),any(),any());sessions.delete("alice",id);
    }
    @Test void sourceSessionIsOwnerBoundAndAuthenticationRemainsRequired() throws Exception {
        String id=id(analyze());
        assertEquals(404,assertThrows(ResponseStatusException.class,()->sessions.preview("bob",id,preview(TARGET))).getStatusCode().value());
        assertEquals(401,assertThrows(ResponseStatusException.class,()->sessions.analyze("",request(),new MockMultipartFile("file",CSV.getBytes(StandardCharsets.UTF_8)))).getStatusCode().value());
        verifyNoInteractions(access);verify(storage,never()).release(any(),any(),any());sessions.delete("alice",id);
    }
    @Test void sourceOnlyStillEnforcesAdmissionAndExpiry() throws Exception {
        String first=id(analyze()),second=id(analyze());
        var excess=spy(new MockMultipartFile("file","excess.csv","text/csv",CSV.getBytes(StandardCharsets.UTF_8)));
        var mvc = MockMvcBuilders.standaloneSetup(new AnalysisApiController(sessions)).build();
        mvc.perform(multipart("/importer/analysis").principal(() -> "alice")
                        .file(new MockMultipartFile("request", "", "application/json", mapper.writeValueAsBytes(request())))
                        .file(excess))
                .andExpect(status().isTooManyRequests()).andExpect(content().json("""
                        {"code":"ANALYSIS_REJECTED","message":"Analysegrenze erreicht. Alte Analysen schließen."}
                        """, JsonCompareMode.STRICT));
        verify(excess,never()).getInputStream();verify(storage,never()).release(any(),any(),any());
        clock.now=clock.now.plusSeconds(901);sessions.expire();
        assertEquals(404,assertThrows(ResponseStatusException.class,()->sessions.preview("alice",first,preview(TARGET))).getStatusCode().value());
        assertEquals(404,assertThrows(ResponseStatusException.class,()->sessions.delete("alice",second)).getStatusCode().value());
        verifyNoInteractions(access);
    }
    @Test void targetCrsPlausibilityIsDeferredUntilFinalPreview() throws Exception {
        var request=request();request.converter=new ConverterDefinitionType().name("Shapefile (ZIP-Ordner mit .shp, .dbf, .prj)")
                .mimeType("application/zip").encoding("UTF-8").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL)
                .parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:25832"))));
        byte[] bytes;try(var input=getClass().getResourceAsStream("/b2/shape-utm32.zip")){bytes=input.readAllBytes();}
        var response=sessions.analyze("alice",request,new MockMultipartFile("file","shape.zip","application/zip",bytes));
        assertFalse(mapper.valueToTree(response).path("findings").toString().contains("CRS_CANDIDATE"));verifyNoInteractions(access);
        Target target=new Target("SPATIAL_UNIT","unit",null);when(access.crsExtent(target)).thenReturn(new double[]{0,0,1,1});
        var preview=new PreviewRequest();preview.target=target;preview.converter=request.converter;
        preview.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("gebiet").nameProperty("gebiet")
                .keepAttributes(false).keepMissingOrNullValueAttributes(false);
        var result=sessions.preview("alice",id(response),preview);
        assertTrue(result.findings.stream().anyMatch(f->f.code().equals("CRS_CANDIDATE")));
        verify(access).crsExtent(target);sessions.delete("alice",id(response));
    }
    @Test void legacyBoundSessionUsesItsTargetAndRejectsAnExplicitDifferentTarget() throws Exception {
        var request=request();request.target=TARGET;
        var response=sessions.analyze("alice",request,new MockMultipartFile("file","legacy.csv","text/csv",CSV.getBytes(StandardCharsets.UTF_8)));
        assertNotNull(((Source)response.get("source")).dataSource());
        var result=sessions.preview("alice",id(response),preview(null));
        assertNotNull(result.source);verify(access,times(2)).requireWrite(TARGET);
        Target other=new Target("INDICATOR","other","spatial");
        assertEquals(400,assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id(response),preview(other))).getStatus());
        verify(access,never()).requireWrite(other);sessions.delete("alice",id(response));
    }
}
