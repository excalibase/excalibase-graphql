package io.github.excalibase.cdc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import io.github.excalibase.support.Fields;
import io.nats.client.Connection;
import io.nats.client.JetStream;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.ConsumerInfo;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * After a restart of the message server, one or three of them, realtime gets every change that is still stored,
 * or says that changes were missed. It never goes on without either, also while the servers' leaders move.
 */
class NatsCDCServiceMissedAfterRestartTest {

    private static final String STREAM = "CDC";
    private static final Duration PATIENCE = Duration.ofSeconds(90);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<Integer> delivered = new CopyOnWriteArrayList<>();
    private final List<String> missed = new CopyOnWriteArrayList<>();
    private final Map<Integer, Long> storedAt = new ConcurrentHashMap<>();
    private volatile long lastToldAt = Long.MIN_VALUE;
    private final List<GenericContainer<?>> servers = new ArrayList<>();
    private final List<Integer> ports = new ArrayList<>();
    /** Every client the test itself opened: all are closed after it, so none tries the next test's servers. */
    private final List<Connection> clients = new CopyOnWriteArrayList<>();
    private Network network;
    private final List<Integer> monitorPorts = new ArrayList<>();
    private NatsCDCService service;
    private int published;
    private Duration checkEvery = Duration.ofSeconds(1);
    /** Where the engine and the test connect when not to all servers. */
    private String engineUrl;
    private String adminUrl;

    /** The servers' own words and what they hold of each other, while they still run. */
    @RegisterExtension
    final AfterTestExecutionCallback serversOnFailure = context -> {
        if (context.getExecutionException().isPresent()) {
            for (int i = 0; i < servers.size(); i++) {
                // A server that was never created has nothing to tell.
                String log = servers.get(i).getContainerId() == null ? "" : servers.get(i).getLogs();
                System.out.println("SERVER n" + i + "\n" + log + jetStreamState(i));
            }
        }
    };

    @AfterEach
    void stopAll() throws InterruptedException {
        try {
            if (service != null) {
                service.stop();
                if (Fields.get(service, "natsConnection") instanceof Connection engine) {
                    assertThat(engine.getStatus()).as("the engine's connection after stop")
                            .isEqualTo(Connection.Status.CLOSED);
                }
            }
            for (Connection client : clients) {
                client.close();
            }
        } finally {
            stopServers();
        }
    }

    @Test
    @DisplayName("a server that was killed and comes back delivers every change stored meanwhile")
    void everythingStoredArrivesAfterARestart() throws Exception {
        startRealtime(1, -1);

        kill(0);
        start(0);
        publish(2000);

        awaitAllDelivered();
        assertThat(missed).isEmpty();
    }

    @Test
    @DisplayName("changes pushed out of the store before they were delivered are reported as missed")
    void changesPushedOutAreReported() throws Exception {
        startRealtime(1, 10);

        // Now and then realtime is back before the first change is stored and nothing is lost: then once more.
        for (int turn = 0; turn < 10 && lost().isEmpty(); turn++) {
            kill(0);
            start(0);
            publish(500);
            await().atMost(PATIENCE).until(() -> delivered.contains(published));
        }

        assertThat(lost()).as("changes pushed out").isNotEmpty();
        awaitAllDeliveredOrTold();
        assertThat(missed).containsOnly("null");
    }

    @Test
    @DisplayName("three servers: changes keep arriving while the one that served realtime stays down")
    void changesArriveWhileOneOfThreeStaysDown() throws Exception {
        // The default interval: the two that are left need a moment to agree on who serves.
        checkEvery = Duration.ofSeconds(5);
        startRealtime(3, -1);

        int killed = consumerLeader();
        boolean dropped = connectedTo(killed);
        kill(killed);
        publish(300);

        awaitAllDelivered();
        assertToldOnlyAfterADrop(dropped);
    }

    @Test
    @DisplayName("three servers, checks faster than the choice of a new leader: every stored change still arrives, and nothing is said")
    void everythingStoredArrivesWhenTheCheckIsFasterThanTheElection() throws Exception {
        checkEvery = Duration.ofMillis(100);
        startRealtime(3, -1);

        // The stream on another server than the consumer: it answers while the consumer has no leader yet.
        separateLeaders();
        int killed = consumerLeader();
        boolean dropped = connectedTo(killed);
        kill(killed);
        publish(300);

        awaitAllDelivered();
        assertToldOnlyAfterADrop(dropped);
    }

    @Test
    @DisplayName("a consumer lost before any change came goes on from what was stored then, and nothing is said")
    void lostBeforeTheFirstChangeSkipsNothing() throws Exception {
        checkEvery = Duration.ofSeconds(2);
        boot(1);
        createStream(1, -1);
        publish(3);
        startService();

        deleteConsumer();
        publish(300);

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(delivered)
                .containsExactlyElementsOf(IntStream.rangeClosed(4, 303).boxed().toList()));
        assertThat(missed).isEmpty();
    }

    @ParameterizedTest(name = "{0} server(s)")
    @ValueSource(ints = {1, 3})
    @DisplayName("a consumer the server no longer has, on the same store: every stored change arrives and nothing is said")
    void lostConsumerOnTheSameStoreSkipsNothing(int count) throws Exception {
        checkEvery = Duration.ofSeconds(2);
        startRealtime(count, -1);

        deleteConsumer();
        publish(300);

        awaitAllDelivered();
        assertThat(missed).isEmpty();
    }

    @Test
    @DisplayName("a purged stream is said to have lost changes once, not at every check")
    void purgedStreamIsReportedOnce() throws Exception {
        startRealtime(1, -1);

        try (Connection admin = connect()) {
            admin.jetStreamManagement().deleteConsumer(STREAM, consumerName(admin));
            publish(20);
            admin.jetStreamManagement().purgeStream(STREAM);
        }

        await().atMost(PATIENCE).until(() -> !missed.isEmpty());
        await().during(Duration.ofSeconds(6)).atMost(PATIENCE).until(() -> missed.size() == 1);
        publish(1);
        await().atMost(PATIENCE).until(() -> delivered.contains(published));
    }

    @Test
    @DisplayName("another stream under the same name is read from now on, and said")
    void anotherStreamStartsNewAndIsReported() throws Exception {
        startRealtime(1, -1);

        try (Connection admin = connect()) {
            admin.jetStreamManagement().deleteStream(STREAM);
            addStream(admin, 1, -1);
        }

        await().atMost(PATIENCE).until(() -> !missed.isEmpty());
        publish(1);
        await().atMost(PATIENCE).until(() -> delivered.contains(published));
    }

    @Test
    @DisplayName("three servers that all restart: every change stored since arrives, or it is said that changes were missed")
    void everythingStoredArrivesAfterAllThreeRestart() throws Exception {
        startRealtime(3, -1);

        for (int i = 0; i < 3; i++) {
            kill(i);
        }
        List<Thread> starting = IntStream.range(0, 3).mapToObj(i -> Thread.ofVirtual().start(() -> start(i))).toList();
        for (Thread thread : starting) {
            thread.join();
        }
        publish(500);

        // All three killed at once can lose what they knew of the consumer: then it is replaced, and that is said.
        await().atMost(PATIENCE).until(() -> delivered.contains(published) || !missed.isEmpty());
        if (missed.isEmpty()) {
            awaitAllDelivered();
        }
        publish(1);
        await().atMost(PATIENCE).until(() -> delivered.contains(published));
    }

    @Test
    @DisplayName("an older store that lost changes realtime never saw: it is said that changes were missed")
    void olderStoreThatLostUnseenChangesIsReported() throws Exception {
        // Long enough for everything below to happen between two checks.
        checkEvery = Duration.ofSeconds(20);
        startRealtime(1, -1);
        deleteConsumer();
        byte[] older = snapshot();
        publish(20); // stored, never delivered, seen by no check

        kill(0);
        restore(older);
        start(0);
        publish(30); // the same numbers again

        await().atMost(PATIENCE).until(() -> delivered.contains(published));
        assertThat(delivered).as("the 20 are gone").doesNotContain(4, 23);
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(missed).containsExactly("null"));
    }

    @Test
    @DisplayName("three servers, two come back older while the engine's own stands still: it is said, once")
    void twoOfThreeComeBackOlder_isToldOnce() throws Exception {
        checkEvery = Duration.ofSeconds(5);
        boot(3);
        createStream(3, -1);
        engineUrl = "nats://localhost:" + ports.getFirst();
        startService();
        publish(3);
        awaitAllDelivered();
        byte[] second = snapshot(1);
        byte[] third = snapshot(2);
        publish(20);
        awaitAllDelivered();
        pause(Duration.ofSeconds(6)); // a check has seen the 20

        kill(1);
        kill(2);
        restore(1, second);
        restore(2, third);
        var docker = servers.getFirst().getDockerClient();
        docker.pauseContainerCmd(servers.getFirst().getContainerId()).exec();
        start(1);
        start(2);
        adminUrl = "nats://localhost:" + ports.get(1) + ",nats://localhost:" + ports.get(2);
        publish(30);
        docker.unpauseContainerCmd(servers.getFirst().getContainerId()).exec();
        try (Connection admin = connect()) {
            assertThat(admin.jetStreamManagement().getStreamInfo(STREAM).getStreamState().getLastSequence())
                    .as("the store went back").isLessThan(published);
        }
        adminUrl = null;
        pause(Duration.ofSeconds(15));
        publish(1);

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(missed).containsExactly("null"));
        await().during(Duration.ofSeconds(12)).atMost(PATIENCE).until(() -> missed.size() == 1);
    }

    @ParameterizedTest(name = "keeping {0}")
    @ValueSource(longs = {-1, 20})
    @DisplayName("three servers, the stream's leader moves again and again under traffic: everything arrives and nothing is said, or a loss is said")
    void leadersMoveUnderTraffic_everythingArrivesOrTheLossIsTold(long keep) throws Exception {
        checkEvery = Duration.ofMillis(300);
        startRealtime(3, keep);

        for (int round = 0; round < 12; round++) {
            publish(60);
            try (Connection admin = connect()) {
                admin.request("$JS.API.STREAM.LEADER.STEPDOWN." + STREAM, null, Duration.ofSeconds(2));
            }
            publish(60);
            pause(Duration.ofSeconds(1));
        }

        if (keep < 0) {
            awaitAllDelivered();
        } else {
            // A server that falls more than these few behind finds the changes between already thrown away.
            awaitAllDeliveredOrTold();
        }
        pause(Duration.ofSeconds(3));
        if (lost().isEmpty()) {
            assertThat(missed).isEmpty();
        }
    }

    @Test
    @DisplayName("three servers, the one that serves realtime stands still while changes are thrown away: each loss is said")
    void servingServerStandsStillPastTheStore_eachLossIsTold() throws Exception {
        checkEvery = Duration.ofMillis(300);
        startRealtime(3, 5);

        for (int loss = 1; loss <= 2; loss++) {
            int before = lost().size();
            // Now and then the server catches up in time and nothing is lost: then it stands still once more.
            for (int turn = 0; turn < 10 && lost().size() == before; turn++) {
                publishWhileTheServingServerStandsStill();
            }
            assertThat(lost()).as("changes lost, time " + loss).hasSizeGreaterThan(before);
            awaitAllDeliveredOrTold();
        }
    }

    private void publishWhileTheServingServerStandsStill() throws Exception {
        separateLeaders();
        var docker = servers.getFirst().getDockerClient();
        String serving = servers.get(consumerLeader()).getContainerId();
        docker.pauseContainerCmd(serving).exec();
        try {
            publish(60);
        } finally {
            docker.unpauseContainerCmd(serving).exec();
        }
        publish(1);
        await().atMost(PATIENCE).until(() -> delivered.contains(published));
    }

    @Test
    void serversRestartedOneByOne_nothingIsTold() throws Exception {
        checkEvery = Duration.ofSeconds(1);
        startRealtime(3, -1);
        for (int i = 0; i < 3; i++) {
            publish(40);
            servers.get(i).getDockerClient().stopContainerCmd(servers.get(i).getContainerId()).withTimeout(10).exec();
            publish(40);
            start(i);
            pause(Duration.ofSeconds(12)); // caught up before the next one goes
            publish(40);
        }
        awaitAllDelivered();
        pause(Duration.ofSeconds(4));
        assertThat(missed).isEmpty();
    }

    @Test
    void engineStartedAnew_nothingIsTold() throws Exception {
        startRealtime(3, -1);
        for (int i = 0; i < 4; i++) {
            service.stop();
            publish(20);
            startService();
            publish(20);
            int last = published;
            await().atMost(PATIENCE).until(() -> delivered.contains(last));
            pause(Duration.ofSeconds(3));
        }
        assertThat(missed).isEmpty();
    }

    @Test
    @DisplayName("no client of one test outlives it")
    void noClientOutlivesItsTest() throws Exception {
        boot(1);
        Connection earlier = connect();

        stopAll(); // what runs between two tests

        assertThat(earlier.getStatus()).as("a client of the earlier test").isEqualTo(Connection.Status.CLOSED);
    }

    /** Lets this much time pass: what is asserted afterwards is that nothing happened in it. */
    private static void pause(Duration time) {
        await().pollDelay(time).atMost(time.plus(PATIENCE)).until(() -> true);
    }

    private byte[] snapshot() throws IOException {
        return snapshot(0);
    }

    private byte[] snapshot(int server) throws IOException {
        try (InputStream data = servers.get(server).getDockerClient()
                .copyArchiveFromContainerCmd(servers.get(server).getContainerId(), "/data").exec()) {
            return data.readAllBytes();
        }
    }

    private void restore(byte[] data) {
        restore(0, data);
    }

    private void restore(int server, byte[] data) {
        servers.get(server).getDockerClient().copyArchiveToContainerCmd(servers.get(server).getContainerId())
                .withTarInputStream(new ByteArrayInputStream(data)).withRemotePath("/").exec();
    }

    private boolean connectedTo(int server) {
        Connection engine = (Connection) Fields.get(service, "natsConnection");
        return engine.getServerInfo().getServerName().equals("n" + server);
    }

    /** A dropped connection may mean an older store, so a replaced consumer then says so, once. */
    private void assertToldOnlyAfterADrop(boolean dropped) {
        System.out.println("ELECTION dropped=" + dropped + " told=" + missed.size());
        assertThat(missed).hasSizeLessThanOrEqualTo(dropped ? 1 : 0);
    }

    private void startRealtime(int count, long maxMessages) throws Exception {
        boot(count);
        createStream(count, maxMessages);
        startService();
        publish(3);
        awaitAllDelivered();
    }

    private void createStream(int count, long maxMessages) {
        eventually("create the stream", () -> {
            try (Connection admin = connect()) {
                addStream(admin, count, maxMessages);
                return null;
            }
        });
    }

    /**
     * Like ignoreExceptions, but a time-out says what the servers answered last. A step returns null when done, or
     * what it was told instead; an exception counts as that answer too.
     */
    private static void eventually(String what, Callable<String> step) {
        eventually(what, Duration.ofMillis(100), step);
    }

    private static void eventually(String what, Duration pollInterval, Callable<String> step) {
        AtomicReference<Object> last = new AtomicReference<>();
        try {
            await().atMost(PATIENCE).pollInterval(pollInterval).until(() -> {
                try {
                    String answer = step.call();
                    last.set(answer);
                    return answer == null;
                } catch (Exception e) {
                    last.set(e);
                    return false;
                }
            });
        } catch (ConditionTimeoutException e) {
            Object answer = last.get();
            throw new AssertionError(what + " did not succeed within " + PATIENCE + "; last answer: " + answer,
                    answer instanceof Exception cause ? cause : e);
        }
    }

    private void startService() {
        service = new NatsCDCService(new SubscriptionService() {
            @Override
            public void publish(String tenantId, CDCEvent event) {
                delivered.add(Integer.parseInt(event.data()));
            }
        }, objectMapper);
        Fields.set(service, "natsEnabled", true);
        Fields.set(service, "natsUrl", engineUrl != null ? engineUrl : url());
        Fields.set(service, "streamName", STREAM);
        Fields.set(service, "subjectPrefix", "cdc");
        Fields.set(service, "resubscribeInterval", checkEvery);
        service.setChangesMissedCallback(project -> {
            lastToldAt = System.nanoTime();
            missed.add(String.valueOf(project));
        });
        service.start();
        // A change published before the engine has subscribed is not for it: a new reader starts after what is stored.
        await().atMost(PATIENCE).until(service::isRunning);
    }

    private void separateLeaders() throws Exception {
        try (Connection admin = connect()) {
            eventually("separate the leaders", Duration.ofSeconds(2), () -> {
                String stream = admin.jetStreamManagement().getStreamInfo(STREAM).getClusterInfo().getLeader();
                if (!stream.equals("n" + consumerLeader())) {
                    return null;
                }
                admin.request("$JS.API.STREAM.LEADER.STEPDOWN." + STREAM, null, Duration.ofSeconds(2));
                return "the stream and its consumer are both led by " + stream;
            });
        }
    }

    private void addStream(Connection admin, int replicas, long maxMessages) throws Exception {
        admin.jetStreamManagement().addStream(StreamConfiguration.builder().name(STREAM).subjects("cdc.>")
                .storageType(StorageType.File).allowDirect(true).replicas(replicas).maxMessages(maxMessages).build());
    }

    private static String consumerName(Connection admin) throws Exception {
        return admin.jetStreamManagement().getConsumers(STREAM).getFirst().getName();
    }

    private void deleteConsumer() throws Exception {
        try (Connection admin = connect()) {
            admin.jetStreamManagement().deleteConsumer(STREAM, consumerName(admin));
        }
    }

    /**
     * Now and then the first leader of three new servers has not yet heard that one of them keeps streams, and counts
     * two for good: no stream of three can then be placed. A set that is not counted whole, or in which a server does
     * not follow the leader, is thrown away and made anew.
     */
    private void boot(int count) throws IOException {
        for (int set = 1; ; set++) {
            startServers(count);
            if (count == 1 || allCounted(count)) {
                return;
            }
            String state = String.join("\n", IntStream.range(0, count)
                    .mapToObj(i -> jetStreamState(i) + "\nhealth of n" + i + ": " + health(i)).toList());
            assertThat(set).as("sets of servers in which not all %s followed one leader:%n%s", count, state).isLessThan(3);
            System.out.println("SERVERS started anew, not all followed one leader:\n" + state);
            stopServers();
        }
    }

    private boolean allCounted(int count) {
        try {
            // A set that is whole is so within seconds.
            await().atMost(Duration.ofSeconds(20)).until(() -> IntStream.range(0, count).mapToObj(this::jetStreamState)
                    .anyMatch(state -> countsAll(state, count))
                    && IntStream.range(0, count).allMatch(i -> health(i).startsWith("200 ")));
            return true;
        } catch (ConditionTimeoutException _) {
            return false;
        }
    }

    /** Only the leader of the servers' own group lists the others. */
    private boolean countsAll(String state, int count) {
        try {
            JsonNode group = objectMapper.readTree(state).path("meta_cluster");
            return group.path("cluster_size").asInt() == count && group.path("replicas").size() == count - 1;
        } catch (IOException _) {
            return false;
        }
    }

    private String jetStreamState(int server) {
        return ask(server, "/jsz", HttpResponse::body);
    }

    /** The status and the words: 200 only when the server follows the leader of the servers' own group. */
    private String health(int server) {
        return ask(server, "/healthz", response -> response.statusCode() + " " + response.body().strip());
    }

    private String ask(int server, String path, Function<HttpResponse<String>, String> read) {
        URI address = URI.create("http://localhost:" + monitorPorts.get(server) + path);
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            return read.apply(http.send(HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(2)).build(),
                    HttpResponse.BodyHandlers.ofString()));
        } catch (IOException e) {
            return "no answer: " + e;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    private void stopServers() {
        servers.forEach(GenericContainer::stop);
        servers.clear();
        ports.clear();
        monitorPorts.clear();
        if (network != null) {
            network.close();
            network = null;
        }
    }

    private void startServers(int count) throws IOException {
        network = Network.newNetwork();
        for (int i = 0; i < count; i++) {
            int port = freePort();
            ports.add(port);
            int monitor = freePort();
            monitorPorts.add(monitor);
            List<String> command = new ArrayList<>(List.of("-js", "--store_dir", "/data", "--name", "n" + i, "-m", "8222"));
            if (count > 1) {
                command.addAll(List.of("--cluster_name", "c", "--cluster", "nats://0.0.0.0:6222",
                        "--routes", "nats://n0:6222,nats://n1:6222,nats://n2:6222"));
            }
            servers.add(new GenericContainer<>("nats:2.10")
                    .withNetwork(network)
                    .withNetworkAliases("n" + i)
                    .withCommand(command.toArray(String[]::new))
                    .withExposedPorts(4222, 8222)
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
                            new PortBinding(Ports.Binding.bindPort(port), new ExposedPort(4222)),
                            new PortBinding(Ports.Binding.bindPort(monitor), new ExposedPort(8222))))
                    .waitingFor(Wait.forLogMessage(".*Server is ready.*", 1)));
        }
        Startables.deepStart(servers).join();
    }

    private void kill(int i) {
        servers.get(i).getDockerClient().killContainerCmd(servers.get(i).getContainerId()).exec();
    }

    private void start(int i) {
        servers.get(i).getDockerClient().startContainerCmd(servers.get(i).getContainerId()).exec();
    }

    private int consumerLeader() throws Exception {
        try (Connection admin = connect()) {
            ConsumerInfo consumer = admin.jetStreamManagement().getConsumers(STREAM).getFirst();
            return Integer.parseInt(consumer.getClusterInfo().getLeader().substring(1));
        }
    }

    private void publish(int count) {
        int last = published + count;
        eventually("publish", () -> {
            try (Connection publisher = connect()) {
                JetStream jetStream = publisher.jetStream();
                while (published < last) {
                    int id = published + 1;
                    CDCEvent event = new CDCEvent("INSERT", "public", "customers", String.valueOf(id), id);
                    jetStream.publish("cdc.public.customers",
                            objectMapper.writeValueAsString(event).getBytes(StandardCharsets.UTF_8));
                    storedAt.put(id, System.nanoTime());
                    published = id;
                }
                return null;
            }
        });
    }

    private void awaitAllDelivered() {
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(delivered)
                .containsAll(IntStream.rangeClosed(1, published).boxed().toList()));
    }

    /** Every change arrived, or the newest did and a loss was said after the last lost one was stored. */
    private void awaitAllDeliveredOrTold() {
        await().atMost(PATIENCE).untilAsserted(() -> {
            assertThat(delivered).contains(published);
            // Nothing lost is right too; what may not be is a lost change that no loss was said after.
            assertThat(lost()).as("lost and not said, said so far: " + missed.size())
                    .filteredOn(id -> missed.isEmpty() || lastToldAt - storedAt.get(id) < 0)
                    .isEmpty();
        });
    }

    private Set<Integer> lost() {
        Set<Integer> lost = new HashSet<>(storedAt.keySet());
        delivered.forEach(lost::remove);
        return lost;
    }

    private String url() {
        return String.join(",", ports.stream().map(port -> "nats://localhost:" + port).toList());
    }

    private Connection connect() throws Exception {
        Connection client = Nats.connect(new Options.Builder().server(adminUrl != null ? adminUrl : url())
                .connectionTimeout(Duration.ofSeconds(2)).build());
        clients.add(client);
        return client;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
