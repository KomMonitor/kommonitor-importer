package org.n52.kommonitor.importer.analysis;

import org.junit.jupiter.api.Test;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.Dataset;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import java.io.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShapeMissingShxParityTest {
    @Test void shapeReadableByFinalConverterIsAlsoAnalyzableWithoutShx() throws Exception {
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var converter=new ShapeConverter(new FeatureDecoder(geometry,new ImportMonitor()));converter.afterPropertiesSet();
        var definition=new ConverterDefinitionType().name(converter.getName()).mimeType("application/zip").encoding("UTF-8").parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:25832"))));
        var source=getClass().getResourceAsStream("/b2/shape-missing-shx.zip").readAllBytes();
        var mapping=new SpatialResourcePropertyMappingType().identifierProperty("gebiet").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
        var values=converter.convertSpatialResources(definition,new Dataset<>(new ByteArrayInputStream(source)),mapping);
        assertFalse(values.isEmpty());
        var repository=mock(ConverterRepository.class);when(repository.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        try(var document=new SourceInspector(repository).inspect(source,definition)){assertEquals(values.size(),document.structures.get(0).rowCount());}
    }
}
