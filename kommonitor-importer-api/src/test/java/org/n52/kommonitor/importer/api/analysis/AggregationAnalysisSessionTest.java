package org.n52.kommonitor.importer.api.analysis;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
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
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AggregationAnalysisSessionTest {
    @TempDir Path directory;
    private AnalysisSessionService sessions;
    private FileStorageService storage;
    private AnalysisTargetAccess access;
    private static final Target BASE=new Target("INDICATOR","indicator","base"),UPPER=new Target("INDICATOR","indicator","upper"),TOP=new Target("INDICATOR","indicator","top");
    private static final String CSV="id;parent;top;date;value\n001;010;100;2024-12-31;2\n002;010;100;2024-12-31;4\n";
    @BeforeEach void authenticate() {
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setUserPrincipal(() -> "alice");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
    }
    @AfterEach void clearPrincipal() { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }

    @BeforeEach void setup() throws Exception {
        storage=spy(new FileStorageService());storage.setFileStorageLocation(directory.toString());storage.afterPropertiesSet();
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var monitor=new ImportMonitor();
        var converter=new TableConverter_indicator(new FeatureDecoder(geometry,monitor));converter.afterPropertiesSet();
        var repo=mock(ConverterRepository.class);when(repo.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        var inspector=new SourceInspector(repo);access=mock(AnalysisTargetAccess.class);when(access.reference(any())).thenReturn(new Reference());when(access.aggregationTargets(any())).thenAnswer(call->PreviewService.aggregationTargets(call.getArgument(0),name->name));
        when(access.referenceWithGeometry(BASE)).thenReturn(new Reference());
        sessions=new AnalysisSessionService(storage,mock(DataSourceRetrieverRepository.class),inspector,new PreviewService(repo,inspector,monitor,tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build()),tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build(),access);
        clearInvocations(storage,access);
    }
    private ConverterDefinitionType converter() {
        return new ConverterDefinitionType().name("Tabelle_Zeitreihe_zu_Indikator").mimeType("text/csv").encoding("UTF-8")
                .encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL).parameters(List.of(new ParameterValueType().name("Trennzeichen").value(";"),new ParameterValueType().name("Datumsformat").value("yyyy-MM-dd")));
    }
    private AggregationType aggregation(String unit,String key) {
        return new AggregationType().aggregateFunction(AggregationType.AggregateFunctionEnum.SUM).spatialReferenceKeyProperty(key)
                .indicatorPutBody(new IndicatorPUTInputType().applicableSpatialUnit(unit).ownerId("owner").permissions(List.of()).isPublic(false));
    }
    private PreviewRequest preview() {
        var request=new PreviewRequest();request.converter=converter();request.target=BASE;
        request.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("id").keepMissingOrNullValueIndicator(false)
                .timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("value").timestampProperty("date")));
        request.aggregations=List.of(aggregation("upper","parent"),aggregation("top","top"));return request;
    }
    private String analyze(boolean legacy) throws Exception {
        var request=new Request();request.converter=converter();if(legacy)request.target=BASE;
        String id=(String)sessions.analyze("alice",request,new MockMultipartFile("file","source.csv","text/csv",CSV.getBytes(StandardCharsets.UTF_8))).get("analysisId");
        return id;
    }
    @Test void checksEveryEffectiveTargetBeforeAnyReferenceReadOrStaging() throws Exception {
        String id=analyze(false);verifyNoInteractions(access);verify(storage,never()).release(any(),any(),any());
        var result=sessions.preview("alice",id,preview());var order=inOrder(access);
        order.verify(access).requireWrite(BASE);order.verify(access).requireWrite(UPPER);order.verify(access).requireWrite(TOP);
        order.verify(access).referenceWithGeometry(BASE);order.verify(access).reference(UPPER);order.verify(access).reference(TOP);
        verify(access, times(1)).referenceWithGeometry(any());
        assertEquals(2,result.aggregations.size());assertNotNull(result.source);
        var stored=new org.n52.kommonitor.importer.io.datasource.FileRetriever(storage).retrieveDataset(result.source.dataSource());
        assertEquals(CSV,Files.readString(stored.getData().toPath()));
        assertTrue(result.aggregations.stream().allMatch(a->a.findings.stream().anyMatch(f->f.code().equals("NOT_CHECKABLE"))));sessions.delete("alice",id);
    }
    @Test void deniedAdditionalTargetPreventsConversionReferencesAndSnapshotRelease() throws Exception {
        String id=analyze(false);doThrow(new AnalysisRejectedException(403,"TARGET_FORBIDDEN","denied")).when(access).requireWrite(TOP);
        assertEquals(403,assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,preview())).getStatus());
        verify(access,never()).reference(any());verify(access,never()).referenceWithGeometry(any());
        verify(storage,never()).release(any(),any(),any());sessions.delete("alice",id);
    }
    @Test void missingTargetReferenceAndInvalidGroupKeyCannotStageSource() throws Exception {
        String id=analyze(false);when(access.reference(UPPER)).thenThrow(new AnalysisRejectedException(422,"UNKNOWN_SPATIAL_UNIT","missing"));
        assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,preview()));verify(storage,never()).release(any(),any(),any());
        doReturn(new Reference()).when(access).reference(UPPER);var request=preview();request.aggregations.get(0).spatialReferenceKeyProperty("absent");
        var result=sessions.preview("alice",id,request);assertNull(result.source);
        assertTrue(result.findings.stream().anyMatch(f->f.code().equals("AGGREGATION_KEY_MISSING")));verify(storage,never()).release(any(),any(),any());sessions.delete("alice",id);
    }
    @Test void legacyTargetFallbackStillChecksEveryAggregationTarget() throws Exception {
        String id=analyze(true);clearInvocations(storage,access);var request=preview();request.target=null;
        var result=sessions.preview("alice",id,request);assertNotNull(result.source);assertEquals(BASE.resourceId(),result.aggregations.get(0).target.resourceId());
        verify(access).requireWrite(BASE);verify(access).requireWrite(UPPER);verify(access).requireWrite(TOP);assertEquals(1,storage.getAll().size());sessions.delete("alice",id);
    }
    @Test void duplicateTargetsAreRejectedBeforeAccessAndUnsuccessfulAggregateCannotReleaseSource() throws Exception {
        String id=analyze(false);var request=preview();request.aggregations.get(1).getIndicatorPutBody().applicableSpatialUnit("upper");
        assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",id,request));verify(access,never()).requireWrite(any());verify(access,never()).reference(any());verify(storage,never()).release(any(),any(),any());
        var reference=new Reference();reference.keys=Set.of("does-not-match");when(access.reference(UPPER)).thenReturn(reference);
        var result=sessions.preview("alice",id,preview());assertNull(result.source);assertEquals(2,result.aggregations.size());
        assertTrue(result.aggregations.get(0).findings.stream().anyMatch(f->f.code().equals("NO_ASSIGNABLE_KEY")));verify(storage,never()).release(any(),any(),any());sessions.delete("alice",id);
    }
}
