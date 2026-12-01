package de.oberdorf_itc.acs.domain;

/**
 * Internal outcome of the access decision pipeline (v3-design §6).
 *
 * <p>Reason codes are kept out of the MQTT AccessEvent (schema is
 * {@code additionalProperties: false}); they are logged and emitted as
 * Prometheus labels.</p>
 */
public enum ReasonCode {
    GRANTED,
    INVALID_INPUT,
    INVALID_CARD_DATA,
    UNKNOWN_ENTRY_POINT,
    UNKNOWN_TRANSPONDER,
    TRANSPONDER_INACTIVE,
    NO_OWNER,
    OWNER_NOT_FOUND,
    USER_ID_MISMATCH,
    DATA_INCOMPLETE,
    HASH_MISMATCH,
    NO_ROLE,
    NO_MATCHING_ROLE,
    RULE_LIMITATION,
    INTERNAL_ERROR
}
