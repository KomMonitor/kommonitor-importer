package org.n52.kommonitor.importer.api.analysis;

import org.n52.kommonitor.importer.analysis.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import java.util.concurrent.*;

/** One bounded worker. A legacy parser ignoring interruption cannot admit more work. */
final class AnalysisCalls {
    private final java.util.concurrent.atomic.AtomicBoolean active=new java.util.concurrent.atomic.AtomicBoolean();
    private final ExecutorService executor=new ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),task->{Thread t=new Thread(task,"import-analysis");t.setDaemon(true);return t;});
    <T> T run(long milliseconds,long maxSourceBytes,Callable<T> task) throws Exception {
        var request=RequestContextHolder.getRequestAttributes();
        var security=SecurityContextHolder.getContext();
        if(!active.compareAndSet(false,true))throw new AnalysisRejectedException(429,"Die vorherige Analyse wird noch beendet. Bitte erneut versuchen oder den Expertenmodus verwenden.");
        Future<T> future;
        try {future=executor.submit(()->{
            RequestContextHolder.setRequestAttributes(request);SecurityContextHolder.setContext(security);
            try(AnalysisBudget budget=new AnalysisBudget(milliseconds,maxSourceBytes)){return task.call();}
            finally {RequestContextHolder.resetRequestAttributes();SecurityContextHolder.clearContext();active.set(false);}
        });}catch(RejectedExecutionException busy){active.set(false);throw new AnalysisRejectedException(429,"Die vorherige Analyse wird noch beendet. Bitte erneut versuchen oder den Expertenmodus verwenden.");}
        try {return future.get(milliseconds,TimeUnit.MILLISECONDS);}
        catch(TimeoutException timeout){future.cancel(true);throw AnalysisBudget.timeout();}
        catch(InterruptedException interrupted){future.cancel(true);Thread.currentThread().interrupt();throw AnalysisBudget.timeout();}
        catch(ExecutionException failed){
            for(Throwable cause=failed.getCause();cause!=null;cause=cause.getCause())
                if(cause instanceof AnalysisRejectedException rejected&&"ANALYSIS_TIMEOUT".equals(rejected.getCode()))throw rejected;
            if(failed.getCause() instanceof Exception cause)throw cause;throw failed;
        }
    }
}
