package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.n52.kommonitor.importer.analysis.AnalysisModels.*;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.calculator.IndicatorCalculator;
import org.n52.kommonitor.models.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AggregationPreviewTest {
    private final ObjectMapper mapper=tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
    private PreviewService service;
    private JsonObjectArrayIndicatorConverter converter;
    private static final byte[] SOURCE=("[{\"ID\":\"001\",\"parent\":\"010\",\"a\":2,\"b\":null},"
            +"{\"ID\":\"002\",\"parent\":\"010\",\"a\":4,\"b\":8},"
            +"{\"ID\":\"003\",\"parent\":\"020\",\"a\":9,\"b\":3}]").getBytes(StandardCharsets.UTF_8);
    @BeforeEach void setup() throws Exception {
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var monitor=new ImportMonitor();
        converter=spy(new JsonObjectArrayIndicatorConverter(new FeatureDecoder(geometry,monitor)));converter.afterPropertiesSet();
        var repo=mock(ConverterRepository.class);when(repo.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        service=new PreviewService(repo,new SourceInspector(repo),monitor,mapper);
    }
    private Preview preview(byte[] source,PreviewRequest request) throws Exception {
        var path=java.nio.file.Files.createTempFile("aggregation-resolved-", ".json");
        try {java.nio.file.Files.write(path,source);return preview(path,request,new Reference(),null,false,Map.of());}
        finally {java.nio.file.Files.deleteIfExists(path);}
    }
    private Preview preview(java.nio.file.Path path,PreviewRequest request,Reference reference,double[] extent,boolean crs,Map<String,Reference> references) throws Exception {
        return service.preview("id",path,request,reference,extent,crs,references,PreviewService.aggregationTargets(request,name->name));
    }
    private PreviewRequest request(String function) throws Exception {
        var request=new PreviewRequest();request.target=new Target("INDICATOR","indicator","base");request.limit=1;
        request.converter=new ConverterDefinitionType().name("JSON-Objektarray-Indikator").mimeType("application/json").encoding("UTF-8")
                .encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL).parameters(List.of());
        request.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("ID").keepMissingOrNullValueIndicator(true)
                .timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("a").timestamp(LocalDate.of(2024,12,31)),
                        new TimeseriesMappingType().indicatorValueProperty("b").timestamp(LocalDate.of(2025,12,31))));
        var tree=mapper.valueToTree(request);
        ((tools.jackson.databind.node.ObjectNode)tree).set("aggregations",mapper.readTree("[{\"aggregateFunction\":\""+function+"\",\"spatialReferenceKeyProperty\":\"parent\",\"indicatorPutBody\":{\"applicableSpatialUnit\":\"upper\",\"permissions\":[],\"ownerId\":\"owner\",\"isPublic\":false,\"indicatorValues\":[]}}]"));
        return mapper.treeToValue(tree,PreviewRequest.class);
    }
    @Test void calculatesActualBoundedGroupedValuesWithPositions() throws Exception {
        var result=mapper.valueToTree(preview(SOURCE,request("SUM")));
        var aggregation=result.path("aggregations").get(0);
        assertNotNull(aggregation,"Actual aggregation output is required");
        assertEquals("upper",aggregation.path("target").path("spatialUnitId").asText());
        assertEquals(3,aggregation.path("checkedRows").asInt());assertEquals(2,aggregation.path("totalRows").asInt());
        assertTrue(aggregation.path("truncated").asBoolean());assertEquals(1,aggregation.path("rows").size());
        var row=aggregation.path("rows").get(0);
        assertEquals("010",row.path("converted").path("spatialReferenceKey").asText());
        assertEquals(6f,(float)row.path("converted").path("timeSeriesValueList").get(0).path("value").asDouble());
        assertEquals(2,row.path("sourcePositions").size());
    }
    @Test void allSixFunctionsKeepTwoTimestampsAndNullSemantics() throws Exception {
        Map<String,Float> expected=Map.of("COUNT",2f,"MEAN",3f,"MAX",4f,"MIN",2f,"SUM",6f,"MEDIAN",3f);
        for(var entry:expected.entrySet()) {
            var request=request(entry.getKey());request.limit=100;
            var preview=preview(SOURCE,request);assertFalse(preview.findings.stream().anyMatch(f->f.severity().equals("ERROR")));
            var target=preview.aggregations.get(0);assertEquals(2,target.rows.size());assertFalse(target.truncated);
            var value=(IndicatorValue)target.rows.get(0).converted();assertEquals("010",value.getSpatialReferenceKey());
            assertEquals(entry.getValue(),value.getTimeSeriesValueList().get(0).getValue());
            assertEquals("COUNT".equals(entry.getKey())?1f:8f,value.getTimeSeriesValueList().get(1).getValue());
            assertEquals(LocalDate.of(2025,12,31),value.getTimeSeriesValueList().get(1).getTimestamp());
            var decoded=converter.convertIndicators(request.converter,new Dataset<>(new java.io.ByteArrayInputStream(SOURCE)),request.indicatorPropertyMapping,request.aggregations);
            var oracle=new IndicatorCalculator().aggregate(decoded,request.aggregations.get(0).getAggregateFunction(),"parent");
            assertEquals(oracle.stream().filter(v->v.getSpatialReferenceKey().equals("010")).findFirst().orElseThrow().getTimeSeriesValueList().stream()
                    .filter(v->v.getTimestamp().equals(LocalDate.of(2024,12,31))).findFirst().orElseThrow().getValue(),entry.getValue());
            assertTrue(target.findings.stream().anyMatch(f->f.code().equals("NOT_CHECKABLE")&&f.category().equals("KEY")));
        }
    }
    @Test void rejectsDuplicatesBaseTargetIncompleteDefinitionsAndNonIndicators() throws Exception {
        var request=request("SUM");var first=request.aggregations.get(0);
        request.aggregations=List.of(first,first);
        assertThrows(AnalysisRejectedException.class,()->preview(SOURCE,request));
        var second=mapper.readValue(mapper.writeValueAsBytes(first),AggregationType.class);second.getIndicatorPutBody().applicableSpatialUnit("other");
        request.aggregations=List.of(first,second);assertThrows(AnalysisRejectedException.class,()->preview(SOURCE,request));
        second.spatialReferenceKeyProperty("other");second.getIndicatorPutBody().applicableSpatialUnit("upper");
        assertThrows(AnalysisRejectedException.class,()->preview(SOURCE,request));
        request.aggregations=List.of(first);first.getIndicatorPutBody().applicableSpatialUnit("base");
        assertThrows(AnalysisRejectedException.class,()->preview(SOURCE,request));first.getIndicatorPutBody().applicableSpatialUnit("upper");
        first.setAggregateFunction(null);assertThrows(AnalysisRejectedException.class,()->preview(SOURCE,request));first.aggregateFunction(AggregationType.AggregateFunctionEnum.SUM);
        first.getIndicatorPutBody().setOwnerId(null);assertThrows(AnalysisRejectedException.class,()->preview(SOURCE,request));first.getIndicatorPutBody().ownerId("owner");
        request.target=new Target("INDICATOR",null,"base");assertThrows(AnalysisRejectedException.class,()->preview(SOURCE,request));
        for(String type:List.of("GEORESOURCE","SPATIAL_UNIT")) {
            request.target=new Target(type,"id",null);assertThrows(AnalysisRejectedException.class,()->preview(SOURCE,request));
        }
        assertThrows(Exception.class,()->request("NOT_A_FUNCTION"));
    }
    @Test void missingNullBlankAndConflictingGroupKeysAreBlocking() throws Exception {
        for(String source:List.of("[{\"ID\":\"001\",\"a\":1}]","[{\"ID\":\"001\",\"parent\":null,\"a\":1}]",
                "[{\"ID\":\"001\",\"parent\":\" \",\"a\":1}]",
                "[{\"ID\":\"001\",\"parent\":\"010\",\"a\":1},{\"ID\":\"001\",\"parent\":\"020\",\"a\":2}]")) {
            var result=preview(source.getBytes(StandardCharsets.UTF_8),request("SUM"));
            assertTrue(result.findings.stream().anyMatch(f->f.severity().equals("ERROR")&&f.category().equals("AGGREGATION")));
            assertNull(result.source);
        }
    }
    @Test void converterThatLosesGroupingKeysCannotApproveAggregations() throws Exception {
        var request=request("SUM");
        doReturn(List.of(new IndicatorValue("001",List.of(new TimeseriesValue<>(2f,LocalDate.of(2024,12,31))))))
                .when(converter).convertIndicators(any(),any(),any(),anyList());
        var result=preview(SOURCE,request);
        assertTrue(result.findings.stream().anyMatch(f->f.code().equals("AGGREGATION_REFERENCE_LOST")&&f.severity().equals("ERROR")));
        assertEquals(0,result.aggregations.get(0).rows.size());
    }
    @Test void functionTargetAndMetadataChangesInvalidateFingerprint() throws Exception {
        var request=request("SUM");String initial=preview(SOURCE,request).configurationFingerprint;
        request.aggregations.get(0).aggregateFunction(AggregationType.AggregateFunctionEnum.MEAN);
        assertNotEquals(initial,preview(SOURCE,request).configurationFingerprint);
        request.aggregations.get(0).aggregateFunction(AggregationType.AggregateFunctionEnum.SUM);request.aggregations.get(0).getIndicatorPutBody().ownerId("changed");
        assertNotEquals(initial,preview(SOURCE,request).configurationFingerprint);
        request.aggregations.get(0).getIndicatorPutBody().ownerId("owner").applicableSpatialUnit("other");
        assertNotEquals(initial,preview(SOURCE,request).configurationFingerprint);
    }
    @Test void domainChecksUseCalculatedTargetValuesAndOwnReference() throws Exception {
        var request=request("SUM");var base=new Reference();base.keys=Set.of("001","002","003");
        var target=new Reference();target.keys=Set.of("010","020");target.minimum=0d;target.maximum=5d;
        target.dates.put("010",Set.of(LocalDate.of(2024,12,31),LocalDate.of(2025,12,31)));
        var path=java.nio.file.Files.createTempFile("aggregation-test-", ".json");
        try {
            java.nio.file.Files.write(path,SOURCE);
            var result=preview(path,request,base,null,false,Map.of("upper",target));
            assertFalse(result.findings.stream().anyMatch(f->f.severity().equals("ERROR")));
            assertTrue(result.aggregations.get(0).findings.stream().anyMatch(f->f.category().equals("KEY")&&f.code().equals("CHECKED_OK")));
            assertTrue(result.aggregations.get(0).findings.stream().anyMatch(f->f.code().equals("OUTLIER")&&f.count()==3));
            target.keys=Set.of("not-a-match");
            assertTrue(preview(path,request,base,null,false,Map.of("upper",target)).findings.stream().anyMatch(f->f.code().equals("NO_ASSIGNABLE_KEY")));
        } finally {java.nio.file.Files.deleteIfExists(path);}
    }
    @Test void resolvedIdentityParticipatesInFingerprintAndUnresolvedPreviewIsRejected() throws Exception {
        var request=request("SUM");var path=java.nio.file.Files.createTempFile("aggregation-identity-", ".json");
        try {
            java.nio.file.Files.write(path,SOURCE);
            var a=service.preview("id",path,request,new Reference(),null,false,Map.of(),List.of(new Target("INDICATOR","indicator","target-a")));
            var b=service.preview("id",path,request,new Reference(),null,false,Map.of(),List.of(new Target("INDICATOR","indicator","target-b")));
            assertNotEquals(a.configurationFingerprint,b.configurationFingerprint);
            assertEquals("upper",request.aggregations.get(0).getIndicatorPutBody().getApplicableSpatialUnit());
            assertThrows(AnalysisRejectedException.class,()->service.preview("id",SOURCE,request));
        } finally {java.nio.file.Files.deleteIfExists(path);}
    }
    @Test void sourcePositionExamplesAreBoundedAndSinglePreviewStaysCompatible() throws Exception {
        String source="["+java.util.stream.IntStream.range(0,9).mapToObj(i->"{\"ID\":\""+i+"\",\"parent\":\"010\",\"a\":1,\"b\":2}").collect(java.util.stream.Collectors.joining(","))+"]";
        var result=preview(source.getBytes(StandardCharsets.UTF_8),request("COUNT"));
        assertEquals(5,result.aggregations.get(0).rows.get(0).sourcePositions().size());assertEquals(9,result.aggregations.get(0).checkedRows);
        var single=request("SUM");single.aggregations=null;
        var plain=preview(SOURCE,single);assertTrue(plain.aggregations.isEmpty());assertEquals("001",((IndicatorValue)plain.rows.get(0).converted()).getSpatialReferenceKey());
        assertEquals("FeatureCollection",plain.featureCollection.get("type"));
    }
}
