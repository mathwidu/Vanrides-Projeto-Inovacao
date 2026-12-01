package com.vanrides.vanrides.whatsapp.team;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vanrides.vanrides.whatsapp.api.WaJson;
import com.vanrides.vanrides.whatsapp.api.WaProblem;
import com.vanrides.vanrides.whatsapp.config.WaClock;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WaTeamDemoControllerTest {
    private static final String PHONE = "+5551999999999";
    private final WaTeamGitHub github = mock(WaTeamGitHub.class);
    private final WaTeamSessions sessions = new WaTeamSessions(github,
        new WaClock(Clock.fixed(Instant.parse("2030-01-01T12:00:00Z"), ZoneOffset.UTC)));
    private final WaTeamEvolutionTestSupport provider = new WaTeamEvolutionTestSupport("synthetic-team", true,
        "5551999999999", "5551999999999@s.whatsapp.net");
    private final WaTeamDemoOperations demo = mock(WaTeamDemoOperations.class);
    private final WaTeamController controller = new WaTeamController(sessions, provider.evolution(), null, null, demo);
    private final WaTeamSessions.Session session;
    private final String cookie;

    WaTeamDemoControllerTest() {
        String[] state = new String[1];
        when(github.login(anyString(), anyString())).thenAnswer(call -> {
            state[0] = call.getArgument(0);
            return "https://github.com/login/oauth/authorize";
        });
        var token = new WaTeamGitHub.Token("synthetic-token", 300);
        when(github.exchange(eq("synthetic-code"), anyString())).thenReturn(token);
        when(github.actor(token)).thenReturn(new WaTeamGitHub.Actor(999, "synthetic-team"));
        var login = sessions.begin(null);
        cookie = sessions.finish(login.cookie, state[0], "synthetic-code", null);
        session = sessions.require(cookie, null, false);
    }

    @Test
    void priorOperationIsReplayedWithoutAskingTheProvider() {
        UUID id = UUID.randomUUID();
        ObjectNode receipt = WaJson.MAPPER.createObjectNode().put("status", "ALREADY_QUEUED");
        when(demo.replay(eq(session.actor), argThat(value -> value != null && value.id().equals(id) && PHONE.equals(value.phone()))))
            .thenReturn(receipt);
        assertThat(controller.demoNotice(request(body(id)))).isSameAs(receipt);
        provider.assertLookupCount(0);
        verify(demo, never()).execute(any(), any(), any(), any(), any());
    }

    @Test
    void newOperationReachesDomainWithTheVerifiedContact() {
        UUID id = UUID.randomUUID();
        ObjectNode queued = WaJson.MAPPER.createObjectNode().put("status", "QUEUED");
        when(demo.execute(eq(session.actor), argThat(value -> value.id().equals(id)),
            argThat(contact -> contact.pn.equals("5551999999999@s.whatsapp.net")), any(), any())).thenReturn(queued);
        assertThat(controller.demoNotice(request(body(id)))).isSameAs(queued);
        provider.assertLookupCount(1);
    }

    @Test
    void malformedBodiesAreRejectedBeforeDomainAndProvider() {
        for (ObjectNode data : new ObjectNode[] {
            body(UUID.randomUUID()).put("action", "DEMO_NOTICE"),
            body(UUID.randomUUID()).put("extra", true),
            body(UUID.randomUUID()).put("phoneNumber", "5551999999999"),
            body(UUID.randomUUID()).put("phoneNumber", "+1"),
            body(UUID.randomUUID()).put("operationId", "invalid"),
            body(UUID.randomUUID()).put("operationId", "00000000-0000-1000-8000-000000000000"),
            body(UUID.randomUUID()).putNull("operationId"),
            body(UUID.randomUUID()).putNull("phoneNumber"),
            WaJson.MAPPER.createObjectNode().put("phoneNumber", PHONE),
            WaJson.MAPPER.createObjectNode().put("operationId", UUID.randomUUID().toString())
        }) {
            assertThatThrownBy(() -> controller.demoNotice(request(data))).isInstanceOf(WaProblem.class);
        }
        verifyNoInteractions(demo);
        provider.assertLookupCount(0);
    }

    @Test
    void bodyOverTwoKilobytesIsRejected() {
        var big = request(body(UUID.randomUUID()).put("padding", "x".repeat(2100)));
        assertThatThrownBy(() -> controller.demoNotice(big)).isInstanceOf(WaProblem.class);
        verifyNoInteractions(demo);
        provider.assertLookupCount(0);
    }

    @Test
    void missingOrWrongCsrfAndMissingSessionAreRejectedBeforeDomain() {
        var noCsrf = request(body(UUID.randomUUID()));
        noCsrf.removeHeader("X-CSRF-Token");
        var wrongCsrf = request(body(UUID.randomUUID()));
        wrongCsrf.removeHeader("X-CSRF-Token");
        wrongCsrf.addHeader("X-CSRF-Token", "wrong");
        var noSession = request(body(UUID.randomUUID()));
        noSession.setCookies();
        for (var request : new MockHttpServletRequest[] {noCsrf, wrongCsrf, noSession})
            assertThatThrownBy(() -> controller.demoNotice(request)).isInstanceOf(WaProblem.class);
        verifyNoInteractions(demo);
        provider.assertLookupCount(0);
    }

    private ObjectNode body(UUID id) {
        return WaJson.MAPPER.createObjectNode().put("operationId", id.toString()).put("phoneNumber", PHONE);
    }

    private MockHttpServletRequest request(ObjectNode data) {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("__Host-vanrides-team", cookie));
        request.addHeader("X-CSRF-Token", session.csrf);
        request.addHeader("X-Correlation-ID", UUID.randomUUID().toString());
        request.setContent(WaJson.write(data).getBytes(StandardCharsets.UTF_8));
        return request;
    }
}
