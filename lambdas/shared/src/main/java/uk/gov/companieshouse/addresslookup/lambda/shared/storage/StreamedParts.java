package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import java.util.List;
import software.amazon.awssdk.services.s3.model.CompletedPart;

/** The uploaded parts of one object, with its size and hex digests. */
record StreamedParts(List<CompletedPart> parts, long bytes, String md5, String sha256) {}
