package uk.gov.companieshouse.addresslookup;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.params.provider.Arguments;

/**
 * Provides regional postcode cases with compact query inputs and canonical response values.
 *
 * <p>The expected values reflect the OS country in the seeded address data. An unresolved
 * border-area address still returns "" on /multiple-addresses and null on /postcode. LL and NP are
 * Welsh prefixes, not border areas.
 */
final class BorderPostcodeFixtures {

    private static final String WALES = "GB-WLS";

    private static final List<Case> CASES =
            List.of(
                    new Case("DG89JA", "DG8 9JA", "GB-SCT", "GB-SCT"),
                    new Case("DG27AZ", "DG2 7AZ", "GB-SCT", "GB-SCT"),
                    new Case("NE119NU", "NE11 9NU", "GB-ENG", "GB-ENG"),
                    new Case("NE311JA", "NE31 1JA", "GB-ENG", "GB-ENG"),
                    new Case("CA11AA", "CA1 1AA", "GB-ENG", "GB-ENG"),
                    new Case("CA101AT", "CA10 1AT", "GB-ENG", "GB-ENG"),
                    new Case("TD12SJ", "TD1 2SJ", "GB-SCT", "GB-SCT"),
                    new Case("TD11BE", "TD1 1BE", "GB-SCT", "GB-SCT"),
                    new Case("CH11DE", "CH1 1DE", "GB-ENG", "GB-ENG"),
                    new Case("CH11DF", "CH1 1DF", "GB-ENG", "GB-ENG"),
                    new Case("SY11EB", "SY1 1EB", "GB-ENG", "GB-ENG"),
                    new Case("SY100AU", "SY10 0AU", "GB-WLS", "GB-WLS"),
                    new Case("HR11AD", "HR1 1AD", "GB-ENG", "GB-ENG"),
                    new Case("HR11AE", "HR1 1AE", "GB-ENG", "GB-ENG"),
                    new Case("SY217BL", "SY21 7BL", "GB-WLS", "GB-WLS"),
                    new Case("LL137TD", "LL13 7TD", WALES, WALES),
                    new Case("NP253EQ", "NP25 3EQ", WALES, WALES));

    private BorderPostcodeFixtures() {}

    /** Leaves out LL137TD. Its only address has no premise, so /multiple-addresses drops it. */
    static Stream<Arguments> multipleAddressesCases() {
        return CASES.stream()
                .filter(postcode -> !"LL137TD".equals(postcode.query()))
                .map(
                        postcode -> Arguments.of(
                                postcode.query(),
                                postcode.canonical(),
                                postcode.multipleAddressesCountry()));
    }

    static Stream<Arguments> postcodeCases() {
        return CASES.stream()
                .map(
                        postcode -> Arguments.of(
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
