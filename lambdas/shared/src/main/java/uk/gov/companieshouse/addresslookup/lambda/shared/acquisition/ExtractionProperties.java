package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.util.HashSet;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

@ConfigurationProperties("extraction")
public record ExtractionProperties(FeedType feed, String osPackageId, Feed monthly) {
    public ExtractionProperties {
        check(feed != null, "Missing or invalid FEED (expected COU or MONTHLY)");
        AcquisitionProperties.required(osPackageId, "OS_PACKAGE_ID");
        KeyLayout.downloadCursorKey(osPackageId);
    }

    public enum FeedType {
        COU(KeyLayout.Feed.DAILY_COU),
        MONTHLY(KeyLayout.Feed.MONTHLY_FULL);

        private final KeyLayout.Feed layout;

        FeedType(KeyLayout.Feed layout) {
            this.layout = layout;
        }

        public KeyLayout.Feed layout() {
            return layout;
        }
    }

    public record Feed(List<DatasetPolicy> datasetPolicies) {}

    public record DatasetPolicy(String dataset, List<String> extractOnly,
            List<String> skip, long maxExtractedBytes, int maxEntries,
            int maxEntryCompressionRatio, int maxArchiveCompressionRatio) {
        public DatasetPolicy {
            if (dataset == null || dataset.isBlank() || maxExtractedBytes <= 0
                    || maxEntries <= 0 || maxEntries >= 100 || maxEntryCompressionRatio <= 0
                    || maxArchiveCompressionRatio <= 0) {
                throw new IllegalArgumentException("Invalid extraction dataset or ZIP limits");
            }
            if (skip == null) {
                throw new IllegalArgumentException("Missing extraction entry policy for " + dataset);
            }
            extractOnly = extractOnly == null ? List.of() : List.copyOf(extractOnly);
            skip = List.copyOf(skip);
            var suffixes = new HashSet<>(extractOnly);
            if (suffixes.size() != extractOnly.size() || new HashSet<>(skip).size() != skip.size()
                    || !suffixes.stream().allMatch(suffix -> suffix.matches("_[a-z0-9_]+"))
                    || !skip.stream().allMatch(suffix -> suffix.matches("_[a-z0-9_]+"))
                    || skip.stream().anyMatch(suffixes::contains)) {
                throw new IllegalArgumentException("Invalid extraction entry policy for " + dataset);
            }
        }
    }
}
