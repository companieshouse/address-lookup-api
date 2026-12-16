package uk.gov.companieshouse.addresslookup.lambda.extraction;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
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
        Map<String, Object> event = parseEvent(input, context);
        JSON.writeValue(output, extract(event, context));
    }

    private Map<String, Object> parseEvent(InputStream input, Context context) throws IOException {
        Map<String, Object> event;
        try {
            event = JSON.readValue(input, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw classifyAndLog(new IllegalArgumentException("Invalid extraction request", e), context);
        }
        if (event == null) {
            throw classifyAndLog(new IllegalArgumentException("Invalid extraction request"), context);
        }
        return event;
    }

    private ExtractionResult extract(Map<String, Object> event, Context context) {
        try {
            return service.extract(event, context);
        } catch (Exception e) {
            throw classifyAndLog(e, context);
        }
    }

    private ExtractionFailureException classifyAndLog(Exception e, Context context) {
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
        return failure;
    }
}
