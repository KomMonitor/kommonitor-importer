package org.n52.kommonitor.importer.analysis;

import org.junit.jupiter.api.Test;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.*;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

class GenericValuePreviewTest {
    @Test void qualitativePreviewPreservesCategoriesAndSelectedDateFormat() throws Exception {
        var result=preview(ClassificationTypeEnum.QUALITATIVE,"hoch");
        var value=(IndicatorValue)result.rows.get(0).converted();
        assertEquals("hoch",value.getTimeSeriesValueList().get(0).getValue());
        assertEquals(LocalDate.of(2026,11,17),value.getTimeSeriesValueList().get(0).getTimestamp());
        assertTrue(result.findings.stream().noneMatch(f->f.severity().equals("ERROR")));
    }
    @Test void quantitativePreviewPreservesDecimalValuesAndSelectedDateFormat() throws Exception {
        var result=preview(ClassificationTypeEnum.QUANTITATIVE,"12,5");
        var value=(IndicatorValue)result.rows.get(0).converted();
        assertEquals(12.5f,value.getTimeSeriesValueList().get(0).getValue());
        assertEquals(LocalDate.of(2026,11,17),value.getTimeSeriesValueList().get(0).getTimestamp());
        assertTrue(result.findings.stream().noneMatch(f->f.severity().equals("ERROR")));
    }
    private Preview preview(ClassificationTypeEnum classification,String raw) throws Exception {
        var monitor=new ImportMonitor();var config=new DecoderConfig();
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();
        var decoder=new FeatureDecoder(geometry,monitor,config);
        var converter=new TableConverter_indicator(decoder);converter.afterPropertiesSet();
        var repository=mock(ConverterRepository.class);
        when(repository.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        var service=new PreviewService(repository,new SourceInspector(repository),monitor,
                JsonMapper.builder().findAndAddModules().build(),config);
        var request=new PreviewRequest();
        request.converter=new ConverterDefinitionType().name(converter.getName()).mimeType("text/csv")
                .encoding("UTF-8").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL)
                .parameters(List.of(new ParameterValueType().name("Trennzeichen").value(";"),
                        new ParameterValueType().name("Datumsformat").value("dd.MM.yyyy")));
        request.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("id")
                .keepMissingOrNullValueIndicator(false).timeseriesMappings(List.of(new TimeseriesMappingType()
                        .indicatorValueProperty("value").timestampProperty("date")));
        var reference=new Reference();reference.classificationType=classification;reference.keys=Set.of("g1");
        return service.preview("generic",("id;date;value\ng1;17.11.2026;"+raw+"\n").getBytes(StandardCharsets.UTF_8),request,reference);
    }
}
