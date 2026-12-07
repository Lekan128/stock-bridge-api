package com.procurepal_services.stock_bridge_api.currency;

import org.springframework.http.HttpStatus;

/** A currency request refused, with the sentence to show and the answer's status. */
public class CurrencyRefusedException extends RuntimeException {

    private final HttpStatus status;

    public CurrencyRefusedException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
