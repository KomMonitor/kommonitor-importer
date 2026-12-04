package org.n52.kommonitor.importer.converter;

import org.geotools.data.simple.SimpleFeatureCollection;
import org.junit.jupiter.api.Test;
import org.n52.kommonitor.importer.analysis.AnalysisBudget;
import org.n52.kommonitor.importer.analysis.AnalysisRejectedException;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TableCsvTraversalTest {
    @Test void sequentialRowsDoNotRequireIndexedDataAccess() throws Exception {
        var rows = new CountedLinkedList();
        rows.add(new String[]{"id", "value"});
        for (int i = 0; i < 1000; i++) rows.add(new String[]{"id-" + i, String.valueOf(i)});

        var features = build(rows);

        assertEquals(1000, features.size());
        assertEquals(1, rows.indexedReads, "Only the header may use constant-cost get(0)");
        var values = attributes(features);
        assertTrue(values.contains(List.of("id-0", "0")));
        assertTrue(values.contains(List.of("id-999", "999")));
    }

    @Test void preservesHeaderFilteringEmptyRowsAndValuesForBothListTypes() throws Exception {
        List<String[]> rows = Arrays.asList(
                new String[]{"id", null, "value"},
                new String[]{"first", "ignored", "quoted; value\nnext line"},
                new String[]{"", null, ""},
                new String[]{},
                new String[]{"second", "ignored", ""},
                new String[]{"third"},
                new String[]{" ", "ignored", "0"});
        List<List<Object>> expected = List.of(
                List.of("first", "quoted; value\nnext line"), List.of("second", ""),
                Arrays.asList("third", null), List.of(" ", "0"));
        for (List<String[]> input : List.of(new ArrayList<>(rows), new LinkedList<>(rows))) {
            var features = build(input);
            assertEquals(List.of("id", "value"), features.getSchema().getAttributeDescriptors().stream()
                    .map(descriptor -> descriptor.getLocalName()).toList());
            // GeoTools sorts the collection by generated feature ID, not by input row.
            var actual = attributes(features);
            assertEquals(expected.size(), actual.size());
            assertTrue(actual.containsAll(expected));
        }
    }

    @Test void preservesHeaderOnlyAndEmptyInputBehavior() throws Exception {
        assertTrue(build(List.<String[]>of(new String[]{"id"})).isEmpty());
        assertThrows(IndexOutOfBoundsException.class, () -> build(new LinkedList<>()));
    }

    @Test void checksBudgetBeforeProcessingEveryRowIncludingEmptyRows() {
        var rows = new LinkedList<String[]>();
        rows.add(new String[]{"id"});
        rows.add(new String[]{""});
        try (var ignored = new AnalysisBudget(-1)) {
            var rejected = assertThrows(AnalysisRejectedException.class, () -> build(rows));
            assertEquals("ANALYSIS_TIMEOUT", rejected.getCode());
        }
    }

    private SimpleFeatureCollection build(List<String[]> rows) throws Exception {
        var method = AbstractTableConverter.class.getDeclaredMethod("buildFeatureCollectionFromCSVRows", List.class);
        method.setAccessible(true);
        try {
            return (SimpleFeatureCollection) method.invoke(new TableConverter_indicator(null), rows);
        } catch (InvocationTargetException ex) {
            if (ex.getCause() instanceof Exception cause) throw cause;
            throw ex;
        }
    }

    private List<List<Object>> attributes(SimpleFeatureCollection features) {
        List<List<Object>> result = new ArrayList<>();
        try (var iterator = features.features()) {
            while (iterator.hasNext()) result.add(iterator.next().getAttributes());
        }
        return result;
    }

    private static class CountedLinkedList extends LinkedList<String[]> {
        int indexedReads;
        @Override public String[] get(int index) {
            indexedReads++;
            return super.get(index);
        }
    }
}
