package com.procurepal_services.stock_bridge_api.share;

import org.springframework.http.HttpStatus;

/** A sharing request that cannot be done, with the status and the sentence to say why. */
public class ShareException extends RuntimeException {

    private final HttpStatus status;

    public ShareException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    /** One answer for every name that can't be had (§9.3), so the check can't be used to learn Business IDs. */
    static ShareException notAvailable() {
        return new ShareException(HttpStatus.CONFLICT, "Not available. Try another name.");
    }

    static ShareException linkNotWorking() {
        return new ShareException(HttpStatus.NOT_FOUND, "This link isn't working.");
    }
}
