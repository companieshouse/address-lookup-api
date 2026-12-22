package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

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
}
