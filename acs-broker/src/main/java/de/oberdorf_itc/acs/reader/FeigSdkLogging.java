package de.oberdorf_itc.acs.reader;

import de.feig.fedm.AppLoggingParam;
import de.feig.fedm.ReaderModule;
import de.feig.fedm.TraceLogManager;
import de.feig.fedm.TraceLogParameter;
import de.oberdorf_itc.acs.config.FeigSdkTrace;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Switches on the FEIG SDK's own logging facilities.
 *
 * <ul>
 *   <li><b>SDK trace</b> ({@code FEIG_SDK_TRACE}): {@link TraceLogManager}.
 *       Written by the native library itself to stdout or to
 *       {@code FEIG_SDK_TRACE_PATH}; it does not pass through log4j. Must be
 *       configured before the first {@link ReaderModule} is created and can
 *       not be changed afterwards.</li>
 *   <li><b>Protocol log</b> ({@code FEIG_PROTOCOL_LOG}): the
 *       {@code ReaderModule.log()} queue logger. Its entries are drained
 *       periodically and forwarded to the SLF4J logger
 *       {@value #PROTOCOL_LOGGER} at INFO level.</li>
 * </ul>
 *
 * <p>The FEIG manual advises against enabling either one in normal
 * production operation because of the performance impact.</p>
 */
final class FeigSdkLogging {

    static final String PROTOCOL_LOGGER = "de.oberdorf_itc.acs.reader.FeigProtocol";

    private static final Logger logger = LoggerFactory.getLogger(FeigSdkLogging.class);
    private static final Logger protocolLogger = LoggerFactory.getLogger(PROTOCOL_LOGGER);
    private static final AtomicBoolean traceConfigured = new AtomicBoolean();
    private static final long DRAIN_INTERVAL_MS = 200;

    private FeigSdkLogging() {}

    /**
     * Applies the SDK trace settings. Has to run before the first
     * {@code new ReaderModule(...)}; later calls are ignored.
     */
    static void configureTrace(FeigSdkTrace trace) {
        if (!trace.enabled()) {
            logger.debug("FEIG SDK trace disabled (FEIG_SDK_TRACE not set)");
            return;
        }
        if (!traceConfigured.compareAndSet(false, true)) {
            logger.debug("FEIG SDK trace already configured; ignoring repeated call");
            return;
        }
        TraceLogParameter p = new TraceLogParameter();
        if (trace.logPath() != null) {
            p.setLogToFile(trace.logPath());
        } else {
            p.setLogToConsole();
        }
        if (trace.feispEnabled()) {
            p.setLogFeisp(trace.feispCommunication(), trace.feispManager(), trace.feispError());
        }
        if (trace.fedmEnabled()) {
            p.setLogFedm(trace.fedmTrace(), trace.fedmError());
        }
        TraceLogManager.setParameter(p);
        logger.warn("FEIG SDK trace enabled (feisp-communication={}, feisp-manager={}, feisp-error={}, "
                        + "fedm-trace={}, fedm-error={}) -> {}. Debugging only, affects performance.",
                trace.feispCommunication(), trace.feispManager(), trace.feispError(),
                trace.fedmTrace(), trace.fedmError(),
                trace.logPath() != null ? trace.logPath() : "stdout");
    }

    /**
     * Starts the SDK protocol logger for {@code reader} and a daemon thread
     * that forwards its queue to SLF4J.
     *
     * @return the drain scheduler, to be passed to {@link #stopProtocolLog},
     *         or {@code null} if protocol logging could not be started
     */
    static ScheduledExecutorService startProtocolLog(ReaderModule reader) {
        int rc = reader.log().startLogging(AppLoggingParam.createQueueLogger());
        if (rc != 0) {
            logger.warn("FEIG protocol log could not be started: rc={} ({})", rc, reader.lastErrorStatusText());
            return null;
        }
        ScheduledExecutorService drainer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "feig-protocol-log");
            t.setDaemon(true);
            return t;
        });
        drainer.scheduleWithFixedDelay(() -> drain(reader),
                DRAIN_INTERVAL_MS, DRAIN_INTERVAL_MS, TimeUnit.MILLISECONDS);
        logger.warn("FEIG protocol log enabled -> logger '{}'. Debugging only, affects performance.",
                PROTOCOL_LOGGER);
        return drainer;
    }

    /** Stops the drain thread, flushes remaining entries and stops the SDK logger. */
    static void stopProtocolLog(ReaderModule reader, ScheduledExecutorService drainer) {
        if (drainer == null) return;
        drainer.shutdown();
        try {
            if (!drainer.awaitTermination(1, TimeUnit.SECONDS)) {
                drainer.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        drain(reader);
        try {
            reader.log().stopLogging();
        } catch (RuntimeException e) {
            logger.warn("Error while stopping FEIG protocol log: {}", e.getMessage());
        }
    }

    private static void drain(ReaderModule reader) {
        try {
            String line;
            while ((line = reader.log().popItem()) != null && !line.isEmpty()) {
                protocolLogger.info(line);
            }
        } catch (RuntimeException e) {
            // Never let an exception kill the scheduled task silently.
            logger.warn("Error while draining FEIG protocol log: {}", e.getMessage());
        }
    }
}
