package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import uk.gov.companieshouse.release.model.DatasetDefault;

@ConfigurationProperties("acquisition")
public record AcquisitionProperties(
        String controlBucket,
        String landingBucket,
        String eventBus,
        String osApiKeyParameter,
        @DefaultValue("21474836480") long maxZipBytes,
        List<DatasetDefault> datasets,
        @DefaultValue("https://api.os.uk/downloads/v1/dataPackages/{dataPackage}/versions/{version}") String osHttpURLTemplate,
        @DefaultValue("1073741824") long maxExtractedBytes,
        @DefaultValue("20") int sweepLimit,
        @DefaultValue("20s") Duration connectTimeout,
        @DefaultValue("1740s") Duration requestTimeout,
        // Download function only. Checked at start-up by the Download Lambda.
        String feed,
        String osPackageId) {
    public AcquisitionProperties {
        check(
                maxZipBytes > 0 && maxExtractedBytes > 0 && sweepLimit > 0,
                "Limits must be positive");
        check(
                !connectTimeout.isNegative()
                        && !connectTimeout.isZero()
                        && !requestTimeout.isNegative()
                        && !requestTimeout.isZero(),
                "Timeouts must be positive");
    }

    // Configuration records must never include injected credentials in logs.
    @Override
    public String toString() {
        return "AcquisitionProperties[credentials redacted]";
    }

    public static String required(String value, String name) {
        check(value != null && !value.isBlank(), "Missing " + name);
        return value;
    }

}
