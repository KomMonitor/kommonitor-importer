package org.n52.kommonitor.importer.analysis;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.n52.kommonitor.importer.converter.TableConverter_indicator;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.Dataset;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import java.io.*;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ExcelSheetSelectionTest {
    @Test void actualConverterUsesSelectedSheet() throws Exception {
        byte[] bytes;
        try(var workbook=new XSSFWorkbook();var output=new ByteArrayOutputStream()) {
            for(String name:List.of("First","Second")) {
                var sheet=workbook.createSheet(name);var head=sheet.createRow(0);head.createCell(0).setCellValue("key");head.createCell(1).setCellValue("value");
                var row=sheet.createRow(1);row.createCell(0).setCellValue(name.equals("First")?"001":"002");row.createCell(1).setCellValue(name.equals("First")?1:7);
            }
            workbook.write(output);bytes=output.toByteArray();
        }
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();
        var converter=new TableConverter_indicator(new FeatureDecoder(geometry,new ImportMonitor()));converter.afterPropertiesSet();
        var definition=new ConverterDefinitionType().name(converter.getName()).mimeType("application/excel-spreadsheet").encoding("UTF-8").parameters(new ArrayList<>(List.of(new ParameterValueType().name("Arbeitsblatt").value("Second"))));
        var mapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("key").keepMissingOrNullValueIndicator(false).timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("value").timestamp(LocalDate.of(2025,1,1))));
        var values=converter.convertIndicators(definition,new Dataset<>(new ByteArrayInputStream(bytes)),mapping);
        assertEquals("002",values.get(0).getSpatialReferenceKey());
        assertEquals(7f,values.get(0).getTimeSeriesValueList().get(0).getValue());
    }
}
