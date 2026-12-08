package uk.gov.companieshouse.addresslookup.lambda.extraction;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import java.util.Map;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ExtractionFailureException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.TransientExtractionException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionComponent;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionResult;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.AcquisitionApplication;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

public final class Handler implements RequestHandler<Map<String, Object>, ExtractionResult> {
    private static final Logger LOG = LoggerFactory.getLogger(Handler.class.getName());

    private final ExtractionComponent service =
            AcquisitionApplication.start(ExtractionComponent.class);

    public ExtractionResult handleRequest(Map<String, Object> event, Context context) {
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
