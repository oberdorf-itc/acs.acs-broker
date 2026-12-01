package de.oberdorf_itc.acs.reader;

import de.feig.fedm.BrmItem;
import de.feig.fedm.DiagEventItem;
import de.feig.fedm.EventType;
import de.feig.fedm.IConnectListener;
import de.feig.fedm.IReaderListener;
import de.feig.fedm.ListenerParam;
import de.feig.fedm.PeerInfo;
import de.feig.fedm.ReaderModule;
import de.feig.fedm.ReaderType;
import de.feig.fedm.RequestMode;
import de.feig.fedm.types.IntRef;
import de.oberdorf_itc.acs.config.BrokerConfig;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * FEIG SDK 7.3.0 backed implementation of {@link ReaderAdapter}.
 *
 * <p>Follows the sequence from v3-design §3:</p>
 * <pre>
 *   ReaderModule r = new ReaderModule(RequestMode.UniDirectional);
 *   r.setReaderType(ReaderType.CPR50_XX);
 *   r.brm().setSendAcknowlegdeToBrmEvent_0x22(true);
 *   r.brm().setQueueMaxItemCount(n);
 *   r.async().startNotification(this);
 *   r.startListenerThread(ListenerParam.createTcpListenerParam(...), this);
 * </pre>
 *
 * <p>The SDK's notification callback ({@link #onNewRequest()}) runs on an SDK
 * thread and must be short and reentrant. We only drain the SDK queues and
 * submit copied payloads to the supplied {@link Executor}, so all downstream
 * work (LDAP/MQTT) happens on broker-controlled threads.</p>
 *
 * <p>This class references the FEIG SDK types directly. It is kept out of the
 * unit test path; {@link ReaderAdapter}'s interface is enough for tests of the
 * handler, watchdog, and message server.</p>
 */
public final class FeigSdkReaderAdapter
        implements ReaderAdapter, IReaderListener, IConnectListener {

    private static final Logger logger = LoggerFactory.getLogger(FeigSdkReaderAdapter.class);

    private final BrokerConfig config;
    private final ReaderEventSink sink;
    private final Executor executor;

    private final AtomicReference<String> currentReaderIp = new AtomicReference<>();
    private volatile ReaderModule reader;
    private ScheduledExecutorService protocolLogDrainer;

    public FeigSdkReaderAdapter(BrokerConfig config, ReaderEventSink sink, Executor executor) {
        this.config = config;
        this.sink = sink;
        this.executor = executor;
    }

    @Override
    public synchronized void start() {
        if (reader != null) {
            throw new IllegalStateException("adapter already started");
        }
        logger.debug("Starting FEIG adapter: readerType=CPR50_XX, requestMode=UniDirectional, "
                        + "listener={}:{}, tcpKeepalive={}, notifyAck(0x32)={}, brmQueueMax={}, "
                        + "uidReverseBytes={}, sdkTrace={}, protocolLog={}",
                config.feigListenerAddr(), config.feigListenerPort(), config.feigTcpKeepalive(),
                config.feigNotifyAck(), config.feigBrmQueueMax(), config.feigUidReverseBytes(),
                config.feigSdkTrace().enabled(), config.feigProtocolLog());

        // The SDK trace must be configured before the first ReaderModule exists.
        FeigSdkLogging.configureTrace(config.feigSdkTrace());
        ReaderModule r = new ReaderModule(RequestMode.UniDirectional);
        if (config.feigProtocolLog()) {
            protocolLogDrainer = FeigSdkLogging.startProtocolLog(r);
        }
        int rcType = r.setReaderType(ReaderType.CPR50_XX);
        logger.trace("setReaderType(CPR50_XX) rc={}", rcType);
        r.brm().setSendAcknowlegdeToBrmEvent_0x22(config.feigNotifyAck());
        r.brm().setQueueMaxItemCount(config.feigBrmQueueMax());
        int rcNotify = r.async().startNotification(this);
        logger.debug("async().startNotification rc={}", rcNotify);

        ListenerParam param = ListenerParam.createTcpListenerParam(
                config.feigListenerPort(),
                config.feigListenerAddr(),
                config.feigTcpKeepalive());
        int rc = r.startListenerThread(param, this);
        logger.debug("startListenerThread rc={}", rc);
        if (rc != 0) {
            String err = r.lastErrorStatusText();
            FeigSdkLogging.stopProtocolLog(r, protocolLogDrainer);
            protocolLogDrainer = null;
            r.close();
            throw new IllegalStateException("startListenerThread returned " + rc + " (" + err + ")");
        }
        this.reader = r;
        logger.info("FEIG listener started on {}:{}", config.feigListenerAddr(), config.feigListenerPort());
    }

    @Override
    public synchronized void stop() {
        if (reader == null) return;
        logger.debug("Stopping FEIG adapter");
        try {
            int rcListener = reader.stopListenerThread();
            int rcNotify = reader.async().stopNotification();
            logger.debug("stopListenerThread rc={}, stopNotification rc={}", rcListener, rcNotify);
            FeigSdkLogging.stopProtocolLog(reader, protocolLogDrainer);
        } catch (RuntimeException e) {
            logger.warn("Error while stopping FEIG adapter: {}", e.getMessage());
        } finally {
            try {
                reader.close();
            } catch (Exception e) {
                logger.warn("Error while closing ReaderModule: {}", e.getMessage());
            }
            reader = null;
            protocolLogDrainer = null;
        }
    }

    // ---- IConnectListener -------------------------------------------------

    // Exceptions thrown from an SDK callback end up in native code and vanish
    // without a trace, so every callback is wrapped and logs its failures.

    @Override
    public void onConnect(PeerInfo peer) {
        logger.trace("SDK callback onConnect(peer={})", peer);
        try {
            handleConnect(peer);
        } catch (Throwable t) {
            logger.error("Unhandled error in FEIG onConnect callback", t);
        }
    }

    private void handleConnect(PeerInfo peer) {
        String ip = peer == null ? null : peer.ipAddress();
        String previous = currentReaderIp.getAndSet(ip);
        if (ip == null) {
            logger.warn("Reader connect without IP (peer={}); events of this connection cannot be dispatched",
                    peer);
            return;
        }
        logger.debug("Reader connected: {}:{}", ip, peer.port());
        if (previous != null && !previous.equals(ip)) {
            logger.debug("Reader IP switched from {} to {} without a disconnect in between", previous, ip);
        }
        executor.execute(() -> sink.onConnect(ip));
    }

    @Override
    public void onDisconnect() {
        logger.trace("SDK callback onDisconnect()");
        try {
            handleDisconnect();
        } catch (Throwable t) {
            logger.error("Unhandled error in FEIG onDisconnect callback", t);
        }
    }

    private void handleDisconnect() {
        String ip = currentReaderIp.getAndSet(null);
        if (ip == null) {
            logger.debug("Reader disconnected (no reader IP known)");
            return;
        }
        logger.debug("Reader disconnected: {}", ip);
        executor.execute(() -> sink.onDisconnect(ip));
    }

    // ---- IReaderListener --------------------------------------------------

    @Override
    public void onNewRequest() {
        logger.trace("SDK callback onNewRequest()");
        try {
            handleNewRequest();
        } catch (Throwable t) {
            logger.error("Unhandled error in FEIG onNewRequest callback", t);
        }
    }

    private void handleNewRequest() {
        ReaderModule r = reader;
        if (r == null) {
            logger.debug("onNewRequest before the listener finished starting (or after stop); "
                    + "events stay queued in the SDK until the next notification");
            return;
        }
        String ip = currentReaderIp.get();
        if (ip == null) {
            // IConnectListener should have fired first, but defend anyway: if
            // we have no IP we cannot publish anything downstream.
            logger.debug("onNewRequest without known reader IP; draining queues to avoid backpressure");
        }
        if (logger.isDebugEnabled()) {
            logger.debug("onNewRequest: reader={}, queued events={}, queued BRM items={}",
                    ip, r.async().eventCount(), r.brm().queueItemCount());
        }
        Counts counts = new Counts();
        IntRef state = new IntRef();
        EventType et;
        while ((et = r.async().popEvent(state)) != EventType.Invalid) {
            counts.events++;
            logger.trace("FEIG event popped: type={}, state=0x{}", et, Integer.toHexString(state.getValue()));
            if (state.getValue() != 0) {
                logger.warn("FEIG event {} delivered with state=0x{}", et, Integer.toHexString(state.getValue()));
            }
            switch (et) {
                case BrmEvent -> drainBrm(r, ip, counts);
                case DiagEvent -> drainDiag(r, ip, counts);
                default -> logger.warn("Ignoring unsupported FEIG event type {} from reader {} "
                        + "(only BrmEvent/0x22 and DiagEvent are handled; check reader notification config)",
                        et, ip);
            }
        }
        logger.debug("onNewRequest done: reader={}, events={}, transponders dispatched={}, "
                        + "dropped={}, invalid={}, keep-alives={}",
                ip, counts.events, counts.dispatched, counts.dropped, counts.invalid, counts.diag);
    }

    private void drainBrm(ReaderModule r, String ip, Counts counts) {
        BrmItem item;
        while ((item = r.brm().popItem()) != null) {
            if (!item.dataBlocks().isValid()) {
                counts.invalid++;
                logger.debug("BrmItem from {} without valid data blocks; skipping (UID={}, tag valid={})",
                        ip, safeUid(item), item.tag().isValid());
                continue;
            }
            String uid = item.tag().iddToHexString();
            byte[] blocks = item.dataBlocks().blocks();
            byte[] copy = blocks == null ? new byte[0] : blocks.clone();
            if (logger.isTraceEnabled()) {
                // Never dump the block contents: they hold the card hash (v3-design §9).
                logger.trace("BrmItem details: reader={}, UID={}, trType=0x{}, blockCount={}, blockSize={}, "
                                + "bytes={}, antennas={}, readerTime={}",
                        ip, uid, Integer.toHexString(item.tag().trType()),
                        item.dataBlocks().blockCount(), item.dataBlocks().blockSize(), copy.length,
                        item.antennas().isValid() ? Long.toHexString(item.antennas().antennas()) : "n/a",
                        item.dateTime().isValid() ? item.dateTime() : "n/a");
            }
            if (ip == null) {
                counts.dropped++;
                logger.warn("Dropping transponder event with UID={}: no reader IP known "
                        + "(onConnect missing or onDisconnect arrived before the notification was drained)", uid);
                continue;
            }
            counts.dispatched++;
            logger.debug("Transponder read: reader={}, UID={}, data={} bytes -> dispatching", ip, uid, copy.length);
            executor.execute(() -> sink.onTransponder(ip, uid, copy));
        }
    }

    private void drainDiag(ReaderModule r, String ip, Counts counts) {
        DiagEventItem item;
        while ((item = r.diagnostic().popItem()) != null) {
            counts.diag++;
            if (logger.isTraceEnabled()) {
                logger.trace("DiagEvent from {}: {}", ip, item.toReport());
            }
            if (ip == null) {
                logger.debug("Dropping keep-alive/diag event: no reader IP known");
                continue;
            }
            logger.debug("Keep-alive/diag event from {}", ip);
            executor.execute(() -> sink.onKeepAlive(ip));
        }
    }

    private static String safeUid(BrmItem item) {
        try {
            return item.tag().iddToHexString();
        } catch (RuntimeException e) {
            return "n/a";
        }
    }

    /** Per-notification statistics for the DEBUG summary line. */
    private static final class Counts {
        int events;
        int dispatched;
        int dropped;
        int invalid;
        int diag;
    }
}
