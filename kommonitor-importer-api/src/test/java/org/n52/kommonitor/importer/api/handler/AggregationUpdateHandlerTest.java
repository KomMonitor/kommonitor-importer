package org.n52.kommonitor.importer.api.handler;

import org.junit.jupiter.api.*;
import org.n52.kommonitor.datamanagement.api.client.IndicatorsApi;
import org.n52.kommonitor.importer.api.encoder.IndicatorEncoder;
import org.n52.kommonitor.importer.calculator.IndicatorCalculator;
import org.n52.kommonitor.importer.converter.AbstractConverter;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.exceptions.ImportParameterException;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AggregationUpdateHandlerTest {
    private IndicatorUpdateHandler handler;
    private AbstractConverter converter;
    private IndicatorsApi api;
    private IndicatorEncoder encoder;
    private ImportMonitor monitor;
    private IndicatorCalculator calculator;
    @BeforeEach void setup() throws Exception {
        handler=new IndicatorUpdateHandler();handler.validator=new EntityValidator();converter=mock(AbstractConverter.class);
        api=mock(IndicatorsApi.class);encoder=mock(IndicatorEncoder.class);monitor=new ImportMonitor();calculator=spy(new IndicatorCalculator());
        ReflectionTestUtils.setField(handler,"apiClient",api);ReflectionTestUtils.setField(handler,"encoder",encoder);
        ReflectionTestUtils.setField(handler,"monitor",monitor);ReflectionTestUtils.setField(handler,"indicatorCalculator",calculator);
        ReflectionTestUtils.setField(handler,"decoderConfig",new org.n52.kommonitor.importer.decoder.DecoderConfig());
        when(api.getIndicatorByIdWithHttpInfo(anyString())).thenReturn(ResponseEntity.ok(new IndicatorOverviewType()));
        when(converter.convertIndicators(any(),any(),any(),anyList())).thenReturn(List.of(new IndicatorValue("001",List.of(new TimeseriesValue<>(2f,LocalDate.of(2024,12,31))),Map.of("parent","010"))));
        when(encoder.encode(any(UpdateIndicatorPOSTInputType.class),anyList())).thenAnswer(i->((UpdateIndicatorPOSTInputType)i.getArgument(0)).getIndicatorPutBody());
        when(encoder.encode(any(IndicatorPUTInputType.class),anyList())).thenAnswer(i->i.getArgument(0));
        when(api.updateIndicatorAsBodyWithHttpInfo(anyString(),any())).thenReturn(ResponseEntity.ok().header("location","/synthetic").build());
    }
    private IndicatorPUTInputType body(String unit) {return new IndicatorPUTInputType().applicableSpatialUnit(unit).permissions(List.of()).ownerId("owner").isPublic(false);}
    private UpdateIndicatorPOSTInputType request(boolean dry) {
        return new UpdateIndicatorPOSTInputType().indicatorId("indicator").indicatorPutBody(body("base")).dryRun(dry)
                .propertyMapping(new IndicatorPropertyMappingType().keepMissingOrNullValueIndicator(false))
                .aggregations(List.of(new AggregationType().aggregateFunction(AggregationType.AggregateFunctionEnum.SUM).spatialReferenceKeyProperty("parent").indicatorPutBody(body("upper"))));
    }
    @Test void duplicateDefinitionsAreRejectedBeforeConversionOrWrite() throws Exception {
        var request=request(false);request.aggregations(List.of(request.getAggregations().get(0),request.getAggregations().get(0)));
        assertThrows(ImportParameterException.class,()->handler.handleRequestForType(request,converter,new ConverterDefinitionType(),new Dataset<>("unused")));
        verify(converter,never()).convertIndicators(any(),any(),any(),anyList());verifyNoInteractions(api,encoder,calculator);
    }
    @Test void dryRunCalculatesExistingAggregateWithoutEncodingOrWriting() throws Exception {
        var request=request(true);var result=handler.handleRequestForType(request,converter,new ConverterDefinitionType(),new Dataset<>("unused"));
        assertEquals(List.of("001"),result.getImportedFeatures());assertEquals("upper",result.getImportedAggregations().get(0).getSpatialUnit());
        assertEquals(List.of("010"),result.getImportedAggregations().get(0).getImportedFeatures());verifyNoInteractions(encoder);
        verify(api,never()).updateIndicatorAsBodyWithHttpInfo(anyString(),any());
        verify(calculator).aggregate(anyList(),eq(AggregationType.AggregateFunctionEnum.SUM),eq("parent"));
    }
    @Test void commitWithFailedAggregateKeepsBaseResultAndMonitorErrorWithoutRetry() throws Exception {
        var request=request(false);
        when(api.updateIndicatorAsBodyWithHttpInfo(eq("indicator"),argThat(b->"upper".equals(b.getApplicableSpatialUnit())))).thenThrow(new RestClientException("synthetic unavailable outcome"));
        var result=handler.handleRequestForType(request,converter,new ConverterDefinitionType(),new Dataset<>("unused"));
        assertEquals(List.of("001"),result.getImportedFeatures());assertTrue(result.getImportedAggregations().isEmpty());
        assertTrue(monitor.getErrorMessages().stream().anyMatch(s->s.contains("upper")));
        verify(api,times(2)).updateIndicatorAsBodyWithHttpInfo(eq("indicator"),any());
    }
    @Test void calculationFailureIsReportedAsAggregationError() throws Exception {
        doThrow(new ImportParameterException("synthetic calculation rejection")).when(calculator).aggregate(anyList(),any(),anyString());
        var result=handler.handleRequestForType(request(true),converter,new ConverterDefinitionType(),new Dataset<>("unused"));
        assertTrue(result.getImportedAggregations().isEmpty());assertFalse(monitor.getFailedAggregations().isEmpty());verifyNoInteractions(encoder);
        verify(api,never()).updateIndicatorAsBodyWithHttpInfo(anyString(),any());
    }
}
