package org.n52.kommonitor.importer.analysis;

import tools.jackson.databind.*;
import org.n52.kommonitor.datamanagement.api.client.*;
import org.n52.kommonitor.models.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

/** Existing targets use the token-relaying client (GET); creation uses the verified token. */
@Component
public class AnalysisTargetAccess {
    private final IndicatorsApi indicators;
    private final SpatialUnitsApi spatialUnits;
    private final GeoresourcesApi georesources;
    private final ObjectMapper mapper;
    @Value("${kommonitor.access-control.profile:group-based}") private String accessControlProfile="group-based";
    @Value("${kommonitor.importer.analysis.time-interval-months:12}") private int intervalMonths=12;
    @Value("${kommonitor.importer.analysis.outlier-tolerance:0}") private double outlierTolerance=0;
    public AnalysisTargetAccess(IndicatorsApi indicators,SpatialUnitsApi spatialUnits,GeoresourcesApi georesources,ObjectMapper mapper) {
        this.indicators=indicators;this.spatialUnits=spatialUnits;this.georesources=georesources;this.mapper=mapper;
    }
    public void requireWrite(Target target) {
        if(target==null||!Set.of("INDICATOR","SPATIAL_UNIT","GEORESOURCE").contains(target.resourceType()==null?"":target.resourceType()))throw new AnalysisRejectedException("Ziel mit gültigem resourceType erforderlich.");
        if("INDICATOR".equals(target.resourceType())&&(target.spatialUnitId()==null||target.spatialUnitId().isBlank()))throw new AnalysisRejectedException("Ziel-Raumebene erforderlich.");
        if(!"INDICATOR".equals(target.resourceType())&&target.spatialUnitId()!=null)throw new AnalysisRejectedException("spatialUnitId ist nur für Indikatoren zulässig.");
        boolean allowed;
        try {
            if(target.resourceId()==null) {
                allowed=hasResourceCreationPermission();
            } else {
                List<PermissionLevelType> permissions=switch(target.resourceType()) {
                    case "INDICATOR" -> indicators.getIndicatorById(target.resourceId()).getUserPermissions();
                    case "SPATIAL_UNIT" -> spatialUnits.getSpatialUnitsById(target.resourceId()).getUserPermissions();
                    default -> georesources.getGeoresourceById(target.resourceId()).getUserPermissions();
                };
                allowed=permissions!=null&&(permissions.contains(PermissionLevelType.EDITOR)||permissions.contains(PermissionLevelType.CREATOR));
            }
        } catch(HttpClientErrorException denied) {
            throw new AnalysisRejectedException(403,"TARGET_FORBIDDEN","Das Ziel ist für den Nutzer nicht schreibbar oder nicht verfügbar.");
        }
        if(!allowed)throw new AnalysisRejectedException(403,"TARGET_FORBIDDEN","Am Ziel fehlt das bestehende Schreib- bzw. Anlagerecht.");
    }
    /** Resolve existing import-contract names using the same user-token-relaying catalogue. */
    public List<Target> aggregationTargets(PreviewRequest request) {
        // Load lazily so invalid definitions and ordinary previews need no catalogue request.
        List<List<SpatialUnitOverviewType>> catalogue=new ArrayList<>();
        return PreviewService.aggregationTargets(request,name->{
            if(catalogue.isEmpty()) {
                try {catalogue.add(spatialUnits.getSpatialUnits());}
                catch(org.springframework.web.client.RestClientException unavailable) {
                    throw new AnalysisRejectedException(403,"TARGET_FORBIDDEN","Zielraumebenen sind für den Nutzer nicht verfügbar.");
                }
            }
            List<SpatialUnitOverviewType> units=catalogue.get(0);
            List<SpatialUnitOverviewType> matches=units==null?List.of():units.stream()
                    .filter(Objects::nonNull).filter(unit->name.equals(unit.getSpatialUnitLevel())).toList();
            if(matches.size()!=1||matches.get(0).getSpatialUnitId()==null||matches.get(0).getSpatialUnitId().isBlank())
                throw new AnalysisRejectedException(422,"UNKNOWN_SPATIAL_UNIT","Die Ziel-Raumebene ist nicht eindeutig verfügbar.");
            return matches.get(0).getSpatialUnitId();
        });
    }
    // Deliberate mirror of Data Management 67a61e57, under
    // src/main/java/de/hsbo/kommonitor/datamanagement/auth/:
    // provider/GroupBasedAuthInfoProvider.hasRequiredPermissionLevel(creator, resources),
    // its roleExtractorRegex and hasAdminPermissionForResourceType; token/JwtTokenParser
    // getOwnedRoles/hasRealmAdminRole read ONLY realm_access.roles. Preserve the exact
    // regex split, including its delimiter semantics. The configured group-based mode
    // matches application.properties and application-docker.properties in that source.
    // provider/RoleBasedAuthInfoProvider's two-argument check always returns false.
    // Data Management independently checks the final POST again.
    private static final Pattern CREATION_ROLE_EXTRACTOR=Pattern.compile(
            ".(?=(client-resources-creator)|(unit-resources-creator)|(client-themes-creator)"
                    + "|(unit-themes-creator)|(client-users-creator)|(unit-users-creator)$)");
    private boolean hasResourceCreationPermission() {
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        if(!(authentication instanceof JwtAuthenticationToken token)||!token.isAuthenticated())
            throw new AnalysisRejectedException(401,"ANALYSIS_UNAUTHORIZED","Anmeldung mit geprüftem Nutzer-Token erforderlich.");
        if(!"group-based".equals(accessControlProfile))return false;
        Object realmAccess=token.getTokenAttributes().get("realm_access");
        if(!(realmAccess instanceof Map<?,?> realm)||!(realm.get("roles") instanceof Collection<?> roles))return false;
        if(roles.contains("kommonitor-creator"))return true;
        return roles.stream().filter(String.class::isInstance).map(String.class::cast)
                .map(role->CREATION_ROLE_EXTRACTOR.split(role,2))
                .filter(parts->parts.length==2).map(parts->parts[1])
                .anyMatch(role->role.equals("client-resources-creator")||role.equals("unit-resources-creator"));
    }
    public Reference reference(Target target) throws Exception {
        return reference(target, false);
    }

    /** Only the base preview emits map features; aggregation references need keys and history only. */
    public Reference referenceWithGeometry(Target target) throws Exception {
        return reference(target, true);
    }

    private Reference reference(Target target, boolean includeGeometry) throws Exception {
        Reference result=new Reference();
        if(intervalMonths<1||!Double.isFinite(outlierTolerance)||outlierTolerance<0)throw new IllegalStateException("Invalid analysis thresholds");
        result.intervalMonths=intervalMonths;result.outlierTolerance=outlierTolerance;
        if(!"INDICATOR".equals(target.resourceType()))return result;
        byte[] features;
        try {features=spatialUnits.getAllSpatialUnitFeaturesById(target.spatialUnitId(),null);}
        catch(HttpClientErrorException.NotFound missing){throw new AnalysisRejectedException(422,"UNKNOWN_SPATIAL_UNIT","Die Ziel-Raumebene ist unbekannt. Bitte Ziel oder Expertenmodus prüfen.");}
        JsonNode spatial=mapper.readTree(features);
        result.keys=new HashSet<>();
        for(JsonNode feature:spatial.path("features")) {
            AnalysisBudget.check();
            JsonNode properties = feature.path("properties");
            JsonNode id=properties.get("ID");
            if(id==null||id.isNull())id=feature.get("id");
            if(id!=null&&!id.isNull()) {
                String key=id.asText();
                result.keys.add(key);
                if (includeGeometry) {
                    JsonNode geometry = feature.get("geometry");
                    if (geometry != null && geometry.isObject()) {
                        JsonNode name = properties.path("NAME");
                        String label = name.isString() ? name.asText().strip() : "";
                        result.geometriesByKey.computeIfAbsent(key, k -> new LinkedHashMap<>())
                                .merge(geometry, label, (current, candidate) -> current.isEmpty() ? candidate : current);
                    }
                }
            }
        }
        if (!result.geometriesByKey.isEmpty() && IndicatorPreviewMap.hasTimeForMap())
            result.geometrySrid = readGeometrySrid(target.spatialUnitId());
        if(target.resourceId()==null)return result;
        var indicator=indicators.getIndicatorById(target.resourceId());
        if(indicator.getDefaultClassificationMapping()!=null&&indicator.getDefaultClassificationMapping().getClassificationType()!=null)
            result.classificationType=indicator.getDefaultClassificationMapping().getClassificationType();
        var applicableSpatialUnits=indicator.getApplicableSpatialUnits();
        // Data Management authorizes history through the indicator/spatial-unit join and
        // returns 403 when no join exists. Only an explicit metadata list proves its absence.
        if(applicableSpatialUnits!=null&&applicableSpatialUnits.stream()
                .noneMatch(unit->target.spatialUnitId().equals(unit.getSpatialUnitId())))return result;
        // The generated without-geometry model drops dynamic DATE_* properties. Its existing
        // generic read method preserves those fields without creating a second HTTP client.
        String path=indicators.getApiClient().expandPath("/indicators/{indicatorId}/{spatialUnitId}/without-geometry",Map.of("indicatorId",target.resourceId(),"spatialUnitId",target.spatialUnitId()));
        JsonNode rows;
        try {rows=indicators.invokeAPI(path,HttpMethod.GET,null,new ParameterizedTypeReference<JsonNode>(){}).getBody();}
        catch(HttpClientErrorException.NotFound noSeries){return result;}
        if(rows==null)return result;
        for(JsonNode row:rows) {
            AnalysisBudget.check();
            String id=row.path("ID").asText(row.path("id").asText());
            var dates=result.dates.computeIfAbsent(id,k->new TreeSet<>());
            var fields=row.properties().iterator();
            while(fields.hasNext()) {
                var entry=fields.next();
                if(!entry.getKey().startsWith("DATE_"))continue;
                LocalDate date=LocalDate.parse(entry.getKey().substring(5));
                dates.add(date);
                JsonNode value=entry.getValue();
                if(result.classificationType==ClassificationTypeEnum.QUANTITATIVE&&!value.isNull()&&StructureAnalyzer.number(value.asText())) {
                    double number=org.n52.kommonitor.importer.decoder.FeatureDecoder.parsePropertyValueAsFloat(value.asText());
                    result.minimum=result.minimum==null?number:Math.min(result.minimum,number);
                    result.maximum=result.maximum==null?number:Math.max(result.maximum,number);
                }
            }
        }
        return result;
    }

    private Integer readGeometrySrid(String spatialUnitId) {
        try {
            var level = spatialUnits.getSpatialUnitsById(spatialUnitId);
            var metadata = level == null ? null : level.getMetadata();
            var srid = metadata == null ? null : metadata.getSridEPSG();
            return srid != null && srid.signum() > 0 ? srid.intValueExact() : null;
        } catch (RestClientException | ArithmeticException unavailable) {
            // Optional map metadata must not change the outcome of the existing key check.
            return null;
        }
    }

    /** Read-only reference extent through the existing user-token-relaying Data Management client. */
    public double[] crsExtent(Target target) throws Exception {
        String id=switch(target.resourceType()) {
            case "INDICATOR" -> target.spatialUnitId();
            case "SPATIAL_UNIT" -> target.resourceId();
            default -> null;
        };
        boolean explicit=id!=null;
        if(id==null) {
            List<SpatialUnitOverviewType> units;
            try {units=spatialUnits.getSpatialUnits();}
            catch(HttpClientErrorException.Forbidden|HttpClientErrorException.Unauthorized unavailable) {return null;}
            if(units==null)return null;
            // V6 exposes memberships in several hierarchies. A unit is a root when
            // it has no membership or is the top member of at least one hierarchy.
            // Stable ID order resolves several accessible roots without inventing a union.
            id=units.stream().filter(u->u.getHierarchies()==null||u.getHierarchies().isEmpty()
                            ||u.getHierarchies().stream().anyMatch(h->h.getNextUpperSpatialUnitId()==null||h.getNextUpperSpatialUnitId().isBlank()))
                    .map(SpatialUnitOverviewType::getSpatialUnitId).filter(Objects::nonNull).sorted().findFirst().orElse(null);
        }
        if(id==null)return null;
        byte[] bytes;
        try {bytes=spatialUnits.getAllSpatialUnitFeaturesById(id,null);}
        catch(HttpClientErrorException.NotFound missing) {
            if(explicit)throw new AnalysisRejectedException(422,"UNKNOWN_SPATIAL_UNIT","Die Ziel-Raumebene ist unbekannt. Bitte Ziel oder Expertenmodus prüfen.");
            return null;
        } catch(HttpClientErrorException.Forbidden|HttpClientErrorException.Unauthorized unavailable) {return null;}
        if(bytes==null||bytes.length==0)return null;
        var envelope=new org.locationtech.jts.geom.Envelope();
        var reader=new org.geotools.geojson.geom.GeometryJSON(12);
        JsonNode collection=mapper.readTree(bytes);
        if(collection==null||!"FeatureCollection".equals(collection.path("type").asText())||!collection.path("features").isArray())
            throw new AnalysisRejectedException("Ungültige Zielausdehnung aus Data Management.");
        for(JsonNode feature:collection.path("features")) {
            AnalysisBudget.check();
            JsonNode geometry=feature.path("geometry");
            if(geometry.isMissingNode()||geometry.isNull())continue;
            envelope.expandToInclude(reader.read(new java.io.StringReader(geometry.toString())).getEnvelopeInternal());
        }
        if(!envelope.isNull()&&(!Double.isFinite(envelope.getMinX())||!Double.isFinite(envelope.getMaxX())
                ||!Double.isFinite(envelope.getMinY())||!Double.isFinite(envelope.getMaxY())
                ||envelope.getMinX() < -180||envelope.getMaxX() > 180||envelope.getMinY() < -90||envelope.getMaxY() > 90))
            throw new AnalysisRejectedException("Zielausdehnung ist kein gültiges WGS84 GeoJSON.");
        return envelope.isNull()?null:new double[]{envelope.getMinX(),envelope.getMinY(),envelope.getMaxX(),envelope.getMaxY()};
    }
}
