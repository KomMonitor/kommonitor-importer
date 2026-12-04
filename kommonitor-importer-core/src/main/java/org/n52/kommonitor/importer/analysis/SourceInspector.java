package org.n52.kommonitor.importer.analysis;

import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.data.simple.SimpleFeatureCollection;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.geotools.geojson.geom.GeometryJSON;
import org.geotools.referencing.CRS;
import org.locationtech.jts.geom.Geometry;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.entities.Dataset;
import org.n52.kommonitor.models.ConverterDefinitionType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.util.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

/** Shares geospatial source readers with the final converters. No network or import writer dependency. */
@Component
public class SourceInspector {
    private final ConverterRepository converters;
    private final ObjectMapper mapper = new ObjectMapper();
    public SourceInspector(ConverterRepository converters) { this.converters=converters; }

    public Document inspect(byte[] bytes,ConverterDefinitionType definition) throws Exception {
        return inspect(() -> new ByteArrayInputStream(bytes),definition);
    }
    public Document inspect(java.nio.file.Path path,ConverterDefinitionType definition) throws Exception {
        return inspect(() -> java.nio.file.Files.newInputStream(path),definition);
    }
    private Document inspect(StructureAnalyzer.Input source,ConverterDefinitionType definition) throws Exception {
        AnalysisBudget.check();
        String mime=definition.getMimeType();
        String encoding=definition.getEncodingMethod()==ConverterDefinitionType.EncodingMethodEnum.MANUAL ? definition.getEncoding():null;
        String sheet=parameter(definition,"Arbeitsblatt"),sep=parameter(definition,"Trennzeichen"),crs=parameter(definition,"CRS");
        if(!"application/zip".equals(mime)&&!"application/geopackage+sqlite3".equals(mime)&&!"WFS_v1".equals(definition.getName())) return new StructureAnalyzer().analyze(source,mime,encoding,sep,sheet,crs);
        byte[] bytes;try(InputStream input=source.open()){bytes=input.readAllBytes();}
        AbstractConverter converter=converters.getConverter(definition.getName()).orElseThrow(()->new AnalysisRejectedException("Unbekannter Konverter."));
        SimpleFeatureCollection collection;
        if(converter instanceof ShapeConverter shape) collection=shape.inspectSource(definition,new Dataset<>(new ByteArrayInputStream(bytes)));
        else if(converter instanceof WFSv1Converter wfs) {
            String schema=parameter(definition,"SCHEMA_LOCATION");
            if(schema!=null&&!schema.isBlank()) throw new AnalysisRejectedException("Externe WFS-Schemata sind für Analyse gesperrt. Bitte den Expertenmodus verwenden.");
            try {collection=wfs.inspectSource(definition,new Dataset<>(new ByteArrayInputStream(bytes)));}
            catch(org.xml.sax.SAXException rejected) {throw new AnalysisRejectedException("WFS-XML mit DTD oder ungültiger Struktur ist für Analyse gesperrt. Bitte den Expertenmodus verwenden.");}
        }
        else if(converter instanceof GeopackageConverter gpkg) collection=gpkg.inspectSource(definition,new Dataset<>(new ByteArrayInputStream(bytes)));
        else throw new AnalysisRejectedException("Der Konverter unterstützt diese Strukturanalyse nicht. Bitte den Expertenmodus verwenden.");
        if(collection==null) throw new AnalysisRejectedException("Die Quelle enthält keine lesbare FeatureCollection.");
        Document doc=new Document();
        doc.mimeType=mime;doc.encoding=encoding==null?converter.getDefaultEncoding():encoding;doc.selectedStructure="features";
        if(converter instanceof GeopackageConverter)doc.selectedStructure=collection.getSchema().getTypeName();
        Set<String> columns=new LinkedHashSet<>();
        String declared=collection.getSchema().getCoordinateReferenceSystem()==null?null:CRS.toSRS(collection.getSchema().getCoordinateReferenceSystem());
        doc.declaredCrs=declared;
        doc.crs=crs==null?declared:crs;
        doc.crsReason=declared==null?"Keine KRS-Deklaration belegt. Explizite Auswahl erforderlich.":"KRS aus dem Quellschema, bei Shapefile aus .prj. Vor Import bestätigen.";
        if(crs!=null&&declared!=null&&!CRS.equalsIgnoreMetadata(CRS.decode(crs),collection.getSchema().getCoordinateReferenceSystem())) doc.findings.add(finding("DECISION","CRS","CRS_CONFLICT","Quell-KRS und explizite Auswahl unterscheiden sich.",null,"Vergleich der CRS-Definitionen"));
        if(doc.crs==null) doc.findings.add(finding("DECISION","CRS","CRS_REQUIRED","Ein verlässliches Quell-KRS muss angegeben werden.",null,"Kein KRS in Quellmetadaten"));
        long index=0;
        try(SimpleFeatureIterator iterator=collection.features()) {
            while(iterator.hasNext()) {
                SimpleFeature feature=iterator.next();
                Map<String,Object> values=new LinkedHashMap<>();
                feature.getProperties().forEach(p->{if(!(p.getValue() instanceof Geometry)) values.put(p.getName().getLocalPart(),p.getValue());});
                if(index<StructureAnalyzer.SAMPLE_ROWS)columns.addAll(values.keySet());
                AnalysisBudget.check();
                Geometry geometry=(Geometry)feature.getDefaultGeometry();
                Object json=null;
                if(geometry!=null) {
                    StringWriter writer=new StringWriter();new GeometryJSON(12).write(geometry,writer);json=mapper.readTree(writer.toString());
                    doc.geometryTypes.add(geometry.getGeometryType());
                    var e=geometry.getEnvelopeInternal();
                    if(!e.isNull()) {
                        if(doc.extent==null) doc.extent=new double[]{e.getMinX(),e.getMinY(),e.getMaxX(),e.getMaxY()};
                        else {doc.extent[0]=Math.min(doc.extent[0],e.getMinX());doc.extent[1]=Math.min(doc.extent[1],e.getMinY());doc.extent[2]=Math.max(doc.extent[2],e.getMaxX());doc.extent[3]=Math.max(doc.extent[3],e.getMaxY());}
                    }
                    if(!geometry.isValid()) doc.findings.add(finding("WARNING","GEOMETRY_COUNT","INVALID_GEOMETRY","Die Quellgeometrie ist topologisch ungültig.",new Position(doc.selectedStructure,index+1,feature.getID()),"JTS Geometry.isValid"));
                }
                StructureAnalyzer.addRow(doc,new SourceRow(new Position(doc.selectedStructure,++index,feature.getID()),values,json));
            }
        }
        doc.structures.add(StructureAnalyzer.structure(doc.selectedStructure,new ArrayList<>(columns),doc.sourceRows));
        StructureAnalyzer.finish(doc);return doc;
    }
    public static String parameter(ConverterDefinitionType definition,String name) {
        return definition.getParameters()==null?null:definition.getParameters().stream().filter(p->name.equals(p.getName())).map(p->p.getValue()).findFirst().orElse(null);
    }
}
