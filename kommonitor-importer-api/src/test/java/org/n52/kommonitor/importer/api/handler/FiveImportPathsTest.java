package org.n52.kommonitor.importer.api.handler;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.n52.kommonitor.importer.api.*;
import org.n52.kommonitor.importer.api.exceptions.ImportException;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.io.datasource.*;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Existing controllers, dispatch, retriever, converter and final validator. All writers are mocks. */
class FiveImportPathsTest {
    private final ObjectMapper mapper = tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
    private SpatialUnitsApiController spatialController;
    private GeoresourcesApiController geoController;
    private IndicatorsApiController indicatorController;
    private final Object spatialApi = mock(org.n52.kommonitor.datamanagement.api.client.SpatialUnitsApi.class);
    private final Object geoApi = mock(org.n52.kommonitor.datamanagement.api.client.GeoresourcesApi.class);
    private final Object indicatorApi = mock(org.n52.kommonitor.datamanagement.api.client.IndicatorsApi.class);
    private ConverterDefinitionType definition;
    private DataSourceDefinitionType source;
    private SpatialResourcePropertyMappingType spatialMapping;

    @BeforeEach void setup() throws Exception {
        var geometry = new GeometryHelper(); geometry.afterPropertiesSet();
        var monitor = new ImportMonitor(); var converter = new GeoJsonConverter(new FeatureDecoder(geometry, monitor)); converter.afterPropertiesSet();
        var converters = new ConverterRepository(); ReflectionTestUtils.setField(converters, "converterList", List.of(converter));
        var retriever = new InlineTextRetriever(); retriever.afterPropertiesSet();
        var retrievers = new DataSourceRetrieverRepository(); ReflectionTestUtils.setField(retrievers, "retrieverList", List.of(retriever));
        var handlers = List.of(new SpatialUnitImportHandler(), new SpatialUnitUpdateHandler(), new GeoresourceImportHandler(), new GeoresourceUpdateHandler(), new IndicatorUpdateHandler());
        for (var handler : handlers) {
            ReflectionTestUtils.setField(handler, "converterRepository", converters);
            ReflectionTestUtils.setField(handler, "retrieverRepository", retrievers);
            ReflectionTestUtils.setField(handler, "monitor", monitor);
            ReflectionTestUtils.setField(handler, AbstractRequestHandler.class, "monitor", monitor, ImportMonitor.class);
            ReflectionTestUtils.setField(handler, "validator", new EntityValidator());
            ReflectionTestUtils.setField(handler, "apiClient", handler instanceof IndicatorUpdateHandler ? indicatorApi :
                    handler instanceof SpatialUnitImportHandler || handler instanceof SpatialUnitUpdateHandler ? spatialApi : geoApi);
            if(handler instanceof IndicatorUpdateHandler)ReflectionTestUtils.setField(handler,"decoderConfig",new org.n52.kommonitor.importer.decoder.DecoderConfig());
        }
        var handlerRepository = new RequestHandlerRepository(); ReflectionTestUtils.setField(handlerRepository, "requestHandlerList", handlers);
        spatialController = new SpatialUnitsApiController(mapper, new MockHttpServletRequest());
        geoController = new GeoresourcesApiController(mapper, new MockHttpServletRequest());
        indicatorController = new IndicatorsApiController(mapper, new MockHttpServletRequest());
        for (var controller : List.of(spatialController, geoController, indicatorController)) ReflectionTestUtils.setField(controller, "requestHandlerRepository", handlerRepository);
        definition = new ConverterDefinitionType().name("GeoJSON").mimeType("application/geo+json").encoding("UTF-8")
                .parameters(List.of(new ParameterValueType().name("CRS").value("EPSG:4326")));
        source = new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.INLINE).parameters(List.of(new ParameterValueType().name("payload").value(
                "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{\"id\":\"001\",\"name\":\"Nord\",\"wert\":12.1,\"datum\":\"2025-01-01\"},\"geometry\":{\"type\":\"Point\",\"coordinates\":[7,51]}}]}")));
        spatialMapping = new SpatialResourcePropertyMappingType().identifierProperty("id").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
    }
    @AfterEach void noProductWrite() { verifyNoInteractions(spatialApi, geoApi, indicatorApi); }
    private <T> T roundtrip(T request, Class<T> type) throws Exception { return mapper.readValue(mapper.writeValueAsBytes(request), type); }
    private void converted(ResponseEntity<ImportResponseType> response) {
        assertEquals(200, response.getStatusCode().value());
        assertEquals(List.of("001"), response.getBody().getImportedFeatures());
        assertTrue(response.getBody().getErrors().isEmpty()); assertNull(response.getBody().getUri());
    }
    @Test void createSpatialUnitDryRun() throws Exception {
        converted(spatialController.importSpatialUnit(roundtrip(new ImportSpatialUnitPOSTInputType().dryRun(true).converter(definition).dataSource(source)
                .propertyMapping(spatialMapping).spatialUnitPostBody(new SpatialUnitPOSTInputType().spatialUnitLevel("matrix")), ImportSpatialUnitPOSTInputType.class)));
    }
    @Test void updateSpatialUnitFeaturesDryRun() throws Exception {
        converted(spatialController.updateSpatialUnit(roundtrip(new UpdateSpatialUnitPOSTInputType().dryRun(true).converter(definition).dataSource(source)
                .propertyMapping(spatialMapping).spatialUnitId("matrix"), UpdateSpatialUnitPOSTInputType.class)));
    }
    @Test void createGeoresourceDryRun() throws Exception {
        converted(geoController.importGeoresource(roundtrip(new ImportGeoresourcePOSTInputType().dryRun(true).converter(definition).dataSource(source)
                .propertyMapping(spatialMapping).georesourcePostBody(new GeoresourcePOSTInputType().datasetName("matrix")), ImportGeoresourcePOSTInputType.class)));
    }
    @Test void updateGeoresourceFeaturesDryRun() throws Exception {
        converted(geoController.updateGeoresource(roundtrip(new UpdateGeoresourcePOSTInputType().dryRun(true).converter(definition).dataSource(source)
                .propertyMapping(spatialMapping).georesourceId("matrix"), UpdateGeoresourcePOSTInputType.class)));
    }
    @Test void updateIndicatorValuesDryRun() throws Exception {
        var api=(org.n52.kommonitor.datamanagement.api.client.IndicatorsApi)indicatorApi;
        when(api.getIndicatorByIdWithHttpInfo("matrix")).thenReturn(ResponseEntity.ok(new IndicatorOverviewType()));
        var mapping = new IndicatorPropertyMappingType().spatialReferenceKeyProperty("id").keepMissingOrNullValueIndicator(false)
                .timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("wert").timestampProperty("datum")));
        converted(indicatorController.updateIndicator(roundtrip(new UpdateIndicatorPOSTInputType().dryRun(true).converter(definition).dataSource(source)
                .propertyMapping(mapping).indicatorId("matrix"), UpdateIndicatorPOSTInputType.class)));
        verify(api).getIndicatorByIdWithHttpInfo("matrix");
        clearInvocations(api);
    }
    @Test void finalDryRunRejectsSameInvalidNameAsPreview() {
        source.getParameters().get(0).setValue(source.getParameters().get(0).getValue().replace("Nord", ""));
        assertThrows(ImportException.class, () -> geoController.updateGeoresource(new UpdateGeoresourcePOSTInputType().dryRun(true).converter(definition)
                .dataSource(source).propertyMapping(spatialMapping).georesourceId("matrix")));
    }
}
