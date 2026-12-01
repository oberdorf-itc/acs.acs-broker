package de.oberdorf_itc.acs.config;

import java.util.Locale;
import java.util.function.Consumer;

/**
 * Which internal trace channels of the FEIG SDK should be switched on
 * (see {@code de.feig.fedm.TraceLogManager} / {@code TraceLogParameter}).
 *
 * <p>Built from {@code FEIG_SDK_TRACE}, a comma- or space-separated list of
 * the tokens below. Empty, {@code off}, {@code none} or {@code false} keep the
 * trace disabled; {@code all} or {@code true} enable every channel.</p>
 *
 * <ul>
 *   <li>{@code feisp-communication} – raw protocol frames on the wire</li>
 *   <li>{@code feisp-manager} – connection / listener management</li>
 *   <li>{@code feisp-error} – errors of the communication layer</li>
 *   <li>{@code fedm-trace} – SDK function calls (FEDM layer)</li>
 *   <li>{@code fedm-error} – errors of the FEDM layer</li>
 * </ul>
 *
 * @param logPath value of {@code FEIG_SDK_TRACE_PATH}; when set the SDK writes
 *                its trace there instead of to the console (stdout)
 */
public record FeigSdkTrace(
        boolean feispCommunication,
        boolean feispManager,
        boolean feispError,
        boolean fedmTrace,
        boolean fedmError,
        String logPath
) {

    public static final FeigSdkTrace OFF = new FeigSdkTrace(false, false, false, false, false, null);

    public boolean enabled() {
        return feispEnabled() || fedmEnabled();
    }

    public boolean feispEnabled() {
        return feispCommunication || feispManager || feispError;
    }

    public boolean fedmEnabled() {
        return fedmTrace || fedmError;
    }

    /**
     * Parses a {@code FEIG_SDK_TRACE} value.
     *
     * @param spec          the raw value (may be {@code null})
     * @param logPath       optional trace target path, {@code null} = console
     * @param unknownTokens receives every token that is not recognised
     */
    public static FeigSdkTrace parse(String spec, String logPath, Consumer<String> unknownTokens) {
        if (spec == null || spec.isBlank()) {
            return OFF;
        }
        boolean comm = false, mgr = false, feispErr = false, fedm = false, fedmErr = false;
        for (String raw : spec.split("[,\\s]+")) {
            String token = raw.trim().toLowerCase(Locale.ROOT);
            switch (token) {
                case "" , "off", "none", "false" -> { }
                case "all", "true" -> { comm = mgr = feispErr = fedm = fedmErr = true; }
                case "feisp-communication" -> comm = true;
                case "feisp-manager" -> mgr = true;
                case "feisp-error" -> feispErr = true;
                case "fedm-trace" -> fedm = true;
                case "fedm-error" -> fedmErr = true;
                default -> unknownTokens.accept(raw);
            }
        }
        FeigSdkTrace t = new FeigSdkTrace(comm, mgr, feispErr, fedm, fedmErr, logPath);
        return t.enabled() ? t : OFF;
    }
}
