package org.n52.kommonitor.importer.analysis;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class NumberInterpretationTest {
    @Test void decimalCommaMatchesExistingImportDecoder() {
        assertTrue(StructureAnalyzer.number("12,1"));
        assertFalse(StructureAnalyzer.number("1.234,56"));
    }
}
