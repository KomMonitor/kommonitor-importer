package org.n52.kommonitor.importer.converter;

import org.junit.jupiter.api.Test;
import org.n52.kommonitor.importer.analysis.AnalysisBudget;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.Dataset;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

class ShapeArchivePolicyTest {
    @Test void sameArchiveAboveFormerAbsoluteLimitWorksWithAndWithoutAnalysisBudget() throws Exception {
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();
        var converter=new ShapeConverter(new FeatureDecoder(geometry,new ImportMonitor()));converter.afterPropertiesSet();
        byte[] bytes=archive();
        var def=new ConverterDefinitionType().name(converter.getName()).mimeType("application/zip").parameters(List.of(new ParameterValueType().name("CRS").value("EPSG:25832")));
        var mapping=new SpatialResourcePropertyMappingType().identifierProperty("gebiet").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
        try(var budget=new AnalysisBudget(30000)) {
            assertEquals(6,converter.inspectSource(def,new Dataset<>(new ByteArrayInputStream(bytes))).size());
            assertEquals(6,converter.convertSpatialResources(def,new Dataset<>(new ByteArrayInputStream(bytes)),mapping).size());
        }
        assertEquals(6,converter.convertSpatialResources(def,new Dataset<>(new ByteArrayInputStream(bytes)),mapping).size());
    }
    private byte[] archive() throws Exception {
        var output=new ByteArrayOutputStream();
        try(var zip=new ZipOutputStream(output);var input=new ZipInputStream(getClass().getResourceAsStream("/b2/shape-utm32.zip"))) {
            ZipEntry entry;
            while((entry=input.getNextEntry())!=null) {
                zip.putNextEntry(new ZipEntry(entry.getName()));input.transferTo(zip);zip.closeEntry();
            }
            // Incompressible padding crosses 20 MiB without approaching the expansion ratio.
            zip.setLevel(0);zip.putNextEntry(new ZipEntry("padding.bin"));
            byte[] block=new byte[1024*1024];new Random(42).nextBytes(block);
            for(int i=0;i<21;i++)zip.write(block);
            zip.closeEntry();
        }
        return output.toByteArray();
    }
}
