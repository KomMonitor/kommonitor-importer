package org.n52.kommonitor.importer.analysis;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

/** Explicit, local benchmark. No installation service or remote source is contacted. */
class B2AnalysisBenchmarkTest {
    @TempDir Path directory;
    @Test void measureNamedExamplesAndTwoHundredThousandRows() throws Exception {
        String examples=System.getProperty("b2.examples");Assumptions.assumeTrue(examples!=null,"Explicit benchmark only");
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var monitor=new ImportMonitor();var decoder=new FeatureDecoder(geometry,monitor);
        var repository=mock(ConverterRepository.class);
        for(AbstractConverter converter:List.of(new TableConverter_indicator(decoder),new GeoJsonConverter(decoder),new ShapeConverter(decoder),new WFSv1Converter(decoder))){converter.afterPropertiesSet();when(repository.getConverter(converter.getName())).thenReturn(Optional.of(converter));}
        var inspector=new SourceInspector(repository);
        try(var files=Files.walk(Path.of(examples))) {
            for(Path file:files.filter(Files::isRegularFile).sorted().toList()) {
                String name=file.getFileName().toString();String extension=name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
                if(!Set.of("csv","xlsx","geojson","zip","gml","json").contains(extension)||Set.of("manifest.json","pruefergebnis.json").contains(name))continue;
                var definition=definition(extension);long start=System.nanoTime();String status="OK";
                try(var budget=new AnalysisBudget(120000);var doc=inspector.inspect(file,definition)){assertNotNull(doc.selectedStructure);}
                catch(AnalysisRejectedException expected){status=expected.getCode();}
                catch(Exception expected){status=expected.getClass().getSimpleName();}
                System.out.println("B2_BENCH analysis "+name+" bytes="+Files.size(file)+" ms="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)+" status="+status);
            }
        }
        Path large=directory.resolve("large.csv");
        try(BufferedWriter writer=Files.newBufferedWriter(large)){writer.write("id;date;value\n");for(int i=0;i<200000;i++)writer.write(String.format(Locale.ROOT,"%06d;2025-01-01;%d\n",i,i));}
        var definition=definition("csv");long start=System.nanoTime();
        try(var budget=new AnalysisBudget(120000);var doc=inspector.inspect(large,definition)){assertEquals(200000,doc.structures.get(0).rowCount());assertEquals(1000,doc.sampleRows.size());}
        System.out.println("B2_BENCH analysis synthetic-200000.csv bytes="+Files.size(large)+" ms="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)+" status=OK");
        definition.getParameters().add(new ParameterValueType().name("Trennzeichen").value(";"));
        var request=new PreviewRequest();request.converter=definition;request.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("id").keepMissingOrNullValueIndicator(false).timeseriesMappings(List.of(new TimeseriesMappingType().timestampProperty("date").indicatorValueProperty("value")));
        var reference=new Reference();reference.minimum=0d;reference.maximum=100d;reference.keys=new HashSet<>();for(int i=0;i<200000;i++)reference.keys.add(String.format(Locale.ROOT,"%06d",i));
        start=System.nanoTime();
        String previewStatus="OK";
        try(var budget=new AnalysisBudget(Long.getLong("b2.preview-budget-ms",120000L))) {
            var preview=new PreviewService(repository,inspector,monitor,tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build()).preview("benchmark",large,request,reference);
            assertEquals(200000,preview.checkedRows);assertEquals(50,preview.rows.size());assertEquals(199899,preview.findings.stream().filter(f->f.code().equals("OUTLIER")).findFirst().orElseThrow().count());
        }
        catch(AnalysisRejectedException timeout){assertEquals("ANALYSIS_TIMEOUT",timeout.getCode());previewStatus=timeout.getCode();}
        System.out.println("B2_BENCH preview synthetic-200000.csv bytes="+Files.size(large)+" ms="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)+" status="+previewStatus);
    }
    private ConverterDefinitionType definition(String extension) {
        String mime=switch(extension){case "csv"->"text/csv";case "xlsx"->"application/excel-spreadsheet";case "zip"->"application/zip";case "gml"->"application/xml";default->"application/geo+json";};
        String name=switch(extension){case "csv","xlsx"->"Tabelle_Zeitreihe_zu_Indikator";case "zip"->"Shapefile (ZIP-Ordner mit .shp, .dbf, .prj)";case "gml"->"WFS_v1";default->"GeoJSON";};
        return new ConverterDefinitionType().name(name).mimeType(mime).encoding("UTF-8").schema(extension.equals("gml")?"http://schemas.opengis.net/wfs/1.1.0/wfs.xsd":null).parameters(new ArrayList<>());
    }
}
