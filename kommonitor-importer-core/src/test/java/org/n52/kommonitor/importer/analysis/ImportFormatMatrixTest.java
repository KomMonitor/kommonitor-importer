package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.ObjectMapper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

/** Real readers, decoder and final-conversion parity. No remote acquisition or writer. */
class ImportFormatMatrixTest {
    private final ObjectMapper mapper = tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
    private ConverterRepository repository;
    private PreviewService previews;
    private SourceInspector inspector;
    private final EntityValidator validator = new EntityValidator();

    @BeforeEach void setup() throws Exception {
        var geometry = new GeometryHelper(); geometry.afterPropertiesSet();
        var monitor = new ImportMonitor(); var decoder = new FeatureDecoder(geometry, monitor);
        repository = mock(ConverterRepository.class);
        for (AbstractConverter converter : List.of(new TableConverter_indicator(decoder), new TableConverter_latLon(decoder),
                new GeoJsonConverter(decoder), new APIFeaturesConverter(decoder), new ShapeConverter(decoder), new WFSv1Converter(decoder))) {
            converter.afterPropertiesSet(); when(repository.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        }
        inspector = new SourceInspector(repository);
        previews = new PreviewService(repository, inspector, monitor, mapper);
    }

    private ConverterDefinitionType definition(String name, String mime) {
        return new ConverterDefinitionType().name(name).mimeType(mime).encoding("UTF-8")
                .encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL)
                .parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:4326"))));
    }
    private IndicatorPropertyMappingType indicator(String key, String value) {
        return new IndicatorPropertyMappingType().spatialReferenceKeyProperty(key).keepMissingOrNullValueIndicator(false)
                .timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty(value).timestamp(LocalDate.of(2025, 1, 1))));
    }
    private SpatialResourcePropertyMappingType spatial(String key) {
        return new SpatialResourcePropertyMappingType().identifierProperty(key).nameProperty("name")
                .keepAttributes(false).keepMissingOrNullValueAttributes(false);
    }
    private byte[] geojson(String name, String value) {
        return ("{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{\"id\":\"001\",\"name\":\"" + name +
                "\",\"wert\":\"" + value + "\"},\"geometry\":{\"type\":\"Point\",\"coordinates\":[7,51]}}]}").getBytes(StandardCharsets.UTF_8);
    }
    record Case(String label, byte[] bytes, ConverterDefinitionType definition, String key, String value, int count, boolean spatial) {}

    private List<Case> cases() throws Exception {
        var cases = new ArrayList<Case>();
        byte[] csv = "id;name;wert;x;y\n001;Nord;12,1;7;51\n".getBytes(StandardCharsets.UTF_8);
        byte[] xlsx;
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Daten"); var header = sheet.createRow(0); var row = sheet.createRow(1);
            String[] names = {"id", "name", "wert", "x", "y"};
            for (int i = 0; i < names.length; i++) header.createCell(i).setCellValue(names[i]);
            row.createCell(0).setCellValue("001"); row.createCell(1).setCellValue("Nord");
            row.createCell(2).setCellValue(12.1); row.createCell(3).setCellValue(7); row.createCell(4).setCellValue(51);
            workbook.write(output); xlsx = output.toByteArray();
        }
        for (String mime : List.of("text/csv", "application/excel-spreadsheet", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) {
            for (String name : List.of("Tabelle_Zeitreihe_zu_Indikator", "Tabelle_XY_Koordinate_zu_Punkt")) {
                var def = definition(name, mime); def.getParameters().add(new ParameterValueType().name("Trennzeichen").value(";"));
                def.getParameters().add(new ParameterValueType().name("Arbeitsblatt").value("Daten"));
                def.getParameters().add(new ParameterValueType().name("X_Koordinatenspalte_Rechtswert").value("x"));
                def.getParameters().add(new ParameterValueType().name("Y_Koordinatenspalte_Hochwert").value("y"));
                cases.add(new Case(mime + " " + name, mime.equals("text/csv") ? csv : xlsx, def, "id", "wert", 1, name.contains("Koordinate")));
            }
        }
        for (String name : List.of("GeoJSON", "OGC API - Features"))
            cases.add(new Case(name, geojson("Nord", "12.1"), definition(name, "application/geo+json"), "id", "wert", 1, true));
        var shape = definition("Shapefile (ZIP-Ordner mit .shp, .dbf, .prj)", "application/zip");
        shape.getParameters().get(0).setValue("EPSG:25832");
        cases.add(new Case("Shape", getClass().getResourceAsStream("/b2/shape-utm32.zip").readAllBytes(), shape, "gebiet", "gebiet", 6, true));
        var wfs = definition("WFS_v1", "application/xml").schema("http://schemas.opengis.net/wfs/1.1.0/wfs.xsd");
        cases.add(new Case("WFS 1.1", getClass().getResourceAsStream("/b2/wfs11-response.gml").readAllBytes(), wfs, "gebiet", "gebiet", 6, true));
        return cases;
    }

    @TestFactory Stream<DynamicTest> supportedReadersHavePreviewAndFinalConversionParity() throws Exception {
        return cases().stream().flatMap(c -> (c.spatial ? Stream.of(false, true) : Stream.of(false)).map(spatial ->
                DynamicTest.dynamicTest(c.label + (spatial ? " spatial" : " indicator"), () -> {
                    var request = new PreviewRequest(); request.converter = mapper.readValue(mapper.writeValueAsBytes(c.definition), ConverterDefinitionType.class);
                    request.limit = 1; request.checks = new Checks();
                    if (spatial) { request.spatialPropertyMapping = spatial(c.key); request.checks.expectedGeometryCount = c.count; }
                    else request.indicatorPropertyMapping = indicator(c.key, c.value);
                    assertEquals(c.count, inspector.inspect(c.bytes, request.converter).sourceRows.size());
                    var result = previews.preview(c.label, c.bytes, request);
                    assertEquals(1, result.rows.size()); assertEquals(c.count > 1, result.truncated);
                    assertTrue(result.findings.stream().noneMatch(f -> f.severity().equals("ERROR")), result.findings.toString());
                    assertFalse(result.rows.get(0).sourcePositions().isEmpty());
                    var converter = repository.getConverter(c.definition.getName()).orElseThrow();
                    // Use an independent definition, since XLSX conversion rewrites its separator internally.
                    var finalDef = mapper.readValue(mapper.writeValueAsBytes(c.definition), ConverterDefinitionType.class);
                    if (spatial) {
                        var values = converter.convertSpatialResources(finalDef, new Dataset<>(new ByteArrayInputStream(c.bytes)), request.spatialPropertyMapping);
                        assertEquals(c.count, values.size()); assertTrue(values.stream().allMatch(validator::isValid));
                        assertEquals(values.get(0).getId(), ((Map<?, ?>) result.rows.get(0).converted()).get("id"));
                        assertTrue(result.findings.stream().anyMatch(f -> f.category().equals("GEOMETRY_COUNT") && f.code().equals("CHECKED_OK")));
                    } else {
                        var values = converter.convertIndicators(finalDef, new Dataset<>(new ByteArrayInputStream(c.bytes)), request.indicatorPropertyMapping);
                        assertEquals(c.count, values.size()); assertTrue(values.stream().allMatch(v -> validator.isValid(v, false)));
                        var preview = (IndicatorValue) result.rows.get(0).converted();
                        var actual = values.stream().filter(v -> v.getSpatialReferenceKey().equals(preview.getSpatialReferenceKey())).findFirst().orElseThrow();
                        assertEquals(actual.getTimeSeriesValueList().get(0).getValue(), preview.getTimeSeriesValueList().get(0).getValue());
                        assertEquals(LocalDate.of(2025, 1, 1), preview.getTimeSeriesValueList().get(0).getTimestamp());
                    }
                })));
    }

    @Test void previewFlagsSpatialResourcesRejectedByFinalHandlerValidation() throws Exception {
        var request = new PreviewRequest(); request.converter = definition("GeoJSON", "application/geo+json"); request.spatialPropertyMapping = spatial("id");
        byte[] bytes = geojson("", "12");
        var converted = repository.getConverter("GeoJSON").orElseThrow().convertSpatialResources(request.converter, new Dataset<>(new ByteArrayInputStream(bytes)), request.spatialPropertyMapping);
        assertFalse(validator.isValid(converted.get(0)));
        var result = previews.preview("invalid-name", bytes, request);
        assertTrue(result.findings.stream().anyMatch(f -> f.code().equals("FINAL_VALIDATION_FAILED") && f.severity().equals("WARNING") && f.sourcePosition().row() == 1));
    }

    @Test void previewFlagsIndicatorNullValueRejectedByFinalHandlerValidation() throws Exception {
        var request = new PreviewRequest(); request.converter = definition("GeoJSON", "application/geo+json"); request.indicatorPropertyMapping = indicator("id", "wert");
        byte[] bytes = geojson("Nord", "NaN");
        var converted = repository.getConverter("GeoJSON").orElseThrow().convertIndicators(request.converter, new Dataset<>(new ByteArrayInputStream(bytes)), request.indicatorPropertyMapping);
        assertFalse(validator.isValid(converted.get(0), false));
        var result = previews.preview("invalid-value", bytes, request);
        assertTrue(result.findings.stream().anyMatch(f -> f.code().equals("FINAL_VALIDATION_FAILED") && f.severity().equals("WARNING")));
    }

    @Test void finalValidationIncludesRowsBeyondDisplayedPreview() throws Exception {
        var request = new PreviewRequest(); request.converter = definition("GeoJSON", "application/geo+json"); request.spatialPropertyMapping = spatial("id"); request.limit = 1;
        var source = mapper.readTree(geojson("Nord", "12"));
        var invalid = mapper.readTree(geojson("", "13")).path("features").get(0);
        ((tools.jackson.databind.node.ObjectNode) invalid.path("properties")).put("id", "002");
        ((tools.jackson.databind.node.ArrayNode) source.path("features")).add(invalid);
        var result = previews.preview("hidden-invalid-name", mapper.writeValueAsBytes(source), request);
        assertEquals(1, result.rows.size()); assertTrue(result.truncated);
        assertTrue(result.findings.stream().anyMatch(f -> f.code().equals("FINAL_VALIDATION_FAILED") && f.sourcePosition().row() == 2));
    }

    @Test void explicitlyAllowedMissingIndicatorRetainsFinalHandlerSemantics() throws Exception {
        var request = new PreviewRequest(); request.converter = definition("GeoJSON", "application/geo+json"); request.indicatorPropertyMapping = indicator("id", "wert");
        request.indicatorPropertyMapping.setKeepMissingOrNullValueIndicator(true);
        var result = previews.preview("allowed-missing-value", geojson("Nord", "NaN"), request);
        assertEquals(1, result.rows.size());
        assertTrue(result.findings.stream().noneMatch(f -> f.severity().equals("ERROR")));
        assertNull(((IndicatorValue) result.rows.get(0).converted()).getTimeSeriesValueList().get(0).getValue());
    }
}
