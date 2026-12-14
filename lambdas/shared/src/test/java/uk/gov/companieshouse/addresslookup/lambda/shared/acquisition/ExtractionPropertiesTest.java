package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

final class ExtractionPropertiesTest {
    @Test
    void requiresFeedAndPackageIdAtBinding() {
        for (Map<String, String> invalid : List.of(
                Map.of("extraction.os-package-id", "24833"),
                Map.of("extraction.feed", "MONTHLY"),
                Map.of("extraction.feed", "FULL", "extraction.os-package-id", "24833"),
                Map.of("extraction.feed", "MONTHLY", "extraction.os-package-id", "../other"))) {
            assertThrows(
                    RuntimeException.class,
                    () -> new Binder(new MapConfigurationPropertySource(invalid))
                            .bind("extraction", Bindable.of(ExtractionProperties.class))
                            .orElseThrow(IllegalStateException::new),
                    invalid.toString());
        }
        for (String feed : List.of("COU", "MONTHLY")) {
            var bound =
                    new Binder(new MapConfigurationPropertySource(
                            Map.of(
                                    "extraction.feed", feed,
                                    "extraction.os-package-id", "24833")))
                            .bind("extraction", Bindable.of(ExtractionProperties.class))
                            .orElseThrow(IllegalStateException::new);
            assertEquals(
                    feed.equals("COU") ? "landing/daily_cou/" : "landing/monthly_full/",
                    uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout.feedManifestPrefix(
                            bound.feed().layout()));
        }
    }

    @Test
    void bindsDistinctSuffixesAndLimitsForEveryMonthlyDataset() throws IOException {
        var properties = new Properties();
        try (var stream = getClass().getResourceAsStream("/acquisition.properties")) {
            assertNotNull(stream);
            properties.load(stream);
        }

        var values = new HashMap<String, String>();
        for (String name : properties.stringPropertyNames()) {
            values.put(name, properties.getProperty(name));
        }
        List<ExtractionProperties.DatasetPolicy> policies =
                new Binder(new MapConfigurationPropertySource(values))
                        .bind("extraction.monthly.dataset-policies",
                                Bindable.listOf(ExtractionProperties.DatasetPolicy.class))
                        .orElseThrow(() -> new IllegalStateException("Missing MONTHLY extraction policies"));

        assertEquals(6, policies.size());
        assertEquals(6, policies.stream().map(ExtractionProperties.DatasetPolicy::dataset)
                .distinct().count());
        for (var policy : policies) {
            assertEquals(List.of(), policy.extractOnly());
        }
        var royalMailSkipped = List.of("_multires", "_dlpalias", "_otralias", "_rltenty");
        var builtAddressSkipped = List.of("_altadd", "_otrclass", "_rltenty");
        assertEquals(royalMailSkipped, policies.get(0).skip());
        assertEquals(builtAddressSkipped, policies.get(1).skip());
        assertEquals(royalMailSkipped, policies.get(2).skip());
        assertEquals(builtAddressSkipped, policies.get(3).skip());
        assertEquals(builtAddressSkipped, policies.get(4).skip());
        assertEquals(builtAddressSkipped, policies.get(5).skip());
        assertEquals(68719476736L, policies.get(1).maxExtractedBytes());
        for (var policy : policies) {
            assertEquals(99, policy.maxEntries());
            assertEquals(100, policy.maxEntryCompressionRatio());
            assertEquals(20, policy.maxArchiveCompressionRatio());
        }
    }
}
