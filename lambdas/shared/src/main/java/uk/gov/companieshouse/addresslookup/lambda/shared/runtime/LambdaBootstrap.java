package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * Starts a Lambda's Spring context. A plain {@link AnnotationConfigApplicationContext} is used
 * rather than SpringApplication, so there is no Boot banner and no auto-configuration: each
 * handler names its own configuration class and the entry service to fetch from the context.
 */
public final class LambdaBootstrap {
    private LambdaBootstrap() {}

    public static <T> T start(Class<?> configuration, Class<T> entryService) {
        return startContext(configuration).getBean(entryService);
    }

    /**
     * Starts the context without fetching a bean, for handlers that need more than one service
     * from it: one scan and one set of clients then serve every bean instead of one per service.
     */
    public static ApplicationContext startContext(Class<?> configuration) {
        var context = new AnnotationConfigApplicationContext();
        context.register(configuration);
        context.scan("uk.gov.companieshouse.addresslookup.lambda");
        context.refresh();
        context.registerShutdownHook();
        return context;
    }
}
