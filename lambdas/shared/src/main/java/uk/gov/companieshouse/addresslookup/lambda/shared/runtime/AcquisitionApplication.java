package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionConfiguration;

public final class AcquisitionApplication {
    private AcquisitionApplication() {}

    public static <T> T start(Class<T> entryService) {
        var context = new AnnotationConfigApplicationContext();
        context.register(AcquisitionConfiguration.class);
        context.scan("uk.gov.companieshouse.addresslookup.lambda");
        context.refresh();
        context.registerShutdownHook();
        return context.getBean(entryService);
    }
}
