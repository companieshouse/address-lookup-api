package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import java.util.Map;

public final class Commands {

    public static final class CommandDispatchException extends EventPublicationException {
        CommandDispatchException(String message) {
            super(message);
        }

        CommandDispatchException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    Commands() {
        // Created only by AcquisitionConfiguration. Nothing publishes EventBridge commands now.
    }

    // Keep the historical signature for the buildable retired scan module; never publish.
    @SuppressWarnings("java:S1172")
    public void sendIngestion(String action, Map<String, ?> payload) {
        throw new UnsupportedOperationException("Scan ingestion events have been retired");
    }
}
