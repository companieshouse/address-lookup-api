package uk.gov.companieshouse.addresslookup.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import uk.gov.companieshouse.addresslookup.model.AddressLookupResponse;
import uk.gov.companieshouse.addresslookup.model.LegacyAddress;
import uk.gov.companieshouse.addresslookup.model.RoyalMailAddressDto;
import uk.gov.companieshouse.addresslookup.service.AddressLookupService;
import uk.gov.companieshouse.addresslookup.validation.PostcodeValidator;

import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
public class AddressLookupController {

    private final AddressLookupService addressLookupService;

    public AddressLookupController(AddressLookupService addressLookupService) {
        this.addressLookupService = addressLookupService;
    }

    @GetMapping("/address-lookup-api/addresses")
    public AddressLookupResponse lookupAddress(@RequestParam("postcode") String postcode) {
        validatePostcode(postcode);
        List<RoyalMailAddressDto> addresses = addressLookupService.lookupByPostcode(postcode);
        return new AddressLookupResponse(postcode, addresses.size(), addresses);
    }

    @GetMapping("/multiple-addresses/{postcode}")
    public List<LegacyAddress> lookupMultipleAddresses(@PathVariable("postcode") String postcode) {
        if (!PostcodeValidator.isValid(postcode) || containsWhitespace(postcode)) {
            return List.of();
        }
        return addressLookupService.lookupLegacyAddressesByPostcode(postcode);
    }

    @GetMapping("/postcode/{postcode}")
    public LegacyAddress lookupPostcode(@PathVariable("postcode") String postcode) {
        if (!PostcodeValidator.isValid(postcode) || containsWhitespace(postcode)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Address not found");
        }
        return addressLookupService
                .lookupLegacyAddressByPostcode(postcode)
                .orElseThrow(
                        () ->
                                new ResponseStatusException(
                                        HttpStatus.NOT_FOUND, "Address not found"));
    }

    /**
     * Answers a legacy path with an empty postcode in the same way as legacy.
     *
     * <p>Legacy has no route for these paths, so Go returns its default plain-text 404.
     *
     * @return 404 with the Go default body and headers
     */
    @GetMapping({"/postcode/", "/multiple-addresses/"})
    public ResponseEntity<String> lookupWithEmptyPostcode() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .header("X-Content-Type-Options", "nosniff")
                .body("404 page not found\n");
    }

    /**
     * Answers the legacy health check in the same way as legacy.
     *
     * <p>It always returns 200 with an empty body and does not check the database. The Actuator
     * health check at /address-lookup-api/healthcheck still reports the database status.
     *
     * @return 200 with no body
     */
    @GetMapping("/healthcheck")
    public ResponseEntity<Void> healthcheck() {
        return ResponseEntity.ok().build();
    }

    // Stored postcodes are matched in compact form only, so spaced input never matches.
    private static boolean containsWhitespace(String postcode) {
        return postcode.chars().anyMatch(Character::isWhitespace);
    }

    private static boolean containsNonAlphanumeric(String postcode) {
        return postcode.chars().anyMatch(c -> !Character.isLetterOrDigit(c));
    }

    // Empty input or non-alphanumeric characters (including whitespace) can never match a stored
    // postcode, so they are reported as not found rather than as malformed requests.
    private static void validatePostcode(String postcode) {
        if (postcode.isEmpty() || containsNonAlphanumeric(postcode)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Address not found");
        }

        if (!PostcodeValidator.isValid(postcode)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid postcode");
        }
    }
}
