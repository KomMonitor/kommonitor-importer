package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

/** Sequential full-file findings without retaining every source row in the session heap. */
final class RowStore extends AbstractList<SourceRow> implements AutoCloseable {
    private final ObjectMapper mapper=tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
    private final Path path;
    private final BufferedWriter output;
    private final Set<BufferedReader> readers=new HashSet<>();
    private boolean closed;
    private int size;
    RowStore() throws IOException {path=Files.createTempFile("analysis-rows-",".jsonl");output=Files.newBufferedWriter(path);}
    @Override public boolean add(SourceRow row) {
        requireOpen();
        AnalysisBudget.check();
        try {output.write(mapper.writeValueAsString(row));output.newLine();size++;return true;}
        catch(IOException failure){throw new UncheckedIOException(failure);}
    }
    @Override public int size(){return size;}
    @Override public java.util.stream.Stream<SourceRow> stream(){
        requireOpen();
        try {output.flush();return Files.lines(path).map(line->{AnalysisBudget.check();return mapper.readValue(line,SourceRow.class);});}
        catch(IOException e){throw new UncheckedIOException(e);}
    }
    @Override public SourceRow get(int index) {
        Objects.checkIndex(index,size);
        try(var rows=stream()){return rows.skip(index).findFirst().orElseThrow();}
    }
    @Override public Iterator<SourceRow> iterator() {
        requireOpen();
        try {
            output.flush();
            BufferedReader input=Files.newBufferedReader(path);
            readers.add(input);
            return new Iterator<>() {
                String next=read();
                private String read(){try {String line=input.readLine();if(line==null){input.close();readers.remove(input);}return line;}catch(IOException e){throw new UncheckedIOException(e);}}
                public boolean hasNext(){requireOpen();return next!=null;}
                public SourceRow next(){requireOpen();if(next==null)throw new NoSuchElementException();AnalysisBudget.check();String line=next;next=read();return mapper.readValue(line,SourceRow.class);}
            };
        } catch(IOException e){throw new UncheckedIOException(e);}
    }
    @Override public java.util.Spliterator<SourceRow> spliterator(){return Spliterators.spliterator(iterator(),size,Spliterator.ORDERED);}
    private void requireOpen(){if(closed)throw new IllegalStateException("Source rows are closed");}
    @Override public void close() throws IOException {
        if(closed)return;
        closed=true;
        IOException failure=null;
        try {output.close();}catch(IOException e){failure=e;}
        for(BufferedReader reader:readers)try {reader.close();}catch(IOException e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        readers.clear();
        try {Files.deleteIfExists(path);}catch(IOException e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        if(failure!=null)throw failure;
    }
}
