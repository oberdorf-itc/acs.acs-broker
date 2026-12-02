package de.oberdorf_itc.acs.ldap.model;

import java.util.List;

/**
 * Host-mode endpoint of a reader, read from an entry point that is assigned to
 * this broker via {@code oitcACSBrokerID} (v3-design D13). Values are passed
 * on as stored; validation happens in the reader initialization.
 *
 * @param dn                     full DN of the entry point
 * @param cn                     {@code cn} attribute
 * @param ipHostNumbers          all {@code ipHostNumber} values (multi-valued in {@code ipHost})
 * @param hostModePort           {@code oitcACSReaderHostModeTCPPort}; {@code null} if not set
 * @param communicationEncrypted {@code oitcACSReaderCommunicationEncrypted}; {@code null} if not set
 */
public record ReaderEndpoint(
        String dn,
        String cn,
        List<String> ipHostNumbers,
        Integer hostModePort,
        Boolean communicationEncrypted) {

    /** Port used when {@code oitcACSReaderHostModeTCPPort} is not set. */
    public static final int DEFAULT_HOST_MODE_PORT = 10001;

    public ReaderEndpoint {
        ipHostNumbers = ipHostNumbers == null ? List.of() : List.copyOf(ipHostNumbers);
    }
}
