package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.release.model.DatasetDefault;
import java.time.Duration;
import java.util.List;

public class AcquisitionPropertiesTest {

    private AcquisitionProperties properties;

    @BeforeEach
    void setUp() {
        properties = properties("12345=daily_cou,12346=initial_full");
    }

    @Test
    void testPackageForFeed() throws Exception{
        assertEquals("12345", properties.packageForFeed(KeyLayout.Feed.DAILY_COU));
    }

    @Test
    void testPackageForFeedNoPackage() {
        properties = properties("12346=initial_full");
        assertThrows(PermanentFailureException.class, () ->
                properties.packageForFeed(KeyLayout.Feed.DAILY_COU));
    }

    private static AcquisitionProperties properties(String packages) {
        return new AcquisitionProperties(
                "control-bucket",
                "landing-bucket",
                "event-bus",
                "redacted",
                packages,
                512L * 1024L * 1024L,
                List.of(new DatasetDefault("add_gb_royalmailaddress","1.0"),
                        new DatasetDefault("add_isl_royalmailaddress","1.0")),
                null,
                1024L * 1024L * 1024L,
                20,
                Duration.ofSeconds(20),
                Duration.ofSeconds(840));
    }
}
