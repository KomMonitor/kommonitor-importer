package org.n52.kommonitor.importer.api.analysis;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.n52.kommonitor.importer.analysis.*;
import org.n52.kommonitor.importer.analysis.AnalysisModels.*;
import org.n52.kommonitor.importer.api.AnalysisApiController;
import org.n52.kommonitor.importer.converter.*;
import org.n52.kommonitor.importer.decoder.FeatureDecoder;
import org.n52.kommonitor.importer.entities.*;
import org.n52.kommonitor.importer.io.datasource.*;
import org.n52.kommonitor.importer.io.file.FileStorageService;
import org.n52.kommonitor.importer.utils.*;
import org.n52.kommonitor.models.*;
import org.springframework.mock.web.*;
import org.springframework.web.context.request.*;
import org.springframework.web.server.ResponseStatusException;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisSessionServiceTest {
    @TempDir Path directory;
    private FileStorageService storage;
    private AnalysisSessionService sessions;
    private DataSourceRetrieverRepository retrievers;
    private ConverterRepository converters;
    private AnalysisTargetAccess access;
    private final ObjectMapper mapper=tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
    private final MutableClock clock=new MutableClock();
    static class MutableClock extends Clock {
        Instant now=Instant.parse("2026-10-23T10:00:00Z");
        public java.time.ZoneId getZone(){return java.time.ZoneOffset.UTC;}
        public Clock withZone(java.time.ZoneId zone){return this;}
        public Instant instant(){return now;}
    }
    @BeforeEach void setup() throws Exception {
        storage=new FileStorageService();storage.setFileStorageLocation(directory.toString());storage.afterPropertiesSet();
        retrievers=mock(DataSourceRetrieverRepository.class);converters=mock(ConverterRepository.class);
        var geometry=new GeometryHelper();geometry.afterPropertiesSet();var monitor=new ImportMonitor();var decoder=new FeatureDecoder(geometry,monitor);
        for(AbstractConverter converter:List.of(new TableConverter_indicator(decoder),new GeoJsonConverter(decoder),new APIFeaturesConverter(decoder),new WFSv1Converter(decoder),new ShapeConverter(decoder),new GeopackageConverter(decoder))) {
            converter.afterPropertiesSet();when(converters.getConverter(converter.getName())).thenReturn(Optional.of(converter));
        }
        var inspector=new SourceInspector(converters);access=mock(AnalysisTargetAccess.class);when(access.reference(any())).thenReturn(new Reference());
        when(access.referenceWithGeometry(any())).thenReturn(new Reference());
        sessions=new AnalysisSessionService(storage,retrievers,inspector,new PreviewService(converters,inspector,monitor,mapper),mapper,clock,access);
    }
    @AfterEach void clearRequest(){RequestContextHolder.resetRequestAttributes();org.springframework.security.core.context.SecurityContextHolder.clearContext();}
    private Request request() {
        var request=new Request();request.target=new Target("INDICATOR","indicator","spatial-unit");request.converter=new ConverterDefinitionType().name("Tabelle_Zeitreihe_zu_Indikator").mimeType("text/csv").encoding("UTF-8").parameters(new ArrayList<>(List.of(new ParameterValueType().name("Trennzeichen").value(";"))));return request;
    }
    @Test void deniedLegacyTargetNeverReadsOrStoresSource() throws Exception {
        var upload=spy(new MockMultipartFile("file","source.csv","text/csv","id;value\n001;1\n".getBytes()));
        doThrow(new AnalysisRejectedException(403,"TARGET_FORBIDDEN","Kein Schreibrecht")).when(access).requireWrite(any());
        assertEquals(403,assertThrows(AnalysisRejectedException.class,()->sessions.analyze("alice",request(),upload)).getStatus());
        verify(upload,never()).getInputStream();assertEquals(0,storage.getAll().size());
    }
    @Test void multipart403LeavesExistingStorageBytesAndNamesUnchanged() throws Exception {
        Files.writeString(directory.resolve("source.csv"),"existing source");
        Files.writeString(directory.resolve("other.csv"),"other source");
        doThrow(new AnalysisRejectedException(403,"TARGET_FORBIDDEN","Kein Schreibrecht")).when(access).requireWrite(any());
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new AnalysisApiController(sessions)).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/importer/analysis")
                .file(new MockMultipartFile("request","","application/json",mapper.writeValueAsBytes(request())))
                .file(new MockMultipartFile("file","source.csv","text/csv","replacement".getBytes())).principal(()->"alice"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        assertEquals("existing source",Files.readString(directory.resolve("source.csv")));
        assertEquals("other source",Files.readString(directory.resolve("other.csv")));
        try (var entries = Files.walk(directory)) {
            var names = entries.filter(path -> !path.equals(directory)).map(directory::relativize)
                    .map(Path::toString).collect(java.util.stream.Collectors.toSet());
            assertEquals(Set.of("uploads", "releases", "source.csv", "other.csv"), names);
        }
        verifyNoInteractions(retrievers);
    }
    @Test void multipartAnalysisUsesSelectedGeoPackageLayerAndItsOwnColumns() throws Exception {
        Path file=directory.resolve("two-layers.gpkg");
        try(var gpkg=new org.geotools.geopkg.GeoPackage(file.toFile())) {
            gpkg.init();
            for(String layer:List.of("A","B")) {
                var schema=new org.geotools.feature.simple.SimpleFeatureTypeBuilder();schema.setName(layer);
                schema.setCRS(org.geotools.referencing.CRS.decode("EPSG:4326",true));
                schema.add("geom",org.locationtech.jts.geom.Point.class);schema.add("id_"+layer,String.class);schema.add("value_"+layer,String.class);
                var type=schema.buildFeatureType();var feature=new org.geotools.feature.simple.SimpleFeatureBuilder(type);
                feature.add(new org.locationtech.jts.geom.GeometryFactory().createPoint(new org.locationtech.jts.geom.Coordinate(7,51)));
                feature.add("key-"+layer);feature.add("value-"+layer);
                var collection=new org.geotools.feature.DefaultFeatureCollection(null,type);collection.add(feature.buildFeature("1"));
                var entry=new org.geotools.geopkg.FeatureEntry();entry.setTableName(layer);
                entry.setBounds(new org.geotools.geometry.jts.ReferencedEnvelope(7,7,51,51,type.getCoordinateReferenceSystem()));gpkg.create(entry,type);
                try(var connection=gpkg.getDataSource().getConnection();var statement=connection.createStatement()) {
                    statement.executeUpdate("INSERT INTO "+layer+" (id_"+layer+",value_"+layer+") VALUES ('key-"+layer+"','value-"+layer+"')");
                }
            }
        }
        byte[] bytes=Files.readAllBytes(file);
        for(String layer:List.of("A","B")) {
            var request=request();request.converter=new ConverterDefinitionType().name("Geopackage (*.gpkg)").mimeType("application/geopackage+sqlite3")
                    .parameters(List.of(new ParameterValueType().name("Layer").value(layer)));
            var result=sessions.analyze("alice",request,new MockMultipartFile("file","selected.gpkg","application/geopackage+sqlite3",bytes));
            var json=mapper.valueToTree(result);
            assertEquals(layer,json.path("selectedStructure").asText());
            var columns=json.path("structures").get(0).path("columns");
            assertTrue(columns.toString().contains("id_"+layer));
            assertFalse(columns.toString().contains("id_"+(layer.equals("A")?"B":"A")));
            assertEquals("key-"+layer,json.path("sampleRows").get(0).path("values").path("id_"+layer).asText());
            sessions.delete("alice",(String)result.get("analysisId"));
        }
    }
    @Test void converterParametersControlEncodingSeparatorAndWorkbookSheet() throws Exception {
        var request=request();request.converter.encoding("windows-1252").encodingMethod(ConverterDefinitionType.EncodingMethodEnum.MANUAL)
                .parameters(List.of(new ParameterValueType().name("Trennzeichen").value("|")));
        var result=sessions.analyze("alice",request,new MockMultipartFile("file","encoding.csv","text/csv","id|name\n001|Münster\n".getBytes(java.nio.charset.Charset.forName("windows-1252"))));
        assertEquals("Münster",mapper.valueToTree(result).path("sampleRows").get(0).path("values").path("name").asText());
        assertEquals("|",result.get("separator"));sessions.delete("alice",(String)result.get("analysisId"));
        var output=new ByteArrayOutputStream();
        try(var workbook=new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            for(String name:List.of("first","selected")) {var sheet=workbook.createSheet(name);sheet.createRow(0).createCell(0).setCellValue("id_"+name);sheet.createRow(1).createCell(0).setCellValue(name);}
            workbook.write(output);
        }
        request.converter.mimeType("application/excel-spreadsheet").parameters(List.of(new ParameterValueType().name("Arbeitsblatt").value("selected")));
        result=sessions.analyze("alice",request,new MockMultipartFile("file","sheets.xlsx","application/excel-spreadsheet",output.toByteArray()));
        assertEquals("selected",result.get("selectedStructure"));
        assertEquals("selected",mapper.valueToTree(result).path("sampleRows").get(0).path("values").path("id_selected").asText());
    }
    @Test void shapefileCandidatesUseTargetExtentWithoutSettingCrsAndRejectWrongPrj() throws Exception {
        var spatial=mock(org.n52.kommonitor.datamanagement.api.client.SpatialUnitsApi.class);
        var indicators=mock(org.n52.kommonitor.datamanagement.api.client.IndicatorsApi.class);
        var geo=mock(org.n52.kommonitor.datamanagement.api.client.GeoresourcesApi.class);
        when(spatial.getSpatialUnitsById("s")).thenReturn(new SpatialUnitOverviewType().userPermissions(List.of(PermissionLevelType.EDITOR)));
        var realAccess=new AnalysisTargetAccess(indicators,spatial,geo,mapper);
        var inspector=new SourceInspector(converters);var monitor=new ImportMonitor();
        sessions=new AnalysisSessionService(storage,retrievers,inspector,new PreviewService(converters,inspector,monitor,mapper),mapper,clock,realAccess);
        byte[] original=getClass().getResourceAsStream("/b2/shape-utm32.zip").readAllBytes();
        var request=request();request.target=new Target("SPATIAL_UNIT","s",null);
        request.converter=new ConverterDefinitionType().name("Shapefile (ZIP-Ordner mit .shp, .dbf, .prj)").mimeType("application/zip").parameters(new ArrayList<>());
        double[] extent;
        try(var doc=inspector.inspect(original,request.converter)) {
            var e=doc.extent;
            var bounds=new org.geotools.geometry.jts.ReferencedEnvelope(e[0],e[2],e[1],e[3],org.geotools.referencing.CRS.decode("EPSG:25832",true))
                    .transform(org.geotools.referencing.CRS.decode("EPSG:4326",true),true,20);
            extent=new double[]{bounds.getMinX()-.01,bounds.getMinY()-.01,bounds.getMaxX()+.01,bounds.getMaxY()+.01};
        }
        byte[] missingPrj=replacePrj(original,null);
        for(int mode=0;mode<4;mode++) {
            double[] target=mode==1?new double[]{-180,-85,180,85}:mode==2?new double[]{-80,-70,-79,-69}:extent;
            when(spatial.getAllSpatialUnitFeaturesById("s",null)).thenReturn(targetFeatures(target));
            byte[] input=mode==3?replacePrj(original,org.geotools.referencing.CRS.decode("EPSG:4326",true).toWKT()):missingPrj;
            var result=sessions.analyze("alice",request,new MockMultipartFile("file","crs.zip","application/zip",input));
            var json=mapper.valueToTree(result);var candidates=json.path("crsCandidates");assertEquals(5,candidates.size());
            assertEquals(List.of("EPSG:25832","EPSG:4326","EPSG:3857","EPSG:31466","EPSG:31467"),mapper.convertValue(candidates.findValues("code"),new tools.jackson.core.type.TypeReference<List<String>>(){}));
            long fits=java.util.stream.StreamSupport.stream(candidates.spliterator(),false).filter(c->c.path("fits").asBoolean()).count();
            if(mode==0||mode==3) {assertEquals(1,fits);assertEquals("EPSG:25832",json.path("crsSuggestion").asText());}
            else {if(mode==2)assertEquals(0,fits);else assertTrue(fits>1);assertTrue(json.path("crsSuggestion").isNull());}
            assertTrue(candidates.findValues("reason").stream().allMatch(v->!v.asText().isBlank()));
            assertTrue(json.path("findings").toString().contains("CRS_CANDIDATE"));
            assertEquals(mode==3?"EPSG:4326":null,result.get("crs"));
            assertTrue(request.converter.getParameters().isEmpty());
            sessions.delete("alice",(String)result.get("analysisId"));
        }
        verify(spatial,times(4)).getAllSpatialUnitFeaturesById("s",null);
        verifyNoInteractions(indicators,geo);
    }
    private byte[] targetFeatures(double[] e) throws Exception {
        String polygon="{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{},\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[[%s,%s],[%s,%s],[%s,%s],[%s,%s],[%s,%s]]]}}]}";
        return String.format(Locale.ROOT,polygon,e[0],e[1],e[2],e[1],e[2],e[3],e[0],e[3],e[0],e[1]).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    private byte[] replacePrj(byte[] original,String prj) throws Exception {
        var output=new ByteArrayOutputStream();
        try(var zip=new java.util.zip.ZipOutputStream(output);var input=new java.util.zip.ZipInputStream(new ByteArrayInputStream(original))) {
            java.util.zip.ZipEntry entry;
            while((entry=input.getNextEntry())!=null) {
                if(entry.getName().endsWith(".prj")) {if(prj==null)continue;zip.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));zip.write(prj.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
                else {zip.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));input.transferTo(zip);}
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }
    @Test void previewRechecksStoredTargetAndRejectsRevokedWritePermission() throws Exception {
        var request=request();var response=sessions.analyze("alice",request,new MockMultipartFile("file","source.csv","text/csv","ags;datum;wert\n001;2025-01-01;12\n".getBytes()));
        doThrow(new AnalysisRejectedException(403,"TARGET_FORBIDDEN","Kein Schreibrecht")).when(access).requireWrite(request.target);
        var preview=new PreviewRequest();preview.converter=request.converter;
        assertEquals(403,assertThrows(AnalysisRejectedException.class,()->sessions.preview("alice",(String)response.get("analysisId"),preview)).getStatus());
        verify(access,times(2)).requireWrite(request.target);
    }
    @Test void newTargetsUseVerifiedTokenInWorkerAndRecheckCreationRightsBeforePreview() throws Exception {
        var indicators=mock(org.n52.kommonitor.datamanagement.api.client.IndicatorsApi.class);
        var spatial=mock(org.n52.kommonitor.datamanagement.api.client.SpatialUnitsApi.class);
        var geo=mock(org.n52.kommonitor.datamanagement.api.client.GeoresourcesApi.class);
        var realAccess=new AnalysisTargetAccess(indicators,spatial,geo,mapper);
        var monitor=new ImportMonitor();var inspector=new SourceInspector(converters);
        sessions=new AnalysisSessionService(storage,retrievers,inspector,new PreviewService(converters,inspector,monitor,mapper),mapper,clock,realAccess);
        var controller=new AnalysisApiController(sessions);
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        for(String type:List.of("SPATIAL_UNIT","GEORESOURCE")) {
            var request=request();request.target=new Target(type,null,null);
            for(String role:List.of("kommonitor-creator","kommune.unit-resources-creator","kommune.client-resources-creator","kommune-viewer","kommune-editor")) {
                var token=creationToken(role);
                org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(token);
                var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/importer/analysis")
                        .file(new MockMultipartFile("request","","application/json",mapper.writeValueAsBytes(request)))
                        .file(new MockMultipartFile("file","creation.csv","text/csv","ags;datum;wert\n001;2025-01-01;12\n".getBytes()))
                        .principal(token)).andReturn().getResponse();
                boolean allowed=role.equals("kommonitor-creator")||role.endsWith("resources-creator");
                assertEquals(allowed?201:403,response.getStatus(),type+" "+role);
                if(!allowed)continue;
                String id=mapper.readTree(response.getContentAsByteArray()).path("analysisId").asText();
                var preview=new PreviewRequest();preview.converter=request.converter;
                preview.indicatorPropertyMapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("ags").keepMissingOrNullValueIndicator(false)
                        .timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("wert").timestampProperty("datum")));
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/importer/analysis/"+id+"/preview")
                        .contentType("application/json").content(mapper.writeValueAsBytes(preview)).principal(token))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
                var viewer=creationToken("kommune-viewer");
                org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(viewer);
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/importer/analysis/"+id+"/preview")
                        .contentType("application/json").content(mapper.writeValueAsBytes(preview)).principal(viewer))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
                sessions.delete("alice",id);
            }
        }
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/importer/analysis")
                .contentType("application/json").content(mapper.writeValueAsBytes(request())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        verifyNoInteractions(indicators,spatial,geo);
    }
    private org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken creationToken(String role) {
        var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("test-token").header("alg","RS256").subject("alice")
                .claim("realm_access",Map.of("roles",List.of(role))).build();
        return new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt,List.of());
    }
    @Test void rejectsXlsWithExplicitCodeAndDisabledControllerReturns404ForAllRoutes() throws Exception {
        var failure=assertThrows(AnalysisRejectedException.class,()->sessions.analyze("alice",request(),new MockMultipartFile("file","old.xls","application/excel-spreadsheet",new byte[]{1})));
        assertEquals("XLS_NOT_SUPPORTED",failure.getCode());assertEquals(400,failure.getStatus());
        var controller=new AnalysisApiController(sessions);org.springframework.test.util.ReflectionTestUtils.setField(controller,"enabled",false);
        assertEquals(404,assertThrows(ResponseStatusException.class,()->controller.analyze(request(),()->"alice")).getStatusCode().value());
        assertEquals(404,assertThrows(ResponseStatusException.class,()->controller.analyzeUpload(request(),null,()->"alice")).getStatusCode().value());
        assertEquals(404,assertThrows(ResponseStatusException.class,()->controller.preview("id",new PreviewRequest(),()->"alice")).getStatusCode().value());
        assertEquals(404,assertThrows(ResponseStatusException.class,()->controller.delete("id",()->"alice")).getStatusCode().value());
        var body=controller.failure(AnalysisBudget.timeout());assertEquals(422,body.getStatusCode().value());assertEquals("ANALYSIS_TIMEOUT",body.getBody().get("code"));
    }
    @Test void disabledAnalysisKeepsLegacyUploadRouteAndStorageSemantics() throws Exception {
        var analysis=new AnalysisApiController(sessions);org.springframework.test.util.ReflectionTestUtils.setField(analysis,"enabled",false);
        var upload=new org.n52.kommonitor.importer.api.UploadApiController(mapper,new MockHttpServletRequest());
        org.springframework.test.util.ReflectionTestUtils.setField(upload,"storageService",storage);
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(analysis,upload).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/importer/analysis").contentType("application/json").content(mapper.writeValueAsBytes(request())).principal(()->"alice"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/importer/upload").file(new MockMultipartFile("file","legacy.csv","text/csv","unchanged".getBytes())))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("legacy.csv"));
        assertEquals("unchanged",Files.readString(storage.get("legacy.csv").toPath()));
    }
    @Test void uploadsAreOwnerBoundExpireAndCleanup() throws Exception {
        var source=new MockMultipartFile("file","daten.csv","text/csv","ags;datum;wert\n001;2025-01-01;12,1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var result=sessions.analyze("alice",request(),source);String id=(String)result.get("analysisId");
        Source staged=(Source)result.get("source");String name=staged.dataSource().getParameters().get(0).getValue();
        assertTrue(storage.getOwned(name,"alice").isFile());assertFalse(storage.getOwned(name,"bob").exists());
        assertEquals(404,assertThrows(ResponseStatusException.class,()->sessions.delete("bob",id)).getStatusCode().value());
        clock.now=clock.now.plusSeconds(901);sessions.expire();
        assertTrue(storage.getOwned(name,"alice").exists());
        assertEquals(404,assertThrows(ResponseStatusException.class,()->sessions.delete("alice",id)).getStatusCode().value());
    }
    @Test void expiredReleaseCannotBeOpenedAfterRestart() throws Exception {
        var result = sessions.analyze("alice", request(),
                new MockMultipartFile("file", "source.csv", "text/csv", "id;value\n001;1\n".getBytes()));
        String name = ((Source) result.get("source")).dataSource().getParameters().get(0).getValue();
        Files.setLastModifiedTime(storage.getOwned(name, "alice").toPath(), java.nio.file.attribute.FileTime.fromMillis(0));
        var restarted = new FileStorageService();
        restarted.setFileStorageLocation(directory.toString());
        restarted.afterPropertiesSet();
        assertFalse(restarted.getOwned(name, "alice").exists());
    }
    @Test void webSourceSnapshotIsUsedByExistingFileRetrieverAndConverter() throws Exception {
        var retriever=mock(HttpRetriever.class);byte[] original="ags;datum;wert\n001;2025-01-01;12,1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(retrievers.getDataSourceRetriever("HTTP")).thenReturn(Optional.of(retriever));
        when(retriever.retrieveDataset(any())).thenReturn(new Dataset<>(new ByteArrayInputStream(original)));
        var request=request();request.dataSource=new DataSourceDefinitionType().type(DataSourceDefinitionType.TypeEnum.HTTP).parameters(List.of(new ParameterValueType().name("URL").value("https://example.invalid/source.csv")));
        var result=sessions.analyze("alice",request,null);Source snapshot=(Source)result.get("source");
        assertEquals(DataSourceDefinitionType.TypeEnum.FILE,snapshot.dataSource().getType());
        var servletRequest=new MockHttpServletRequest();servletRequest.setUserPrincipal(()->"alice");RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(servletRequest));
        var finalSource=new FileRetriever(storage).retrieveDataset(snapshot.dataSource());
        assertArrayEquals(original,Files.readAllBytes(finalSource.getData().toPath()));
        var converter=converters.getConverter(request.converter.getName()).orElseThrow();
        var mapping=new IndicatorPropertyMappingType().spatialReferenceKeyProperty("ags").keepMissingOrNullValueIndicator(false).timeseriesMappings(List.of(new TimeseriesMappingType().indicatorValueProperty("wert").timestampProperty("datum")));
        var values=converter.convertIndicators(request.converter,finalSource,mapping);
        assertEquals("001",values.get(0).getSpatialReferenceKey());assertEquals(12.1f,values.get(0).getTimeSeriesValueList().get(0).getValue());
        verify(retriever,times(1)).retrieveDataset(any());
        var previewRequest=new PreviewRequest();previewRequest.converter=request.converter;previewRequest.indicatorPropertyMapping=mapping;
        var preview=sessions.preview("alice",(String)result.get("analysisId"),previewRequest);
        var json=mapper.valueToTree(preview);assertEquals(2,json.path("rows").get(0).path("sourcePosition").path("row").asInt());
        assertEquals(2,json.path("rows").get(0).path("sourcePositions").get(0).path("row").asInt());
        verify(retriever,times(1)).retrieveDataset(any());
    }
    @Test void reanalysisOwnsIndependentSnapshotAndAdmissionIsBounded() throws Exception {
        var upload=new MockMultipartFile("file","file.csv","text/csv","id;value\n001;1\n".getBytes());
        var first=sessions.analyze("alice",request(),upload);var secondRequest=request();secondRequest.dataSource=((Source)first.get("source")).dataSource();
        var second=sessions.analyze("alice",secondRequest,null);
        sessions.delete("alice",(String)first.get("analysisId"));
        String secondName=((Source)second.get("source")).dataSource().getParameters().get(0).getValue();
        assertTrue(storage.getOwned(secondName,"alice").exists());
        sessions.analyze("alice",request(),upload);
        assertEquals(429,assertThrows(ResponseStatusException.class,()->sessions.analyze("alice",request(),upload)).getStatusCode().value());
    }
    @Test void controllerRejectsAnonymousEvenWithoutSecurityFilter() {
        var controller=new AnalysisApiController(sessions);
        assertEquals(401,assertThrows(ResponseStatusException.class,()->controller.analyze(request(),null)).getStatusCode().value());
    }
    @Test void remoteSpatialSnapshotsUseExistingFinalFilePathWithoutRefetch() throws Exception {
        byte[] geojson="{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{\"gebiet\":\"001\",\"name\":\"Nord\"},\"geometry\":{\"type\":\"Point\",\"coordinates\":[7,51]}}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] wfs=getClass().getResourceAsStream("/b2/wfs11-response.gml").readAllBytes();
        for(String name:List.of("GeoJSON","OGC API - Features","WFS_v1")) {
            var retriever=mock(HttpRetriever.class);boolean isWfs=name.equals("WFS_v1");
            var type=name.equals("OGC API - Features")?DataSourceDefinitionType.TypeEnum.OGCAPI_FEATURES:DataSourceDefinitionType.TypeEnum.HTTP;
            when(retrievers.getDataSourceRetriever(type.getValue())).thenReturn(Optional.of(retriever));
            byte[] original=isWfs?wfs:geojson;
            when(retriever.retrieveDataset(any())).thenReturn(new Dataset<>(new ByteArrayInputStream(original)));
            var request=new Request();request.target=new Target("INDICATOR","indicator","spatial-unit");request.dataSource=new DataSourceDefinitionType().type(type).parameters(List.of(new ParameterValueType().name("URL").value("https://example.invalid/source")));
            request.converter=new ConverterDefinitionType().name(name).mimeType(isWfs?"application/xml":"application/geo+json").encoding("UTF-8").parameters(new ArrayList<>(List.of(new ParameterValueType().name("CRS").value("EPSG:4326"))));
            if(isWfs) request.converter.setSchema("http://schemas.opengis.net/wfs/1.1.0/wfs.xsd");
            var result=sessions.analyze("alice",request,null);var snapshot=(Source)result.get("source");
            assertEquals(DataSourceDefinitionType.TypeEnum.FILE,snapshot.dataSource().getType());
            var servletRequest=new MockHttpServletRequest();servletRequest.setUserPrincipal(()->"alice");RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(servletRequest));
            var finalSource=new FileRetriever(storage).retrieveDataset(snapshot.dataSource());assertArrayEquals(original,Files.readAllBytes(finalSource.getData().toPath()));
            var mapping=new SpatialResourcePropertyMappingType().identifierProperty("gebiet").nameProperty("name").keepAttributes(false).keepMissingOrNullValueAttributes(false);
            var converted=converters.getConverter(name).orElseThrow().convertSpatialResources(request.converter,finalSource,mapping);
            assertEquals(isWfs?6:1,converted.size());assertTrue(converted.stream().allMatch(value->value.getGeom()!=null));
            var previewRequest=new PreviewRequest();previewRequest.converter=request.converter;previewRequest.spatialPropertyMapping=mapping;
            var preview=sessions.preview("alice",(String)result.get("analysisId"),previewRequest);assertEquals(converted.size(),preview.rows.size());
            verify(retriever,times(1)).retrieveDataset(any());
            sessions.delete("alice",(String)result.get("analysisId"));assertTrue(finalSource.getData().exists());
        }
    }
    @Test void multipartControllerUsesDocumentedPartsAndSerialization() throws Exception {
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new AnalysisApiController(sessions)).build();
        var metadata=new MockMultipartFile("request","request.json","application/json",mapper.writeValueAsBytes(request()));
        var file=new MockMultipartFile("file","source.csv","text/csv","ags;datum;wert\n001;2025-01-01;12,1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/importer/analysis").file(metadata).file(file).principal(()->"alice"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated()).andReturn().getResponse();
        var json=mapper.readTree(response.getContentAsString());assertTrue(json.hasNonNull("analysisId"));assertEquals("FILE",json.path("source").path("dataSource").path("type").asText());
        assertEquals("001",json.path("sampleRows").get(0).path("values").path("ags").asText());assertFalse(json.has("sourceRows"));
    }
}
