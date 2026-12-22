package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.PropertySource;
import org.springframework.stereotype.Component;

/**
 * Covers the bootstrap contract every Lambda handler relies on: a registered configuration with
 * bound properties and imported services (the Upload pattern), plus component-scanned services
 * (the Download/Extraction pattern).
 */
final class LambdaBootstrapTest {
    private static final String TEST_VALUE = "als.bootstrap.test.value";

    @AfterEach
    void clearSystemProperty() {
        System.clearProperty(TEST_VALUE);
    }

    @Test
    void bindsPropertiesFromTheEnvironmentWithADefault() {
        System.setProperty(TEST_VALUE, "from-the-environment");

        var entry = LambdaBootstrap.start(BootstrapApplication.class, EntryService.class);

        assertEquals("from-the-environment", entry.message());
    }

    @Test
    void fallsBackToTheDefaultWhenTheEnvironmentIsAbsent() {
        var entry = LambdaBootstrap.start(BootstrapApplication.class, EntryService.class);

        assertEquals("default-message", entry.message());
    }

    @Test
    void discoversScannedComponents() {
        var scanned = LambdaBootstrap.start(BootstrapApplication.class, ScannedComponent.class);

        assertEquals("scanned", scanned.ping());
    }

    @Test
    void servesEveryServiceFromOneStartedContext() {
        var context = LambdaBootstrap.startContext(BootstrapApplication.class);

        assertEquals("default-message", context.getBean(EntryService.class).message());
        assertEquals("scanned", context.getBean(ScannedComponent.class).ping());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(BootstrapProperties.class)
    @PropertySource("classpath:lambda-bootstrap-test.properties")
    @Import(EntryService.class)
    static class BootstrapApplication {}

    @ConfigurationProperties("bootstrap.test")
    record BootstrapProperties(String message) {}

    static class EntryService {
        private final BootstrapProperties properties;

        EntryService(BootstrapProperties properties) {
            this.properties = properties;
        }

        String message() {
            return properties.message();
        }
    }

    @Component
    static class ScannedComponent {
        String ping() {
            return "scanned";
        }
    }
}
