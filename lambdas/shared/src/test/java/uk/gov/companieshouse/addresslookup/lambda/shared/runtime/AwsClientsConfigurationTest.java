package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import software.amazon.awssdk.core.SdkClient;

import uk.gov.companieshouse.release.model.ReleaseJson;

final class AwsClientsConfigurationTest {
    private static final String REGION = "aws.region";

    private final AwsClientsConfiguration configuration = new AwsClientsConfiguration();
    private String previousRegion;

    @BeforeEach
    void setRegion() {
        previousRegion = System.setProperty(REGION, "eu-west-2");
    }

    @AfterEach
    void restoreRegion() {
        if (previousRegion == null) {
            System.clearProperty(REGION);
        } else {
            System.setProperty(REGION, previousRegion);
        }
    }

    @Test
    void createsEveryAwsClientWithoutCallingAws() {
        try (SdkClient s3 = configuration.s3Client();
                SdkClient events = configuration.eventBridgeClient();
                SdkClient ssm = configuration.ssmClient();
                SdkClient secrets = configuration.secretsManagerClient()) {
            assertNotNull(s3);
            assertNotNull(events);
            assertNotNull(ssm);
            assertNotNull(secrets);
        }
    }

    @Test
    void sharesTheReleaseObjectMapper() {
        assertSame(ReleaseJson.MAPPER, configuration.releaseObjectMapper());
    }
}
