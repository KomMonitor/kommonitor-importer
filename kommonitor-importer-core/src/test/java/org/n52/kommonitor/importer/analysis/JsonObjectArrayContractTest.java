package org.n52.kommonitor.importer.analysis;

import org.junit.jupiter.api.Test;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JsonObjectArrayContractTest {
    private static final byte[] SOURCE = ("[{\"ID\":\"001\",\"parent\":\"010\",\"DATE_2024-12-31\":12.5,"
            + "\"DATE_2025-12-31\":null,\"DATE_2025-02-30\":3}]").getBytes(StandardCharsets.UTF_8);
    private final StructureAnalyzer analyzer = new StructureAnalyzer();

    @Test void analyzesArrayPreservingKeysAndRejectingInvalidDates() throws Exception {
        try (var doc = analyzer.analyze(SOURCE,"application/json","UTF-8",null,null,null)) {
            assertEquals("objects",doc.selectedStructure);
            assertEquals("001",doc.sourceRows.get(0).values().get("ID"));
            assertEquals(1,doc.sourceRows.get(0).sourcePosition().row());
            var tree = tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().disable(tools.jackson.databind.cfg.DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build().valueToTree(doc);
            assertEquals(2,tree.path("timeseriesSuggestions").size());
            assertEquals("2024-12-31",tree.path("timeseriesSuggestions").get(0).path("timestamp").asText());
            assertTrue(doc.findings.stream().anyMatch(f->f.code().equals("INVALID_DATE_FIELD") && f.message().contains("DATE_2025-02-30")));
        }
    }

    @Test void rejectsNestedArraysAndGeojsonConfusion() throws Exception {
        for (String source : List.of("[{\"ID\":{\"nested\":1}}]","[1]","[{\"ID\":[]} ]","[{\"ID\":1,\"ID\":2}]","[] {}"))
            assertThrows(Exception.class,()->analyzer.analyze(source.getBytes(StandardCharsets.UTF_8),"application/json","UTF-8",null,null,null));
        assertThrows(Exception.class,()->analyzer.analyze(SOURCE,"application/geo+json","UTF-8",null,null,null));
        try(var doc=analyzer.analyze("{\"type\":\"FeatureCollection\",\"features\":[]}".getBytes(StandardCharsets.UTF_8),"application/json","UTF-8",null,null,null)) {
            assertEquals("features",doc.selectedStructure);
        }
    }

    @Test void converterUsesDecoderAndPreviewForSameSnapshot() throws Exception {
        var geometry = new GeometryHelper();geometry.afterPropertiesSet();var monitor = new ImportMonitor();
        var decoder = new FeatureDecoder(geometry,monitor);
        var converter = (AbstractConverter) Class.forName("org.n52.kommonitor.importer.converter.JsonObjectArrayIndicatorConverter")
                .getConstructor(FeatureDecoder.class).newInstance(decoder);
        converter.afterPropertiesSet();
        assertEquals("JSON-Objektarray-Indikator",converter.getName());
        assertEquals(Set.of("FILE","HTTP"),converter.getSupportedDatasources());
        var definition = new ConverterDefinitionType().name(converter.getName()).mimeType("application/json").encoding("UTF-8")
                .encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL).parameters(List.of());
        var mapping = new IndicatorPropertyMappingType().spatialReferenceKeyProperty("ID").keepMissingOrNullValueIndicator(true)
                .timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("DATE_2024-12-31").timestamp(LocalDate.parse("2024-12-31")),
                        new TimeseriesMappingType().indicatorValueProperty("DATE_2025-12-31").timestamp(LocalDate.parse("2025-12-31"))));
        byte[] unchanged=SOURCE.clone();
        var values = converter.convertIndicators(definition,new Dataset<>(new ByteArrayInputStream(SOURCE)),mapping);
        assertEquals("001",values.get(0).getSpatialReferenceKey());
        assertEquals(12.5f,values.get(0).getTimeSeriesValueList().get(0).getValue());
        assertNull(values.get(0).getTimeSeriesValueList().get(1).getValue());
        var repo=mock(ConverterRepository.class);when(repo.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        var request=new AnalysisModels.PreviewRequest();request.converter=definition;request.indicatorPropertyMapping=mapping;
        var preview=new PreviewService(repo,new SourceInspector(repo),monitor,tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build()).preview("raw",SOURCE,request);
        assertEquals("001",((IndicatorValue)preview.rows.get(0).converted()).getSpatialReferenceKey());
        assertEquals(1,preview.rows.get(0).sourcePositions().get(0).row());
        assertArrayEquals(unchanged,SOURCE);
        var snapshot=java.nio.file.Files.createTempFile("raw-json-", ".json");
        try {
            java.nio.file.Files.write(snapshot,SOURCE);
            var fromFile=converter.convertIndicators(definition,new Dataset<>(snapshot.toFile()),mapping);
            assertEquals(values.get(0).getTimeSeriesValueList().get(0).getValue(),fromFile.get(0).getTimeSeriesValueList().get(0).getValue());
            assertArrayEquals(unchanged,java.nio.file.Files.readAllBytes(snapshot));
        } finally {java.nio.file.Files.deleteIfExists(snapshot);}
        mapping.setKeepMissingOrNullValueIndicator(false);
        assertEquals(1,converter.convertIndicators(definition,new Dataset<>(new ByteArrayInputStream(SOURCE)),mapping).get(0).getTimeSeriesValueList().size());
        var aggregation=new AggregationType().spatialReferenceKeyProperty("parent");
        assertFalse(converter.convertIndicators(definition,new Dataset<>(new ByteArrayInputStream(SOURCE)),mapping,List.of(aggregation)).get(0).getUpperSpatialUnitReferences().isEmpty());
    }

    @Test void xyCatalogUsesColumnNames() {
        var converter=new TableConverter_latLon(null);converter.afterPropertiesSet();
        assertTrue(converter.getConverterParameters().stream().filter(p->p.getName().startsWith("X_Koordinat")||p.getName().startsWith("Y_Koordinat"))
                .allMatch(p->p.getType()==ConverterParameter.ParameterTypeValues.STRING));
    }

    @Test void previewReportsDatesBeyondItsRowLimit() throws Exception {
        byte[] source = """
                [{"ID":"001","DATE_2024-12-31":12.5},
                 {"ID":"002","DATE_2025-12-31":13.5}]
                """.getBytes(StandardCharsets.UTF_8);
        var geometry = new GeometryHelper();
        geometry.afterPropertiesSet();
        var monitor = new ImportMonitor();
        var converter = new JsonObjectArrayIndicatorConverter(new FeatureDecoder(geometry, monitor));
        converter.afterPropertiesSet();
        var repo = mock(ConverterRepository.class);
        when(repo.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        var request = new AnalysisModels.PreviewRequest();
        request.converter = new ConverterDefinitionType().name(converter.getName())
                .mimeType("application/json").encoding("UTF-8");
        try (var document = analyzer.analyze(source, "application/json", null, null, null, null)) {
            request.indicatorPropertyMapping = new IndicatorPropertyMappingType()
                    .spatialReferenceKeyProperty("ID").keepMissingOrNullValueIndicator(false)
                    .timeseriesMappings(document.timeseriesSuggestions);
        }
        request.limit = 1;
        var preview = new PreviewService(repo, new SourceInspector(repo), monitor, new ObjectMapper())
                .preview("limited", source, request);

        assertTrue(preview.truncated);
        assertEquals(1, preview.rows.size());
        var dates = preview.findings.stream().filter(finding -> finding.code().equals("IMPORT_DATES"))
                .findFirst().orElseThrow();
        assertEquals(2, dates.count());
        assertTrue(dates.message().contains("2024-12-31"));
        assertTrue(dates.message().contains("2025-12-31"));
    }

    @Test void parserBoundsAndAnalysisDeadlineRemainEffective() {
        var byteLimit=assertThrows(IOException.class,()->JsonObjectArrayParser.parse(new InputStream() {
            boolean start=true;
            @Override public int read() {if(start) {start=false;return '[';}return ' ';}
            @Override public int read(byte[] bytes,int offset,int length) {Arrays.fill(bytes,offset,offset+length,(byte)' ');if(start){bytes[offset]='[';start=false;}return length;}
        }));
        assertTrue(byteLimit.getMessage().contains("20 MiB"));
        String tooMany="["+"{\"ID\":1},".repeat(100000)+"{\"ID\":1}]";
        var rows=assertThrows(IOException.class,()->JsonObjectArrayParser.parse(new ByteArrayInputStream(tooMany.getBytes(StandardCharsets.UTF_8))));
        assertTrue(rows.getMessage().contains("100000"));
        var wide=new StringBuilder("[{");
        for(int i=0;i<1001;i++) {if(i>0)wide.append(',');wide.append('"').append(i).append("\":0");}
        wide.append("}]");
        assertThrows(IOException.class,()->JsonObjectArrayParser.parse(new ByteArrayInputStream(wide.toString().getBytes(StandardCharsets.UTF_8))));
        try(var budget=new AnalysisBudget(-1)) {
            assertThrows(AnalysisRejectedException.class,()->JsonObjectArrayParser.parse(new ByteArrayInputStream(SOURCE)));
        }
    }

    @Test void structureFailuresNameRowAndFieldAndUtf8BomIsSupported() throws Exception {
        var invalid=assertThrows(IOException.class,()->JsonObjectArrayParser.parse(new ByteArrayInputStream("[{\"ID\":{}}]".getBytes(StandardCharsets.UTF_8))));
        assertTrue(invalid.getMessage().contains("row 1 field 'ID'"));
        var publicFailure=assertThrows(AnalysisRejectedException.class,()->analyzer.analyze("[{\"ID\":{}}]".getBytes(StandardCharsets.UTF_8),"application/json","UTF-8",null,null,null));
        assertEquals("JSON_ARRAY_INVALID",publicFailure.getCode());
        assertTrue(publicFailure.getMessage().contains("row 1 field 'ID'"));
        var valid=JsonObjectArrayParser.parse(new ByteArrayInputStream("\uFEFF[{\"ID\":\"001\",\"name\":\"M\u00fcnster\"}]".getBytes(StandardCharsets.UTF_8)));
        assertEquals("M\u00fcnster",valid.rows().get(0).values().get("name"));
        assertThrows(IOException.class,()->JsonObjectArrayParser.parse(new ByteArrayInputStream(new byte[]{'[','{','"','x','"',':','"',(byte)0xff,'"','}',']'})));
    }
}
