package de.oberdorf_itc.acs.domain;

import de.oberdorf_itc.acs.model.StatusEvent;
import java.util.List;

/**
 * Outcome of the access decision pipeline (v3-design §6). Carries everything
 * the caller needs to:
 * <ul>
 *   <li>decide the {@code status} field of the MQTT AccessEvent,</li>
 *   <li>derive its {@code entrypoint_location}, {@code user_id}, {@code user_dn}
 *       and {@code user_display_name} fields (each may be {@code null} if the
 *       lookup never reached that step),</li>
 *   <li>set the {@code notification} field per D8,</li>
 *   <li>publish zero or more StatusEvents the pipeline collected along the way
 *       (missing role/rule, malformed pair, parse errors).</li>
 * </ul>
 *
 * <p>The {@link ReasonCode} is deliberately not part of the AccessEvent (schema
 * forbids extra properties) but is kept here for logging and metrics labels.</p>
 */
public record AccessDecision(
        boolean granted,
        ReasonCode reasonCode,
        boolean notification,
        String entryPointLocation,
        String transponderUid,
        String userId,
        String userDn,
        String userDisplayName,
        List<StatusEvent> statusEvents) {

    public AccessDecision {
        statusEvents = statusEvents == null ? List.of() : List.copyOf(statusEvents);
    }
}
