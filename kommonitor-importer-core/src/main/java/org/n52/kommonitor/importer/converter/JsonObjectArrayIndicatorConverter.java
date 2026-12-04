package org.n52.kommonitor.importer.converter;

import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.exceptions.*;
import org.n52.kommonitor.models.*;
import org.springframework.stereotype.Component;
import java.io.*;
import java.util.*;

/** Flat JSON indicators reuse the table feature adapter and all decoder/null/aggregation rules. */
@Component
public class JsonObjectArrayIndicatorConverter extends AbstractConverter {
    public static final String NAME = "JSON-Objektarray-Indikator";
    private final FeatureDecoder decoder;
    public JsonObjectArrayIndicatorConverter(FeatureDecoder decoder) {this.decoder=decoder;}
    @Override public String initName() {return NAME;}
    @Override public Set<String> initSupportedMimeType() {return Set.of("application/json");}
    @Override public Set<String> initSupportedSchemas() {return null;}
    @Override public Set<String> initSupportedEncoding() {return Set.of("UTF-8");}
    @Override public Set<String> initSupportedDatasources() {return Set.of("FILE","HTTP");}
    @Override public String getDefaultEncoding() {return "UTF-8";}
    @Override public Set<ConverterParameter> initConverterParameters() {return Set.of();}
    @Override public List<SpatialResource> convertSpatialResources(ConverterDefinitionType definition,Dataset dataset,SpatialResourcePropertyMappingType mapping) throws ImportParameterException {
        throw new ImportParameterException("JSON object arrays support indicator values only.");
    }
    @Override public List<IndicatorValue> convertIndicators(ConverterDefinitionType definition,Dataset dataset,IndicatorPropertyMappingType mapping) throws ConverterException,ImportParameterException {
        return convertIndicators(definition,dataset,mapping,null);
    }
    @Override public List<IndicatorValue> convertIndicators(ConverterDefinitionType definition,Dataset dataset,IndicatorPropertyMappingType mapping,List<AggregationType> aggregations) throws ConverterException,ImportParameterException {
        try(InputStream input=getInputStream(definition,dataset)) {
            return decoder.withDateFormat(definition).decodeFeatureCollectionToIndicatorValues(JsonObjectArrayParser.parse(input).features(),mapping,aggregations);
        } catch(IOException invalid) {throw new ConverterException("Invalid flat JSON object array: "+invalid.getMessage(),invalid);}
    }
}
