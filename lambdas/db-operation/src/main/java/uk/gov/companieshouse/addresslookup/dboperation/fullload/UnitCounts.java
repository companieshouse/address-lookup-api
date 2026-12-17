package uk.gov.companieshouse.addresslookup.dboperation.fullload;

/** How many units are done and how many remain. */
record UnitCounts(int done, int remaining) {

    /** The counts once one more unit has run. */
    UnitCounts ran() {
        return new UnitCounts(done + 1, remaining - 1);
    }

    UnitCounts plus(UnitCounts other) {
        return new UnitCounts(done + other.done, remaining + other.remaining);
    }
}
