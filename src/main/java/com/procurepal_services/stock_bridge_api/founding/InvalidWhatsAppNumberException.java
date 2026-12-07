package com.procurepal_services.stock_bridge_api.founding;

public class InvalidWhatsAppNumberException extends RuntimeException {

    public InvalidWhatsAppNumberException() {
        super("Enter a WhatsApp number, like 0803 123 4567, or with its country code, like +250 788 123 456.");
    }
}
