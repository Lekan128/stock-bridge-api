package com.procurepal_services.stock_bridge_api.demo.visitor;

/**
 * Which demo a visitor chose on /try (TRY_THE_DEMO_PLAN.md, version 4; owner, 2026-12-05): "Restaurant, hotel or bar"
 * or "Shop, supermarket or other business". Each kind has its own ready demos.
 */
public enum VisitorDemoKind {
    RESTAURANT("Demo Restaurant", "demo restaurant", "Opening the restaurant"),
    SHOP("Demo Supermarket", "demo supermarket", "Opening the shop");

    private final String companyName;
    private final String slugBase;
    private final String firstStep;

    VisitorDemoKind(String companyName, String slugBase, String firstStep) {
        this.companyName = companyName;
        this.slugBase = slugBase;
        this.firstStep = firstStep;
    }

    public String companyName() {
        return companyName;
    }

    String slugBase() {
        return slugBase;
    }

    String firstStep() {
        return firstStep;
    }

    /** What the page sent; anything else (an older page sends nothing) is the restaurant. */
    public static VisitorDemoKind from(String value) {
        return "SHOP".equalsIgnoreCase(value == null ? "" : value.trim()) ? SHOP : RESTAURANT;
    }
}
