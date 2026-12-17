package uk.gov.companieshouse.addresslookup.dboperation.fullload;

/**
 * Names one FULL load unit. The import phase is prepare, one import per dataset, then the
 * completeness check; the index phase is one build per index definition, then recording the release.
 */
sealed interface UnitId {

    /** The name in the response, such as {@code import:add_gb_builtaddress}. */
    String wireName();

    sealed interface ImportUnit extends UnitId {}

    sealed interface IndexUnit extends UnitId {}

    record Prepare() implements ImportUnit {
        @Override
        public String wireName() {
            return "prepare";
        }
    }

    record ImportDataset(String dataset) implements ImportUnit {
        @Override
        public String wireName() {
            return "import:" + dataset;
        }
    }

    record Check() implements ImportUnit {
        @Override
        public String wireName() {
            return "check";
        }
    }

    record BuildIndex(String index) implements IndexUnit {
        @Override
        public String wireName() {
            return "index:" + index;
        }
    }

    record RecordRelease() implements IndexUnit {
        @Override
        public String wireName() {
            return "record-release";
        }
    }
}
