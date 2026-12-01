package com.vanrides.vanrides.whatsapp.team;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vanrides.vanrides.whatsapp.admission.WaAdmissionStore;
import com.vanrides.vanrides.whatsapp.api.WaJson;
import com.vanrides.vanrides.whatsapp.api.WaProblem;
import com.vanrides.vanrides.whatsapp.auth.WaCrypto;
import com.vanrides.vanrides.whatsapp.auth.WaPrincipal;
import com.vanrides.vanrides.whatsapp.config.WaClock;
import com.vanrides.vanrides.whatsapp.config.WaSettings;
import com.vanrides.vanrides.whatsapp.tracking.WaApproachPolicy;
import com.vanrides.vanrides.whatsapp.transport.WaEventService;
import com.vanrides.vanrides.whatsapp.transport.WaEvolutionNormalizer;
import com.vanrides.vanrides.whatsapp.transport.WaTransportAccess;
import com.vanrides.vanrides.whatsapp.transport.WaTransportTestDatabase;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.vanrides.vanrides.whatsapp.team.WaTeamOperations.Action.ADMIT_PASSENGER;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers(disabledWithoutDocker = true)
class TeamDemoNoticeIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
        .withDatabaseName("wa_team_demo").withUsername("vanrides_test").withPassword("synthetic-team-db");
    private static final WaTransportTestDatabase DATABASE = new WaTransportTestDatabase(POSTGRES);
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");
    private static final String ENV = "synthetic-team-test", INSTANCE = "synthetic-team";
    private static final String PHONE = "+12025550101", PN = "12025550101@s.whatsapp.net";
    private static final String OTHER_PHONE = "+12025550102";
    private static final WaTeamGitHub.Actor GITHUB = new WaTeamGitHub.Actor(314, "synthetic-collaborator");
    private static final Runnable LIVE = () -> { };
    private Clock time;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private WaTeamOperations admissions;
    private WaTeamDemoOperations demo;
    private WaEventService events;
    private WaPrincipal channel;
    private UUID cohort;

    @BeforeEach
    void reset() {
        var source = DATABASE.nextDataSource();
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        time = mock(Clock.class);
        when(time.instant()).thenReturn(NOW);
        var clock = new WaClock(time);
        var settings = new WaSettings(new MockEnvironment().withProperty("vanrides.wa.enabled", "true")
            .withProperty("vanrides.wa.environment", ENV)
            .withProperty("vanrides.wa.public-base-url", "http://127.0.0.1:8080")
            .withProperty("vanrides.wa.hash-key", key((byte) 1))
            .withProperty("vanrides.wa.response-key", key((byte) 2))
            .withProperty("vanrides.wa.operator-credential", key((byte) 3))
            .withProperty("vanrides.wa.operator-expires-at", "2035-01-01T00:00:00Z"));
        var crypto = new WaCrypto(settings);
        var team = mock(WaTeamSettings.class);
        cohort = UUID.randomUUID();
        when(team.enabled()).thenReturn(true);
        when(team.instance()).thenReturn(INSTANCE);
        when(team.cohort()).thenReturn(cohort);
        when(team.strictIngress(INSTANCE)).thenReturn(true);
        var admission = new WaAdmissionStore(jdbc, crypto);
        admissions = new WaTeamOperations(jdbc, admission, team, settings, crypto, clock);
        demo = new WaTeamDemoOperations(jdbc, admission, admissions, team, settings, crypto, clock);
        events = new WaEventService(jdbc, new WaTransportAccess(jdbc, settings, clock), new WaEvolutionNormalizer(crypto),
            settings, clock, team, admission);
        jdbc.update("INSERT INTO wa.test_cohort(id,environment,synthetic) VALUES (?,?,false)", cohort, ENV);
        channel = new WaPrincipal(WaPrincipal.Kind.CHANNEL, UUID.randomUUID(), null, null, INSTANCE, null, 0, false);
        jdbc.update("""
            INSERT INTO wa.service_credential(id,principal,environment,token_hash,allowed_instance_id,created_at,expires_at)
            VALUES (?,'CHANNEL',?,?,?,?,?)
            """, channel.credentialId(), ENV, WaCrypto.digest(channel.credentialId().toString()), INSTANCE,
            Timestamp.from(NOW), Timestamp.from(NOW.plusSeconds(604800)));
    }

    @Test
    void admittedParticipantWhoWroteGetsOneQueuedNoticeAndReplayAddsNothing() {
        UUID identity = contactedParticipant();
        var request = request(PHONE);
        UUID correlation = UUID.randomUUID();
        var first = execute(GITHUB, request, correlation, LIVE);
        assertThat(first.path("status").asText()).isEqualTo("QUEUED");
        assertThat(first.path("expiresAt").asText()).isEqualTo(NOW.plusSeconds(120).toString());
        assertThat(jdbc.queryForList("""
            SELECT recipient_identity_id,purpose,policy_version,state,payload_json->>'text' AS text,expires_at
            FROM wa.message_outbox WHERE business_key=?
            """, "team-demo:" + request.id())).singleElement().satisfies(row -> {
                assertThat(row).containsEntry("recipient_identity_id", identity).containsEntry("purpose", "OPERATIONAL")
                    .containsEntry("policy_version", "team-demo-v1").containsEntry("state", "PENDING")
                    .containsEntry("text", WaApproachPolicy.MESSAGE);
            });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM wa.team_demo_notice WHERE operation_id=? AND recipient_identity_id=?",
            Long.class, request.id(), identity)).isOne();
        assertThat(jdbc.queryForList("SELECT github_actor_id,github_login,action,identity_id,correlation_id FROM wa.team_admission_operation WHERE id=?",
            request.id())).singleElement().satisfies(row -> assertThat(row).containsEntry("github_actor_id", GITHUB.id())
                .containsEntry("github_login", GITHUB.login()).containsEntry("action", "DEMO_NOTICE")
                .containsEntry("identity_id", identity).containsEntry("correlation_id", correlation));

        var replayed = demo.replay(GITHUB, request);
        assertThat(replayed.path("status").asText()).isEqualTo("ALREADY_QUEUED");
        assertThat(replayed.path("expiresAt").asText()).isEqualTo(first.path("expiresAt").asText());
        var again = execute(GITHUB, request, UUID.randomUUID(), LIVE);
        assertThat(again).isEqualTo(replayed);
        assertThat(count("wa.team_demo_notice")).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM wa.message_outbox WHERE policy_version='team-demo-v1'", Long.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM wa.team_admission_operation WHERE action='DEMO_NOTICE'", Long.class)).isOne();
    }

    @Test
    void replayWithAnotherPhoneOrActorIsAConflict() {
        contactedParticipant();
        var request = request(PHONE);
        execute(GITHUB, request, UUID.randomUUID(), LIVE);
        assertThatThrownBy(() -> demo.replay(GITHUB, new WaTeamDemoOperations.Request(OTHER_PHONE, request.id())))
            .isInstanceOfSatisfying(WaProblem.class, problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.IDEMPOTENCY_CONFLICT));
        assertThatThrownBy(() -> demo.replay(new WaTeamGitHub.Actor(200, "another"), request))
            .isInstanceOfSatisfying(WaProblem.class, problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.IDEMPOTENCY_CONFLICT));
        assertThat(count("wa.team_demo_notice")).isOne();
    }

    @Test
    void operationIdOfAnotherActionIsAConflictAndNeverQueues() {
        var admit = new WaTeamOperations.Request(PHONE, ADMIT_PASSENGER, UUID.randomUUID());
        tx.execute(status -> admissions.execute(GITHUB, admit, contact(), UUID.randomUUID(), LIVE));
        event();
        var request = new WaTeamDemoOperations.Request(PHONE, admit.id());
        assertThatThrownBy(() -> execute(GITHUB, request, UUID.randomUUID(), LIVE))
            .isInstanceOfSatisfying(WaProblem.class, problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.IDEMPOTENCY_CONFLICT));
        assertThat(count("wa.team_demo_notice")).isZero();
    }

    @Test
    void unknownParticipantIsNotFound() {
        assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE))
            .isInstanceOfSatisfying(WaProblem.class, problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.RESOURCE_NOT_ACCESSIBLE));
        assertNothingQueued();
    }

    @Test
    void knownPhoneWithoutTeamAdmissionIsNotAdmitted() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO wa.identity(id,test_cohort_id) VALUES (?,?)", id, cohort);
        jdbc.update("""
            INSERT INTO wa.identity_alias(id,identity_id,provider,instance_id,alias_type,alias_value)
            VALUES (?,?,'EVOLUTION',?,'PN',?)
            """, UUID.randomUUID(), id, INSTANCE, PN);
        assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE))
            .isInstanceOfSatisfying(WaProblem.class, problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.ACTION_NOT_ALLOWED));
        assertNothingQueued();
    }

    @Test
    void pausedConversationIsRejected() {
        UUID identity = contactedParticipant();
        jdbc.update("""
            INSERT INTO wa.conversation_state(identity_id,stage) VALUES (?,'PAUSED')
            ON CONFLICT (identity_id) DO UPDATE SET stage='PAUSED'
            """, identity);
        assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE))
            .isInstanceOfSatisfying(WaTeamProblem.class, problem -> assertThat(problem.code).isEqualTo(WaTeamProblem.Code.CONVERSATION_PAUSED));
        assertNothingQueued();
    }

    @Test
    void admittedParticipantWhoNeverWroteIsRejected() {
        tx.execute(status -> admissions.execute(GITHUB, new WaTeamOperations.Request(PHONE, ADMIT_PASSENGER, UUID.randomUUID()),
            contact(), UUID.randomUUID(), LIVE));
        assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE))
            .isInstanceOfSatisfying(WaTeamProblem.class, problem -> assertThat(problem.code).isEqualTo(WaTeamProblem.Code.PARTICIPANT_NOT_CONTACTED));
        assertNothingQueued();
    }

    @Test
    void arrivalNoticesOffOrNeverSetIsRejectedAndQueuesNothing() {
        UUID identity = contactedParticipant();
        for (String preferences : new String[] {"{\"APPROACH_MESSAGES\":false}", "{}"}) {
            profile(identity, "ACTIVE", preferences);
            assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE))
                .isInstanceOfSatisfying(WaTeamProblem.class, problem -> assertThat(problem.code).isEqualTo(WaTeamProblem.Code.APPROACH_MESSAGES_OFF));
            assertNothingQueued();
        }
    }

    @Test
    void profileThatIsNotActiveIsNotAllowed() {
        UUID identity = contactedParticipant();
        for (String status : new String[] {"ONBOARDING", "SUSPENDED", "CLOSED"}) {
            profile(identity, status, "{\"APPROACH_MESSAGES\":true}");
            assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE))
                .isInstanceOfSatisfying(WaProblem.class, problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.ACTION_NOT_ALLOWED));
            assertNothingQueued();
        }
    }

    @Test
    void contactedParticipantWithoutProfileIsNotAllowed() {
        tx.execute(status -> admissions.execute(GITHUB, new WaTeamOperations.Request(PHONE, ADMIT_PASSENGER, UUID.randomUUID()),
            contact(), UUID.randomUUID(), LIVE));
        event();
        assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE))
            .isInstanceOfSatisfying(WaProblem.class, problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.ACTION_NOT_ALLOWED));
        assertNothingQueued();
    }

    @Test
    void secondNoticeForTheSameParticipantWithinAMinuteIsRateLimitedUntilItPasses() {
        contactedParticipant();
        execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE);
        when(time.instant()).thenReturn(NOW.plusSeconds(59));
        assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE))
            .isInstanceOfSatisfying(WaProblem.class, problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.RATE_LIMITED));
        assertThat(count("wa.team_demo_notice")).isOne();
        assertThat(count("wa.message_outbox")).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM wa.team_admission_operation WHERE action='DEMO_NOTICE'", Long.class)).isOne();
        when(time.instant()).thenReturn(NOW.plusSeconds(60));
        assertThat(execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE).path("status").asText()).isEqualTo("QUEUED");
        assertThat(count("wa.team_demo_notice")).isEqualTo(2);
    }

    @Test
    void concurrentNoticesForTheSameParticipantQueueExactlyOne() throws Exception {
        contactedParticipant();
        var start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var first = concurrentNotice(pool, start);
            var second = concurrentNotice(pool, start);
            start.countDown();
            var rejected = Stream.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS))
                .filter(Objects::nonNull).toList();
            assertThat(rejected).singleElement()
                .satisfies(problem -> assertThat(problem.code()).isEqualTo(WaProblem.Code.RATE_LIMITED));
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("wa.team_demo_notice")).isOne();
        assertThat(count("wa.message_outbox")).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM wa.team_admission_operation WHERE action='DEMO_NOTICE'", Long.class)).isOne();
    }

    @Test
    void revokedBrowserSessionRollsBackTheNoticeAndItsAudit() {
        contactedParticipant();
        assertThatThrownBy(() -> execute(GITHUB, request(PHONE), UUID.randomUUID(), () -> { throw WaProblem.unauthorized(); }))
            .isInstanceOf(WaProblem.class);
        assertNothingQueued();
    }

    private Future<WaProblem> concurrentNotice(ExecutorService pool, CountDownLatch start) {
        return pool.submit(() -> {
            start.await();
            try {
                execute(GITHUB, request(PHONE), UUID.randomUUID(), LIVE);
                return null;
            } catch (WaProblem problem) {
                return problem;
            }
        });
    }

    private void assertNothingQueued() {
        assertThat(count("wa.team_demo_notice")).isZero();
        assertThat(count("wa.message_outbox")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM wa.team_admission_operation WHERE action='DEMO_NOTICE'", Long.class)).isZero();
    }

    private UUID contactedParticipant() {
        var admitted = tx.execute(status -> admissions.execute(GITHUB,
            new WaTeamOperations.Request(PHONE, ADMIT_PASSENGER, UUID.randomUUID()), contact(), UUID.randomUUID(), LIVE));
        assertThat(event().path("status").asText()).isEqualTo("PERSISTED");
        UUID identity = UUID.fromString(admitted.path("identityId").asText());
        profile(identity, "ACTIVE", "{\"APPROACH_MESSAGES\":true}");
        return identity;
    }

    private void profile(UUID identity, String status, String preferences) {
        jdbc.update("""
            INSERT INTO wa.profile(identity_id,role,status,preferences_json) VALUES (?,'PASSENGER',?,?::jsonb)
            ON CONFLICT (identity_id) DO UPDATE SET status=EXCLUDED.status,preferences_json=EXCLUDED.preferences_json
            """, identity, status, preferences);
    }

    private WaTeamDemoOperations.Request request(String phone) {
        return new WaTeamDemoOperations.Request(phone, UUID.randomUUID());
    }

    private WaTeamEvolution.Contact contact() { return new WaTeamEvolution.Contact(PN, PN, null); }

    private ObjectNode execute(WaTeamGitHub.Actor actor, WaTeamDemoOperations.Request request, UUID correlation, Runnable live) {
        return tx.execute(status -> demo.execute(actor, request, contact(), correlation, live));
    }

    private ObjectNode event() {
        ObjectNode envelope = WaJson.MAPPER.createObjectNode().put("event", "messages.upsert").put("instance", INSTANCE);
        var data = envelope.putObject("data").put("messageTimestamp", NOW.getEpochSecond());
        data.putObject("key").put("id", UUID.randomUUID().toString()).put("fromMe", false).put("remoteJid", PN);
        data.putObject("message").put("conversation", "synthetic test");
        return tx.execute(status -> events.accept(channel, envelope));
    }

    private static String key(byte value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, value);
        return WaCrypto.base64(bytes);
    }

    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class); }
}
