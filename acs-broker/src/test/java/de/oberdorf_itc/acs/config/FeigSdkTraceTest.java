package de.oberdorf_itc.acs.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class FeigSdkTraceTest {

    private final List<String> unknown = new ArrayList<>();

    private FeigSdkTrace parse(String spec) {
        return FeigSdkTrace.parse(spec, null, unknown::add);
    }

    @Test
    void emptyOrOffDisablesTrace() {
        assertEquals(FeigSdkTrace.OFF, parse(null));
        assertEquals(FeigSdkTrace.OFF, parse(""));
        assertEquals(FeigSdkTrace.OFF, parse("  "));
        assertEquals(FeigSdkTrace.OFF, parse("off"));
        assertEquals(FeigSdkTrace.OFF, parse("none"));
        assertEquals(FeigSdkTrace.OFF, parse("FALSE"));
        assertFalse(FeigSdkTrace.OFF.enabled());
        assertTrue(unknown.isEmpty());
    }

    @Test
    void allEnablesEveryChannel() {
        FeigSdkTrace t = parse("all");
        assertEquals(new FeigSdkTrace(true, true, true, true, true, null), t);
        assertEquals(t, parse("TRUE"));
    }

    @Test
    void singleTokensAreCaseInsensitiveAndSeparatorTolerant() {
        FeigSdkTrace t = parse("FEISP-Communication;fedm-trace".replace(';', ' '));
        assertTrue(t.feispCommunication());
        assertTrue(t.fedmTrace());
        assertFalse(t.feispManager());
        assertFalse(t.feispError());
        assertFalse(t.fedmError());
        assertTrue(t.feispEnabled());
        assertTrue(t.fedmEnabled());

        FeigSdkTrace u = parse("feisp-manager,feisp-error");
        assertTrue(u.feispEnabled());
        assertFalse(u.fedmEnabled());
    }

    @Test
    void unknownTokensAreReportedAndIgnored() {
        FeigSdkTrace t = parse("feisp-error, bogus");
        assertTrue(t.feispError());
        assertEquals(List.of("bogus"), unknown);

        assertEquals(FeigSdkTrace.OFF, parse("only-garbage"));
    }

    @Test
    void logPathIsKept() {
        FeigSdkTrace t = FeigSdkTrace.parse("fedm-error", "/var/log/feig", unknown::add);
        assertEquals("/var/log/feig", t.logPath());
    }
}
