package de.oberdorf_itc.acs.reader;

/**
 * Callback surface the FEIG adapter uses to deliver reader events to the rest
 * of the broker. All methods are invoked on a worker thread (never the SDK
 * notification thread) and must not throw — implementations are expected to
 * handle their own errors.
 */
public interface ReaderEventSink {

    /** Called once per TCP connection from a reader. */
    void onConnect(String readerIp);

    /** Called when the reader disconnects, including unexpected drops. */
    void onDisconnect(String readerIp);

    /** Called for every {@code DiagEvent} / keep-alive the reader emits. */
    void onKeepAlive(String readerIp);

    /**
     * Called for every {@code BrmItem} the reader delivers. {@code cardData} is
     * a copy of the SDK's data block buffer and may contain trailing padding;
     * the handler is expected to feed it through {@link
     * de.oberdorf_itc.acs.domain.CardData#parse(byte[])}.
     */
    void onTransponder(String readerIp, String rawUid, byte[] cardData);
}
