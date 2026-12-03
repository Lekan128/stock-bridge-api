package com.procurepal_services.stock_bridge_api.demo.visitor;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * "Try the demo" (TRY_THE_DEMO_PLAN.md, owner 2026-12-03). The one setting SuperAdmin changes - how long unused
 * before a demo ends - lives in the database ({@code visitor_demo_settings}); these are the server's.
 *
 * @param enabled       off until a server has real Turnstile keys (VISITOR_DEMOS_ENABLED)
 * @param ready         demos kept ready for the next visitor: 2 (owner: "two or max of 3")
 * @param maxTotal      demo companies at any time, ready ones included: 20 (owner)
 * @param maxAge        a demo ends this long after it started, used or not: 24 hours (owner)
 * @param ipOpenLimit   demos waiting or in use from one address at once; loose, a mobile network shares addresses
 * @param ipHourLimit   demos started from one address in an hour
 * @param turnstileSecret Cloudflare Turnstile's secret key (TURNSTILE_SECRET_KEY)
 * @param allowTestKeys whether Cloudflare's test secret keys are accepted - the local profiles only
 */
@ConfigurationProperties(prefix = "app.demo.visitor")
public record VisitorDemoProperties(Boolean enabled, Integer ready, Integer maxTotal, Duration maxAge,
        Integer ipOpenLimit, Integer ipHourLimit, String turnstileSecret, Boolean allowTestKeys) {

    public VisitorDemoProperties {
        enabled = Boolean.TRUE.equals(enabled);
        ready = ready == null || ready < 1 ? 2 : Math.min(ready, 3);
        maxTotal = maxTotal == null || maxTotal < ready ? 20 : maxTotal;
        maxAge = maxAge == null || maxAge.isNegative() || maxAge.isZero() ? Duration.ofHours(24) : maxAge;
        ipOpenLimit = ipOpenLimit == null || ipOpenLimit < 1 ? 2 : ipOpenLimit;
        ipHourLimit = ipHourLimit == null || ipHourLimit < 1 ? 4 : ipHourLimit;
        turnstileSecret = turnstileSecret == null || turnstileSecret.isBlank() ? null : turnstileSecret.trim();
        allowTestKeys = Boolean.TRUE.equals(allowTestKeys);
    }

    /** Cloudflare's dummy secret keys all start like this (1x = passes, 2x = fails, 3x = token spent). */
    boolean usesTestKey() {
        return turnstileSecret != null && turnstileSecret.matches("^[123]x0{20,}.*");
    }

    /** Null when visitors can start demos here, otherwise why not (for SuperAdmin and the log). */
    public String whyUnavailable() {
        if (!enabled) {
            return "Visitor demos are off on this server (VISITOR_DEMOS_ENABLED).";
        }
        if (turnstileSecret == null) {
            return "No Cloudflare Turnstile secret key is set (TURNSTILE_SECRET_KEY).";
        }
        if (usesTestKey() && !allowTestKeys) {
            return "The Turnstile secret key is one of Cloudflare's test keys, which stop no bots. Set the real key.";
        }
        return null;
    }
}
