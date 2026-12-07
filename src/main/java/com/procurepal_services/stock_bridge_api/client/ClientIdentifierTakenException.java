package com.procurepal_services.stock_bridge_api.client;

import java.util.List;

public class ClientIdentifierTakenException extends RuntimeException {

    private final String identifier;
    /** Free IDs to offer instead, at sign-up (BusinessIds); empty elsewhere. */
    private final List<String> suggestions;

    public ClientIdentifierTakenException(String identifier) {
        this(identifier, List.of());
    }

    public ClientIdentifierTakenException(String identifier, List<String> suggestions) {
        super("Client identifier '" + identifier + "' is already taken. Please choose a different one.");
        this.identifier = identifier;
        this.suggestions = List.copyOf(suggestions);
    }

    public String getIdentifier() {
        return identifier;
    }

    public List<String> getSuggestions() {
        return suggestions;
    }
}
