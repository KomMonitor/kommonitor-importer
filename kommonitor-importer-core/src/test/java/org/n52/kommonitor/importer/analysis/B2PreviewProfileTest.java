package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.Dataset;
import org.n52.kommonitor.importer.entities.IndicatorValue;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;

import java.io.*;
import java.nio.file.*;
import java.lang.management.ManagementFactory;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

/** Explicit local sampling probe. No services, network, or production instrumentation. */
class B2PreviewProfileTest {
    @TempDir Path directory;

    @Test void profileFullPreviewAndIsolatedExistingConverter() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("b2.profile"),"Explicit profiling only");
        Path source=directory.resolve("large.csv");
        var reference=new Reference();reference.minimum=0d;reference.maximum=100d;reference.keys=new HashSet<>();
        try(var writer=Files.newBufferedWriter(source)) {
            writer.write("id;date;value\n");
            for(int i=0;i<200000;i++) {
                String id=String.format(Locale.ROOT,"%06d",i);
                writer.write(id+";2025-01-01;"+i+"\n");reference.keys.add(id);
            }
        }
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();
        var monitor=new ImportMonitor();var decoder=new FeatureDecoder(geometry,monitor);
        var converter=spy(new TableConverter_indicator(decoder));converter.afterPropertiesSet();
        var repository=mock(ConverterRepository.class);
        when(repository.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        var stage=new AtomicReference<>("B2");
        var conversionCalls=new AtomicInteger();var beforeConversionMs=new AtomicLong();
        var convertedRows=new AtomicInteger();
        var start=new AtomicLong();
        doAnswer(call->{
            conversionCalls.incrementAndGet();beforeConversionMs.set(millis(start.get()));
            stage.set("CONVERTER");long conversionStart=System.nanoTime();
            try{
                @SuppressWarnings("unchecked") var values=(List<IndicatorValue>)call.callRealMethod();
                assertResults(values);convertedRows.set(values.size());return values;
            }
            finally {System.out.println("B2_PROFILE converter_ms="+millis(conversionStart));stage.set("B2");}
        }).when(converter).convertIndicators(any(),any(),any());
        var inspector=new SourceInspector(repository);
        var definition=new ConverterDefinitionType().name(converter.getName()).mimeType("text/csv").encoding("UTF-8")
                .parameters(new ArrayList<>(List.of(new ParameterValueType().name("Trennzeichen").value(";"))));
        var request=new PreviewRequest();request.converter=definition;
        request.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("id").keepMissingOrNullValueIndicator(false)
                .timeseriesMappings(List.of(new TimeseriesMappingType().timestampProperty("date").indicatorValueProperty("value")));
        Thread measured=Thread.currentThread();
        var runtime=Runtime.getRuntime();var peakHeapBytes=new AtomicLong();
        var processCpu=(com.sun.management.OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean();
        long cpuStart=processCpu.getProcessCpuTime();
        Map<String,Long> stages=new ConcurrentHashMap<>(),stacks=new ConcurrentHashMap<>();
        var sampler=Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(()->{
            peakHeapBytes.accumulateAndGet(runtime.totalMemory()-runtime.freeMemory(),Math::max);
            String current=stage.get();stages.merge(current,1L,Long::sum);
            var frames=measured.getStackTrace();
            String stack=current+" "+Arrays.stream(frames).limit(12).map(StackTraceElement::toString).reduce((a,b)->a+" <- "+b).orElse("empty");
            stacks.merge(stack,1L,Long::sum);
        },0,20,TimeUnit.MILLISECONDS);
        try {
            start.set(System.nanoTime());
            try(var budget=new AnalysisBudget(120000)) {
                var preview=new PreviewService(repository,inspector,monitor,tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build())
                        .preview("profile",source,request,reference);
                assertEquals(200000,preview.checkedRows);assertEquals(50,preview.rows.size());
                assertTrue(preview.truncated);
                assertTrue(preview.findings.stream().noneMatch(f->f.severity().equals("ERROR")));
                for(var row:preview.rows) assertResult((IndicatorValue)row.converted());
                System.out.println("B2_PROFILE checked_rows="+preview.checkedRows+" preview_rows="+preview.rows.size()
                        +" converted_rows="+convertedRows.get()+" all_converted_values_verified=true");
            }
            System.out.println("B2_PROFILE preview rows=200000 bytes="+Files.size(source)+" total_ms="+millis(start.get())
                    +" before_converter_ms="+beforeConversionMs.get()+" converter_calls="+conversionCalls.get()+" status=OK");
            assertEquals(1,conversionCalls.get());
            stage.set("ISOLATED_CONVERTER");start.set(System.nanoTime());
            // Negative control: identical source and mapping without any B2 inspection/checks/row storage.
            var isolated=new TableConverter_indicator(decoder);isolated.afterPropertiesSet();
            try(var budget=new AnalysisBudget(120000);var input=Files.newInputStream(source)) {
                var values=isolated.convertIndicators(definition,new Dataset<>(input),request.indicatorPropertyMapping);
                assertResults(values);
                System.out.println("B2_PROFILE isolated_converter budget_ms=120000 elapsed_ms="+millis(start.get())
                        +" converted_rows="+values.size()+" all_converted_values_verified=true status=OK");
            }
        } finally {
            sampler.shutdownNow();assertTrue(sampler.awaitTermination(5,TimeUnit.SECONDS));
            System.out.println("B2_PROFILE resources pid="+ProcessHandle.current().pid()+" max_heap_bytes="+runtime.maxMemory()
                    +" sampled_peak_used_heap_bytes="+peakHeapBytes.get()+" process_cpu_ms="
                    +TimeUnit.NANOSECONDS.toMillis(processCpu.getProcessCpuTime()-cpuStart));
            System.out.println("B2_PROFILE sample_period_ms=20 stage_samples="+new TreeMap<>(stages));
            stacks.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(8)
                    .forEach(entry->System.out.println("B2_PROFILE stack samples="+entry.getValue()+" "+entry.getKey()));
        }
    }
    private static void assertResults(List<IndicatorValue> values) {
        assertEquals(200000,values.size());
        var keys=new HashSet<String>();
        for(var value:values) {assertTrue(keys.add(value.getSpatialReferenceKey()));assertResult(value);}
    }
    private static void assertResult(IndicatorValue value) {
        int index=Integer.parseInt(value.getSpatialReferenceKey());
        assertTrue(index>=0&&index<200000);assertEquals(6,value.getSpatialReferenceKey().length());
        assertEquals(1,value.getTimeSeriesValueList().size());
        var timeSeries=value.getTimeSeriesValueList().get(0);
        assertEquals((float)index,timeSeries.getValue());assertEquals(LocalDate.of(2025,1,1),timeSeries.getTimestamp());
    }
    private static long millis(long start) {return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);}
}
