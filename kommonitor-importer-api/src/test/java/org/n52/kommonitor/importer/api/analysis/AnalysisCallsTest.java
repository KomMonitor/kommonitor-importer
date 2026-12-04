package org.n52.kommonitor.importer.api.analysis;

import org.junit.jupiter.api.Test;
import org.n52.kommonitor.importer.analysis.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class AnalysisCallsTest {
    @Test void wrappedConverterTimeoutStillUsesExplicitTimeoutCode() {
        var failure=assertThrows(AnalysisRejectedException.class,()->new AnalysisCalls().run(1000,1024,()->{
            throw new org.n52.kommonitor.importer.exceptions.ConverterException("wrapped",AnalysisBudget.timeout());
        }));
        assertEquals("ANALYSIS_TIMEOUT",failure.getCode());assertEquals(422,failure.getStatus());
    }
    @Test void hardTimeoutReturns422WhileUninterruptibleParserCannotAdmitMoreWork() throws Exception {
        var calls=new AnalysisCalls();var release=new CountDownLatch(1);var started=new CountDownLatch(1);
        long start=System.nanoTime();
        try {
            var failure=assertThrows(AnalysisRejectedException.class,()->calls.run(100,1024,()->{
                started.countDown();
                while(release.getCount()>0){try{release.await();}catch(InterruptedException ignored){}}
                AnalysisBudget.check();return "too late";
            }));
            assertEquals(0,started.getCount());assertEquals(422,failure.getStatus());assertEquals("ANALYSIS_TIMEOUT",failure.getCode());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)<5000);
            assertEquals(429,assertThrows(AnalysisRejectedException.class,()->calls.run(100,1024,()->"second")).getStatus());
        } finally {release.countDown();}
    }
    @Test void workerRetainsUserAndRequestContextButDoesNotLeakAnalysisRestrictions() throws Exception {
        var attributes=new ServletRequestAttributes(new MockHttpServletRequest());RequestContextHolder.setRequestAttributes(attributes);
        var auth=new TestingAuthenticationToken("user","test-token");SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            var calls=new AnalysisCalls();
            assertTrue(calls.run(1000,1024,()->AnalysisBudget.active()&&RequestContextHolder.getRequestAttributes()==attributes&&SecurityContextHolder.getContext().getAuthentication()==auth));
            assertFalse(AnalysisBudget.active());
        } finally {RequestContextHolder.resetRequestAttributes();SecurityContextHolder.clearContext();}
    }
}
