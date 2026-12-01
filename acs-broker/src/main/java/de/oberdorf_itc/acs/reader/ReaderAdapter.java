package de.oberdorf_itc.acs.reader;

/**
 * Lifecycle surface for the physical reader integration. The concrete
 * implementation ({@link FeigSdkReaderAdapter}) is the only place that depends
 * on the FEIG SDK and its native libraries; everything else in the broker
 * programs against this interface so unit tests can exercise the flow without
 * {@code libfedm4j.so} on the path.
 */
public interface ReaderAdapter extends AutoCloseable {

    /**
     * Opens the TCP listener and begins routing reader events into the
     * {@link ReaderEventSink} supplied at construction.
     */
    void start();

    /** Stops the listener and releases native resources. */
    void stop();

    @Override
    default void close() {
        stop();
    }
}
