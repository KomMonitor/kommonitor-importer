package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import java.nio.charset.StandardCharsets;
import java.nio.charset.Charset;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

class AnalysisPreviewTest {
    private PreviewService service;
    private SourceInspector inspector;
    private ConverterRepository repository;
    private FeatureDecoder decoder;
    @BeforeEach void setup() throws Exception {
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var monitor=new ImportMonitor();
        decoder=new FeatureDecoder(geometry,monitor);repository=mock(ConverterRepository.class);
        for(AbstractConverter converter:List.of(new TableConverter_indicator(decoder),new GeoJsonConverter(decoder),new APIFeaturesConverter(decoder),new WFSv1Converter(decoder),new ShapeConverter(decoder))) {
            converter.afterPropertiesSet();when(repository.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        }
        inspector=new SourceInspector(repository);service=new PreviewService(repository,inspector,monitor,tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build());
    }
    private PreviewRequest request() {
        var request=new PreviewRequest();
        request.converter=new ConverterDefinitionType().name("Tabelle_Zeitreihe_zu_Indikator").mimeType("text/csv").encoding("UTF-8").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL).parameters(new ArrayList<>(List.of(new ParameterValueType().name("Trennzeichen").value(";"))));
        request.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("ags").keepMissingOrNullValueIndicator(false).timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("wert").timestampProperty("datum")));
        return request;
    }
    @Test void browserCsvIndicatorPreviewRequestConvertsGroupedValues() throws Exception {
        var request=request();
        request.converter.setEncoding("ISO-8859-1");
        request.converter.getParameters().add(new ParameterValueType().name("Datumsformat").value("yyyy-MM-dd"));
        request.converter.getParameters().add(new ParameterValueType().name("Arbeitsblatt").value("table"));
        request.indicatorPropertyMapping.setKeepMissingOrNullValueIndicator(true);
        request.limit=50;request.checks=new Checks();
        var reference=new Reference();reference.keys=Set.of("001","002");
        reference.minimum=10d;reference.maximum=20d;
        reference.dates.put("001",Set.of(java.time.LocalDate.parse("2025-01-01")));
        byte[] source="ags;datum;wert\n001;2026-01-01;12,1\n002;2026-01-01;13,2\n001;2026-02-01;14,3\n002;2026-02-01;15,4\n".getBytes(StandardCharsets.ISO_8859_1);
        var result=service.preview("browser",source,request,reference);
        assertEquals(4,result.checkedRows);assertEquals(2,result.rows.size());
        assertEquals(12.1f,((IndicatorValue)result.rows.get(0).converted()).getTimeSeriesValueList().get(0).getValue());
        assertFalse(result.findings.stream().anyMatch(f->f.severity().equals("ERROR")));
    }
    @Test void asciiCsvDefaultsToUtf8() throws Exception {
        byte[] source = "ags;datum;wert\n001;2026-01-01;12\n".getBytes(StandardCharsets.US_ASCII);
        try (var document = new StructureAnalyzer().analyze(source, "text/csv", null, ";", null, null)) {
            assertEquals("UTF-8", document.encoding);
        }
    }

    @Test void csvAnalysisAndConversionPreserveAccentedKeys() throws Exception {
        for (Charset encoding : List.of(StandardCharsets.UTF_8, StandardCharsets.ISO_8859_1)) {
            byte[] source = ("ags;datum;wert\nRüttenscheid;2026-01-01;12\n"
                    + "Altendorf-Süd;2026-01-01;13\n").getBytes(encoding);
            try (var document = new StructureAnalyzer().analyze(source, "text/csv", null, ";", null, null)) {
                assertEquals(encoding.name(), document.encoding);
            }
            var request = request();
            request.converter.setEncoding(encoding.name());
            request.converter.setEncodingMethod(ConverterDefinitionType.EncodingMethodEnum.AUTO);
            var result = service.preview("encoding", source, request);
            assertEquals(Set.of("Rüttenscheid", "Altendorf-Süd"), result.rows.stream()
                    .map(row -> ((IndicatorValue) row.converted()).getSpatialReferenceKey())
                    .collect(java.util.stream.Collectors.toSet()));
        }
    }
    @Test void previewUsesActualConverterAndAllGroupedSourcePositions() throws Exception {
        byte[] source="ags;datum;wert;alternative\n001;2025-01-01;12;99\n\n001;2025-03-01;15;98\n".getBytes(StandardCharsets.UTF_8);
        var request=request();request.checks=new Checks();request.checks.referenceKeys=List.of("001");request.checks.timeIntervalMonths=1;
        Reference reference=new Reference();reference.keys=java.util.Set.of("001");reference.intervalMonths=1;reference.dates.put("001",java.util.Set.of(java.time.LocalDate.parse("2025-01-01")));
        Preview result=service.preview("session",source,request,reference);
        assertEquals(1,result.rows.size());var value=(IndicatorValue)result.rows.get(0).converted();
        assertEquals("001",value.getSpatialReferenceKey());assertEquals(12f,value.getTimeSeriesValueList().get(0).getValue());
        assertEquals(List.of(2L,4L),result.rows.get(0).sourcePositions().stream().map(Position::row).toList());
        assertTrue(result.findings.stream().anyMatch(f->f.code().equals("TIME_GAP")&&f.sourcePosition().row()==4));
        String fingerprint=result.configurationFingerprint;
        request.indicatorPropertyMapping.getTimeseriesMappings().get(0).setIndicatorValueProperty("alternative");
        Preview changed=service.preview("session",source,request);
        assertNotEquals(fingerprint,changed.configurationFingerprint);
        assertEquals(99f,((IndicatorValue)changed.rows.get(0).converted()).getTimeSeriesValueList().get(0).getValue());
    }
    @Test void missingBusinessReferencesAreNotClaimedAsPassed() throws Exception {
        Preview result=service.preview("id","ags;datum;wert\n001;2025-01-01;12\n".getBytes(StandardCharsets.UTF_8),request());
        for(String category:List.of("KEY","TIME_GAP","OUTLIER","GEOMETRY_COUNT")) assertTrue(result.findings.stream().anyMatch(f->f.category().equals(category)&&f.code().equals("NOT_CHECKABLE")),category);
    }
    @Test void indicatorMapUsesAllConvertedAreasAndOnlyAuthorizedGeometry() throws Exception {
        var request = request();
        request.limit = 1;
        var reference = new Reference();
        reference.keys = Set.of("001", "002", "003", "004");
        reference.geometrySrid = 4326;
        var json = new ObjectMapper();
        var north = new LinkedHashMap<JsonNode, String>();
        north.put(json.readTree("{\"type\":\"Point\",\"coordinates\":[7,51]}"), "Nord");
        north.put(json.readTree("{\"type\":\"Point\",\"coordinates\":[7.1,51]}"), "Alt-Nord");
        reference.geometriesByKey.put("001", north);
        reference.geometriesByKey.put("002", Map.of(json.readTree("{\"type\":\"Point\",\"coordinates\":[8,51]}"), ""));
        reference.geometriesByKey.put("003", Map.of(json.readTree("{\"type\":\"Point\",\"coordinates\":[9,51]}"), "Nicht betroffen"));
        reference.geometriesByKey.put("004", Map.of(json.readTree("{\"type\":\"Point\",\"coordinates\":[9.1,51]}"), "Ungültig"));
        // Geometry without an authorized key is never returned.
        reference.geometriesByKey.put("999", Map.of(json.readTree("{\"type\":\"Point\",\"coordinates\":[10,51]}"), "Nicht autorisiert"));
        byte[] source = """
                ags;datum;wert
                001;2025-01-01;12
                001;2025-02-01;15
                002;2025-01-01;13
                004;2025-01-01;nicht-numerisch
                999;2025-01-01;14
                """.getBytes(StandardCharsets.UTF_8);

        var result = service.preview("map", source, request, reference);
        assertEquals(1, result.rows.size());
        assertTrue(result.truncated);
        JsonNode features = json.valueToTree(result.featureCollection.get("features"));
        List<String> keys = new ArrayList<>();
        for (JsonNode feature : features) {
            keys.add(feature.path("id").asText());
            assertTrue(feature.path("properties").isObject());
        }
        assertEquals(2, Collections.frequency(keys, "001"));
        assertEquals(1, Collections.frequency(keys, "002"));
        assertEquals(3, keys.size());
        assertEquals(json.readTree("{\"name\":\"Nord\"}"), features.get(0).path("properties"));
        assertEquals(json.readTree("{\"name\":\"Alt-Nord\"}"), features.get(1).path("properties"));
        assertTrue(features.get(2).path("properties").isEmpty());
        assertTrue(result.findings.stream().anyMatch(f -> f.code().equals("UNKNOWN_KEY") && f.count() == 1));
    }
    @Test void indicatorMapReprojectsAuthorizedGeometryAndLeavesUnavailableShapesAdvisory() throws Exception {
        var reference = new Reference();
        reference.keys = Set.of("001", "002");
        reference.geometrySrid = 25832;
        var json = new ObjectMapper();
        reference.geometriesByKey.put("001", Map.of(json.readTree("{\"type\":\"Point\",\"coordinates\":[500000,5700000]}"), ""));
        reference.geometriesByKey.put("002", Map.of(json.readTree("{\"type\":\"Point\",\"coordinates\":[]}"), ""));
        byte[] source = "ags;datum;wert\n001;2025-01-01;12\n002;2025-01-01;13\n".getBytes(StandardCharsets.UTF_8);

        var projected = service.preview("map", source, request(), reference);
        assertEquals("EPSG:4326", projected.outputCrs);
        JsonNode features = json.valueToTree(projected.featureCollection.get("features"));
        assertEquals(1, features.size());
        JsonNode coordinates = features.get(0).path("geometry").path("coordinates");
        assertEquals(9.0, coordinates.get(0).asDouble(), 0.001);
        assertEquals(51.45, coordinates.get(1).asDouble(), 0.05);
        assertTrue(projected.findings.stream().anyMatch(f -> f.code().equals("INDICATOR_MAP_INCOMPLETE")
                && f.count() == 1 && f.severity().equals("NOTE")));

        reference.geometrySrid = null;
        var unknownCrs = service.preview("map", source, request(), reference);
        assertEquals(2, unknownCrs.rows.size());
        assertTrue(((List<?>) unknownCrs.featureCollection.get("features")).isEmpty());
        assertFalse(unknownCrs.findings.stream().anyMatch(f -> f.severity().equals("ERROR")));
    }
    @Test void indicatorMapLimitsFeatureCountSeparatelyFromTheValueTable() throws Exception {
        var reference = new Reference();
        reference.keys = new HashSet<>();
        reference.geometrySrid = 4326;
        var geometry = new ObjectMapper().readTree("{\"type\":\"Point\",\"coordinates\":[7,51]}");
        var source = new StringBuilder("ags;datum;wert\n");
        for (int index = 120; index >= 1; index--) {
            String key = Integer.toString(1000 + index);
            reference.keys.add(key);
            reference.geometriesByKey.put(key, Map.of(geometry, ""));
            source.append(key).append(";2025-01-01;12\n");
        }
        var request = request();
        request.limit = 2;

        var preview = service.preview("bounded-map", source.toString().getBytes(StandardCharsets.UTF_8), request, reference);
        assertEquals(120, preview.checkedRows);
        assertEquals(2, preview.rows.size());
        JsonNode features = new ObjectMapper().valueToTree(preview.featureCollection.get("features"));
        assertEquals(100, features.size());
        assertEquals("1001", features.get(0).path("id").asText());
        assertEquals("1100", features.get(99).path("id").asText());
        assertTrue(preview.findings.stream().anyMatch(f -> f.code().equals("INDICATOR_MAP_TRUNCATED")
                && f.count() == 100 && f.severity().equals("NOTE")));
    }
    @Test void oversizedGeometryIsSkippedAndDoesNotSuppressTheFollowingArea() throws Exception {
        var reference = new Reference();
        reference.keys = Set.of("001", "002");
        reference.geometrySrid = 4326;
        var json = new ObjectMapper();
        reference.geometriesByKey.put("001", Map.of(json.readTree(
                "{\"type\":\"MultiPoint\",\"coordinates\":[" + "[7,51],".repeat(42_000) + "[7,51]]}"), ""));
        reference.geometriesByKey.put("002", Map.of(json.readTree("{\"type\":\"Point\",\"coordinates\":[8,51]}"), ""));
        byte[] source = "ags;datum;wert\n001;2025-01-01;12\n002;2025-01-01;13\n".getBytes(StandardCharsets.UTF_8);

        var preview = service.preview("bounded-map", source, request(), reference);
        assertEquals(2, preview.rows.size());
        JsonNode features = json.valueToTree(preview.featureCollection.get("features"));
        assertEquals(1, features.size());
        assertEquals("002", features.get(0).path("id").asText());
        assertTrue(preview.findings.stream().anyMatch(f -> f.code().equals("INDICATOR_MAP_TRUNCATED")
                && f.severity().equals("NOTE")));
    }
    @Test void ogcSnapshotProducesExistingConverterGeometryInWgs84() throws Exception {
        String json="{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{\"id\":\"001\",\"name\":\"Nord\"},\"geometry\":{\"type\":\"Point\",\"coordinates\":[7,51]}}]}";
        var request=new PreviewRequest();request.converter=new ConverterDefinitionType().name("OGC API - Features").mimeType("application/geo+json").encoding("UTF-8").parameters(new ArrayList<>());
        request.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("id").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
        request.checks=new Checks();request.checks.expectedGeometryCount=1;
        Preview result=service.preview("ogc",json.getBytes(StandardCharsets.UTF_8),request);
        assertEquals("EPSG:4326",result.outputCrs);assertEquals(1,result.rows.size());
        var features=(List<?>)result.featureCollection.get("features");assertEquals(1,features.size());
        var geometry=((Map<?,?>)features.get(0)).get("geometry");assertEquals("Point",new ObjectMapper().valueToTree(geometry).path("type").asText());
        assertTrue(result.findings.stream().anyMatch(f->f.category().equals("GEOMETRY_COUNT")&&f.code().equals("CHECKED_OK")));
    }
    @Test void outlierComparesHistoricalRangeAndDoesNotBlockImport() throws Exception {
        var request=request();var reference=new Reference();reference.minimum=1d;reference.maximum=3d;
        var result=service.preview("stats","ags;datum;wert\n001;2025-01-01;1\n001;2025-02-01;2\n001;2025-03-01;2\n001;2025-04-01;3\n001;2025-05-01;100\n".getBytes(StandardCharsets.UTF_8),request,reference);
        var hint=result.findings.stream().filter(f->f.code().equals("OUTLIER")).findFirst().orElseThrow();
        assertEquals("WARNING",hint.severity());assertTrue(hint.reference().contains("Bestandsspannweite"));assertEquals(6,hint.sourcePosition().row());assertEquals(1,hint.count());
    }
    @Test void geometryChecksIncludeFeaturesBeyondPreviewLimitWithoutRepair() throws Exception {
        String json="{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{\"id\":\"001\",\"name\":\"Nord\"},\"geometry\":{\"type\":\"Point\",\"coordinates\":[7,51]}},{\"type\":\"Feature\",\"properties\":{\"id\":\"002\",\"name\":\"Zweifelhaft\"},\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[[200,0],[202,2],[200,2],[202,0],[200,0]]]}}]}";
        var request=new PreviewRequest();request.converter=new ConverterDefinitionType().name("OGC API - Features").mimeType("application/geo+json").encoding("UTF-8").parameters(new ArrayList<>());
        request.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("id").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);request.limit=1;
        var result=service.preview("geometry",json.getBytes(StandardCharsets.UTF_8),request);
        assertEquals(1,result.rows.size());assertTrue(result.truncated);assertEquals(2,result.checkedRows);
        assertTrue(result.findings.stream().anyMatch(f->f.code().equals("CRS_COORDINATE_RANGE")&&f.severity().equals("DECISION")));
        assertTrue(result.findings.stream().anyMatch(f->f.code().equals("INVALID_CONVERTED_GEOMETRY")&&f.sourcePosition().row()==2));
        assertTrue(result.findings.stream().anyMatch(f->f.code().equals("CONVERTED_COORDINATE_RANGE")&&f.sourcePosition().row()==2));
    }
    @Test void wfsCannotRequestUnapprovedExternalSchemas() {
        var definition=new ConverterDefinitionType().name("WFS_v1").mimeType("application/xml").encoding("UTF-8").schema("http://schemas.opengis.net/wfs/1.0.0/wfs.xsd").parameters(new ArrayList<>());
        assertThrows(IllegalArgumentException.class,()->inspector.inspect("<FeatureCollection xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:schemaLocation=\"ns http://127.0.0.1/schema.xsd\"/>".getBytes(StandardCharsets.UTF_8),definition));
        assertThrows(AnalysisRejectedException.class,()->inspector.inspect("<?xml version=\"1.0\" encoding=\"UTF-16\"?><!DOCTYPE x [<!ENTITY secret SYSTEM 'file:///never-read'>]><x>&secret;</x>".getBytes(StandardCharsets.UTF_16),definition));
        assertThrows(AnalysisRejectedException.class,()->inspector.inspect("<?xml version=\"1.0\" encoding=\"UTF-16\"?><x xmlns:a=\"http://www.w3.org/2001/XMLSchema-instance\" a:schemaLocation=\"ns http://example.invalid/schema.xsd\"/>".getBytes(StandardCharsets.UTF_16),definition));
    }
    @Test void excelDateTextKeyDecimalAndFormulaHaveImportParity() throws Exception {
        byte[] source=getClass().getResourceAsStream("/b2/iso-timeseries.xlsx").readAllBytes();
        var request=request();request.converter.setMimeType("application/excel-spreadsheet");request.converter.getParameters().add(new ParameterValueType().name("Arbeitsblatt").value("Daten"));
        var document=inspector.inspect(source,request.converter);
        assertEquals(2,document.structures.size());assertEquals("001",document.sampleRows.get(0).values().get("ags"));
        assertEquals("2025-01-01",document.sampleRows.get(0).values().get("datum"));
        assertEquals("C2*2",document.sampleRows.get(0).values().get("berechnet"));
        var result=service.preview("excel",source,request);
        assertEquals(2,result.rows.size());assertEquals(12.1f,((IndicatorValue)result.rows.get(0).converted()).getTimeSeriesValueList().get(0).getValue());
        assertTrue(result.findings.stream().anyMatch(f->f.code().equals("FORMULA_UNEVALUATED")));
        request.indicatorPropertyMapping.getTimeseriesMappings().get(0).setIndicatorValueProperty("berechnet");
        var formula=service.preview("formula",source,request);
        assertTrue(formula.findings.stream().anyMatch(f->f.code().equals("CONVERSION_FAILED")));
    }
    @Test void shapefileUsesExistingReaderCrsAndConvertedGeometries() throws Exception {
        byte[] source=getClass().getResourceAsStream("/b2/shape-utm32.zip").readAllBytes();
        var request=new PreviewRequest();request.converter=new ConverterDefinitionType().name("Shapefile (ZIP-Ordner mit .shp, .dbf, .prj)").mimeType("application/zip").encoding("UTF-8").parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:25832"))));
        request.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("gebiet").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
        var document=inspector.inspect(source,request.converter);assertEquals("EPSG:25832",document.crs);assertEquals(6,document.sourceRows.size());
        var result=service.preview("shape",source,request);assertEquals(6,result.rows.size());assertEquals(6,((List<?>)result.featureCollection.get("features")).size());
        assertTrue(result.rows.stream().allMatch(row->!row.sourcePositions().isEmpty()));
    }
    @Test void missingShapefileIndexIsRejectedBeforeReaderCanRepairIt() throws Exception {
        byte[] source=getClass().getResourceAsStream("/b2/shape-missing-shx.zip").readAllBytes();
        var definition=new ConverterDefinitionType().name("Shapefile (ZIP-Ordner mit .shp, .dbf, .prj)").mimeType("application/zip").encoding("UTF-8").parameters(new ArrayList<>());
        try(var document=inspector.inspect(source,definition)){assertFalse(document.sampleRows.isEmpty());}
    }
    @Test void schemaFreeWfsResponseSupportsActualPreview() throws Exception {
        byte[] source=getClass().getResourceAsStream("/getWfs100FeatureResponseTest.xml").readAllBytes();
        var request=new PreviewRequest();request.converter=new ConverterDefinitionType().name("WFS_v1").mimeType("application/xml").encoding("UTF-8").schema("http://schemas.opengis.net/wfs/1.0.0/wfs.xsd").parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:25832"))));
        request.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("Baublock_ID").nameProperty("Baublock_ID").keepAttributes(false).keepMissingOrNullValueAttributes(false);
        var result=service.preview("wfs",source,request);assertEquals(3,result.rows.size());assertEquals(3,((List<?>)result.featureCollection.get("features")).size());
    }
    @Test void schemaFreeWfs11ResponseSupportsActualPreview() throws Exception {
        byte[] source=getClass().getResourceAsStream("/b2/wfs11-response.gml").readAllBytes();
        var request=new PreviewRequest();request.converter=new ConverterDefinitionType().name("WFS_v1").mimeType("application/xml").encoding("UTF-8").schema("http://schemas.opengis.net/wfs/1.1.0/wfs.xsd").parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:4326"))));
        request.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("gebiet").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
        var result=service.preview("wfs11",source,request);assertEquals(6,result.rows.size());assertEquals(6,((List<?>)result.featureCollection.get("features")).size());
    }
}
