package com.vanrides.vanrides.whatsapp.team;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vanrides.vanrides.whatsapp.admission.WaAdmissionStore;
import com.vanrides.vanrides.whatsapp.api.WaJson;
import com.vanrides.vanrides.whatsapp.api.WaProblem;
import com.vanrides.vanrides.whatsapp.auth.WaCrypto;
import com.vanrides.vanrides.whatsapp.config.WaClock;
import com.vanrides.vanrides.whatsapp.config.WaSettings;
import com.vanrides.vanrides.whatsapp.transport.WaEventService;
import com.vanrides.vanrides.whatsapp.transport.WaTeamDemoNotices;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.vanrides.vanrides.whatsapp.team.WaTeamProblem.Code.*;

@Service
class WaTeamDemoOperations {
    private static final String ACTION = "DEMO_NOTICE";
    record Request(String phone, UUID id) {
        @Override public String toString() { return "WaTeamDemoOperation[" + id + "]"; }
    }
    private record Receipt(long actor, String fingerprint, String action) { }

    private final JdbcTemplate jdbc;
    private final WaAdmissionStore store;
    private final WaTeamOperations admissions;
    private final WaTeamSettings team;
    private final WaSettings settings;
    private final WaCrypto crypto;
    private final WaClock clock;

    WaTeamDemoOperations(JdbcTemplate jdbc, WaAdmissionStore store, WaTeamOperations admissions, WaTeamSettings team,
                         WaSettings settings, WaCrypto crypto, WaClock clock) {
        this.jdbc = jdbc;
        this.store = store;
        this.admissions = admissions;
        this.team = team;
        this.settings = settings;
        this.crypto = crypto;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public ObjectNode replay(WaTeamGitHub.Actor actor, Request request) {
        requireCohort(false);
        return replay(actor, request, receipt(request.id()));
    }

    @Transactional
    public ObjectNode execute(WaTeamGitHub.Actor actor, Request request, WaTeamEvolution.Contact contact,
                              UUID correlation, Runnable assertSessionLive) {
        requireCohort(true);
        jdbc.query("SELECT pg_advisory_xact_lock(?)", (rs, i) -> 0,
            WaEventService.lockKey("TEAM_OPERATION", team.instance(), request.id().toString()));
        ObjectNode prior = replay(actor, request, receipt(request.id()));
        if (prior != null) {
            assertSessionLive.run();
            return prior;
        }
        UUID identity = admissions.findIdentity(contact, true);
        if (identity == null) throw WaProblem.missing();
        store.profile(identity, true);
        admissions.requireIdentity(identity, true);
        if (!store.teamAdmitted(identity)) throw WaProblem.denied();
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        jdbc.update("""
            INSERT INTO wa.team_admission_operation(id,github_actor_id,github_login,action,request_fingerprint,
                identity_id,correlation_id,created_at) VALUES (?,?,?,?,?,?,?,?)
            """, request.id(), actor.id(), actor.login(), ACTION, fingerprint(request), identity, correlation, Timestamp.from(now));
        jdbc.query("SELECT pg_advisory_xact_lock(?)", (rs, i) -> 0,
            WaEventService.lockKey("TEAM_DEMO", team.instance(), identity.toString()));
        require(WaTeamDemoNotices.save(jdbc, request.id(), identity, settings.environment(), team.instance(), now));
        ObjectNode result = result("QUEUED", WaTeamDemoNotices.expiresAt(jdbc, request.id()));
        assertSessionLive.run();
        return result;
    }

    private static void require(WaTeamDemoNotices.Result saved) {
        switch (saved) {
            case NOT_ACTIVE -> throw WaProblem.denied();
            case APPROACH_OFF -> throw new WaTeamProblem(APPROACH_MESSAGES_OFF);
            case PAUSED -> throw new WaTeamProblem(CONVERSATION_PAUSED);
            case NOT_CONTACTED -> throw new WaTeamProblem(PARTICIPANT_NOT_CONTACTED);
            case COOLDOWN -> throw new WaProblem(WaProblem.Code.RATE_LIMITED);
            case QUEUED -> { }
        }
    }

    private void requireCohort(boolean lock) {
        admissions.requireReady();
        store.requireCohort(settings.environment(), team.cohort(), lock);
    }

    private ObjectNode replay(WaTeamGitHub.Actor actor, Request request, Receipt receipt) {
        if (receipt == null) return null;
        if (receipt.actor() != actor.id() || !ACTION.equals(receipt.action()) || !WaCrypto.same(receipt.fingerprint(), fingerprint(request)))
            throw new WaProblem(WaProblem.Code.IDEMPOTENCY_CONFLICT);
        return result("ALREADY_QUEUED", WaTeamDemoNotices.expiresAt(jdbc, request.id()));
    }

    private static ObjectNode result(String status, Instant expires) {
        return WaJson.MAPPER.createObjectNode().put("status", status).put("expiresAt", expires.toString());
    }

    private Receipt receipt(UUID id) {
        return jdbc.query("""
            SELECT github_actor_id,request_fingerprint,action FROM wa.team_admission_operation WHERE id=?
            """, (rs, row) -> new Receipt(rs.getLong(1), rs.getString(2), rs.getString(3)), id).stream().findFirst().orElse(null);
    }

    private String fingerprint(Request request) {
        return crypto.secretHash("team-demo-request-v1", settings.environment() + "\0" + team.cohort() + "\0"
            + team.instance() + "\0" + ACTION + "\0" + request.phone());
    }
}
