package com.procurepal_services.stock_bridge_api.talktous;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/** A message that can't be sent or changed as asked, said plainly; 400 unless another status fits. */
@Getter
public class TalkToUsException extends RuntimeException {

    private final HttpStatus status;

    public TalkToUsException(String message) {
        this(message, HttpStatus.BAD_REQUEST);
    }

    public TalkToUsException(String message, HttpStatus status) {
        super(message);
        this.status = status;
    }
}
