package uk.gov.companieshouse.addresslookup.lambda.extraction.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

public record ExtractionResult(
        Status status,
        String mode,
        String feed,
        String reason,
        Version version,
        int filesDone,
        int filesRemaining,
        List<Failure> failed) {
    public enum Status {
        IN_PROGRESS,
        COMPLETE,
        NOTHING_NEW,
        NEEDS_ATTENTION
    }

    public record Version(
            @JsonProperty("data_package") String dataPackage,
            @JsonProperty("version_id") String versionId) {
        public Version {
            Objects.requireNonNull(dataPackage);
            Objects.requireNonNull(versionId);
        }
    }

    public record Failure(String file, boolean needsAttention, String lastError) {
        public Failure {
            Objects.requireNonNull(file);
            Objects.requireNonNull(lastError);
        }
    }

    public ExtractionResult {
        Objects.requireNonNull(status);
        Objects.requireNonNull(mode);
        Objects.requireNonNull(feed);
        Objects.requireNonNull(version);
        if ((status == Status.NEEDS_ATTENTION) != (reason != null)) {
            throw new IllegalArgumentException("Invalid extraction reason");
        }
        failed = List.copyOf(failed);
        if (filesDone < 0 || filesRemaining < 0) {
            throw new IllegalArgumentException("Invalid extraction file counts");
        }
    }
}
