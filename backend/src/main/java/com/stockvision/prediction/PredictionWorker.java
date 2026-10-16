package com.stockvision.prediction;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
class PredictionWorker {
    private static final Logger log=LoggerFactory.getLogger(PredictionWorker.class);
    private final PredictionService service;
    private final AtomicBoolean busy=new AtomicBoolean();
    private final ExecutorService executor=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"btc-prediction-worker");t.setDaemon(true);return t;});
    PredictionWorker(PredictionService service){this.service=service;}
    @Scheduled(initialDelay=3000,fixedDelay=1500)
    void step(){
        // Training must never occupy Spring's scheduler used by trading and imports.
        if(busy.compareAndSet(false,true))executor.execute(()->{try{service.runNext();}catch(RuntimeException e){log.warn("Prediction worker will retry after {}",e.getClass().getSimpleName());}finally{busy.set(false);}});
    }
    @PreDestroy void close(){executor.shutdownNow();}
}
