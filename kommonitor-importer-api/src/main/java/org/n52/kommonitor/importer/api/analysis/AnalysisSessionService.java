package org.n52.kommonitor.importer.api.analysis;

import tools.jackson.databind.ObjectMapper;
import org.n52.kommonitor.importer.analysis.*;
import org.n52.kommonitor.importer.analysis.AnalysisModels.*;
import org.n52.kommonitor.importer.entities.Dataset;
import org.n52.kommonitor.importer.io.datasource.DataSourceRetrieverRepository;
import org.n52.kommonitor.importer.io.file.FileStorageService;
import org.n52.kommonitor.models.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

/** Owner-bound immutable snapshots, bounded in size/count/time, used exclusively for read-only conversion. */
@Service
@EnableScheduling
public class AnalysisSessionService {
    private record Session(String owner,java.nio.file.Path path,String mime,String filename,Target target,Instant expiresAt) {}
    private final Map<String,Session> sessions=new LinkedHashMap<>();
    private final FileStorageService storage;
    private final DataSourceRetrieverRepository retrievers;
    private final SourceInspector inspector;
    private final PreviewService previews;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final AnalysisTargetAccess access;
    private final AnalysisCalls calls=new AnalysisCalls();
    @Value("${kommonitor.importer.analysis.timeout-seconds:120}") private long timeoutSeconds=120;
    @Value("${spring.servlet.multipart.max-file-size:500MB}") private org.springframework.util.unit.DataSize maxSourceSize=org.springframework.util.unit.DataSize.ofMegabytes(500);
    @Value("${kommonitor.importer.analysis.max-sessions:8}") private int maxSessions=8;
    @Value("${kommonitor.importer.analysis.max-sessions-per-owner:2}") private int maxPerOwner=2;
    @Value("${kommonitor.importer.analysis.ttl-seconds:900}") private long ttlSeconds=900;

    @org.springframework.beans.factory.annotation.Autowired
    public AnalysisSessionService(FileStorageService storage,DataSourceRetrieverRepository retrievers,SourceInspector inspector,PreviewService previews,ObjectMapper mapper,AnalysisTargetAccess access) {
        this(storage,retrievers,inspector,previews,mapper,Clock.systemUTC(),access);
    }
    AnalysisSessionService(FileStorageService storage,DataSourceRetrieverRepository retrievers,SourceInspector inspector,PreviewService previews,ObjectMapper mapper,Clock clock,AnalysisTargetAccess access) {
        this.storage=storage;this.retrievers=retrievers;this.inspector=inspector;this.previews=previews;this.mapper=mapper;this.clock=clock;this.access=access;
    }
    // Serial admission also bounds concurrent parser/network allocations independently of servlet thread count.
    public Map<String,Object> analyze(String owner,Request request,MultipartFile upload) throws Exception {
        return calls.run(timeoutSeconds*1000,maxSourceSize.toBytes(),()->analyzeWork(owner,request,upload));
    }
    private synchronized Map<String,Object> analyzeWork(String owner,Request request,MultipartFile upload) throws Exception {
        requireOwner(owner);expire();
        if(sessions.size()>=maxSessions||sessions.values().stream().filter(s->s.owner.equals(owner)).count()>=maxPerOwner) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Analysegrenze erreicht. Alte Analysen schließen.");
        if(request==null||request.converter==null||request.converter.getMimeType()==null) throw new IllegalArgumentException("Konverter und Format erforderlich.");
        // Legacy clients may bind a target early. Source-first preparation only inspects
        // caller-provided bytes; target authorization belongs to the final preview.
        boolean legacyBound=request.target!=null;
        if(legacyBound)access.requireWrite(request.target);
        ConverterDefinitionType definition=normalize(request);
        if("application/vnd.ms-excel".equals(definition.getMimeType())||(upload!=null&&upload.getOriginalFilename()!=null&&upload.getOriginalFilename().toLowerCase(Locale.ROOT).endsWith(".xls")))throw new AnalysisRejectedException(400,"XLS_NOT_SUPPORTED","XLS wird nicht unterstützt. Bitte als XLSX speichern oder den Expertenmodus verwenden.");
        java.nio.file.Path snapshot=java.nio.file.Files.createTempFile("analysis-source-",".data");
        boolean retained=false;
        try {
        byte[] bytes=null;
        String displayName=null;
        DataSourceDefinitionType source=request.dataSource;
        boolean stage=false;
        if(upload!=null) {
            if(source!=null) throw new IllegalArgumentException("Datei und Datenquelle sind alternativ.");
            if(upload.getSize()>maxSourceSize.toBytes()) throw sizeLimit();
            try(InputStream input=upload.getInputStream()) {copyBounded(input,snapshot);}
            displayName=upload.getOriginalFilename();stage=true;
        } else {
            if(source==null||source.getType()==null) throw new IllegalArgumentException("Quelle erforderlich.");
            if(source.getType()==DataSourceDefinitionType.TypeEnum.FILE) {
                // Named FILE analyses retain the target-bound request contract.
                if(!legacyBound)throw new AnalysisRejectedException(400,"SOURCE_TARGET_REQUIRED","Eine bestehende serverseitige Datei benötigt ein geprüftes Importziel. Bitte die Quelldatei direkt auswählen.");
                String name=source.getParameters()==null?null:source.getParameters().stream().filter(p->"NAME".equals(p.getName())).map(ParameterValueType::getValue).findFirst().orElse(null);
                if(name==null) throw new IllegalArgumentException("Dateiname fehlt.");
                try (var file = storage.openOwned(name, owner); var input = new FileInputStream(file.getData())) {
                    copyBounded(input, snapshot);
                } catch (java.nio.file.NoSuchFileException missing) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Quelldatei nicht vorhanden oder abgelaufen.");
                }
                displayName=name;stage=true;
            } else {
                if(source.getType()!=DataSourceDefinitionType.TypeEnum.HTTP&&source.getType()!=DataSourceDefinitionType.TypeEnum.INLINE&&source.getType()!=DataSourceDefinitionType.TypeEnum.OGCAPI_FEATURES) throw new AnalysisRejectedException("Diese Datenquelle erfordert den Expertenmodus. Die Analyse unterstützt nur FILE, INLINE und freigegebene HTTP/OGC-Ziele.");
                var retriever=retrievers.getDataSourceRetriever(source.getType().getValue()).orElseThrow(()->new IllegalArgumentException("Kein registrierter Quellenabruf."));
                Dataset<?> dataset=retriever.retrieveDataset(source);
                Object data=dataset.getData();
                if(data instanceof InputStream input) {try(input){copyBounded(input,snapshot);}}
                else if(data instanceof String text) {bytes=text.getBytes(StandardCharsets.UTF_8);if(bytes.length>maxSourceSize.toBytes()) throw sizeLimit();java.nio.file.Files.write(snapshot,bytes);}
                else throw new IllegalArgumentException("Nicht unterstützte Quellantwort.");
                // Final imports use the same existing FILE retriever against the exact inspected bytes.
                displayName="source"+extension(definition.getMimeType());stage=true;
            }
        }
        try(InputStream signature=java.nio.file.Files.newInputStream(snapshot)) {
            byte[] magic=signature.readNBytes(4);
            if(java.util.Arrays.equals(magic,new byte[]{(byte)0xD0,(byte)0xCF,0x11,(byte)0xE0}))throw new AnalysisRejectedException(400,"XLS_NOT_SUPPORTED","XLS wird nicht unterstützt. Bitte als XLSX speichern oder den Expertenmodus verwenden.");
        }
        if(java.nio.file.Files.size(snapshot)==0) throw new IllegalArgumentException("Quelle ist leer.");
        try(Document doc=inspector.inspect(snapshot,definition)) {
        AnalysisBudget.check();
        if(legacyBound&&"application/zip".equals(definition.getMimeType()))CrsCandidates.evaluate(doc,access.crsExtent(request.target));
        String id=UUID.randomUUID().toString();
        if(stage&&legacyBound) {
            String stagedName=storage.release(new SnapshotFile(snapshot,displayName,definition.getMimeType()),snapshotName(id,definition.getMimeType()),owner);
            source=new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.FILE).parameters(List.of(new ParameterValueType().name("NAME").value(stagedName)));
        }
        doc.findings.add(AnalysisModels.finding("NOTE","SOURCE","SOURCE_SNAPSHOT",legacyBound
                ?"Vorschau und Endimport verwenden dieselben analysierten Quellbytes über einen eigenen Speicherbezug dieses Schnappschusses."
                :"Die Quelle wird als geschützter temporärer Schnappschuss untersucht. Ein Upload für den bestehenden Importweg erfolgt erst nach erfolgreicher Abschlussprüfung.",null,"Unveränderte Quellbytes"));
        Instant expires=clock.instant().plusSeconds(ttlSeconds);
        Map<String,Object> response=mapper.convertValue(doc,LinkedHashMap.class);
        response.put("analysisId",id);response.put("expiresAt",expires.toString());response.put("source",new Source(legacyBound?source:null,displayName));
        AnalysisBudget.check();sessions.put(id,new Session(owner,snapshot,definition.getMimeType(),displayName,request.target,expires));retained=true;return response;
        }
        } finally {if(!retained)java.nio.file.Files.deleteIfExists(snapshot);}
    }
    public Preview preview(String owner,String id,PreviewRequest request) throws Exception {
        return calls.run(timeoutSeconds*1000,maxSourceSize.toBytes(),()->previewWork(owner,id,request));
    }
    private synchronized Preview previewWork(String owner,String id,PreviewRequest request) throws Exception {
        requireOwner(owner);expire();Session session=get(owner,id);
        if(request==null||request.converter==null||!session.mime.equals(request.converter.getMimeType())) throw new IllegalArgumentException("Vorschauformat muss zur Analysenquelle passen.");
        Target target=request.target!=null?request.target:session.target;
        if(target==null)throw new AnalysisRejectedException("Bitte das Importziel für die Abschlussprüfung angeben.");
        if(session.target!=null&&request.target!=null&&!session.target.equals(request.target))
            throw new AnalysisRejectedException("Das Ziel einer bestehenden zielgebundenen Analyse darf nicht geändert werden.");
        // Normalize the effective target into the fingerprint, including legacy fallbacks.
        PreviewRequest checked=mapper.readValue(mapper.writeValueAsBytes(request),PreviewRequest.class);
        checked.target=target;
        List<Target> aggregationTargets=access.aggregationTargets(checked);
        access.requireWrite(target);
        for(Target aggregationTarget:aggregationTargets) {AnalysisBudget.check();access.requireWrite(aggregationTarget);}
        Reference reference=checked.indicatorPropertyMapping!=null ? access.referenceWithGeometry(target) : access.reference(target);
        Map<String,Reference> aggregationReferences=new LinkedHashMap<>();
        for(Target aggregationTarget:aggregationTargets) {AnalysisBudget.check();aggregationReferences.put(aggregationTarget.spatialUnitId(),access.reference(aggregationTarget));}
        Preview result=previews.preview(id,session.path,checked,reference,
                session.target==null&&"application/zip".equals(session.mime)?access.crsExtent(target):null,session.target==null,aggregationReferences,aggregationTargets);
        AnalysisBudget.check();
        if(result.findings.stream().noneMatch(finding->"ERROR".equals(finding.severity()))) {
            String name = storage.release(new SnapshotFile(session.path,session.filename,session.mime),
                    snapshotName(id,session.mime), owner);
            result.source=new Source(new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.FILE)
                    .parameters(List.of(new ParameterValueType().name("NAME").value(name))),session.filename);
        }
        return result;
    }
    public synchronized void delete(String owner,String id) throws IOException {
        requireOwner(owner);expire();Session session=get(owner,id);remove(id,session);
    }
    @Scheduled(fixedDelay=60000)
    public synchronized void expire() {
        for(var entry:new ArrayList<>(sessions.entrySet())) if(!entry.getValue().expiresAt.isAfter(clock.instant())) {
            try {remove(entry.getKey(),entry.getValue());} catch(IOException failure) {throw new IllegalStateException("Temporäre Analysequelle konnte nicht entfernt werden.");}
        }
    }
    private Session get(String owner,String id) {
        Session session=sessions.get(id);
        if(session==null||!session.owner.equals(owner)) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Analyse nicht vorhanden oder abgelaufen.");
        return session;
    }
    private void remove(String id,Session session) throws IOException {
        java.nio.file.Files.deleteIfExists(session.path);
        sessions.remove(id);
    }
    private String extension(String mime) {
        return switch(mime) {
            case "text/csv" -> ".csv";
            case "application/excel-spreadsheet","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> ".xlsx";
            case "application/geo+json","application/json" -> ".geojson";
            case "application/zip" -> ".zip";
            case "application/xml","test/xml","text/xml" -> ".xml";
            case "application/geopackage+sqlite3" -> ".gpkg";
            default -> throw new IllegalArgumentException("Format kann nicht als unveränderter Importschnappschuss bereitgestellt werden.");
        };
    }
    private String snapshotName(String id,String mime) {return "analysis-"+id+extension(mime);}
    private ConverterDefinitionType normalize(Request request) throws IOException {
        ConverterDefinitionType def=mapper.readValue(mapper.writeValueAsBytes(request.converter),ConverterDefinitionType.class);
        if(def.getParameters()==null) def.setParameters(new ArrayList<>());
        else def.setParameters(new ArrayList<>(def.getParameters()));
        if(request.encoding!=null) {def.setEncoding(request.encoding);def.setEncodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL);}
        if(request.sheet!=null) setParameter(def,"Arbeitsblatt",request.sheet);
        if(request.separator!=null) setParameter(def,"Trennzeichen",request.separator);
        if(request.crs!=null) setParameter(def,"CRS",request.crs);
        return def;
    }
    private void setParameter(ConverterDefinitionType def,String name,String value) {
        def.getParameters().removeIf(p->name.equals(p.getName()));def.getParameters().add(new ParameterValueType().name(name).value(value));
    }
    private void copyBounded(InputStream input,java.nio.file.Path path) throws IOException {
        try(OutputStream output=java.nio.file.Files.newOutputStream(path)){byte[] buffer=new byte[65536];long total=0;int n;while((n=input.read(buffer))!=-1){AnalysisBudget.check();total+=n;if(total>maxSourceSize.toBytes())throw sizeLimit();output.write(buffer,0,n);}}
    }
    private ResponseStatusException sizeLimit() {return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Die Quelle überschreitet die konfigurierte Dateigrenze.");}
    private void requireOwner(String owner) {if(owner==null||owner.isBlank()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Anmeldung erforderlich.");}
    private record SnapshotFile(java.nio.file.Path path,String filename,String contentType) implements MultipartFile {
        public String getName(){return "file";} public String getOriginalFilename(){return filename;} public String getContentType(){return contentType;}
        public boolean isEmpty(){return getSize()==0;} public long getSize(){try{return java.nio.file.Files.size(path);}catch(IOException e){throw new UncheckedIOException(e);}}
        public byte[] getBytes() throws IOException{return java.nio.file.Files.readAllBytes(path);}
        public InputStream getInputStream() throws IOException{return java.nio.file.Files.newInputStream(path);}
        public void transferTo(File dest) throws IOException {java.nio.file.Files.copy(path,dest.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);}
    }
}
