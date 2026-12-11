package app.openfork.mobile;

/** Error that maps 1:1 onto a BrokerError arm of the OpenFork browser protocol. */
final class BrowserException extends Exception {
    final String tag;
    final boolean retryable;

    BrowserException(String tag, String message, boolean retryable) {
        super(message);
        this.tag = tag;
        this.retryable = retryable;
    }
}
