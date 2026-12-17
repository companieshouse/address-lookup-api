package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.util.Map;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Resolves the OS Data Hub API key from Secrets Manager, through Parameter Store's Secrets Manager reference path, in one
 * call. Only the secret name is logged, never the value.
 */
public final class OsApiKeySource {
    static final String SECRETS_MANAGER_REFERENCE = "/aws/reference/secretsmanager/";

    private static final Logger LOG = LoggerFactory.getLogger(OsApiKeySource.class.getName());

    private final SsmClient ssm;

    public OsApiKeySource(SsmClient ssm) {
        this.ssm = ssm;
    }

    public String read(String secretName) {
        LOG.info("Reading OS API key", Map.of("secret", secretName));
        String key;
        try {
            key = ssm.getParameter(b -> b.name(SECRETS_MANAGER_REFERENCE + secretName).withDecryption(true))
                    .parameter()
                    .value();
        } catch (ParameterNotFoundException e) {
            throw new IllegalStateException("Secret " + secretName + " does not exist", e);
        }
        check(key != null && !key.isBlank(), "Secret " + secretName + " is empty");
        return key;
    }
}
