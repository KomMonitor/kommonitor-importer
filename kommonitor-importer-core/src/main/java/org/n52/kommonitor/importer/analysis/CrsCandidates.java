package org.n52.kommonitor.importer.analysis;

import org.geotools.geometry.jts.ReferencedEnvelope;
import org.geotools.referencing.CRS;
import java.util.List;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

/** Advisory CRS plausibility check. Never sets the converter's CRS or transforms source data. */
public final class CrsCandidates {
    private static final List<String> CODES=List.of("EPSG:25832","EPSG:4326","EPSG:3857","EPSG:31466","EPSG:31467");
    private CrsCandidates() {}

    public static void evaluate(Document doc,double[] targetExtent) {
        if(doc.declaredCrs!=null&&fits(doc.extent,doc.declaredCrs,targetExtent))return;
        for(String code:CODES) {
            AnalysisBudget.check();
            boolean matches=fits(doc.extent,code,targetExtent);
            String reason=targetExtent==null?"Keine lesbare Zielausdehnung vorhanden, kein Vorschlag möglich."
                    :doc.extent==null?"Keine Quellkoordinaten vorhanden, kein Vorschlag möglich."
                    :matches?"Die unter "+code+" nach EPSG:4326 transformierte Quellausdehnung liegt innerhalb der Zielausdehnung."
                    :"Die Quellausdehnung ist unter "+code+" nicht innerhalb der Zielausdehnung in EPSG:4326 abbildbar.";
            doc.crsCandidates.add(new CrsCandidate(code,matches,reason));
        }
        var matches=doc.crsCandidates.stream().filter(CrsCandidate::fits).toList();
        doc.crsSuggestion=matches.size()==1?matches.get(0).code():null;
        doc.findings.add(finding("DECISION","CRS","CRS_CANDIDATE",
                (doc.declaredCrs==null?"Die .prj liefert kein verlässliches KRS. ":"Das KRS der .prj ist gegenüber der Zielausdehnung nicht plausibel belegt. ")
                        +(doc.crsSuggestion==null?"Bitte aus der festen Kandidatenliste wählen und bestätigen.":"Einziger passender Kandidat ist "+doc.crsSuggestion+". Bitte ausdrücklich bestätigen."),
                null,"D6, vollständige Quellausdehnung gegen Data-Management-Zielausdehnung, feste Kandidatenliste"));
    }

    private static boolean fits(double[] source,String code,double[] target) {
        if(source==null||target==null)return false;
        for(double value:source)if(!Double.isFinite(value))return false;
        for(double value:target)if(!Double.isFinite(value))return false;
        try {
            // Coordinates and GeoJSON extents are x/y (longitude/latitude in EPSG:4326).
            var from=CRS.decode(code,true);var wgs84=CRS.decode("EPSG:4326",true);
            if(CRS.equalsIgnoreMetadata(from,wgs84)&&(source[0]<-180||source[2]>180||source[1]<-90||source[3]>90))return false;
            var bounds=new ReferencedEnvelope(source[0],source[2],source[1],source[3],from).transform(wgs84,true,20);
            double[] projected={bounds.getMinX(),bounds.getMinY(),bounds.getMaxX(),bounds.getMaxY()};
            for(double value:projected)if(!Double.isFinite(value))return false;
            if(projected[0]<-180||projected[2]>180||projected[1]<-90||projected[3]>90)return false;
            // A tiny angular tolerance avoids rejecting identical envelopes on round trips.
            double epsilon=1e-6;
            return projected[0]>=target[0]-epsilon&&projected[1]>=target[1]-epsilon
                    &&projected[2]<=target[2]+epsilon&&projected[3]<=target[3]+epsilon;
        } catch(org.geotools.api.referencing.FactoryException|org.geotools.api.referencing.operation.TransformException|IllegalArgumentException invalid) {
            return false;
        } catch(RuntimeException failure) {
            // GeoTools wraps TransformException when envelope stack traces are disabled.
            // Invalid candidates are expected; unrelated runtime failures must still abort.
            if(failure.getCause() instanceof org.geotools.api.referencing.operation.TransformException)return false;
            throw failure;
        }
    }
}
