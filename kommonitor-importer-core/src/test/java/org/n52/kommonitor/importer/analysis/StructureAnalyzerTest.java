package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;
import static org.junit.jupiter.api.Assertions.*;

class StructureAnalyzerTest {
    private JsonNode analyze(String csv) throws Exception {
        Class<?> type = Class.forName("org.n52.kommonitor.importer.analysis.StructureAnalyzer");
        Object analyzer = type.getConstructor().newInstance();
        Object result = type.getMethod("analyze", byte[].class, String.class, String.class, String.class, String.class, String.class)
            .invoke(analyzer, csv.getBytes(StandardCharsets.UTF_8), "text/csv", null, null, null, null);
        return new ObjectMapper().valueToTree(result);
    }
    @Test void preservesLeadingZeroKeysAndPhysicalPositions() throws Exception {
        JsonNode result = analyze("ags;datum;wert\n001;2025-01-01;12\n\n002;2025-02-01;14\n");
        assertEquals(";", result.path("separator").asText());
        assertEquals("001", result.path("sampleRows").get(0).path("values").path("ags").asText());
        assertEquals(4, result.path("sampleRows").get(1).path("sourcePosition").path("row").asInt());
        assertTrue(result.path("suggestions").toString().contains("KEY"));
    }
    @Test void quotedSeparatorsDoNotBecomeColumns() throws Exception {
        JsonNode result = analyze("id;name;value\n01;\"Nord;West\";3\n");
        assertEquals(3, result.path("structures").get(0).path("columns").size());
        assertEquals("Nord;West", result.path("sampleRows").get(0).path("values").path("name").asText());
    }

    @Test void transliteratedKeyIsNotAValueSuggestionInCsv() throws Exception {
        byte[] source = "gebietsschluessel;datum;wert\n001;2025-01-01;12\n002;2025-02-01;14\n"
                .getBytes(StandardCharsets.UTF_8);
        try (Document result = new StructureAnalyzer().analyze(source, "text/csv", "UTF-8", null, null, null)) {
            assertTransliteratedKeySuggestions(result);
        }
    }

    @Test void transliteratedKeyIsNotAValueSuggestionInXlsx() throws Exception {
        byte[] source;
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Daten");
            var header = sheet.createRow(0);
            List<String> columns = List.of("gebietsschluessel", "datum", "wert");
            for (int index = 0; index < columns.size(); index++) header.createCell(index).setCellValue(columns.get(index));
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue("001");
            row.createCell(1).setCellValue("2025-01-01");
            row.createCell(2).setCellValue(12);
            workbook.write(output);
            source = output.toByteArray();
        }
        try (Document result = new StructureAnalyzer().analyze(source,
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "UTF-8", null, null, null)) {
            assertTransliteratedKeySuggestions(result);
        }
    }

    private void assertTransliteratedKeySuggestions(Document result) {
        assertEquals(List.of("gebietsschluessel"), result.suggestions.stream()
                .filter(suggestion -> suggestion.role().equals("KEY")).map(Suggestion::column).toList());
        assertEquals(List.of("wert"), result.suggestions.stream()
                .filter(suggestion -> suggestion.role().equals("VALUE")).map(Suggestion::column).toList());
        assertEquals(List.of("datum"), result.suggestions.stream()
                .filter(suggestion -> suggestion.role().equals("TIME")).map(Suggestion::column).toList());
        assertEquals("001", result.sampleRows.get(0).values().get("gebietsschluessel"));
    }
}
