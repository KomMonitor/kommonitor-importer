package org.n52.kommonitor.importer.analysis;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.n52.kommonitor.importer.analysis.AnalysisModels.*;

class CrsCandidatesTest {
    @Test void missingReferenceReturnsFixedListWithoutSuggestionOrAutomaticCrs() {
        var doc=new Document();doc.extent=new double[]{7,51,8,52};
        CrsCandidates.evaluate(doc,null);
        assertEquals(5,doc.crsCandidates.size());assertTrue(doc.crsCandidates.stream().noneMatch(CrsCandidate::fits));
        assertNull(doc.crsSuggestion);assertNull(doc.crs);
        assertTrue(doc.findings.stream().anyMatch(f->f.code().equals("CRS_CANDIDATE")&&f.severity().equals("DECISION")&&f.scope().equals("FULL")));
    }
    @Test void matchingPrjNeedsNoReplacementProposal() {
        var doc=new Document();doc.extent=new double[]{7,51,8,52};doc.declaredCrs="EPSG:4326";doc.crs="EPSG:4326";
        CrsCandidates.evaluate(doc,new double[]{6,50,9,53});
        assertTrue(doc.crsCandidates.isEmpty());assertNull(doc.crsSuggestion);assertTrue(doc.findings.isEmpty());assertEquals("EPSG:4326",doc.crs);
    }
    @Test void missingCoordinatesAndNonFiniteCoordinatesNeverProduceSuggestion() {
        for(double[] extent:new double[][]{null,new double[]{Double.NaN,51,8,52}}) {
            var doc=new Document();doc.extent=extent;CrsCandidates.evaluate(doc,new double[]{6,50,9,53});
            assertEquals(5,doc.crsCandidates.size());assertNull(doc.crsSuggestion);assertTrue(doc.crsCandidates.stream().noneMatch(CrsCandidate::fits));
        }
    }
}
