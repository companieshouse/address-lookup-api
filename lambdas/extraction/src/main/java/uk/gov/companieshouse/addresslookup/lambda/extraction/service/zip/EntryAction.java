package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.ExtractionProperties;

/** What to do with a ZIP member, decided by its name and the dataset policy. */
enum EntryAction {
    LOAD,
    EXTRACT_ONLY,
    SKIP;

    /** Returns the action for a member name, or null when the policy does not allow the name. */
    static EntryAction of(
            String name, String dataset, ExtractionProperties.DatasetPolicy policy) {
        if (name.equals(dataset + ".csv"))
            return LOAD;
        for (String suffix : policy.extractOnly()) {
            if (name.equals(dataset + suffix + ".csv"))
                return EXTRACT_ONLY;
        }
        for (String suffix : policy.skip()) {
            if (name.equals(dataset + suffix + ".csv"))
                return SKIP;
        }
        return null;
    }
}
