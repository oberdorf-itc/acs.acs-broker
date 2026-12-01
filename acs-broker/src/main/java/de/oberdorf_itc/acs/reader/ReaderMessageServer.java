package de.oberdorf_itc.acs.reader;

import de.oberdorf_itc.acs.config.BrokerConfig;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lifecycle holder for the reader-side pipeline: owns the bounded
 * {@link ExecutorService} that services SDK callbacks, the
 * {@link ScheduledExecutorService} that drives the keep-alive watchdog, and
 * the {@link ReaderAdapter} itself.
 *
 * <p>Start / stop are idempotent so shutdown hooks can be fired more than
 * once without side effects.</p>
 */
public final class ReaderMessageServer implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(ReaderMessageServer.class);

    private final BrokerConfig config;
    private final KeepAliveWatchdog watchdog;
    private final ReaderAdapter adapter;

    private ThreadPoolExecutor workerPool;
    private ScheduledExecutorService scheduler;
    private boolean started;

    public ReaderMessageServer(BrokerConfig config,
                               KeepAliveWatchdog watchdog,
                               AdapterFactory adapterFactory,
                               ReaderEventSink sink) {
        this.config = config;
        this.watchdog = watchdog;
        this.workerPool = newWorkerPool();
        this.adapter = adapterFactory.create(config, sink, workerPool);
    }

    public synchronized void start() {
        if (started) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(named("acs-watchdog"));
        long period = Math.max(1, Math.min(30, config.feigKeepaliveTimeoutSeconds() / 2L));
        scheduler.scheduleAtFixedRate(this::safeTick, period, period, TimeUnit.SECONDS);
        adapter.start();
        started = true;
        logger.info("Reader message server started (watchdog period: {}s, timeout: {}s)",
                period, config.feigKeepaliveTimeoutSeconds());
    }

    public synchronized void stop() {
        if (!started) return;
        try {
            adapter.stop();
        } catch (RuntimeException e) {
            logger.warn("Error stopping reader adapter: {}", e.getMessage());
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (workerPool != null) {
            workerPool.shutdown();
            try {
                if (!workerPool.awaitTermination(5, TimeUnit.SECONDS)) {
                    workerPool.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                workerPool.shutdownNow();
            }
        }
        started = false;
    }

    @Override
    public void close() {
        stop();
    }

    private void safeTick() {
        try {
            watchdog.tick();
        } catch (RuntimeException e) {
            logger.warn("Watchdog tick failed: {}", e.getMessage());
        }
    }

    private ThreadPoolExecutor newWorkerPool() {
        int core = 2;
        int max = Math.max(core, Math.min(8, config.feigBrmQueueMax() / 32));
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                core, max,
                30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256),
                named("acs-reader"),
                new ThreadPoolExecutor.CallerRunsPolicy());
        pool.allowCoreThreadTimeOut(false);
        logger.debug("Reader worker pool: core={}, max={}, queue=256, rejection=caller-runs", core, max);
        return pool;
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** Factory abstraction so tests can inject a stub adapter without pulling
     *  in {@link FeigSdkReaderAdapter} (which requires {@code libfedm4j.so}). */
    @FunctionalInterface
    public interface AdapterFactory {
        ReaderAdapter create(BrokerConfig config, ReaderEventSink sink, java.util.concurrent.Executor executor);
    }

    /** Default factory wiring the real FEIG SDK adapter. */
    public static final AdapterFactory DEFAULT_ADAPTER_FACTORY =
            (cfg, sink, exec) -> new FeigSdkReaderAdapter(cfg, sink, exec);

    /** @return the keep-alive duration derived from configuration. */
    public static Duration keepAliveDuration(BrokerConfig config) {
        return Duration.ofSeconds(config.feigKeepaliveTimeoutSeconds());
    }
}
