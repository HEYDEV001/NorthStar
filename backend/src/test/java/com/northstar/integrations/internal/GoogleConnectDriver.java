package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestTokens;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only (step 6.2a): drives a Google connect through the real login path and the worker's action executor, and reads
 * what it stored as postgres. Shared by the Google connect tests.
 */
final class GoogleConnectDriver {

    static final JsonMapper JSON = JsonMapper.builder().build();

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final ExecuteActionHandler executeAction;
    private final JdbcClient admin;

    GoogleConnectDriver(
            MockMvcTester mvc, TestTokens tokens, ExecuteActionHandler executeAction, PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.executeAction = executeAction;
        this.admin = postgres.jdbc();
    }

    /** A started attempt: its ID, Google's URL, its query, and the state the URL carries. */
    record Started(UUID attemptId, String url, Map<String, String> query, String state, String body) {}

    /** The attempt row as postgres sees it, secrets included, for checks. */
    record Row(
            UUID id,
            UUID tenantId,
            UUID membershipId,
            UUID targetMembershipId,
            String stateHash,
            String verifier,
            String status,
            String resultCode,
            String code,
            boolean codeExpiresInTenMinutes,
            UUID actionId,
            UUID connectionId) {}

    MvcTestResult startRequest(UUID user, String which) {
        return mvc.post()
                .uri("/api/v1/calendar-connections/{which}/connect", which)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .exchange();
    }

    /** Starts connecting the user's own calendar ("me") or the business's ("business"), expecting 201. */
    Started start(UUID user, String which) {
        MvcTestResult result = startRequest(user, which);
        assertThat(result).as(body(result)).hasStatus(201);
        JsonNode answer = JSON.readTree(body(result));
        assertThat(answer.propertyNames()).containsExactly("attemptId", "authorizationUrl", "expiresAt");
        String url = answer.get("authorizationUrl").stringValue();
        Map<String, String> query = query(url);
        return new Started(
                UUID.fromString(answer.get("attemptId").stringValue()), url, query, query.get("state"), body(result));
    }

    MvcTestResult complete(UUID user, String state, String code) {
        return completeWith(
                user,
                JSON.createObjectNode().put("state", state).put("code", code).toString());
    }

    MvcTestResult completeWith(UUID user, String body) {
        return mvc.post()
                .uri("/api/v1/calendar-connections/connect/complete")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    /** Completes, expecting 202. */
    void completed(UUID user, String state, String code) {
        MvcTestResult result = complete(user, state, code);
        assertThat(result).as(body(result)).hasStatus(202);
    }

    MvcTestResult get(UUID user, String path) {
        return mvc.get()
                .uri(path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .exchange();
    }

    /** Runs the attempt's connect action as the worker runs it. */
    void run(UUID tenant, UUID attemptId) {
        UUID actionId = row(attemptId).actionId();
        outsideRequest(() -> executeAction.run(new ExecuteAction(tenant, actionId)));
    }

    /**
     * Runs worker code as the worker does, on a thread with no web request: MockMvc leaves its last request bound to the
     * test's thread, and the system context refuses to run inside one.
     */
    static void outsideRequest(Runnable work) {
        RequestAttributes bound = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.resetRequestAttributes();
        try {
            work.run();
        } finally {
            if (bound != null) RequestContextHolder.setRequestAttributes(bound);
        }
    }

    /** A new random code, shaped as Google's are. */
    static String code() {
        return "4/0A" + UUID.randomUUID().toString().replace("-", "") + "-test-code";
    }

    Row row(UUID attemptId) {
        return admin.sql("""
                        select id, tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status,
                               result_code, authorization_code, action_id, connection_id,
                               coalesce(code_expires_at between now() + interval '9 minutes'
                                                        and now() + interval '10 minutes 1 second', false) as ten
                        from northstar.google_connect_attempts where id = :id""")
                .param("id", attemptId)
                .query((rs, n) -> new Row(
                        rs.getObject("id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("target_membership_id", UUID.class),
                        rs.getString("state_hash"),
                        rs.getString("code_verifier"),
                        rs.getString("status"),
                        rs.getString("result_code"),
                        rs.getString("authorization_code"),
                        rs.getBoolean("ten"),
                        rs.getObject("action_id", UUID.class),
                        rs.getObject("connection_id", UUID.class)))
                .single();
    }

    /** The action's status, attempts and last error code. */
    Map<String, Object> action(UUID actionId) {
        return admin.sql("""
                        select status, attempts, last_error_class, last_error_code, payload::text as payload,
                               result::text as result
                        from northstar.actions where id = :id""").param("id", actionId).query().singleRow();
    }

    /**
     * Moves an attempt's times back by the interval, as if that much time had passed: as postgres, with triggers off
     * for this one statement's transaction, since the table's trigger keeps both lifetimes for the database alone.
     */
    void age(UUID attemptId, String columns, String interval) {
        StringBuilder set = new StringBuilder();
        for (String column : columns.split(",")) {
            if (!set.isEmpty()) set.append(", ");
            set.append(column.trim())
                    .append(" = ")
                    .append(column.trim())
                    .append(" - interval '")
                    .append(interval)
                    .append("'");
        }
        admin.sql("do $$ begin set local session_replication_role = replica; update northstar.google_connect_attempts"
                        + " set " + set + " where id = '" + attemptId + "'; end $$")
                .update();
    }

    int connections(UUID tenant, UUID membershipOrNull) {
        return admin.sql("""
                        select count(*) from northstar.calendar_connections
                        where tenant_id = :t and membership_id is not distinct from cast(:m as uuid)""")
                .param("t", tenant)
                .param("m", membershipOrNull)
                .query(Integer.class)
                .single();
    }

    int credentials(UUID tenant) {
        return admin.sql(
                        "select count(*) from secrets.integration_credentials where tenant_id = :t and provider = 'google'")
                .param("t", tenant)
                .query(Integer.class)
                .single();
    }

    static Map<String, String> query(String url) {
        Map<String, String> query = new LinkedHashMap<>();
        for (String pair : URI.create(url).getRawQuery().split("&")) {
            int equals = pair.indexOf('=');
            query.put(
                    URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
        }
        return query;
    }

    static String code(MvcTestResult result) {
        return JSON.readTree(body(result)).get("code").stringValue();
    }

    static String body(MvcTestResult result) {
        try {
            return result.getMvcResult().getResponse().getContentAsString();
        } catch (UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
