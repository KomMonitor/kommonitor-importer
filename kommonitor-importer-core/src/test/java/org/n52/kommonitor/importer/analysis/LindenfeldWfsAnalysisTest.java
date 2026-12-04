package org.n52.kommonitor.importer.analysis;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

class LindenfeldWfsAnalysisTest {
    @Test void syntheticWfsResponseAnalyzesAndPreviewsWithoutSchemaRequests() throws Exception {
        AtomicInteger requests=new AtomicInteger();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{requests.incrementAndGet();exchange.sendResponseHeaders(500,-1);exchange.close();});
        server.start();
        try {
            var geometry=new GeometryHelper();geometry.afterPropertiesSet();
            var monitor=new ImportMonitor();
            var converter=new WFSv1Converter(new FeatureDecoder(geometry,monitor));converter.afterPropertiesSet();
            var repository=mock(ConverterRepository.class);when(repository.getConverter("WFS_v1")).thenReturn(Optional.of(converter));
            var inspector=new SourceInspector(repository);
            var previews=new PreviewService(repository,inspector,monitor,tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build());
            String raw=new String(getClass().getResourceAsStream("/b2/lindenfeld-wfs11-utm.gml").readAllBytes(),StandardCharsets.UTF_8);
            String endpoint="http://127.0.0.1:"+server.getAddress().getPort()+"/schema.xsd";
            // Keep the synthetic application namespace, repeated polygon properties and UTM coordinates.
            // Redirect every schema hint to a counting trap, including escaped UTF-16 input.
            String trapped=raw.replaceAll("(?s)xsi:schemaLocation=\"[^\"]*\"","xsi:schemaLocation=\"https://lindenfeld.example/planung "+endpoint+"\" xsi:noNamespaceSchemaLocation=\""+endpoint+"\"");
            var definition=new ConverterDefinitionType().name("WFS_v1").mimeType("application/xml").encoding("UTF-8").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL).schema("http://schemas.opengis.net/wfs/1.1.0/wfs.xsd").parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:25832"))));
            for(byte[] source:List.of(raw.getBytes(StandardCharsets.UTF_8),trapped.getBytes(StandardCharsets.UTF_8),trapped.replace("UTF-8","UTF-16").getBytes(StandardCharsets.UTF_16),trapped.replace("gml:","geo:").replace("xmlns:gml=","xmlns:geo=").getBytes(StandardCharsets.UTF_8))) {
                try(var doc=inspector.inspect(source,definition)) {
                    assertEquals(3,doc.sourceRows.size());assertEquals("EPSG:25832",doc.crs);
                    assertEquals(Set.of("LF-01","LF-02","LF-03"),new HashSet<>(doc.sampleRows.stream().map(r->r.values().get("planid")).toList()));
                    assertTrue(doc.sampleRows.stream().allMatch(r->r.values().get("name")!=null&&r.geometry()!=null));
                    assertDoesNotThrow(()->new tools.jackson.databind.ObjectMapper().writeValueAsString(doc));
                }
                var request=new PreviewRequest();request.converter=definition;
                request.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("planid").nameProperty("name").keepAttributes(true).keepMissingOrNullValueAttributes(false);
                var preview=previews.preview("lindenfeld",source,request);
                assertEquals(3,preview.checkedRows);assertEquals(3,preview.rows.size());
                assertTrue(preview.findings.stream().noneMatch(f->f.severity().equals("ERROR")),()->preview.findings.toString());
                assertDoesNotThrow(()->new tools.jackson.databind.ObjectMapper().writeValueAsString(preview));
                var json=new tools.jackson.databind.ObjectMapper().valueToTree(preview.featureCollection);
                assertEquals(3,json.path("features").size());
                for(var feature:json.path("features")) {
                    var shape=new org.geotools.geojson.geom.GeometryJSON().read(new java.io.StringReader(feature.path("geometry").toString()));
                    var bounds=shape.getEnvelopeInternal();
                    assertTrue(bounds.getMinX()>8.99&&bounds.getMaxX()<9.01&&bounds.getMinY()>50.5&&bounds.getMaxY()<50.6,"WGS84 preview must locate the synthetic UTM grid near the zone meridian: "+bounds);
                    if(feature.path("id").asText().equals("LF-03")) {
                        assertEquals(2,shape.getNumGeometries());
                        assertEquals(9.002823241,bounds.getMinX(),0.00001);
                        assertEquals(50.553730969,bounds.getMinY(),0.00001);
                        assertEquals(9.004658419,bounds.getMaxX(),0.00001);
                        assertEquals(50.554450411,bounds.getMaxY(),0.00001);
                    }
                }
                var finalValues=converter.convertSpatialResources(definition,new org.n52.kommonitor.importer.entities.Dataset<>(new java.io.ByteArrayInputStream(source)),request.spatialPropertyMapping);
                assertEquals(3,finalValues.size());
                assertEquals(2,finalValues.stream().filter(v->v.getId().equals("LF-03")).findFirst().orElseThrow().getGeom().getNumGeometries());
                assertEquals(0,requests.get(),"Analysis and conversion must never fetch schema hints");
            }
            byte[] dtd=("<!DOCTYPE x SYSTEM '"+endpoint+"'><x/>").getBytes(StandardCharsets.UTF_8);
            assertThrows(AnalysisRejectedException.class,()->inspector.inspect(dtd,definition));
            byte[] xxe=("<?xml version='1.0' encoding='UTF-16'?><!DOCTYPE x [<!ENTITY external SYSTEM '"+endpoint+"'>]><x>&external;</x>").getBytes(StandardCharsets.UTF_16);
            assertThrows(AnalysisRejectedException.class,()->inspector.inspect(xxe,definition));
            for(String instruction:List.of("<xi:include xmlns:xi='http://www.w3.org/2001/XInclude' href='"+endpoint+"'/>","<xs:schema xmlns:xs='http://www.w3.org/2001/XMLSchema'><xs:import schemaLocation='"+endpoint+"'/></xs:schema>")) {
                byte[] included=("<wfs:FeatureCollection xmlns:wfs='http://www.opengis.net/wfs'>"+instruction+"</wfs:FeatureCollection>").getBytes(StandardCharsets.UTF_8);
                assertThrows(AnalysisRejectedException.class,()->inspector.inspect(included,definition));
            }
            definition.getParameters().add(new ParameterValueType().name("SCHEMA_LOCATION").value(endpoint));
            assertThrows(AnalysisRejectedException.class,()->inspector.inspect(raw.getBytes(StandardCharsets.UTF_8),definition));
            assertEquals(0,requests.get(),"DTD must be rejected before resolution");
        } finally {server.stop(0);}
    }
}
