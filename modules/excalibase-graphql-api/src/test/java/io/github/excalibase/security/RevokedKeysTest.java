package io.github.excalibase.security;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The engine's copy of the revoked API key list (EXC-1221). */
class RevokedKeysTest {

    private static final Instant REVOKED = Instant.parse("2026-12-24T10:00:00Z");
    private static final String LIST = "{\"keys\":[{\"projectId\":\"p1\",\"keyId\":4,\"revokedAt\":\"2026-12-24T10:00:00.5Z\"}]}";

    private final List<String> asked = new ArrayList<>();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private HttpServer platform;
    private volatile int status = 200;
    private volatile String body = LIST;
    private long now = REVOKED.toEpochMilli();
    private RevokedKeys keys;

    @BeforeEach
    void serve() throws IOException {
        platform = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        platform.createContext("/api/revoked-api-keys", exchange -> {
            asked.add(exchange.getRequestHeaders().getFirst("Authorization") + " "
                    + exchange.getRequestHeaders().getFirst("If-None-Match"));
            byte[] answer = status == 200 ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
            exchange.getResponseHeaders().add("ETag", "\"v1\"");
            exchange.sendResponseHeaders(status, answer.length == 0 ? -1 : answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        platform.start();
        keys = new RevokedKeys("http://127.0.0.1:" + platform.getAddress().getPort() + "/api",
                new TokenFileSource(null, "svc"), () -> now, meters);
    }

    @AfterEach
    void stop() {
        platform.stop(0);
        keys.close();
    }

    private static JwtClaims claims(String project, long keyId, Instant issuedAt) {
        return new JwtClaims(null, project, "acme", null, "", "anon", null, "public", keyId,
                java.util.Map.of("iat", java.util.Date.from(issuedAt)));
    }

    private boolean refused(long keyId, Instant issuedAt) {
        return keys.revoked(claims("p1", keyId, issuedAt));
    }

    @Test
    @DisplayName("before the list was read, everything is accepted")
    void noListAccepts() {
        assertThat(refused(4, REVOKED.minusSeconds(60))).isFalse();
    }

    @Test
    @DisplayName("a listed key refuses its own project's tokens issued before the revoke, and no other")
    void refusesOnlyWhatIsListed() {
        keys.refresh();

        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
        assertThat(refused(4, REVOKED.plusSeconds(20))).isTrue();
        assertThat(refused(4, REVOKED.plusSeconds(60))).isFalse();
        assertThat(refused(5, REVOKED.minusSeconds(60))).isFalse();
        assertThat(keys.revoked(claims("p2", 4, REVOKED.minusSeconds(60)))).isFalse();
        assertThat(asked).containsExactly("Bearer svc null");
    }

    @Test
    @DisplayName("an unchanged answer keeps the rows and counts as read")
    void unchanged() {
        keys.refresh();
        status = 304;
        now += 60_000;
        keys.refresh();

        assertThat(asked).last().isEqualTo("Bearer svc \"v1\"");
        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
        assertThat(age()).isZero();
    }

    @Test
    @DisplayName("a platform that cannot answer leaves the rows, and the list ages")
    void platformDown() {
        keys.refresh();
        now += 90_000;
        status = 503;
        keys.refresh();
        status = 200;
        body = "not json";
        keys.refresh();

        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
        assertThat(age()).isEqualTo(90);
    }

    @Test
    @DisplayName("a platform that answers 404 is a list that cannot be read, never an empty one")
    void notFoundIsNotAnEmptyList() {
        status = 404;
        now += 70_000;
        keys.refresh();
        assertThat(age()).isEqualTo(70);

        status = 200;
        keys.refresh();
        status = 404;
        now += 90_000;
        keys.refresh();
        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
        assertThat(age()).isEqualTo(90);
    }

    @Test
    @DisplayName("a row that left the list is forgotten")
    void rowsFallOff() {
        keys.refresh();
        body = "{\"keys\":[]}";
        keys.refresh();

        assertThat(refused(4, REVOKED.minusSeconds(60))).isFalse();
    }

    private static final String SID = "3f1c6f0a-1b2d-4c55-9a11-0d6b2f7e9c01";
    private static final String OTHER_SID = "8a0e2b4c-77d1-4f0e-b2aa-5c9d1e3f4a02";

    private static String listWith(String sessions) {
        return "{\"keys\":[],\"sessions\":" + sessions + "}";
    }

    private static JwtClaims userClaims(Object sessionId) {
        java.util.Map<String, Object> extra = sessionId == null
                ? java.util.Map.of() : java.util.Map.of("session_id", sessionId);
        return new JwtClaims("u1", "p1", "acme", null, "", "user", null, null, 0, extra);
    }

    private boolean ended(Object sessionId) {
        return keys.revoked(userClaims(sessionId));
    }

    private void read(String answer) {
        body = answer;
        keys.refresh();
    }

    @Test
    @DisplayName("a sign-in is accepted until it is listed, then refused; another one is not touched")
    void beforeItIsListedItWorks() {
        read(listWith("[]"));
        assertThat(ended(SID)).isFalse();

        read(listWith("[\"" + SID + "\"]"));

        assertThat(ended(SID)).isTrue();
        assertThat(ended(OTHER_SID)).isFalse();
    }

    @Test
    @DisplayName("an id listed twice is refused as once")
    void listedTwice() {
        read(listWith("[\"" + SID + "\",\"" + SID + "\"]"));

        assertThat(ended(SID)).isTrue();
        assertThat(age()).isZero();
    }

    @Test
    @DisplayName("a sign-in that left the list is forgotten, and an unchanged answer keeps it")
    void aSignInThatLeftTheListIsForgotten() {
        read(listWith("[\"" + SID + "\"]"));
        status = 304;
        keys.refresh();
        assertThat(ended(SID)).isTrue();

        status = 200;
        read(listWith("[]"));

        assertThat(ended(SID)).isFalse();
    }

    @Test
    @DisplayName("a platform that sends no sessions, or null, refuses keys as before and no sign-in")
    void anOlderPlatformSendsNoSessions() {
        for (String answer : new String[] {LIST, "{\"keys\":[],\"sessions\":null}"}) {
            read(answer);

            assertThat(ended(SID)).isFalse();
            assertThat(age()).isZero();
        }
        read(LIST);
        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
    }

    @Test
    @DisplayName("an answer without sessions, as an older platform beside a newer one sends, keeps the ones held")
    void anAnswerWithoutSessionsKeepsTheHeldOnes() {
        for (String answer : new String[] {LIST, "{\"keys\":[],\"sessions\":null}"}) {
            read(listWith("[\"" + SID + "\"]"));

            read(answer);

            assertThat(ended(SID)).as(answer).isTrue();
            assertThat(age()).as(answer).isZero();
        }
        read(listWith("[]"));
        assertThat(ended(SID)).isFalse();
    }

    @Test
    @DisplayName("a new engine whose first read fails accepts a listed sign-in until the first good read")
    void afterARestartTheFirstGoodReadRefuses() {
        status = 503;
        read(listWith("[\"" + SID + "\"]"));
        assertThat(ended(SID)).isFalse();

        status = 200;
        keys.refresh();

        assertThat(ended(SID)).isTrue();
    }

    @Test
    @DisplayName("sessions of the wrong type: the keys are still taken, the held sessions stay, and the list ages")
    void aFieldOfTheWrongTypeKeepsTheKeysAndTheHeldSessions() {
        for (String wrong : new String[] {"\"" + OTHER_SID + "\"", "{}", "5", "[1]", "[{\"id\":\"x\"}]",
                "[\"" + OTHER_SID + "\",null]"}) {
            read(listWith("[\"" + SID + "\"]"));
            now += 90_000;

            read("{\"keys\":[{\"projectId\":\"p1\",\"keyId\":4,\"revokedAt\":\"2026-12-24T10:00:00Z\"}],"
                    + "\"sessions\":" + wrong + "}");

            assertThat(refused(4, REVOKED.minusSeconds(60))).as(wrong).isTrue();
            assertThat(ended(SID)).as(wrong).isTrue();
            assertThat(age()).as(wrong).isEqualTo(90);
            assertThat(asked).last().asString().as(wrong).endsWith("\"v1\"");
            keys.refresh();
            assertThat(asked).last().as("read again in full").isEqualTo("Bearer svc null");
        }
    }

    @Test
    @DisplayName("an answer that is an error or cannot be read keeps the sessions held")
    void anAnswerThatCannotBeReadKeepsTheSessions() {
        read(listWith("[\"" + SID + "\"]"));

        for (int code : new int[] {403, 404, 503}) {
            status = code;
            keys.refresh();
            assertThat(ended(SID)).as("HTTP " + code).isTrue();
        }
        status = 200;
        for (String cut : new String[] {"", "{\"keys\":[],\"sessions\":[\"", "{}", "{\"sessions\":[]}"}) {
            read(cut);
            assertThat(ended(SID)).as(cut).isTrue();
        }
    }

    @Test
    @DisplayName("a token without a session id, or with one that is not text, is accepted")
    void aTokenWithoutSessionIdPasses() {
        read(listWith("[\"" + SID + "\",\"5\"]"));

        assertThat(ended(null)).isFalse();
        assertThat(ended(5)).isFalse();
        assertThat(ended(java.util.List.of(SID))).isFalse();
    }

    @Test
    @DisplayName("an empty id on the list refuses nothing, and the other ids still count")
    void emptyAndOddIdsAreIgnored() {
        read(listWith("[\"\",\"" + SID + "\"]"));

        assertThat(ended("")).isFalse();
        assertThat(ended(SID)).isTrue();
        assertThat(age()).isZero();
    }

    @Test
    @DisplayName("a check made while the list is read again never lets a listed sign-in through")
    void checksDuringARereadStillRefuse() throws Exception {
        read(listWith("[\"" + SID + "\"]"));
        var accepted = new java.util.concurrent.atomic.AtomicInteger();
        var done = new java.util.concurrent.atomic.AtomicBoolean();
        Thread requests = Thread.ofPlatform().start(() -> {
            while (!done.get()) {
                if (!ended(SID)) {
                    accepted.incrementAndGet();
                }
            }
        });

        String one = "[\"" + SID + "\"]";
        String both = "[\"" + SID + "\",\"" + OTHER_SID + "\"]";
        for (int i = 0; i < 50; i++) {
            read(listWith(i % 2 == 0 ? both : one));
        }
        done.set(true);
        requests.join();

        assertThat(accepted).hasValue(0);
    }

    @Test
    @DisplayName("100,000 ended sign-ins are read well inside the read timeout, and one check stays a lookup")
    void aHundredThousandSessions() {
        StringBuilder ids = new StringBuilder("[");
        for (int i = 0; i < 100_000; i++) {
            ids.append('"').append(new java.util.UUID(1, i)).append("\",");
        }
        String answer = listWith(ids.append('"').append(SID).append("\"]").toString());
        long before = usedHeap();

        long started = System.nanoTime();
        read(answer);
        long readMillis = (System.nanoTime() - started) / 1_000_000;
        long heldBytes = usedHeap() - before;
        JwtClaims listed = userClaims(new java.util.UUID(1, 99_999).toString());
        JwtClaims unlisted = userClaims(OTHER_SID);
        started = System.nanoTime();
        int refusals = 0;
        for (int i = 0; i < 500_000; i++) {
            if (keys.revoked(listed)) {
                refusals++;
            }
            if (keys.revoked(unlisted)) {
                refusals++;
            }
        }
        long nanosPerCheck = (System.nanoTime() - started) / 1_000_000;

        System.out.printf("100k sessions: %d bytes of answer, read in %d ms, %d bytes held, %d ns a check%n",
                answer.length(), readMillis, heldBytes, nanosPerCheck);
        assertThat(refusals).isEqualTo(500_000);
        assertThat(readMillis).isLessThan(4_000);
        assertThat(heldBytes).isLessThan(64L * 1024 * 1024);
        assertThat(nanosPerCheck).isLessThan(2_000);
    }

    private static long usedHeap() {
        System.gc();
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
    }

    private double age() {
        return meters.get("excalibase.apikey.revoked.list.age").gauge().value();
    }
}
