package com.vanrides.vanrides.whatsapp.transport;

import com.vanrides.vanrides.whatsapp.api.WaJson;
import com.vanrides.vanrides.whatsapp.config.WaSettings;
import com.vanrides.vanrides.whatsapp.tracking.WaApproachPolicy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class WaTeamDemoNotices implements WaRoutedNotice {
    public static final String POLICY = "team-demo-v1";
    public static final long COOLDOWN_SECONDS = 60;
    public enum Result { OK, QUEUED, PAUSED, NOT_CONTACTED, APPROACH_OFF, NOT_ACTIVE, COOLDOWN }
    static final String ELIGIBLE = """
        (o.purpose='OPERATIONAL' AND o.policy_version='team-demo-v1' AND o.command_id IS NULL AND EXISTS (
          SELECT 1 FROM wa.team_demo_notice n WHERE n.outbox_id=o.id AND n.recipient_identity_id=o.recipient_identity_id
            AND n.instance_id=delivery_scope.instance_id AND n.environment=delivery_scope.environment))
        """;

    private final JdbcTemplate jdbc;
    private final WaSettings settings;

    WaTeamDemoNotices(JdbcTemplate jdbc, WaSettings settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    public static Result save(JdbcTemplate jdbc, UUID operation, UUID identity,
                              String environment, String instance, Instant now) {
        UUID source = WaDriverAttendanceNotices.latestSource(jdbc, identity, instance);
        if (source == null) return Result.NOT_CONTACTED;
        Result eligibility = eligibility(jdbc, identity, true);
        if (eligibility != Result.OK) return eligibility;
        if (coolingDown(jdbc, identity, now)) return Result.COOLDOWN;
        UUID outbox = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO wa.message_outbox(id,recipient_identity_id,purpose,business_key,policy_version,
              payload_kind,payload_json,not_before,expires_at,created_at)
            VALUES (?,?,'OPERATIONAL',?,?,'TEXT',?::jsonb,?,?,?)
            """, outbox, identity, "team-demo:" + operation, POLICY,
            WaJson.write(Map.of("type", "TEXT", "text", WaApproachPolicy.MESSAGE, "referenceTime", now.toString())),
            Timestamp.from(now), Timestamp.from(now.plusSeconds(120)), Timestamp.from(now));
        jdbc.update("""
            INSERT INTO wa.team_demo_notice(outbox_id,operation_id,recipient_identity_id,recipient_source_event_id,
              environment,instance_id,created_at)
            VALUES (?,?,?,?,?,?,?)
            """, outbox, operation, identity, source, environment, instance, Timestamp.from(now));
        return Result.QUEUED;
    }

    private static boolean coolingDown(JdbcTemplate jdbc, UUID recipient, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM wa.team_demo_notice WHERE recipient_identity_id=? AND created_at>?)
            """, Boolean.class, recipient, Timestamp.from(now.minusSeconds(COOLDOWN_SECONDS))));
    }

    public static Instant expiresAt(JdbcTemplate jdbc, UUID operation) {
        return jdbc.queryForObject("""
            SELECT o.expires_at FROM wa.message_outbox o JOIN wa.team_demo_notice n ON n.outbox_id=o.id WHERE n.operation_id=?
            """, (rs, row) -> rs.getTimestamp(1).toInstant(), operation);
    }

    @Override
    public boolean current(UUID outbox, String instance, boolean lock) {
        var notices = notice(outbox, instance);
        if (notices.size() != 1) return false;
        if (eligibility(jdbc, (UUID) notices.get(0).get("recipient_identity_id"), lock) != Result.OK) return false;
        return aliases(outbox, instance).size() == 1;
    }

    @Override
    public List<Map<String, Object>> aliases(UUID outbox, String instance) {
        var notices = notice(outbox, instance);
        if (notices.size() != 1) return List.of();
        return WaPassengerDelivery.senderAlias(jdbc, (UUID) notices.get(0).get("recipient_source_event_id"),
            (UUID) notices.get(0).get("recipient_identity_id"), instance, true);
    }

    private static Result eligibility(JdbcTemplate jdbc, UUID identity, boolean lock) {
        var profiles = jdbc.queryForList("SELECT status," + WaApproachPolicy.OPTED_IN_SQL
            + " AS opted_in FROM wa.profile WHERE identity_id=?" + (lock ? " FOR SHARE" : ""), identity);
        if (profiles.isEmpty() || !"ACTIVE".equals(profiles.get(0).get("status"))) return Result.NOT_ACTIVE;
        if (!Boolean.TRUE.equals(profiles.get(0).get("opted_in"))) return Result.APPROACH_OFF;
        if (WaPassengerDelivery.paused(jdbc, identity, lock)) return Result.PAUSED;
        return Result.OK;
    }

    private List<Map<String, Object>> notice(UUID outbox, String instance) {
        return jdbc.queryForList("SELECT * FROM wa.team_demo_notice WHERE outbox_id=? AND instance_id=? AND environment=?",
            outbox, instance, settings.environment());
    }
}
