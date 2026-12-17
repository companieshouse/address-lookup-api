package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.util.List;

/** Why an invocation stopped without running its unit, or what an expected failure was. */
record FullLoadHalt(HaltReason reason, String detail, List<String> keys) {

    /** A halt that names no Landing keys. */
    FullLoadHalt(HaltReason reason, String detail) {
        this(reason, detail, List.of());
    }

    FullLoadStatus status() {
        return reason.status();
    }
}
