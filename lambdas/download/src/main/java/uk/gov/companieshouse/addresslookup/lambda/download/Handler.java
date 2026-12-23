package uk.gov.companieshouse.addresslookup.lambda.download;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import java.util.Map;
import org.springframework.context.ApplicationContext;
import uk.gov.companieshouse.addresslookup.lambda.download.discovery.DiscoveryService;
import uk.gov.companieshouse.addresslookup.lambda.download.discovery.DownloadPlan;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.download.transfer.DownloadService;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.AcquisitionApplication;
import uk.gov.companieshouse.release.model.ReleaseManifest;

/**
 * Lambda entry point: discovers the version, then downloads it. Every run returns a JSON result
 * (ALS-147). A failure does not fail the Lambda; {@link FailedRunReporter} turns it into an
 * IN_PROGRESS or NEEDS_ATTENTION result and an ERROR log with a reason code.
 */
public final class Handler implements RequestHandler<Map<String, Object>, DownloadResponse> {
    private final ApplicationContext spring = AcquisitionApplication.startContext();
    private final DiscoveryService discoveryService = spring.getBean(DiscoveryService.class);
    private final DownloadService downloadService = spring.getBean(DownloadService.class);
    private final FailedRunReporter failedRunReporter = new FailedRunReporter(discoveryService::feed);

    @Override
    public DownloadResponse handleRequest(Map<String, Object> request, Context context) {
        ReleaseManifest manifest = null;
        try {
            DownloadPlan downloadPlan = discoveryService.discover(request);
            manifest = downloadPlan.manifest();
            return downloadService.download(downloadPlan, context);
        } catch (Exception failure) {
            return failedRunReporter.report(request, manifest, failure);
        }
    }
}
