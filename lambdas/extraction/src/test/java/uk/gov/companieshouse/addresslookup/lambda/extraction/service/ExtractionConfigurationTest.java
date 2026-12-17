package uk.gov.companieshouse.addresslookup.lambda.extraction.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.ExtractionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

final class ExtractionConfigurationTest {
    @Test
    void startsWithValidFeedAndPackage() {
        try (var context = context(Map.of(
                "extraction.feed", "MONTHLY",
                "extraction.os-package-id", "26094"))) {
            context.refresh();
            var extraction = context.getBean(ExtractionProperties.class);
            assertEquals(ExtractionProperties.FeedType.MONTHLY, extraction.feed());
            var version =
                    new KeyLayout.PackageVersion(
                            extraction.feed().layout(), extraction.osPackageId(), "158437");
            assertEquals("landing/monthly_full/26094/158437/", KeyLayout.versionPrefix(version));
            assertEquals(
                    "landing/monthly_full/26094/158437/manifest/unpack_state.json",
                    KeyLayout.unpackStateKey(version));
        }
    }

    @Test
    void refusesToStartWithoutFeedOrPackage() {
        for (Map<String, Object> properties : List.<Map<String, Object>>of(
                Map.of("extraction.os-package-id", "24833"),
                Map.of("extraction.feed", "MONTHLY"),
                Map.of("extraction.feed", "MONTHLY", "extraction.os-package-id", ""),
                Map.of("extraction.feed", "", "extraction.os-package-id", "26094"),
                Map.of("extraction.feed", "FULL", "extraction.os-package-id", "24833"),
                Map.of("extraction.feed", "MONTHLY", "extraction.os-package-id", "../other"))) {
            try (var context = context(properties)) {
                assertThrows(BeanCreationException.class, context::refresh, properties.toString());
            }
        }
    }

    private static AnnotationConfigApplicationContext context(Map<String, Object> properties) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment()
                .getPropertySources()
                .addFirst(new MapPropertySource("test", properties));
        context.register(ExtractionConfiguration.class);
        return context;
    }
}
