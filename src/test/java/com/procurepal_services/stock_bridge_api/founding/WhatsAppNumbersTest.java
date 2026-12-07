package com.procurepal_services.stock_bridge_api.founding;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WhatsAppNumbersTest {

    @Test
    void theWaysPeopleTypeANigerianMobileAllBecomeOneNumber() {
        for (String typed : new String[] {"0803 123 4567", "08031234567", "2348031234567", "+234 803 123 4567", "+234-803-123-4567", "(0803) 123 4567", "002348031234567"}) {
            assertThat(WhatsAppNumbers.normalise(typed)).as(typed).contains("+2348031234567");
        }
        assertThat(WhatsAppNumbers.normalise("0708 765 4321")).contains("+2347087654321");
        assertThat(WhatsAppNumbers.normalise("0915 000 1111")).contains("+2349150001111");
    }

    @Test
    void anythingThatIsNotAMobileNumberIsRefused() {
        // Nigerian numbers stay as strict as before; a number from elsewhere needs its country code.
        for (String typed : new String[] {"", "12345", "0803 123 456", "080312345678", "0603 123 4567", "0803abc4567", null,
                "+2341234567", "+234 603 123 4567", "8031234567"}) {
            assertThat(WhatsAppNumbers.normalise(typed)).as(String.valueOf(typed)).isEmpty();
        }
    }

    @Test
    void anotherCountrysNumberIsReadWithItsCountryCodeOnly() {
        // Refused before 2026-12-07 (Nigerian only); read now, for owners outside Nigeria (SIGNUP_SETUP_PLAN.md).
        assertThat(WhatsAppNumbers.normalise("+44 7700 900123")).hasValue("+447700900123");
        assertThat(WhatsAppNumbers.normalise("+250 788 123 456")).hasValue("+250788123456");
        assertThat(WhatsAppNumbers.normalise("00250788123456")).hasValue("+250788123456");
        // No telling which country these are from.
        assertThat(WhatsAppNumbers.normalise("0788 123 456")).isEmpty();
        assertThat(WhatsAppNumbers.normalise("250788123456")).isEmpty();
        assertThat(WhatsAppNumbers.normalise("+0788123456")).isEmpty();
        assertThat(WhatsAppNumbers.normalise("+2501")).isEmpty();
    }

    @Test
    void aLocalNumberMatchesTheSavedNumberFromAnotherCountry() {
        assertThat(WhatsAppNumbers.sameLocalNumber("0788 123 456", "+250788123456")).isTrue();
        assertThat(WhatsAppNumbers.sameLocalNumber("0788 123 457", "+250788123456")).isFalse();
        assertThat(WhatsAppNumbers.sameLocalNumber("788123456", "+250788123456")).isFalse();
        assertThat(WhatsAppNumbers.sameLocalNumber("0123456", "+250788123456")).isFalse();
        // Nigerian numbers are matched by normalise already.
        assertThat(WhatsAppNumbers.sameLocalNumber("08031234567", "+2348031234567")).isFalse();
    }
}
