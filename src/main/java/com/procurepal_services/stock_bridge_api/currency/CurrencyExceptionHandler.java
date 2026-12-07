package com.procurepal_services.stock_bridge_api.currency;

import com.procurepal_services.stock_bridge_api.auth.ApiError;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class CurrencyExceptionHandler {

    @ExceptionHandler(CurrencyRefusedException.class)
    public ResponseEntity<ApiError> handleRefused(CurrencyRefusedException ex) {
        return ResponseEntity.status(ex.getStatus()).body(new ApiError(ex.getMessage()));
    }
}
