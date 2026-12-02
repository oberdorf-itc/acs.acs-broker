package de.oberdorf_itc.acs.reader;

import de.feig.fedm.Connector;
import de.feig.fedm.ReaderInfo;
import de.feig.fedm.ReaderModule;
import de.feig.fedm.RequestMode;
import de.oberdorf_itc.acs.config.FeigSdkTrace;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * FEIG SDK 7.3.0 implementation of {@link ReaderHostClient}. Mirrors the
 * legacy start sequence ({@code HostModeCommunication.cpuReset}): connect,
 * {@code readReaderInfo()}, {@code softReset()}, disconnect.
 *
 * <p>{@link RequestMode#UniDirectional} selects the advanced protocol. The
 * connection is plain TCP; encrypted readers are filtered out before this
 * class is called because SDK 7.3.0 has no support for the reader's
 * encryption.</p>
 */
public final class FeigSdkReaderHostClient implements ReaderHostClient {

    private static final Logger logger = LoggerFactory.getLogger(FeigSdkReaderHostClient.class);

    private final FeigSdkTrace trace;

    public FeigSdkReaderHostClient(FeigSdkTrace trace) {
        this.trace = trace;
    }

    @Override
    public String initialize(String ip, int port, boolean cpuReset, Duration timeout) {
        // The SDK trace must be configured before the first ReaderModule exists.
        // This runs before the notification listener, so it is the first one.
        FeigSdkLogging.configureTrace(trace);
        int timeoutMs = (int) Math.min(Integer.MAX_VALUE, timeout.toMillis());

        try (ReaderModule reader = new ReaderModule(RequestMode.UniDirectional)) {
            Connector connector = Connector.createTcpConnector(ip, port);
            connector.setTcpConnectTimeout(timeoutMs);
            connector.setReceiveTimeout(timeoutMs);

            logger.debug("Host mode: connecting to reader {}:{} (timeout {} ms)", ip, port, timeoutMs);
            check(reader, reader.connect(connector), "connect", ip, port);
            try {
                check(reader, reader.readReaderInfo(), "[0x66] read reader info", ip, port);
                ReaderInfo info = reader.info();
                String description = info.readerTypeToString() + ", device ID " + info.deviceIdToHexString();
                if (logger.isDebugEnabled()) {
                    logger.debug("Host mode: reader info {}:{}:\n{}", ip, port, info.getReport());
                }
                if (cpuReset) {
                    check(reader, reader.softReset(), "[0x63] CPU reset", ip, port);
                    logger.debug("Host mode: CPU reset sent to {}:{}", ip, port);
                }
                return description;
            } finally {
                // After a CPU reset the reader may already have dropped the
                // connection; a failing disconnect is expected then.
                int rc = reader.disconnect();
                logger.debug("Host mode: disconnect {}:{} rc={}", ip, port, rc);
            }
        }
    }

    private static void check(ReaderModule reader, int rc, String step, String ip, int port) {
        logger.trace("Host mode: {} {}:{} rc={}", step, ip, port, rc);
        if (rc != 0) {
            throw new ReaderHostException(step + " failed: rc=" + rc + " (" + reader.lastErrorStatusText() + ")");
        }
    }
}
