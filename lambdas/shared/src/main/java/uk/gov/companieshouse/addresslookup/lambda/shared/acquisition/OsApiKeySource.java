package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.util.Map;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Reads the OS Data Hub API key from its Parameter Store SecureString, which Terraform copies from Vault. Only the
 * parameter name is logged, never the value.
 */
public final class OsApiKeySource {
    private static final Logger LOG = LoggerFactory.getLogger(OsApiKeySource.class.getName());

    private final SsmClient ssm;

    public OsApiKeySource(SsmClient ssm) {
        this.ssm = ssm;
    }

    public String read(String parameterName) {
        LOG.info("Reading OS API key", Map.of("parameter", parameterName));
        String key;
        try {
            key = ssm.getParameter(b -> b.name(parameterName).withDecryption(true))
                    .parameter()
                    .value();
        } catch (ParameterNotFoundException e) {
            throw new IllegalStateException("Parameter " + parameterName + " does not exist", e);
        }
        check(key != null && !key.isBlank(), "Parameter " + parameterName + " is empty");
        return key;
    }
}
