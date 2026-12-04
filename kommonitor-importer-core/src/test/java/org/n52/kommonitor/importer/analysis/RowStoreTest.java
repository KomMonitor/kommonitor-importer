package org.n52.kommonitor.importer.analysis;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

class RowStoreTest {
    @Test void closingDocumentStopsAnUnfinishedDiskTraversal() throws Exception {
        var document=new Document();
        document.sourceRows=new RowStore();
        document.sourceRows.add(new SourceRow(new Position("table",2,null),Map.of("id","001"),null));
        document.sourceRows.add(new SourceRow(new Position("table",3,null),Map.of("id","002"),null));
        var rows=document.sourceRows.iterator();
        assertEquals("001",rows.next().values().get("id"));
        document.close();
        assertThrows(IllegalStateException.class,rows::next);
        assertDoesNotThrow(document::close);
    }
}
