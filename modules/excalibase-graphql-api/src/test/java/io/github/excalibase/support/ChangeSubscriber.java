package io.github.excalibase.support;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** A signed-in GraphQL subscriber of one table's changes, reading what the engine delivers to it. */
public final class ChangeSubscriber implements AutoCloseable {

    private final WsClient session;
    private final String field;
    private final String refusal;

    private ChangeSubscriber(WsClient session, String field, String refusal) {
        this.session = session;
        this.field = field;
        this.refusal = refusal;
    }

    /**
     * Subscribes to {@code field} (e.g. {@code testNotesChanges}) of {@code projectId}. It is subscribed once the
     * engine answers a ping: it handles a session's messages in order.
     */
    public static ChangeSubscriber open(int port, String projectId, String token, String field) throws Exception {
        WsClient session = WsClient.open(URI.create("ws://localhost:" + port + "/" + projectId + "/graphql"), null,
                List.of("graphql-transport-ws"));
        session.sendJson(Map.of("type", "connection_init", "payload", Map.of("Authorization", "Bearer " + token)));
        session.await("connection_ack");
        session.sendJson(Map.of("type", "subscribe", "id", "sub", "payload",
                Map.of("query", "subscription { " + field + " { operation table data } }")));
        session.sendJson(Map.of("type", "ping"));
        return new ChangeSubscriber(session, field, answeredBeforePong(session));
    }

    /** The refusal that arrived before the ping's answer, or null when the subscription was accepted. */
    private static String answeredBeforePong(WsClient session) throws Exception {
        String refused = null;
        for (int waited = 0; waited < 50; waited++) {
            JsonNode frame = session.pollJson(Duration.ofMillis(200));
            if (frame == null) {
                continue;
            }
            String type = frame.path("type").asText();
            if ("pong".equals(type)) {
                return refused;
            }
            if ("error".equals(type) || frame.has("errors")) {
                refused = frame.toString();
            }
        }
        throw new AssertionError("no pong within 10s");
    }

    /** The next change delivered. */
    public JsonNode nextChange() throws Exception {
        return session.await("next").get("payload").get("data").get(field);
    }

    /** The reason the engine refused the subscription; fails when it was accepted. */
    public String refusal() {
        if (refusal == null) {
            throw new AssertionError("the subscription was accepted");
        }
        return refusal;
    }

    @Override
    public void close() {
        session.close();
    }
}
