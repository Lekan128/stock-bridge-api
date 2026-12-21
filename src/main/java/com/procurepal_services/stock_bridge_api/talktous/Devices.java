package com.procurepal_services.stock_bridge_api.talktous;

import java.util.Locale;

/**
 * "Android phone, Chrome" from a User-Agent: enough for the team to picture the screen, without the long string. The
 * full one is kept when nothing here matches, cut to fit.
 */
final class Devices {

    private Devices() {
    }

    static String describe(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return null;
        }
        String ua = userAgent.toLowerCase(Locale.ROOT);
        String device;
        if (ua.contains("iphone")) {
            device = "iPhone";
        } else if (ua.contains("ipad")) {
            device = "iPad";
        } else if (ua.contains("android")) {
            device = ua.contains("mobile") ? "Android phone" : "Android tablet";
        } else if (ua.contains("windows")) {
            device = "Windows computer";
        } else if (ua.contains("macintosh") || ua.contains("mac os")) {
            device = "Mac";
        } else if (ua.contains("linux")) {
            device = "Linux computer";
        } else {
            return userAgent.length() > 300 ? userAgent.substring(0, 300) : userAgent;
        }
        String browser;
        if (ua.contains("edg/")) {
            browser = "Edge";
        } else if (ua.contains("opr/") || ua.contains("opera")) {
            browser = "Opera";
        } else if (ua.contains("samsungbrowser")) {
            browser = "Samsung Internet";
        } else if (ua.contains("firefox") || ua.contains("fxios")) {
            browser = "Firefox";
        } else if (ua.contains("chrome") || ua.contains("crios")) {
            browser = "Chrome";
        } else if (ua.contains("safari")) {
            browser = "Safari";
        } else {
            return device;
        }
        return device + ", " + browser;
    }
}
