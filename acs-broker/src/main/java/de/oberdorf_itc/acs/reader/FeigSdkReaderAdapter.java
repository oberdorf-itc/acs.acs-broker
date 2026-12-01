package de.oberdorf_itc.acs.reader;

import de.feig.fedm.BrmItem;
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
    private ReaderModule reader;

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
        ReaderModule r = new ReaderModule(RequestMode.UniDirectional);
        r.setReaderType(ReaderType.CPR50_XX);
        r.brm().setSendAcknowlegdeToBrmEvent_0x22(config.feigNotifyAck());
        r.brm().setQueueMaxItemCount(config.feigBrmQueueMax());
        r.async().startNotification(this);

        ListenerParam param = ListenerParam.createTcpListenerParam(
                config.feigListenerPort(),
                config.feigListenerAddr(),
                config.feigTcpKeepalive());
        int rc = r.startListenerThread(param, this);
        if (rc != 0) {
            r.close();
            throw new IllegalStateException("startListenerThread returned " + rc);
        }
        this.reader = r;
        logger.info("FEIG listener started on {}:{}", config.feigListenerAddr(), config.feigListenerPort());
    }

    @Override
    public synchronized void stop() {
        if (reader == null) return;
        try {
            reader.stopListenerThread();
            reader.async().stopNotification();
        } catch (RuntimeException e) {
            logger.warn("Error while stopping FEIG adapter: {}", e.getMessage());
        } finally {
            try {
                reader.close();
            } catch (Exception e) {
                logger.warn("Error while closing ReaderModule: {}", e.getMessage());
            }
            reader = null;
        }
    }

    // ---- IConnectListener -------------------------------------------------

    @Override
    public void onConnect(PeerInfo peer) {
        String ip = peer == null ? null : peer.ipAddress();
        currentReaderIp.set(ip);
        if (ip == null) {
            logger.warn("Reader connect without IP; cannot dispatch events");
            return;
        }
        executor.execute(() -> sink.onConnect(ip));
    }

    @Override
    public void onDisconnect() {
        String ip = currentReaderIp.getAndSet(null);
        if (ip == null) return;
        executor.execute(() -> sink.onDisconnect(ip));
    }

    // ---- IReaderListener --------------------------------------------------

    @Override
    public void onNewRequest() {
        ReaderModule r = reader;
        if (r == null) return;
        String ip = currentReaderIp.get();
        if (ip == null) {
            // IConnectListener should have fired first, but defend anyway: if
            // we have no IP we cannot publish anything downstream.
            logger.debug("onNewRequest without known reader IP; draining queues to avoid backpressure");
        }
        IntRef state = new IntRef();
        EventType et;
        while ((et = r.async().popEvent(state)) != EventType.Invalid) {
            if (state.getValue() != 0) {
                logger.warn("FEIG event {} delivered with state=0x{}", et, Integer.toHexString(state.getValue()));
            }
            switch (et) {
                case BrmEvent -> drainBrm(r, ip);
                case DiagEvent -> drainDiag(r, ip);
                default -> logger.debug("Ignoring FEIG event type {}", et);
            }
        }
    }

    private void drainBrm(ReaderModule r, String ip) {
        BrmItem item;
        while ((item = r.brm().popItem()) != null) {
            if (!item.dataBlocks().isValid()) {
                logger.debug("BrmItem without valid data blocks; skipping");
                continue;
            }
            String uid = item.tag().iddToHexString();
            byte[] blocks = item.dataBlocks().blocks();
            byte[] copy = blocks == null ? new byte[0] : blocks.clone();
            final String ipSnapshot = ip;
            executor.execute(() -> {
                if (ipSnapshot == null) {
                    logger.warn("Dropping transponder event with UID={} — no reader IP known", uid);
                    return;
                }
                sink.onTransponder(ipSnapshot, uid, copy);
            });
        }
    }

    private void drainDiag(ReaderModule r, String ip) {
        while (r.diagnostic().popItem() != null) {
            final String ipSnapshot = ip;
            if (ipSnapshot == null) continue;
            executor.execute(() -> sink.onKeepAlive(ipSnapshot));
        }
    }
}
