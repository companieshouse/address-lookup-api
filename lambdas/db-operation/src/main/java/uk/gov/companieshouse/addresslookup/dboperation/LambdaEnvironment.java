package uk.gov.companieshouse.addresslookup.dboperation;

import java.util.Map;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import uk.gov.companieshouse.addresslookup.dboperation.connection.ConnectionFactory;
import uk.gov.companieshouse.addresslookup.dboperation.credentials.DbCredentialsSource;
import uk.gov.companieshouse.addresslookup.dboperation.credentials.ParameterStoreDbCredentialsSource;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadService;
import uk.gov.companieshouse.addresslookup.dboperation.migration.MigrationConfig;
import uk.gov.companieshouse.addresslookup.dboperation.migration.MigrationService;

/**
 * Composition root: the one place that creates the AWS clients and wires the services from the
 * Lambda environment. The clients are shared by both services.
 */
final class LambdaEnvironment {
    private final Map<String, String> variables;
    private final S3Client s3 = S3Client.create();
    private final DbCredentialsSource credentialsSource = new ParameterStoreDbCredentialsSource(SsmClient.create());
    private final ConnectionFactory connections = ConnectionFactory.jdbc();

    LambdaEnvironment(Map<String, String> variables) {
        this.variables = variables;
    }

    MigrationService migrationService() {
        return MigrationService.create(MigrationConfig.fromEnv(variables), s3, credentialsSource, connections);
    }

    /** Reads the FULL load configuration, so it is called only when a FULL load command arrives. */
    FullLoadService fullLoadService() {
        String credentialsPath = MigrationConfig.fromEnv(variables).dbCredentialsParameterPath();
        return FullLoadService.create(variables, s3, credentialsSource, credentialsPath, connections);
    }
}
