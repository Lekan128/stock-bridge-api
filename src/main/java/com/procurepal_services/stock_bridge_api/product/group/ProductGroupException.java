package com.procurepal_services.stock_bridge_api.product.group;

import org.springframework.http.HttpStatus;

/** A group request that cannot be done, with the status and the sentence to say why. */
public class ProductGroupException extends RuntimeException {

    private final HttpStatus status;

    public ProductGroupException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    static ProductGroupException notFound() {
        return new ProductGroupException(HttpStatus.NOT_FOUND, "We couldn't find that group.");
    }

    static ProductGroupException duplicate(String existingName) {
        return new ProductGroupException(HttpStatus.CONFLICT, "“" + existingName + "” is already a group.");
    }
}
