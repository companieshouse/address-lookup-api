package uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint;

import java.io.IOException;
import java.util.Set;

/** Durable record of which ZIP members have been processed. */
public interface MemberCheckpoint {
    Member completed(String name);

    boolean recovering(String name);

    void markRecovering(String name, Member member) throws IOException;

    void save(String name, Member member) throws IOException;

    Set<String> names();
}
