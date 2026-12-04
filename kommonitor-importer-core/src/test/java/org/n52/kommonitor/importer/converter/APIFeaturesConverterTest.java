package org.n52.kommonitor.importer.converter;

import org.junit.jupiter.api.BeforeAll;
import org.n52.kommonitor.importer.decoder.DecoderConfig;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.utils.GeometryHelper;
import org.n52.kommonitor.importer.utils.ImportMonitor;
import org.n52.kommonitor.models.*;

import java.util.Collections;

/**
 * @author <a href="mailto:s.drost@52north.org">Sebastian Drost</a>
 */
public class APIFeaturesConverterTest extends GeoJsonConverterTest{

    @org.junit.jupiter.api.Test void materializedPagedSnapshotHasFileParity() throws Exception {
        var helper=org.mockito.Mockito.mock(org.n52.kommonitor.importer.io.http.HttpHelper.class);
        String first="{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"id\":\"one\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[7,51]},\"properties\":{\"ID\":\"001\",\"value\":12}}],\"links\":[{\"rel\":\"next\",\"type\":\"application/geo+json\",\"href\":\"?page=2\"}]}";
        String last=first.replace("\"001\"","\"002\"").replace("\"one\"","\"two\"").replace("12}","13}");
        last=last.substring(0,last.indexOf(",\"links\""))+"}";
        org.mockito.Mockito.when(helper.executeHttpGetRequest(org.mockito.ArgumentMatchers.any(org.apache.hc.client5.http.classic.methods.HttpGet.class),org.mockito.ArgumentMatchers.any(org.n52.kommonitor.importer.io.http.HttpSourcePolicy.RequestBudget.class)))
                .thenReturn(first.getBytes(java.nio.charset.StandardCharsets.UTF_8),last.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var source=new DataSourceDefinitionType(DataSourceDefinitionType.TypeEnum.OGCAPI_FEATURES).parameters(java.util.List.of(
                new ParameterValueType("url","https://example.test/collections/test"),new ParameterValueType("bboxType","literal"),new ParameterValueType("bbox","6,50,8,52")));
        var retrieved=new org.n52.kommonitor.importer.io.datasource.APIFeaturesRetriever(helper).retrieveDataset(source);
        byte[] snapshot=retrieved.getData().readAllBytes();
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();
        var local=new APIFeaturesConverter(new FeatureDecoder(geometry,new ImportMonitor()));local.afterPropertiesSet();
        org.junit.jupiter.api.Assertions.assertTrue(local.getSupportedDatasources().contains("FILE"));
        var definition=new ConverterDefinitionType().name(local.getName()).mimeType("application/geo+json").encoding("UTF-8").parameters(java.util.List.of());
        var mapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("ID").keepMissingOrNullValueIndicator(false)
                .timeseriesMappings(java.util.List.of(new TimeseriesMappingType().indicatorValueProperty("value").timestamp(java.time.LocalDate.of(2025,1,1))));
        var direct=local.convertIndicators(definition,new org.n52.kommonitor.importer.entities.Dataset<>(new java.io.ByteArrayInputStream(snapshot)),mapping);
        var file=java.nio.file.Files.createTempFile("ogc-snapshot-", ".json");
        try {
            java.nio.file.Files.write(file,snapshot);
            var fromFile=local.convertIndicators(definition,new org.n52.kommonitor.importer.entities.Dataset<>(file.toFile()),mapping);
            var mapper=tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
            org.junit.jupiter.api.Assertions.assertEquals(mapper.valueToTree(direct),mapper.valueToTree(fromFile));
            org.junit.jupiter.api.Assertions.assertEquals(2,fromFile.size());
            org.junit.jupiter.api.Assertions.assertArrayEquals(snapshot,java.nio.file.Files.readAllBytes(file));
        } finally {java.nio.file.Files.deleteIfExists(file);}
        org.mockito.Mockito.verify(helper,org.mockito.Mockito.times(2)).executeHttpGetRequest(org.mockito.ArgumentMatchers.any(org.apache.hc.client5.http.classic.methods.HttpGet.class),org.mockito.ArgumentMatchers.any(org.n52.kommonitor.importer.io.http.HttpSourcePolicy.RequestBudget.class));
    }

    @BeforeAll
    static void init() throws Exception {
        GeometryHelper geomHelper = new GeometryHelper();
        geomHelper.afterPropertiesSet();
        ImportMonitor monitor = new ImportMonitor();
        DecoderConfig config = new DecoderConfig();
        converter = new APIFeaturesConverter(new FeatureDecoder(geomHelper, monitor, config));

        convDef = new ConverterDefinitionType();
        convDef.setMimeType(MIME_TYPE);
        convDef.setEncoding(ENCODING);
        ParameterValueType param = new ParameterValueType();
        convDef.setParameters(Collections.singletonList(param));

        spatialResourcePropertyMapping = new SpatialResourcePropertyMappingType();
        spatialResourcePropertyMapping.setIdentifierProperty("baublock_id");
        spatialResourcePropertyMapping.setNameProperty("baublock_name");
        spatialResourcePropertyMapping.setKeepMissingOrNullValueAttributes(false);
    }

}
