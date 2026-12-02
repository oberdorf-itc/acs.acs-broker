package de.oberdorf_itc.acs.reader;

import java.time.Duration;

/**
 * Host-mode access to a single reader, limited to the startup initialization
 * of v3-design D13. All other host-mode commands belong to the FEIG Reader
 * Communication API.
 *
 * <p>The FEIG implementation ({@link FeigSdkReaderHostClient}) is the only
 * part that needs the native SDK; tests use a fake.</p>
 */
@FunctionalInterface
public interface ReaderHostClient {

    /**
     * Connects to the reader, reads the reader info ([0x66]), optionally sends
     * a CPU reset ([0x63]) and disconnects again. Runs completely on the
     * calling thread, as the SDK requires.
     *
     * @param ip       reader IPv4 address
     * @param port     host-mode TCP port
     * @param cpuReset {@code true} to send [0x63] after reading the info
     * @param timeout  TCP connect and receive timeout
     * @return short reader description for the log (type, device ID)
     * @throws ReaderHostException if a step fails
     */
    String initialize(String ip, int port, boolean cpuReset, Duration timeout);

    /** A host-mode step failed. The message names the step and the SDK error. */
    final class ReaderHostException extends RuntimeException {
        public ReaderHostException(String message) {
            super(message);
        }
    }
}
