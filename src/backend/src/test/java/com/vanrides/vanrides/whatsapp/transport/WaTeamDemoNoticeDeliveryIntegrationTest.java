package com.vanrides.vanrides.whatsapp.transport;

import static com.vanrides.vanrides.whatsapp.transport.WaPassengerTestSupport.json;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vanrides.vanrides.whatsapp.api.WaProblem;
import com.vanrides.vanrides.whatsapp.tracking.WaApproachPolicy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Testcontainers(disabledWithoutDocker = true)
class WaTeamDemoNoticeDeliveryIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            WaTransportTestSupport.postgres("wa_team_demo_notice_delivery");
    private static final WaTransportTestDatabase DATABASE = new WaTransportTestDatabase(POSTGRES);
    private static final long GITHUB = 314;

    WaPassengerTestSupport fixture;
    UUID participant;

    @BeforeEach
    void setup() {
        fixture = new WaPassengerTestSupport(DATABASE.fixture());
        participant = fixture.passenger();
        profile("ACTIVE", true);
        fixture.conversation.pending(
                participant, json().put("conversation", "oi"), fixture.transport.clock.now());
    }

    @Test
    void demoNoticeIsAuthorizedForTheParticipantAliasWithTheApproachText() {
        UUID box = notice();
        assertEquals("OPERATIONAL", fixture.conversation.string("SELECT purpose FROM wa.message_outbox WHERE id=?", box));
        assertEquals("team-demo-v1", fixture.conversation.string("SELECT policy_version FROM wa.message_outbox WHERE id=?", box));
        var reservation = fixture.conversation.authorize(lease(box));
        assertEquals(address(), reservation.path("recipient").path("address").asText());
        assertEquals(WaApproachPolicy.MESSAGE, reservation.path("content").path("text").asText());
    }

    @Test
    void aPausedConversationCancelsALeasedDemoNoticeAtAuthorization() {
        UUID box = notice();
        var lease = lease(box);
        fixture.transport.jdbc.update(
                "INSERT INTO wa.conversation_state(identity_id,stage) VALUES (?,'PAUSED')"
                        + " ON CONFLICT (identity_id) DO UPDATE SET stage='PAUSED'",
                participant);
        var decision =
                fixture.conversation.outbox.authorize(
                        fixture.conversation.delivery,
                        box,
                        json().put("leaseToken", lease.path("leaseToken").asText()));
        assertEquals(WaProblem.Code.ACTION_NOT_ALLOWED, decision.error());
        assertEquals("CANCELED", state(box));
        assertEquals(
                0,
                fixture.conversation.number(
                        "SELECT count(*) FROM wa.message_attempt WHERE outbox_id=?", box));
    }

    @Test
    void aPausedConversationIsNotClaimed() {
        UUID box = notice();
        fixture.transport.jdbc.update(
                "INSERT INTO wa.conversation_state(identity_id,stage) VALUES (?,'PAUSED')"
                        + " ON CONFLICT (identity_id) DO UPDATE SET stage='PAUSED'",
                participant);
        assertEquals(0, fixture.conversation.outboxClaim().path("items").size());
        assertEquals("CANCELED", state(box));
    }

    @Test
    void turningArrivalNoticesOffAfterQueuingCancelsAtClaim() {
        UUID box = notice();
        profile("ACTIVE", false);
        assertEquals(0, fixture.conversation.outboxClaim().path("items").size());
        assertEquals("CANCELED", state(box));
    }

    @Test
    void turningArrivalNoticesOffAfterLeaseCancelsAtAuthorization() {
        UUID box = notice();
        var lease = lease(box);
        profile("ACTIVE", false);
        var decision =
                fixture.conversation.outbox.authorize(
                        fixture.conversation.delivery,
                        box,
                        json().put("leaseToken", lease.path("leaseToken").asText()));
        assertEquals(WaProblem.Code.ACTION_NOT_ALLOWED, decision.error());
        assertEquals("CANCELED", state(box));
        assertEquals(
                0,
                fixture.conversation.number(
                        "SELECT count(*) FROM wa.message_attempt WHERE outbox_id=?", box));
    }

    @Test
    void aProfileThatIsNoLongerActiveIsNotClaimed() {
        UUID box = notice();
        profile("SUSPENDED", true);
        assertEquals(0, fixture.conversation.outboxClaim().path("items").size());
        assertEquals("CANCELED", state(box));
    }

    private void profile(String status, boolean approachMessages) {
        fixture.transport.jdbc.update(
                """
                INSERT INTO wa.profile(identity_id,role,status,preferences_json)
                VALUES (?,'PASSENGER',?,?::jsonb)
                ON CONFLICT (identity_id) DO UPDATE
                  SET status=EXCLUDED.status,preferences_json=EXCLUDED.preferences_json
                """,
                participant,
                status,
                "{\"APPROACH_MESSAGES\":" + approachMessages + "}");
    }

    private UUID notice() {
        UUID operation = UUID.randomUUID();
        Instant now = fixture.transport.clock.now();
        fixture.transport.transaction.executeWithoutResult(
                status -> {
                    fixture.transport.jdbc.update(
                            """
                            INSERT INTO wa.team_admission_operation(id,github_actor_id,github_login,action,request_fingerprint,
                              identity_id,correlation_id,created_at) VALUES (?,?,'synthetic-collaborator','DEMO_NOTICE',?,?,?,?)
                            """,
                            operation,
                            GITHUB,
                            "0".repeat(64),
                            participant,
                            UUID.randomUUID(),
                            Timestamp.from(now));
                    assertEquals(
                            WaTeamDemoNotices.Result.QUEUED,
                            WaTeamDemoNotices.save(
                                    fixture.transport.jdbc,
                                    operation,
                                    participant,
                                    fixture.transport.settings.environment(),
                                    WaTransportTestSupport.INSTANCE,
                                    now));
                });
        return fixture.transport.jdbc.queryForObject(
                "SELECT id FROM wa.message_outbox WHERE business_key=?",
                UUID.class,
                "team-demo:" + operation);
    }

    private ObjectNode lease(UUID box) {
        for (var item : fixture.conversation.outboxClaim().path("items")) {
            if (item.path("outboxId").asText().equals(box.toString())) {
                return (ObjectNode) item;
            }
        }
        throw new AssertionError("Expected team demo notice lease");
    }

    private String state(UUID box) {
        return fixture.conversation.string("SELECT state FROM wa.message_outbox WHERE id=?", box);
    }

    private String address() {
        return fixture.conversation.string(
                "SELECT alias_value FROM wa.identity_alias WHERE identity_id=?", participant);
    }
}
