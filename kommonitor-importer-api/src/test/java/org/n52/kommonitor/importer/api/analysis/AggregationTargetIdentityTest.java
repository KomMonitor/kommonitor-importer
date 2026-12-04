package org.n52.kommonitor.importer.api.analysis;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.n52.kommonitor.datamanagement.api.client.*;
import org.n52.kommonitor.importer.analysis.*;
import org.n52.kommonitor.importer.analysis.AnalysisModels.*;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.io.datasource.DataSourceRetrieverRepository;
import org.n52.kommonitor.importer.io.file.FileStorageService;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AggregationTargetIdentityTest {
    @TempDir Path directory;
    private SpatialUnitsApi units;
    private AnalysisTargetAccess access;
    private AnalysisSessionService sessions;
    private FileStorageService storage;
    private final ObjectMapper mapper=tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
    private static final Target BASE=new Target("INDICATOR","indicator","source-id");
    private static final String CSV="id;district;city;date;value\n001;010;100;2024-12-31;2\n002;010;100;2024-12-31;4\n";
    @BeforeEach void setup() throws Exception {
        units=mock(SpatialUnitsApi.class);var indicators=mock(IndicatorsApi.class);
        when(indicators.getIndicatorById("indicator")).thenReturn(new IndicatorOverviewType().userPermissions(List.of(PermissionLevelType.EDITOR)).applicableSpatialUnits(List.of()));
        when(units.getSpatialUnits()).thenReturn(List.of(unit("source-id","Source areas"),unit("target-a","Districts"),unit("target-b","Cities")));
        when(units.getAllSpatialUnitFeaturesById(anyString(),isNull())).thenAnswer(call->{
            String id=call.getArgument(0);String[] keys=switch(id){case "source-id" -> new String[]{"001","002"};case "target-a" -> new String[]{"010"};case "target-b" -> new String[]{"100"};default -> throw new AssertionError("Wrong spatial-unit reference query: "+id);};
            return mapper.writeValueAsBytes(Map.of("type","FeatureCollection","features",Arrays.stream(keys).map(k->Map.of("properties",Map.of("ID",k))).toList()));
        });
        access=spy(new AnalysisTargetAccess(indicators,units,mock(GeoresourcesApi.class),mapper));
        storage=spy(new FileStorageService());storage.setFileStorageLocation(directory.toString());storage.afterPropertiesSet();
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var monitor=new ImportMonitor();
        var converter=new TableConverter_indicator(new FeatureDecoder(geometry,monitor));converter.afterPropertiesSet();
        var repo=mock(ConverterRepository.class);when(repo.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        var inspector=new SourceInspector(repo);
        sessions=new AnalysisSessionService(storage,mock(DataSourceRetrieverRepository.class),inspector,new PreviewService(repo,inspector,monitor,mapper),mapper,access);
        clearInvocations(storage,access);
    }
    private SpatialUnitOverviewType unit(String id,String name){return new SpatialUnitOverviewType().spatialUnitId(id).spatialUnitLevel(name);}
    private PreviewRequest request() {
        var request=new PreviewRequest();request.target=BASE;
        request.converter=new ConverterDefinitionType().name("Tabelle_Zeitreihe_zu_Indikator").mimeType("text/csv").encoding("UTF-8").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL)
                .parameters(List.of(new ParameterValueType().name("Trennzeichen").value(";"),new ParameterValueType().name("Datumsformat").value("yyyy-MM-dd")));
        request.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("id").keepMissingOrNullValueIndicator(false).timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("value").timestampProperty("date")));
        request.aggregations=List.of(aggregation("Districts","district"),aggregation("Cities","city"));return request;
    }
    private AggregationType aggregation(String name,String key){return new AggregationType().aggregateFunction(AggregationType.AggregateFunctionEnum.SUM).spatialReferenceKeyProperty(key).indicatorPutBody(new IndicatorPUTInputType().applicableSpatialUnit(name).ownerId("owner").permissions(List.of()).isPublic(false));}
    private String analyze(boolean legacy) throws Exception {
        var request=new Request();request.converter=request().converter;if(legacy)request.target=BASE;
        return (String)sessions.analyze("alice",request,new MockMultipartFile("file","source.csv","text/csv",CSV.getBytes(StandardCharsets.UTF_8))).get("analysisId");
    }
    @Test void namesResolveToRealReferenceAndResponseIdsWithoutChangingImportBodies() throws Exception {
        for(boolean legacy:List.of(false,true)) {
            String id=analyze(legacy);clearInvocations(access,units,storage);var request=request();byte[] original=mapper.writeValueAsBytes(request.aggregations);if(legacy)request.target=null;
            var result=sessions.preview("alice",id,request);
            assertEquals(List.of("target-a","target-b"),result.aggregations.stream().map(a->a.target.spatialUnitId()).toList());
            assertFalse(result.findings.stream().anyMatch(f->"ERROR".equals(f.severity())));assertNotNull(result.source);
            verify(units).getAllSpatialUnitFeaturesById("source-id",null);verify(units).getAllSpatialUnitFeaturesById("target-a",null);verify(units).getAllSpatialUnitFeaturesById("target-b",null);
            verify(access).requireWrite(new Target("INDICATOR","indicator","target-a"));verify(access).requireWrite(new Target("INDICATOR","indicator","target-b"));
            assertArrayEquals(original,mapper.writeValueAsBytes(request.aggregations));sessions.delete("alice",id);
        }
    }
    @Test void absentAmbiguousSourceAndDuplicateResolvedTargetsCannotReleaseSource() throws Exception {
        String id=analyze(false);
        for(List<SpatialUnitOverviewType> catalogue:List.of(
                List.of(unit("target-b","Cities")),
                List.of(unit("target-a","Districts"),unit("other-id","Districts"),unit("target-b","Cities")),
                List.of(unit("source-id","Districts"),unit("target-b","Cities")),
                List.of(unit("target-a","Districts"),unit("target-a","Cities")))) {
            when(units.getSpatialUnits()).thenReturn(catalogue);
            assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,request()));
        }
        verify(units,never()).getAllSpatialUnitFeaturesById(anyString(),any());verify(storage,never()).release(any(),any(),any());sessions.delete("alice",id);
    }
    @Test void inaccessibleCatalogueAndDeniedResolvedTargetBlockAllReferences() throws Exception {
        String id=analyze(false);
        doThrow(new org.springframework.web.client.ResourceAccessException("offline stub")).when(units).getSpatialUnits();
        assertEquals(403,assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,request())).getStatus());
        doReturn(List.of(unit("target-a","Districts"),unit("target-b","Cities"))).when(units).getSpatialUnits();
        doThrow(new AnalysisRejectedException(403,"TARGET_FORBIDDEN","denied")).when(access).requireWrite(new Target("INDICATOR","indicator","target-b"));
        assertEquals(403,assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,request())).getStatus());
        verify(units,never()).getAllSpatialUnitFeaturesById(anyString(),any());verify(storage,never()).release(any(),any(),any());sessions.delete("alice",id);
    }
    @Test void sourceNameAndDuplicateKeysAreRejectedAndMissingResolvedReferenceDoesNotStage() throws Exception {
        String id=analyze(false);var source=request();source.aggregations.get(0).getIndicatorPutBody().applicableSpatialUnit("Source areas");
        assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,source));
        var duplicate=request();duplicate.aggregations.get(1).spatialReferenceKeyProperty("district");
        assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,duplicate));
        doThrow(org.springframework.web.client.HttpClientErrorException.create(org.springframework.http.HttpStatus.NOT_FOUND,"missing",null,null,null))
                .when(units).getAllSpatialUnitFeaturesById("target-b",null);
        assertEquals(422,assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,request())).getStatus());
        verify(storage,never()).release(any(),any(),any());sessions.delete("alice",id);
    }
}
