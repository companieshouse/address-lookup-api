package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

/** What a collapsed COU row does to the active table. */
public enum Operation {
    DELETE,
    UPSERT
}
