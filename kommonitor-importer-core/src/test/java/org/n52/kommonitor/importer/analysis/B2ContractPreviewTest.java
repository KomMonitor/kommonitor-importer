package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

class B2ContractPreviewTest {
    ConverterRepository repository;
    FeatureDecoder decoder;
    SourceInspector inspector;
    PreviewService previews;
    @BeforeEach void setup() throws Exception {
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var monitor=new ImportMonitor();
        decoder=new FeatureDecoder(geometry,monitor);repository=mock(ConverterRepository.class);
        for(AbstractConverter converter:List.of(new TableConverter_indicator(decoder),new GeopackageConverter(decoder)))register(converter);
        inspector=new SourceInspector(repository);previews=new PreviewService(repository,inspector,monitor,tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build());
    }
    void register(AbstractConverter converter){converter.afterPropertiesSet();when(repository.getConverter(converter.getName())).thenReturn(Optional.of(converter));}
    PreviewRequest request(){
        var request=new PreviewRequest();request.converter=new ConverterDefinitionType().name("Tabelle_Zeitreihe_zu_Indikator").mimeType("text/csv").encoding("UTF-8").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL).parameters(new ArrayList<>(List.of(new ParameterValueType().name("Trennzeichen").value(";"))));
        request.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("id").keepMissingOrNullValueIndicator(false).timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("value").timestampProperty("date")));return request;
    }
    @Test void fullChecksIncludeUnknownKeysAndHistoricalOutliersAfterSample() throws Exception {
        StringBuilder csv=new StringBuilder("id;date;value\n");for(int i=0;i<1001;i++)csv.append("001;2025-01-01;10\n");csv.append("unknown;2025-01-01;100\n");
        var reference=new Reference();reference.keys=Set.of("001");reference.minimum=5d;reference.maximum=15d;reference.dates.put("001",Set.of(LocalDate.parse("2025-01-01"),LocalDate.parse("2024-01-01")));
        var request=request();request.limit=1;request.checks=new Checks();request.checks.referenceKeys=List.of("unknown");
        var preview=previews.preview("full",csv.toString().getBytes(StandardCharsets.UTF_8),request,reference);
        assertEquals(1002,preview.checkedRows);assertFalse(preview.findings.stream().anyMatch(f->f.severity().equals("ERROR")));
        for(String category:List.of("KEY","OUTLIER","TIME_GAP")){
            var finding=preview.findings.stream().filter(f->f.category().equals(category)&&f.severity().equals("WARNING")).findFirst().orElseThrow();
            assertEquals("FULL",finding.scope());assertTrue(finding.count()>0);assertNotNull(finding.thresholdNote());assertTrue(finding.examples().size()<=5);
        }
        assertEquals(1003,preview.findings.stream().filter(f->f.code().equals("OUTLIER")).findFirst().orElseThrow().examples().get(0).row());
    }
    @Test void onlyNoAssignableKeyBlocksAndDomainKeyRemainsWarning() throws Exception {
        var reference=new Reference();reference.keys=Set.of("known");
        var preview=previews.preview("none","id;date;value\nunknown;2025-01-01;10\n".getBytes(),request(),reference);
        assertTrue(preview.findings.stream().anyMatch(f->f.code().equals("NO_ASSIGNABLE_KEY")&&f.severity().equals("ERROR")));
        assertTrue(preview.findings.stream().filter(f->f.category().equals("KEY")).allMatch(f->f.severity().equals("WARNING")||f.severity().equals("NOTE")));
    }
    @Test void individualInvalidRecordDoesNotBlockValidRest() throws Exception {
        var preview=previews.preview("invalid","id;date;value\n001;2025-01-01;10\n002;invalid;bad\n".getBytes(),request());
        assertFalse(preview.findings.stream().anyMatch(f->f.severity().equals("ERROR")),preview.findings.toString());
        assertTrue(preview.findings.stream().anyMatch(f->f.severity().equals("WARNING")));
    }
    @Test void confirmedGermanDateUsesSameDecoderInPreviewAndFinalImport() throws Exception {
        byte[] csv="id;date;value\n001;1.2.2025;12,5\n".getBytes();var request=request();
        assertThrows(java.time.format.DateTimeParseException.class,()->FeatureDecoder.parsePropertyValueAsDate("1.2.2025"));
        request.converter.getParameters().add(new ParameterValueType().name("Datumsformat").value("d.M.yyyy"));
        var preview=previews.preview("date",csv,request);
        var actual=(IndicatorValue)preview.rows.get(0).converted();
        var imported=repository.getConverter(request.converter.getName()).orElseThrow().convertIndicators(request.converter,new Dataset<>(new ByteArrayInputStream(csv)),request.indicatorPropertyMapping);
        assertEquals(LocalDate.of(2025,2,1),actual.getTimeSeriesValueList().get(0).getTimestamp());
        assertEquals(actual.getTimeSeriesValueList().get(0).getTimestamp(),imported.get(0).getTimeSeriesValueList().get(0).getTimestamp());
        assertThrows(java.time.format.DateTimeParseException.class,()->FeatureDecoder.parsePropertyValueAsDate("31.2.2025","d.M.yyyy"));
        assertThrows(java.time.format.DateTimeParseException.class,()->FeatureDecoder.parsePropertyValueAsDate("1.2.2025"));
    }
    @Test void addressPreviewNeverReachesHttpTransportWithNegativeControl() throws Exception {
        var address=new TableConverter_address_string(decoder);register(address);
        var factory=mock(ClientHttpRequestFactory.class);when(factory.createRequest(any(),any())).thenThrow(new IOException("HTTP forbidden in test"));
        var template=new RestTemplate(factory);
        ReflectionTestUtils.setField(address,AbstractTableConverter.class,"restTemplate",template,RestTemplate.class);
        var request=new PreviewRequest();request.converter=new ConverterDefinitionType().name(address.getName()).mimeType("text/csv").encoding("UTF-8").parameters(new ArrayList<>(List.of(new ParameterValueType().name("Trennzeichen").value(";"),new ParameterValueType().name("Adresse_Spaltenname").value("address"))));
        request.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("id").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
        byte[] csv="id;name;address\n001;Rathaus;Münster, Prinzipalmarkt 1\n".getBytes(StandardCharsets.UTF_8);
        var preview=previews.preview("address",csv,request);
        assertEquals(1,preview.rows.size());assertTrue(preview.findings.stream().anyMatch(f->f.code().equals("GEOCODING_SKIPPED")));verifyNoInteractions(factory);
        assertThrows(Exception.class,()->address.convertSpatialResources(request.converter,new Dataset<>(new ByteArrayInputStream(csv)),request.spatialPropertyMapping));
        verify(factory).createRequest(any(),any());
    }
    @Test void allThreeAddressConvertersReturnTabularGeocodingSkippedWithoutTransport() throws Exception {
        for(AbstractTableConverter address:List.of(new TableConverter_address_string(decoder),new TableConverter_address_structured(decoder),new TableConverter_address_street_housenumber_city(decoder))) {
            register(address);
            var factory=mock(ClientHttpRequestFactory.class);
            ReflectionTestUtils.setField(address,AbstractTableConverter.class,"restTemplate",new RestTemplate(factory),RestTemplate.class);
            var request=new PreviewRequest();request.converter=new ConverterDefinitionType().name(address.getName()).mimeType("text/csv").encoding("UTF-8").parameters(new ArrayList<>(List.of(new ParameterValueType().name("Trennzeichen").value(";"))));
            for(var parameter:address.getConverterParameters()) if(parameter.isMandatory()) request.converter.getParameters().add(new ParameterValueType().name(parameter.getName()).value("address"));
            request.spatialPropertyMapping=new SpatialResourcePropertyMappingType().identifierProperty("id").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
            var preview=previews.preview(address.getName(),"id;name;address\n001;Rathaus;Prinzipalmarkt 1 Münster\n".getBytes(StandardCharsets.UTF_8),request);
            assertEquals(1,preview.rows.size(),address.getName());
            assertTrue(preview.findings.stream().anyMatch(f->f.code().equals("GEOCODING_SKIPPED")&&f.severity().equals("NOTE")),address.getName());
            assertNull(((Map<?,?>)preview.rows.get(0).converted()).get("geometry"));
            assertTrue(((List<?>)preview.featureCollection.get("features")).isEmpty());
            verifyNoInteractions(factory);
        }
    }
    @Test void geoPackageUsesExistingConverterReaderAndLayer() throws Exception {
        var definition=new ConverterDefinitionType().name("Geopackage (*.gpkg)").mimeType("application/geopackage+sqlite3").parameters(new ArrayList<>());
        byte[] bytes=getClass().getResourceAsStream("/features-test.gpkg").readAllBytes();
        try(var doc=inspector.inspect(bytes,definition)){assertTrue(doc.structures.get(0).rowCount()>0);assertFalse(doc.sampleRows.isEmpty());}
        definition.getParameters().add(new ParameterValueType().name("Layer").value("missing-layer"));
        assertThrows(Exception.class,()->inspector.inspect(bytes,definition));
    }
}
