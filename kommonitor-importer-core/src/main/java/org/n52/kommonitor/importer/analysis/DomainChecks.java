package org.n52.kommonitor.importer.analysis;

import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import java.time.LocalDate;
import java.util.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

/** Full-file advisory checks against server-read Data Management references. */
public final class DomainChecks {
    private DomainChecks() {}
    /** Evaluate actual aggregate output, not unaggregated input values, against each target's references. */
    public static void evaluateIndicators(List<org.n52.kommonitor.importer.entities.IndicatorValue> values,
            Map<String,List<Position>> positions,Reference reference,List<Finding> findings) {
        var request=new PreviewRequest();request.converter=new org.n52.kommonitor.models.ConverterDefinitionType()
                .parameters(List.of(new org.n52.kommonitor.models.ParameterValueType().name("Datumsformat").value("yyyy-MM-dd")));
        request.indicatorPropertyMapping=new org.n52.kommonitor.models.IndicatorPropertyMappingType().spatialReferenceKeyProperty("key")
                .timeseriesMappings(List.of(new org.n52.kommonitor.models.TimeseriesMappingType().indicatorValueProperty("value").timestampProperty("date")));
        Document doc=new Document();
        for(var value:values)for(var point:value.getTimeSeriesValueList()) {
            AnalysisBudget.check();Map<String,Object> row=new LinkedHashMap<>();row.put("key",value.getSpatialReferenceKey());
            row.put("date",point.getTimestamp().toString());row.put("value",point.getValue());
            Position position=positions.getOrDefault(value.getSpatialReferenceKey(),List.of()).stream().findFirst().orElse(null);
            doc.sourceRows.add(new SourceRow(position,row,null));
        }
        evaluate(doc,request,reference,findings);
    }
    public static void evaluate(Document doc,PreviewRequest request,List<Finding> findings) {
        evaluate(doc,request,new Reference(),findings);
    }
    public static void evaluate(Document doc,PreviewRequest request,Reference reference,List<Finding> findings) {
        String key=request.indicatorPropertyMapping!=null?request.indicatorPropertyMapping.getSpatialReferenceKeyProperty():request.spatialPropertyMapping.getIdentifierProperty();
        long unknown=0,known=0;List<Position> examples=new ArrayList<>();
        if(reference.keys==null) findings.add(unchecked("KEY","Keine Feature-IDs einer bestehenden Ziel-Raumebene vorhanden."));
        else {
            for(SourceRow row:doc.sourceRows) {
                Object raw=row.values().get(key);
                if(raw!=null&&reference.keys.contains(raw.toString()))known++;
                else {unknown++;example(examples,row.sourcePosition());}
            }
            findings.add(domain("KEY",unknown==0?"CHECKED_OK":"UNKNOWN_KEY",unknown,"Feature-IDs der Ziel-Raumebene aus Data Management",examples,"Unbekannte Gebietsschlüssel "+unknown+". Zugeordnete Quelldatensätze "+known+"."));
            if(known==0) findings.add(finding("ERROR","VALIDATION","NO_ASSIGNABLE_KEY","Kein einziger Gebietsschlüssel ist der Ziel-Raumebene zuordenbar.",null,"Bestandsablehnung ohne zuordenbaren Rest"));
        }
        if(request.indicatorPropertyMapping==null||request.indicatorPropertyMapping.getTimeseriesMappings()==null) {
            findings.add(unchecked("TIME_GAP","Keine Zeitreihenzuordnung vorhanden."));
            findings.add(unchecked("OUTLIER","Keine numerische Wertzuordnung vorhanden."));return;
        }
        String format=SourceInspector.parameter(request.converter,"Datumsformat");
        Map<String,TreeMap<LocalDate,Position>> dates=new LinkedHashMap<>();
        long outliers=0,invalidDates=0,duplicates=0;List<Position> outlierExamples=new ArrayList<>(),dateExamples=new ArrayList<>(),duplicateExamples=new ArrayList<>();
        for(SourceRow row:doc.sourceRows) {
            String id=String.valueOf(row.values().get(key));
            for(var mapping:request.indicatorPropertyMapping.getTimeseriesMappings()) {
                String property=mapping.getTimestampProperty();
                LocalDate date=null;
                try {date=property==null||property.isEmpty()?mapping.getTimestamp():FeatureDecoder.parsePropertyValueAsDate(row.values().get(property),format);}
                catch(Exception invalid){ /* The converter reports its own failed records as well. */ }
                if(date==null){invalidDates++;example(dateExamples,row.sourcePosition());}
                else if(dates.computeIfAbsent(id,k->new TreeMap<>()).putIfAbsent(date,row.sourcePosition())!=null){duplicates++;example(duplicateExamples,row.sourcePosition());}
                Object raw=row.values().get(mapping.getIndicatorValueProperty());
                if(reference.minimum!=null&&reference.maximum!=null&&raw!=null&&StructureAnalyzer.number(raw.toString())) {
                    double value=FeatureDecoder.parsePropertyValueAsFloat(raw);
                    if(value<reference.minimum-reference.outlierTolerance||value>reference.maximum+reference.outlierTolerance){outliers++;example(outlierExamples,row.sourcePosition());}
                }
            }
        }
        if(invalidDates>0)findings.add(domain("TIME_GAP","INVALID_DATE",invalidDates,"Bestätigtes Datumsformat des FeatureDecoder",dateExamples,"Einzelne Zeitwerte sind ungültig."));
        if(duplicates>0)findings.add(domain("TIME_GAP","DUPLICATE_KEY_TIME",duplicates,"Exakter Schlüssel- und Datumsvergleich",duplicateExamples,"Schlüssel und Zeitpunkt kommen mehrfach vor."));
        if(reference.minimum==null||reference.maximum==null)findings.add(unchecked("OUTLIER","Kein numerischer Bestand des Zielindikators auf der Ziel-Raumebene vorhanden."));
        else findings.add(domain("OUTLIER",outliers==0?"CHECKED_OK":"OUTLIER",outliers,"Bestandsspannweite ["+reference.minimum+", "+reference.maximum+"], Toleranz "+reference.outlierTolerance,outlierExamples,"Werte außerhalb der bisherigen Spannweite "+outliers+"."));
        if(reference.dates.isEmpty()) {findings.add(unchecked("TIME_GAP","Keine Bestandsreihe des Zielindikators auf der Ziel-Raumebene vorhanden."));return;}
        long gaps=0;List<Position> gapExamples=new ArrayList<>();
        Set<String> ids=new LinkedHashSet<>(reference.dates.keySet());ids.addAll(dates.keySet());
        for(String id:ids) {
            var source=dates.getOrDefault(id,new TreeMap<>());
            Set<LocalDate> existing=reference.dates.getOrDefault(id,Set.of());
            for(LocalDate date:existing) if(!source.containsKey(date)){gaps++;if(!source.isEmpty())example(gapExamples,source.firstEntry().getValue());}
            TreeSet<LocalDate> combined=new TreeSet<>(existing);combined.addAll(source.keySet());
            LocalDate prior=null;
            for(LocalDate date:combined) {
                AnalysisBudget.check();
                if(prior!=null) {
                    LocalDate expected=prior.plusMonths(reference.intervalMonths);
                    while(expected.isBefore(date)){gaps++;if(!source.isEmpty())example(gapExamples,source.ceilingEntry(date)==null?source.lastEntry().getValue():source.ceilingEntry(date).getValue());expected=expected.plusMonths(reference.intervalMonths);AnalysisBudget.check();}
                }
                prior=date;
            }
        }
        findings.add(domain("TIME_GAP",gaps==0?"CHECKED_OK":"TIME_GAP",gaps,"Bestandsreihe je Feature-ID aus Data Management, Intervall "+reference.intervalMonths+" Monate",gapExamples,"Fehlende Bestandszeitpunkte und zusätzliche Lücken in Bestand einschließlich Quelle "+gaps+"."));
    }
    public static void geometryCount(Integer actual,Checks checks,List<Finding> findings) {
        if(actual==null||checks==null||checks.expectedGeometryCount==null){findings.add(unchecked("GEOMETRY_COUNT","Keine Sollanzahl oder keine räumliche Konvertierung vorhanden."));return;}
        if(checks.expectedGeometryCount<0)throw new AnalysisRejectedException("Geometrie-Sollanzahl darf nicht negativ sein.");
        long difference=Math.abs((long)actual-checks.expectedGeometryCount);
        findings.add(domain("GEOMETRY_COUNT",difference==0?"CHECKED_OK":"COUNT_MISMATCH",difference,"Bestätigte Geometrie-Sollanzahl "+checks.expectedGeometryCount,List.of(),"Nichtleere konvertierte Geometrien "+actual+"."));
    }
    private static Finding unchecked(String category,String message){return domain(category,"NOT_CHECKABLE",0,"Kein ausreichender Bestand bzw. Sollbezug",List.of(),message);}
    private static void example(List<Position> examples,Position position){if(examples.size()<5&&!examples.contains(position))examples.add(position);}
}
