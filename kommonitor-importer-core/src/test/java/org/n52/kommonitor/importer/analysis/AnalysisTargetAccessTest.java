package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.n52.kommonitor.datamanagement.api.ApiClient;
import org.n52.kommonitor.datamanagement.api.client.*;
import org.n52.kommonitor.models.*;
import org.springframework.http.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

class AnalysisTargetAccessTest {
    IndicatorsApi indicators=mock(IndicatorsApi.class);
    SpatialUnitsApi spatial=mock(SpatialUnitsApi.class);
    GeoresourcesApi geo=mock(GeoresourcesApi.class);
    ObjectMapper mapper=new ObjectMapper();
    AnalysisTargetAccess access=new AnalysisTargetAccess(indicators,spatial,geo,mapper);
    @Test void missingTargetAndViewerAreRejectedButEditorAndCreatorUseEffectiveRights() {
        assertEquals(400,assertThrows(AnalysisRejectedException.class,()->access.requireWrite(null)).getStatus());
        var target=new Target("INDICATOR","i","s");
        for(PermissionLevelType permission:PermissionLevelType.values()) {
            when(indicators.getIndicatorById("i")).thenReturn(new IndicatorOverviewType().userPermissions(List.of(permission)));
            if(permission==PermissionLevelType.VIEWER)assertEquals(403,assertThrows(AnalysisRejectedException.class,()->access.requireWrite(target)).getStatus());
            else assertDoesNotThrow(()->access.requireWrite(target));
        }
        verifyNoInteractions(geo,spatial);
    }
    @AfterEach void clearAuthentication() {SecurityContextHolder.clearContext();}
    private void authenticate(Map<String,Object> claims) {
        var jwt=Jwt.withTokenValue("test-token").header("alg","RS256").subject("alice").claims(c->c.putAll(claims)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,List.of()));
    }
    @Test void newResourcesUseOnlyRealmRolesForTheExistingGroupBasedCreationDecision() {
        for(String type:List.of("INDICATOR","SPATIAL_UNIT","GEORESOURCE")) {
            var target=new Target(type,null,type.equals("INDICATOR")?"s":null);
            for(String role:List.of("kommonitor-creator","kommune.unit-resources-creator","kommune.client-resources-creator")) {
                authenticate(Map.of("realm_access",Map.of("roles",List.of(role))));
                assertDoesNotThrow(()->access.requireWrite(target),type+" "+role);
            }
            for(String role:List.of("kommune-viewer","kommune-editor","kommune-creator","kommune.unit-resources-editor","kommune.client-users-creator","unit-resources-creator","kommune.unit-resources-creator-extra")) {
                authenticate(Map.of("realm_access",Map.of("roles",List.of(role))));
                assertEquals(403,assertThrows(AnalysisRejectedException.class,()->access.requireWrite(target),role).getStatus());
            }
            authenticate(Map.of("resource_access",Map.of("importer",Map.of("roles",List.of("kommonitor-creator","kommune.unit-resources-creator"))),"groups",List.of("/kommune")));
            assertEquals(403,assertThrows(AnalysisRejectedException.class,()->access.requireWrite(target)).getStatus());
        }
        verifyNoInteractions(indicators,spatial,geo);
    }
    @Test void newResourceWithoutVerifiedTokenIsUnauthorized() {
        var target=new Target("SPATIAL_UNIT",null,null);
        assertEquals(401,assertThrows(AnalysisRejectedException.class,()->access.requireWrite(target)).getStatus());
        authenticate(Map.of("realm_access",Map.of("roles",List.of("kommonitor-creator"))));
        SecurityContextHolder.getContext().getAuthentication().setAuthenticated(false);
        assertEquals(401,assertThrows(AnalysisRejectedException.class,()->access.requireWrite(target)).getStatus());
        verifyNoInteractions(indicators,spatial,geo);
    }
    @Test void roleBasedProviderNeverGrantsTheTwoArgumentResourceCreationCheck() {
        ReflectionTestUtils.setField(access,"accessControlProfile","role-based");
        authenticate(Map.of("realm_access",Map.of("roles",List.of("kommonitor-creator","kommune.unit-resources-creator"))));
        assertEquals(403,assertThrows(AnalysisRejectedException.class,()->access.requireWrite(new Target("GEORESOURCE",null,null))).getStatus());
        verifyNoInteractions(indicators,spatial,geo);
    }
    @Test void readsExactFeatureIdsAndAllHistoricalStringValuesWithoutGeneratedModelLoss() throws Exception {
        when(indicators.getIndicatorById("i")).thenReturn(new IndicatorOverviewType().applicableSpatialUnits(List.of(new IndicatorSpatialUnitJoinItem().spatialUnitId("s"))));
        when(spatial.getAllSpatialUnitFeaturesById("s",null)).thenReturn("{\"type\":\"FeatureCollection\",\"features\":[{\"id\":\"technical-id\",\"properties\":{\"ID\":\"001\"}}]}".getBytes(StandardCharsets.UTF_8));
        var client=new ApiClient();when(indicators.getApiClient()).thenReturn(client);
        JsonNode history=mapper.readTree("[{\"ID\":\"001\",\"DATE_2023-01-01\":\"-2.5\",\"DATE_2025-01-01\":\"19\",\"DATE_2024-01-01\":null}]");
        when(indicators.invokeAPI(eq("/indicators/i/s/without-geometry"),eq(HttpMethod.GET),isNull(),any())).thenReturn((ResponseEntity)ResponseEntity.ok(history));
        var reference=access.reference(new Target("INDICATOR","i","s"));
        assertEquals(Set.of("001"),reference.keys);assertEquals(-2.5,reference.minimum);assertEquals(19,reference.maximum);
        assertEquals(3,reference.dates.get("001").size());verifyNoInteractions(geo);
    }
    @Test void missingTargetRelationKeepsSpatialKeysWithoutRequestingUnavailableSeries() throws Exception {
        when(spatial.getAllSpatialUnitFeaturesById("s",null)).thenReturn("{\"type\":\"FeatureCollection\",\"features\":[{\"properties\":{\"ID\":\"001\"}}]}".getBytes(StandardCharsets.UTF_8));
        when(indicators.getApiClient()).thenReturn(new ApiClient());
        when(indicators.invokeAPI(anyString(),eq(HttpMethod.GET),isNull(),any())).thenThrow(org.springframework.web.client.HttpClientErrorException.create(HttpStatus.FORBIDDEN,"missing relation",HttpHeaders.EMPTY,new byte[0],null));
        for(var relations:List.of(List.<IndicatorSpatialUnitJoinItem>of(),List.of(new IndicatorSpatialUnitJoinItem().spatialUnitId("other")))) {
            when(indicators.getIndicatorById("i")).thenReturn(new IndicatorOverviewType().userPermissions(List.of(PermissionLevelType.EDITOR)).applicableSpatialUnits(relations));
            var target=new Target("INDICATOR","i","s");
            access.requireWrite(target);
            var reference=access.reference(target);
            assertEquals(Set.of("001"),reference.keys);assertTrue(reference.dates.isEmpty());
            assertNull(reference.minimum);assertNull(reference.maximum);
        }
        verify(indicators,never()).invokeAPI(anyString(),any(),any(),any());
    }
    @Test void readsOnlyGeometryNameAndCrsFromTheAuthorizedTargetResponse() throws Exception {
        when(spatial.getAllSpatialUnitFeaturesById("s", null)).thenReturn("""
                {"type":"FeatureCollection","features":[
                  {"id":"technical","properties":{"ID":"001","internal":"hidden"},"geometry":{"type":"Point","coordinates":[7,51]}},
                  {"properties":{"ID":"001","NAME":"  Nord  "},"geometry":{"type":"Point","coordinates":[7,51]}},
                  {"properties":{"ID":"001","NAME":"Andere Benennung"},"geometry":{"type":"Point","coordinates":[7,51]}},
                  {"properties":{"ID":"001","NAME":"Alt-Nord"},"geometry":{"type":"Point","coordinates":[8,51]}},
                  {"id":"002","properties":{"NAME":23},"geometry":{"type":"Point","coordinates":[9,51]}},
                  {"id":"003","geometry":null}
                ]}
                """.getBytes(StandardCharsets.UTF_8));
        when(spatial.getSpatialUnitsById("s")).thenReturn(new SpatialUnitOverviewType()
                .metadata(new CommonMetadataType().sridEPSG(BigDecimal.valueOf(4326))));

        var reference = access.referenceWithGeometry(new Target("INDICATOR", null, "s"));
        assertEquals(Set.of("001", "002", "003"), reference.keys);
        assertEquals(Set.of("001", "002"), reference.geometriesByKey.keySet());
        assertEquals(2, reference.geometriesByKey.get("001").size());
        for (JsonNode geometry : reference.geometriesByKey.get("001").keySet()) {
            assertFalse(geometry.has("internal"));
            assertEquals("Point", geometry.path("type").asText());
        }
        assertEquals(List.of("Nord", "Alt-Nord"), new ArrayList<>(reference.geometriesByKey.get("001").values()));
        assertEquals(List.of(""), new ArrayList<>(reference.geometriesByKey.get("002").values()));
        assertEquals(4326, reference.geometrySrid);
        verify(spatial).getAllSpatialUnitFeaturesById("s", null);
        verify(spatial).getSpatialUnitsById("s");
        verifyNoMoreInteractions(spatial);
        verifyNoInteractions(indicators, geo);
    }
    @Test void unavailableMapMetadataLeavesTheAuthorizedKeyCheckIntact() throws Exception {
        when(spatial.getAllSpatialUnitFeaturesById("s", null)).thenReturn("""
                {"type":"FeatureCollection","features":[
                  {"id":"001","geometry":{"type":"Point","coordinates":[7,51]}}
                ]}
                """.getBytes(StandardCharsets.UTF_8));
        when(spatial.getSpatialUnitsById("s")).thenThrow(
                org.springframework.web.client.HttpClientErrorException.create(HttpStatus.FORBIDDEN,
                        "denied", HttpHeaders.EMPTY, new byte[0], null));

        var reference = access.referenceWithGeometry(new Target("INDICATOR", null, "s"));
        assertEquals(Set.of("001"), reference.keys);
        assertNull(reference.geometrySrid);
    }
    @Test void referenceForAggregateChecksKeepsKeysWithoutCollectingMapGeometry() throws Exception {
        when(spatial.getAllSpatialUnitFeaturesById("s", null)).thenReturn("""
                {"type":"FeatureCollection","features":[
                  {"id":"001","geometry":{"type":"Point","coordinates":[7,51]}}
                ]}
                """.getBytes(StandardCharsets.UTF_8));

        var reference = access.reference(new Target("INDICATOR", null, "s"));
        assertEquals(Set.of("001"), reference.keys);
        assertTrue(reference.geometriesByKey.isEmpty());
        assertNull(reference.geometrySrid);
        verify(spatial, never()).getSpatialUnitsById(anyString());
    }
    @Test void deniedGeometryReadNeverFallsBackToAnotherSource() {
        when(spatial.getAllSpatialUnitFeaturesById("s", null)).thenThrow(
                org.springframework.web.client.HttpClientErrorException.create(HttpStatus.FORBIDDEN,
                        "denied", HttpHeaders.EMPTY, new byte[0], null));

        assertThrows(org.springframework.web.client.HttpClientErrorException.Forbidden.class,
                () -> access.reference(new Target("INDICATOR", null, "s")));
        verify(spatial).getAllSpatialUnitFeaturesById("s", null);
        verifyNoMoreInteractions(spatial);
        verifyNoInteractions(indicators, geo);
    }
    @Test void existingTargetRelationDoesNotHideSeriesAuthorizationFailure() {
        when(spatial.getAllSpatialUnitFeaturesById("s",null)).thenReturn("{\"type\":\"FeatureCollection\",\"features\":[]}".getBytes(StandardCharsets.UTF_8));
        when(indicators.getIndicatorById("i")).thenReturn(new IndicatorOverviewType().applicableSpatialUnits(List.of(new IndicatorSpatialUnitJoinItem().spatialUnitId("s"))));
        when(indicators.getApiClient()).thenReturn(new ApiClient());
        when(indicators.invokeAPI(anyString(),eq(HttpMethod.GET),isNull(),any())).thenThrow(org.springframework.web.client.HttpClientErrorException.create(HttpStatus.FORBIDDEN,"denied",HttpHeaders.EMPTY,new byte[0],null));
        assertThrows(org.springframework.web.client.HttpClientErrorException.Forbidden.class,()->access.reference(new Target("INDICATOR","i","s")));
        verify(indicators).invokeAPI(eq("/indicators/i/s/without-geometry"),eq(HttpMethod.GET),isNull(),any());
    }
    @Test void unknownSpatialUnitIsAnExplicitExistingRejection() {
        when(spatial.getAllSpatialUnitFeaturesById("missing",null)).thenThrow(org.springframework.web.client.HttpClientErrorException.create(HttpStatus.NOT_FOUND,"missing",HttpHeaders.EMPTY,new byte[0],null));
        var failure=assertThrows(AnalysisRejectedException.class,()->access.reference(new Target("INDICATOR",null,"missing")));
        assertEquals("UNKNOWN_SPATIAL_UNIT",failure.getCode());assertEquals(422,failure.getStatus());
    }
    @Test void crsExtentUsesIndicatorOrExistingSpatialTargetAndReadableTopLevelForOtherTargets() throws Exception {
        byte[] features="{\"type\":\"FeatureCollection\",\"features\":[{\"geometry\":{\"type\":\"Point\",\"coordinates\":[7,51]}},{\"geometry\":{\"type\":\"Point\",\"coordinates\":[8,52]}}]}".getBytes(StandardCharsets.UTF_8);
        when(spatial.getAllSpatialUnitFeaturesById(anyString(),isNull())).thenReturn(features);
        when(spatial.getSpatialUnits()).thenReturn(List.of(new SpatialUnitOverviewType().spatialUnitId("child")
                .hierarchies(List.of(new SpatialUnitHierarchyMembershipType().hierarchyId("hierarchy").hierarchyLevel(1).nextUpperSpatialUnitId("root"))),
                new SpatialUnitOverviewType().spatialUnitId("root").spatialUnitLevel("Region")));
        for(var target:List.of(new Target("INDICATOR","i","s"),new Target("SPATIAL_UNIT","existing",null),new Target("GEORESOURCE","g",null),new Target("SPATIAL_UNIT",null,null)))
            assertArrayEquals(new double[]{7,51,8,52},access.crsExtent(target));
        verify(spatial).getAllSpatialUnitFeaturesById("s",null);
        verify(spatial).getAllSpatialUnitFeaturesById("existing",null);
        verify(spatial,times(2)).getAllSpatialUnitFeaturesById("root",null);
        verify(spatial,times(2)).getSpatialUnits();verifyNoInteractions(indicators,geo);
    }
    @Test void noReadableCrsReferenceDoesNotInventExtentOrPerformWrites() throws Exception {
        var target=new Target("GEORESOURCE",null,null);
        when(spatial.getSpatialUnits()).thenReturn(List.of());assertNull(access.crsExtent(target));
        when(spatial.getSpatialUnits()).thenThrow(org.springframework.web.client.HttpClientErrorException.create(HttpStatus.FORBIDDEN,"forbidden",HttpHeaders.EMPTY,new byte[0],null));
        assertNull(access.crsExtent(target));
        when(spatial.getAllSpatialUnitFeaturesById("s",null)).thenReturn("{\"type\":\"FeatureCollection\",\"features\":[]}".getBytes());
        assertNull(access.crsExtent(new Target("INDICATOR",null,"s")));
        verifyNoInteractions(indicators,geo);
        verify(spatial,times(2)).getSpatialUnits();verify(spatial).getAllSpatialUnitFeaturesById("s",null);verifyNoMoreInteractions(spatial);
    }
    @Test void unknownCrsTargetAndInvalidManagementDataRemainExplicitFailures() throws Exception {
        when(spatial.getAllSpatialUnitFeaturesById("s",null)).thenThrow(org.springframework.web.client.HttpClientErrorException.create(HttpStatus.NOT_FOUND,"missing",HttpHeaders.EMPTY,new byte[0],null));
        assertEquals("UNKNOWN_SPATIAL_UNIT",assertThrows(AnalysisRejectedException.class,()->access.crsExtent(new Target("SPATIAL_UNIT","s",null))).getCode());
        doReturn("{}".getBytes(StandardCharsets.UTF_8)).when(spatial).getAllSpatialUnitFeaturesById("s",null);
        assertThrows(AnalysisRejectedException.class,()->access.crsExtent(new Target("INDICATOR","i","s")));
        when(spatial.getAllSpatialUnitFeaturesById("s",null)).thenReturn("{\"type\":\"FeatureCollection\",\"features\":[{\"geometry\":{\"type\":\"Point\",\"coordinates\":[500000,5700000]}}]}".getBytes(StandardCharsets.UTF_8));
        assertThrows(AnalysisRejectedException.class,()->access.crsExtent(new Target("INDICATOR","i","s")));
    }
}
