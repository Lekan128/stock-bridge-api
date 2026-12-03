package com.procurepal_services.stock_bridge_api.demo;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.stereotype.Component;

/**
 * The one background thread that fills demos: SuperAdmin's "Reset demo" of the shared demo and the visitor demos
 * of "Try the demo" (owner, 2026-12-03: "One fill at time is good"). A fill is a few thousand stock writes in one
 * transaction; two at once on the 512 MB server would fight for memory and the database.
 */
@Component
public class DemoWorker {

    private final ExecutorService thread = Executors.newSingleThreadExecutor(runnable -> {
        Thread worker = new Thread(runnable, "demo-fill");
        worker.setDaemon(true);
        return worker;
    });

    public Future<?> submit(Runnable fill) {
        return thread.submit(fill);
    }
}
