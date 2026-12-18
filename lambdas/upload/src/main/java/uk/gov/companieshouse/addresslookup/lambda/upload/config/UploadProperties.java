package uk.gov.companieshouse.addresslookup.lambda.upload.config;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

/** The Upload Lambda's configuration, bound from upload.properties and the environment. */
@ConfigurationProperties("upload")
public record UploadProperties(
        String landingBucket,
        String packageId,
        String region,
        String dbParameter,
        @DefaultValue("500000") long maxRows,
        @DefaultValue("120") long timeMarginSeconds,
        @DefaultValue("500") int jdbcBatchSize) {

    public UploadProperties {
        check(landingBucket != null && !landingBucket.isBlank(), "Missing LANDING_BUCKET");
        // The package id is interpolated into S3 keys, so it must be a single safe path component,
        // as KeyLayout requires of every key component.
        check(KeyLayout.isValidComponent(packageId), "OS_PACKAGE_ID must be a valid package ID");
        check(region != null && !region.isBlank(), "Missing AWS_REGION");
        check(dbParameter != null && !dbParameter.isBlank(), "Missing DB_CREDENTIALS_PARAMETER");
        check(maxRows > 0, "UPLOAD_MAX_ROWS must be positive");
        check(timeMarginSeconds >= 0, "Time margin must not be negative");
        check(jdbcBatchSize > 0, "JDBC batch size must be positive");
    }
}
