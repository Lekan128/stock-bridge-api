package com.procurepal_services.stock_bridge_api.setup;

import org.springframework.http.HttpStatus;

/** A set-up request refused, with the sentence to show. */
public class SetupRefusedException extends RuntimeException {

    private final HttpStatus status;

    public SetupRefusedException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
