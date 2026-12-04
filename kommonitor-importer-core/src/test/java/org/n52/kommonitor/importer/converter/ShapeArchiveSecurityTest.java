package org.n52.kommonitor.importer.converter;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;
class ShapeArchiveSecurityTest {
 @Test void rejectsExcessiveEntries() throws Exception { ByteArrayOutputStream bytes=new ByteArrayOutputStream(); try(ZipOutputStream zip=new ZipOutputStream(bytes)) { for(int i=0;i<101;i++){ zip.putNextEntry(new ZipEntry("entry"+i)); zip.write(1); zip.closeEntry(); } } assertThrows(IOException.class,()->new ShapeConverter(null).unzipFolder(new ByteArrayInputStream(bytes.toByteArray()))); }
 @Test void rejectsExcessiveExpansion() throws Exception { ByteArrayOutputStream bytes=new ByteArrayOutputStream(); try(ZipOutputStream zip=new ZipOutputStream(bytes)) { zip.putNextEntry(new ZipEntry("large.shp")); zip.write(new byte[2*1024*1024]); zip.closeEntry(); } assertThrows(IOException.class,()->new ShapeConverter(null).unzipFolder(new ByteArrayInputStream(bytes.toByteArray()))); }
 @Test void countsDirectoryPayloads() throws Exception { ByteArrayOutputStream bytes=new ByteArrayOutputStream(); try(ZipOutputStream zip=new ZipOutputStream(bytes)) { zip.putNextEntry(new ZipEntry("folder/")); zip.write(new byte[2*1024*1024]); zip.closeEntry(); } assertThrows(IOException.class,()->new ShapeConverter(null).unzipFolder(new ByteArrayInputStream(bytes.toByteArray()))); }
}
