package uk.gov.companieshouse.addresslookup.validation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class PostcodeValidatorTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                    "sw1a1aa",
                    "m11ae",
                    "B338TH",
                    "CR26XH",
                    "DN551PT",
                    "W1A0AX",
                    "GIR0AA",
                    "BT557KL",
                    "EC1A1BB",
                    "ZZ11ZZ"
            })
    void shouldAcceptWellFormedPostcodes(String postcode) {
        assertTrue(PostcodeValidator.isValid(postcode));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(
            strings = {
                    "   ",
                    "12345",
                    "A",
                    "INVALID",
                    "INVALID@POSTCODE",
                    "SW1A 1AA; DROP TABLE x",
                    "BT557KLEXTRA",
                    "SW1A\n1AA",
                    "SW1A-1AA",
                    "1A 1AA",
                    "SWA1 1AA",
                    "SW1A 1A1",
                    "SW1A 1AAA",
                    "AAA1 1AA",
                    "S W 1A 1AA",
                    "ＳＷ１Ａ １ＡＡ",
                    "SW1A                1AA",
                    "SW1A 1AA",
                    " M1 1AE ",
                    "GIR 0AA",
                    "SW1A\t1AA",
                    "SW1A\u00a01AA"
            })
    void shouldRejectMalformedPostcodes(String postcode) {
        assertFalse(PostcodeValidator.isValid(postcode));
    }
}
