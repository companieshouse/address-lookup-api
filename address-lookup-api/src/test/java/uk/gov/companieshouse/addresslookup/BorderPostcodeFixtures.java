package uk.gov.companieshouse.addresslookup;

import org.junit.jupiter.params.provider.Arguments;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Provides regional postcode cases with compact query inputs and canonical response values.
 *
 * <p>The country comes from the postcode prefix, as in legacy. Border-area prefixes (DG NE CA TD
 * CH SY HR) return "" on /multiple-addresses and null on /postcode, even when the OS data has a
 * country. LL and NP are Welsh prefixes, not border areas.
 */
final class BorderPostcodeFixtures {

    private static final String WALES = "GB-WLS";

    private static final List<Case> CASES =
            List.of(
                    new Case("DG89JA", "DG8 9JA", "", null),
                    new Case("DG27AZ", "DG2 7AZ", "", null),
                    new Case("NE119NU", "NE11 9NU", "", null),
                    new Case("NE311JA", "NE31 1JA", "", null),
                    new Case("CA11AA", "CA1 1AA", "", null),
                    new Case("CA101AT", "CA10 1AT", "", null),
                    new Case("TD12SJ", "TD1 2SJ", "", null),
                    new Case("TD11BE", "TD1 1BE", "", null),
                    new Case("CH11DE", "CH1 1DE", "", null),
                    new Case("CH11DF", "CH1 1DF", "", null),
                    new Case("SY11EB", "SY1 1EB", "", null),
                    new Case("SY100AU", "SY10 0AU", "", null),
                    new Case("HR11AD", "HR1 1AD", "", null),
                    new Case("HR11AE", "HR1 1AE", "", null),
                    new Case("SY217BL", "SY21 7BL", "", null),
                    new Case("LL137TD", "LL13 7TD", WALES, WALES),
                    new Case("NP253EQ", "NP25 3EQ", WALES, WALES));

    private BorderPostcodeFixtures() {}

    /** Leaves out LL137TD. Its only address has no premise, so /multiple-addresses drops it. */
    static Stream<Arguments> multipleAddressesCases() {
        return CASES.stream()
                .filter(postcode -> !"LL137TD".equals(postcode.query()))
                .map(
                        postcode ->
                                Arguments.of(
                                        postcode.query(),
                                        postcode.canonical(),
                                        postcode.multipleAddressesCountry()));
    }

    static Stream<Arguments> postcodeCases() {
        return CASES.stream()
                .map(
                        postcode ->
                                Arguments.of(
                                        postcode.query(),
                                        postcode.canonical(),
                                        postcode.postcodeCountry()));
    }

    static Set<String> compactPostcodes() {
        return CASES.stream()
                .map(postcode -> postcode.query().replace(" ", ""))
                .collect(Collectors.toUnmodifiableSet());
    }

    private record Case(
            String query,
            String canonical,
            String multipleAddressesCountry,
            String postcodeCountry) {}
}
