package com.procurepal_services.stock_bridge_api.demo.visitor;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link VisitorDemoService#tick} every 5 minutes (owner, 2026-12-03: every minute was more than needed): ends
 * demos that ran out, deletes ended and leftover ones, keeps two ready. A new fill doesn't wait for it: one starts when a
 * demo is taken, and the next when a fill finishes ({@link VisitorDemoService#afterFill}). Runs even with visitor demos off, so turning them off still clears the ones that exist; it fills only
 * when they're on. Tests that drive the service themselves turn it off ({@code app.demo.visitor.sweep=false}).
 */
@Slf4j
@Configuration
@EnableScheduling
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.demo.visitor.sweep", havingValue = "true", matchIfMissing = true)
public class VisitorDemoKeeper {

    private final VisitorDemoService visitorDemoService;

    @Scheduled(fixedDelay = 300_000, initialDelay = 30_000)
    public void tick() {
        try {
            visitorDemoService.tick();
        } catch (Exception e) {
            log.error("Visitor demo sweep failed; it runs again in 5 minutes", e);
        }
    }
}
