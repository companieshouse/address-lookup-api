package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;

import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

import java.util.Map;

/**
 * Resolves the OS Data Hub API key: the Parameter Store parameter holds the Secrets Manager secret
 * ID, and the secret holds the key as a plain string. Only names are logged, never values.
 */
public final class OsApiKeySource {
    private static final Logger LOG = LoggerFactory.getLogger(OsApiKeySource.class.getName());

    private final SsmClient ssm;
    private final SecretsManagerClient secrets;

    public OsApiKeySource(SsmClient ssm, SecretsManagerClient secrets) {
        this.ssm = ssm;
        this.secrets = secrets;
    }

    public String read(String parameterName) {
        LOG.info("Reading OS API key reference", Map.of("parameter", parameterName));
        String secretId;
        try {
            secretId =
                    ssm.getParameter(b -> b.name(parameterName).withDecryption(true))
                            .parameter()
                            .value();
        } catch (ParameterNotFoundException e) {
            throw new IllegalStateException("Parameter " + parameterName + " does not exist", e);
        }
        check(secretId != null && !secretId.isBlank(), "Parameter " + parameterName + " is empty");

        String key;
        try {
            key = secrets.getSecretValue(b -> b.secretId(secretId)).secretString();
        } catch (ResourceNotFoundException e) {
            throw new IllegalStateException(
                    "Secret referenced by " + parameterName + " does not exist", e);
        }
        check(key != null && !key.isBlank(), "Secret referenced by " + parameterName + " is empty");
        return key;
    }
}
