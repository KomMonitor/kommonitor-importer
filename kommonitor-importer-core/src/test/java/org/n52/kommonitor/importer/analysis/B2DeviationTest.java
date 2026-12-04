package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.n52.kommonitor.importer.io.file.FileStorageService;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.charset.*;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class B2DeviationTest {
    @TempDir Path directory;
    @Test void structureSamplesFirstThousandWithoutRejectingFullSource() throws Exception {
        StringBuilder csv=new StringBuilder("id;datum;wert\n");
        for(int i=0;i<6000;i++) csv.append(i).append(";1.2.2025;").append(i<1000?"12,5":"text").append('\n');
        var doc=new StructureAnalyzer().analyze(csv.toString().getBytes(StandardCharsets.UTF_8),"text/csv",null,";",null,null);
        assertEquals(1000,doc.sampleRows.size());
        assertEquals(6000,doc.structures.get(0).rowCount());
        assertEquals("NUMBER",doc.structures.get(0).columns().get(2).type());
        assertEquals("DATE",doc.structures.get(0).columns().get(1).type());
        assertEquals("d.M.yyyy",new ObjectMapper().valueToTree(doc).path("structures").get(0).path("columns").get(1).path("dateFormat").asText());
    }
    @Test void acceptsMoreThanTwoHundredColumns() throws Exception {
        String header=java.util.stream.IntStream.range(0,210).mapToObj(i->"c"+i).collect(java.util.stream.Collectors.joining(";"));
        var doc=new StructureAnalyzer().analyze((header+"\n"+"1;".repeat(209)+"1\n").getBytes(),"text/csv",null,";",null,null);
        assertEquals(210,doc.structures.get(0).columns().size());
    }
    @Test void detectsUtf8AndWindows1252WithExamples() throws Exception {
        for(String charset:new String[]{"UTF-8","windows-1252"}) {
            var doc=new StructureAnalyzer().analyze("name;wert\nMünster €;12,5\n".getBytes(Charset.forName(charset)),"text/csv",null,null,null,null);
            assertEquals("Münster €",doc.sampleRows.get(0).values().get("name"));
        }
    }
    @Test void uploadUsesOriginalNameAndOverwritesCollision() throws Exception {
        var storage=new FileStorageService();storage.setFileStorageLocation(directory.toString());storage.afterPropertiesSet();
        assertEquals("daten.csv",storage.store(new MockMultipartFile("file","daten.csv","text/csv","first".getBytes()),null));
        assertEquals("daten.csv",storage.store(new MockMultipartFile("file","daten.csv","text/csv","second".getBytes()),null));
        assertEquals("second",Files.readString(storage.get("daten.csv").toPath()));
        assertThrows(java.io.IOException.class,()->storage.store(new MockMultipartFile("file","../escape.csv",null,new byte[0]),null));
    }
}
