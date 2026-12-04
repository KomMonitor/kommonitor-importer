package org.n52.kommonitor.importer.converter;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class WfsPolygonPropertiesTest {
    @Test void repeatedPolygonsAreCombinedBeforeGeoTools() throws Exception {
        try(var input=getClass().getResourceAsStream("/b2/lindenfeld-wfs11-utm.gml")) {
            var bytes=WfsPolygonProperties.normalize(input,"UTF-8",true).readAllBytes();
            java.nio.file.Files.write(java.nio.file.Path.of("target/lindenfeld-normalized.gml"),bytes);
            String xml=new String(bytes,java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(4,xml.split("<gml:polygonMember>",-1).length-1);
        }
    }
}
