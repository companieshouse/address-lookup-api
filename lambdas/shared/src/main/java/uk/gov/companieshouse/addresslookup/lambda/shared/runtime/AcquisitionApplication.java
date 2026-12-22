package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import org.springframework.context.ApplicationContext;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionConfiguration;

public final class AcquisitionApplication {
    private AcquisitionApplication() {}

    public static <T> T start(Class<T> entryService) {
        return LambdaBootstrap.start(AcquisitionConfiguration.class, entryService);
    }

    /** Starts the acquisition context for handlers that need more than one service from it. */
    public static ApplicationContext startContext() {
        return LambdaBootstrap.startContext(AcquisitionConfiguration.class);
    }
}
