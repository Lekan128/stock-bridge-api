package com.procurepal_services.stock_bridge_api.expense;

/** What an expense was for (V126). Never "stock": goods bought to sell are a delivery, and cost profit as they sell. */
public enum ExpenseKind {
    RENT("Rent"),
    SALARIES("Salaries"),
    POWER("Fuel and power"),
    TRANSPORT("Transport"),
    REPAIRS("Repairs"),
    INTERNET("Internet and phone"),
    ADVERTISING("Advertising"),
    OTHER("Other");

    private final String label;

    ExpenseKind(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** A kind as stored; anything unknown, or none said, is Other. */
    static ExpenseKind of(String stored) {
        for (ExpenseKind kind : values()) {
            if (kind.name().equals(stored)) {
                return kind;
            }
        }
        return OTHER;
    }
}
