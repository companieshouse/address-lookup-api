package uk.gov.companieshouse.addresslookup.lambda.extraction;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ExtractionFailureException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.TransientExtractionException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionComponent;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionResult;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.AcquisitionApplication;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

public final class Handler implements RequestStreamHandler {
    private static final Logger LOG = LoggerFactory.getLogger(Handler.class.getName());

    private final ExtractionComponent service =
            AcquisitionApplication.start(ExtractionComponent.class);

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context)
            throws IOException {
        Map<String, Object> event = JSON.readValue(input, new TypeReference<>() {});
        JSON.writeValue(output, extract(event, context));
    }

    private ExtractionResult extract(Map<String, Object> event, Context context) {
        try {
            return service.extract(event, context);
        } catch (Exception e) {
            ExtractionFailureException failure = ExtractionFailureClassifier.classify(e);
            LOG.error(
                    "Extraction invocation failed",
                    e,
                    Map.of(
                            "outcome",
                            failure instanceof TransientExtractionException
                                    ? "TRANSIENT_FAILURE"
                                    : "PERMANENT_FAILURE",
                            "request_id", String.valueOf(context.getAwsRequestId())));
            throw failure;
        }
    }
}
