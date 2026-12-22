package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionConfiguration;

public final class AcquisitionApplication {
    private AcquisitionApplication() {}

    public static <T> T start(Class<T> entryService) {
        return LambdaBootstrap.start(AcquisitionConfiguration.class, entryService);
    }
}
