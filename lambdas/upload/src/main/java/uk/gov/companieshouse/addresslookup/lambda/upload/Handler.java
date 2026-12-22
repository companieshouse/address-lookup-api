package uk.gov.companieshouse.addresslookup.lambda.upload;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import java.util.Map;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadApplication;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.UploadService;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Invoked on a schedule after Extraction. The payload is ignored: Upload works out its own position
 * from release_history and Landing. Unexpected errors are rethrown so the Lambda error metric fires;
 * NEEDS_ATTENTION is a normal result, logged with a reason_code that a metric filter can match.
 */
public final class Handler implements RequestHandler<Map<String, Object>, UploadResult> {
    private static final Logger LOG = LoggerFactory.getLogger(Handler.class.getName());

    private final UploadService service = UploadApplication.start(UploadService.class);

    @Override
    public UploadResult handleRequest(Map<String, Object> event, Context context) {
        PeakMemory.reset();
        UploadResult result = service.run(context).withPeakHeapMb(PeakMemory.peakHeapMb());
        LOG.info(
                "upload-lambda finished",
                Map.of(
                        "status", result.status().name(),
                        "applied", String.valueOf(result.applied()),
                        "reason_code", result.reason() == null ? "none" : result.reason().name(),
                        "dataset", result.dataset() == null ? "none" : result.dataset(),
                        // Details name keys, columns and versions, never address values.
                        "detail", result.detail() == null ? "none" : result.detail(),
                        "durationMs", String.valueOf(result.durationMs()),
                        "peakHeapMb", String.valueOf(result.peakHeapMb())));
        return result;
    }
}
