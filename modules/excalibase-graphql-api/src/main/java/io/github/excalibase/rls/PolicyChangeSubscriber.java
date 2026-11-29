package io.github.excalibase.rls;

import io.github.excalibase.nats.NatsOptionsFactory;
import io.github.excalibase.permissions.PermissionVersions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.nats.client.Connection;
import io.nats.client.ConnectionListener;
import io.nats.client.Dispatcher;
import io.nats.client.Message;
import io.nats.client.Nats;
import io.nats.client.Options;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Invalidates a project's cached permissions and engines the moment provisioning signals
 * a change, so edits in Studio converge immediately instead of waiting out the
 * policy-cache TTL. Subscribes with <em>core</em> NATS (not JetStream) to
 * {@code policies.*.changed}: invalidation is fire-and-forget and the TTL is the
 * fallback, so a missed message self-heals and a durable consumer is unwarranted.
 *
 * <p>Scoped to policy eviction only; CDC/DDL schema reload is a separate path.
 * Activation is decided at runtime from {@code app.nats.enabled} rather than via
 * {@code @ConditionalOnProperty}, matching the RLS bean wiring so it survives
 * GraalVM AOT. When NATS is disabled it is a safe no-op.
 */
public class PolicyChangeSubscriber {

    private static final Logger log = LoggerFactory.getLogger(PolicyChangeSubscriber.class);

    /** Wildcard that matches every project's change subject; the project is token 2. */
    static final String SUBJECT = "policies.*.changed";

    private final List<ProjectCacheEvictor> evictors;
    private final List<ProjectCacheEvictor> standingEvictors;
    private final List<ProjectCacheEvictor> closeAtOnceEvictors;
    private final PermissionVersions permissionVersions;
    private final ProjectSockets sockets;
    private final NatsSettings settings;

    private static final Duration RETRY_INTERVAL = Duration.ofSeconds(5);

    /**
     * The changes that leave a project's standing alone: they reshape what it is allowed to see, not whether it is
     * served. Every other kind also evicts what the engine holds to serve the project at all: its database pool, its
     * credentials, its refusals. Evicting too much costs one read; evicting too little keeps a suspended project
     * serving until its next status check, at most a minute later (EXC-845).
     *
     * <p>The {@code project} kind (a project created, renamed or deleted) is routine on purpose: it changes nothing
     * the engine's pool is built from, and a project that is gone or suspended is found by the pool's status check
     * (the vault answers 404), never by this event.
     */
    private static final Set<String> ROUTINE_KINDS = Set.of("permission", "function", "project", "schema");

    /** A rotated credential: the pool built from the old one is retired with the grace period, the sockets stay. */
    private static final String CREDENTIAL_KIND = "credential";

    /** How far a change reaches. */
    private enum Reach {
        /** Only what a project may see changed. */
        ROUTINE,
        /** What serves the project changed, but it is still served: pools retire gracefully, sockets stay. */
        STANDING,
        /** A suspension, or a kind this build cannot judge: pools close at once and every socket closes. */
        UNAVAILABLE
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Opens the connection; a seam so a test can stand in for a NATS that is down. */
    @FunctionalInterface
    interface Connector {
        Connection connect(Options options) throws IOException, InterruptedException;
    }

    /**
     * Where and how the bus is reached.
     *
     * @param username    bus principal, blank for an anonymous connection
     * @param password    principal secret
     * @param inboxPrefix reply-inbox prefix this principal may subscribe to
     */
    public record NatsSettings(boolean enabled, String url, String username, String password, String inboxPrefix) {}

    /** How a connection is made and how a late one is caught up. */
    record Wiring(Connector connector, Duration retryInterval, Runnable catchUp) {}

    private final Wiring wiring;
    private Connection connection;
    private Dispatcher dispatcher;
    private ScheduledExecutorService retrier;
    private boolean stopped;
    private final List<Runnable> stopHooks = new ArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * A permission change reshapes each role's schema, not just its row filters, so the built engines
     * are invalidated alongside the cached permissions, from the same signal: a schema that outlived
     * its permissions would keep serving fields the operator has just taken away.
     */
    public PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, boolean natsEnabled, String natsUrl) {
        this(evictors, natsEnabled, natsUrl, "", "", "");
    }

    public PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, boolean natsEnabled, String natsUrl,
                                  String natsUsername, String natsPassword, String natsInboxPrefix) {
        this(evictors, null, null, new NatsSettings(natsEnabled, natsUrl, natsUsername, natsPassword, natsInboxPrefix),
                () -> { });
    }

    public PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, PermissionVersions permissionVersions,
                                  ProjectSockets sockets, boolean natsEnabled, String natsUrl,
                                  String natsUsername, String natsPassword, String natsInboxPrefix) {
        this(evictors, permissionVersions, sockets,
                new NatsSettings(natsEnabled, natsUrl, natsUsername, natsPassword, natsInboxPrefix), () -> { });
    }

    /**
     * @param permissionVersions compares the permission document before and after the eviction
     * @param sockets     the project's open sockets, closed only when the document actually changed
     * @param catchUp     evicts everything held, run when NATS connects late: signals sent while it was
     *                    unreachable were missed
     */
    public PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, PermissionVersions permissionVersions,
                                  ProjectSockets sockets, NatsSettings settings, Runnable catchUp) {
        this(evictors, List.of(), permissionVersions, sockets, settings, catchUp);
    }

    /**
     * @param standingEvictors holders of what the engine keeps to serve a project at all, evicted before the others
     *                         when the project's standing changes (see {@link #ROUTINE_KINDS})
     */
    public PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, List<ProjectCacheEvictor> standingEvictors,
                                  PermissionVersions permissionVersions, ProjectSockets sockets,
                                  NatsSettings settings, Runnable catchUp) {
        this(evictors, standingEvictors, List.of(), permissionVersions, sockets, settings, catchUp);
    }

    /**
     * @param closeAtOnceEvictors the pool holders that close at once, run first, only for a suspension or a kind that
     *                            cannot be judged; a rotated credential leaves them to the standing holders' grace
     * @param standingEvictors    holders of what the engine keeps to serve a project at all
     * @param catchUp             evicts everything held, run when NATS connects late or reconnects
     */
    public PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, List<ProjectCacheEvictor> standingEvictors,
                                  List<ProjectCacheEvictor> closeAtOnceEvictors,
                                  PermissionVersions permissionVersions, ProjectSockets sockets,
                                  NatsSettings settings, Runnable catchUp) {
        this(evictors, standingEvictors, closeAtOnceEvictors, permissionVersions, sockets, settings,
                new Wiring(Nats::connect, RETRY_INTERVAL, catchUp));
    }

    PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, PermissionVersions permissionVersions,
                           ProjectSockets sockets, NatsSettings settings, Wiring wiring) {
        this(evictors, List.of(), permissionVersions, sockets, settings, wiring);
    }

    PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, List<ProjectCacheEvictor> standingEvictors,
                           PermissionVersions permissionVersions, ProjectSockets sockets,
                           NatsSettings settings, Wiring wiring) {
        this(evictors, standingEvictors, List.of(), permissionVersions, sockets, settings, wiring);
    }

    PolicyChangeSubscriber(List<ProjectCacheEvictor> evictors, List<ProjectCacheEvictor> standingEvictors,
                           List<ProjectCacheEvictor> closeAtOnceEvictors,
                           PermissionVersions permissionVersions, ProjectSockets sockets,
                           NatsSettings settings, Wiring wiring) {
        this.wiring = wiring;
        this.standingEvictors = List.copyOf(standingEvictors);
        this.closeAtOnceEvictors = List.copyOf(closeAtOnceEvictors);
        this.evictors = List.copyOf(evictors);
        this.permissionVersions = permissionVersions;
        this.sockets = sockets;
        this.settings = settings;
    }

    public void start() {
        if (!settings.enabled()) {
            log.info("Policy-change subscriber disabled (app.nats.enabled=false); "
                    + "policy cache converges via TTL only");
            return;
        }
        if (connectAndSubscribe()) {
            return;
        }
        // NATS may be down while the engine boots: try again until it answers or the subscriber stops.
        retrier = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "policy-change-connect");
            thread.setDaemon(true);
            return thread;
        });
        long period = wiring.retryInterval().toMillis();
        retrier.scheduleWithFixedDelay(this::retryUntilConnected, period, period, TimeUnit.MILLISECONDS);
    }

    private void retryUntilConnected() {
        if (connectAndSubscribe()) {
            retrier.shutdown();
            if (running.get()) {
                log.info("Policy-change subscriber connected late; evicting everything held, signals were missed");
                wiring.catchUp().run();
                settleOpenSockets();
            }
        }
    }

    /**
     * A permission change made while NATS was down was never signalled, and the evicted documents leave no earlier
     * copy to compare a refresh with. So every project that has sockets is settled as a signal would: against the
     * document as it is now, the sockets opened under another one closing.
     */
    private void settleOpenSockets() {
        if (sockets == null || permissionVersions == null) {
            return;
        }
        for (String projectId : sockets.projectsWithSockets()) {
            try {
                settleSockets(projectId, false);
            } catch (RuntimeException e) {
                log.error("Settling the sockets of project {} after the late connect failed; closing them", projectId, e);
                sockets.closeForPermissionChange(projectId);
            }
        }
    }

    /** The dial options, with the listener that catches up after a reconnect. */
    Options options() {
        return NatsOptionsFactory
                .builder(settings.url(), settings.username(), settings.password(), settings.inboxPrefix())
                .connectionListener((conn, event) -> connectionEvent(event))
                .build();
    }

    /** A reconnect missed every signal sent while the bus was unreachable: evict what is held and settle the sockets. */
    void connectionEvent(ConnectionListener.Events event) {
        if (event != ConnectionListener.Events.RECONNECTED) {
            return;
        }
        log.info("Policy-change subscriber reconnected; evicting everything held, signals were missed");
        try {
            wiring.catchUp().run();
        } catch (RuntimeException e) {
            log.error("Evicting after the NATS reconnect failed; the TTL still converges", e);
        }
        settleOpenSockets();
    }

    /** True once subscribed, or once stopped, when there is nothing left to try. */
    private synchronized boolean connectAndSubscribe() {
        if (stopped) {
            return true;
        }
        try {
            connection = wiring.connector().connect(options());
            dispatcher = connection.createDispatcher(this::handleMessage);
            dispatcher.subscribe(SUBJECT);
            running.set(true);
            log.info("Policy-change subscriber started - subscribing to '{}'", SUBJECT);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Interrupted while starting policy-change subscriber", e);
            closeConnection();
            return true;
        } catch (Exception e) {
            log.warn("Policy-change subscriber not connected yet, retrying in {}: {}", wiring.retryInterval(),
                    e.getMessage());
            closeConnection();
            return false;
        }
    }

    /** A connection that did not end up subscribed is closed, not left to leak while the next attempt opens another. */
    private void closeConnection() {
        Connection open = connection;
        connection = null;
        dispatcher = null;
        if (open == null) {
            return;
        }
        try {
            open.close();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.debug("Closing an unsubscribed NATS connection failed: {}", e.getMessage());
        }
    }

    /** Registers what stops with the subscriber, such as the sweeper of open sockets. */
    public synchronized void onStop(Runnable hook) {
        stopHooks.add(hook);
    }

    public synchronized void stop() {
        stopped = true;
        stopHooks.forEach(Runnable::run);
        if (retrier != null) {
            retrier.shutdownNow();
        }
        try {
            if (connection != null) {
                connection.close();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        running.set(false);
    }

    public boolean isRunning() {
        return running.get();
    }

    private void handleMessage(Message msg) {
        try {
            evictFor(msg.getSubject(), msg.getData());
        } catch (Exception e) {
            // Never let a bad message kill the dispatcher; TTL still converges.
            log.error("Failed to process policy-change message: subject={}", msg.getSubject(), e);
        }
    }

    /**
     * Evicts the project named by {@code subject}'s 2nd token. Ignores any subject
     * that is not exactly {@code policies.{projectId}.changed} with a single,
     * non-empty, non-wildcard project token — dropping an invalidation is safe
     * (TTL catches up), acting on a malformed one is not.
     */
    public void evictFor(String subject) {
        evictFor(subject, null);
    }

    /** As {@link #evictFor(String)}, the kind in {@code payload} deciding whether the standing holders go too. */
    public void evictFor(String subject, byte[] payload) {
        String projectId = parseProjectId(subject);
        if (projectId == null) {
            log.warn("Ignoring policy-change on malformed subject: {}", subject);
            return;
        }
        Reach reach = reachOf(payload);
        log.info("Policy change for project {} - evicting cached policies and engines{}", projectId,
                reach == Reach.ROUTINE ? "" : " and what serves the project");
        boolean watched = sockets != null && sockets.hasSockets(projectId);
        RuntimeException failure = reach == Reach.UNAVAILABLE ? evictEach(closeAtOnceEvictors, projectId, null) : null;
        failure = reach == Reach.ROUTINE ? failure : evictEach(standingEvictors, projectId, failure);
        failure = evictEach(evictors, projectId, failure);
        if (watched) {
            if (reach == Reach.UNAVAILABLE) {
                sockets.closeProjectUnavailable(projectId);
            } else {
                settleSockets(projectId, failure != null);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** Routine for a {@link #ROUTINE_KINDS} kind, standing for a credential, and unavailable for anything else, an unreadable kind included. */
    private static Reach reachOf(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return Reach.UNAVAILABLE;
        }
        try {
            JsonNode kind = JSON.readTree(payload).get("kind");
            if (kind == null || !kind.isTextual()) {
                return Reach.UNAVAILABLE;
            }
            if (ROUTINE_KINDS.contains(kind.asText())) {
                return Reach.ROUTINE;
            }
            return CREDENTIAL_KIND.equals(kind.asText()) ? Reach.STANDING : Reach.UNAVAILABLE;
        } catch (IOException _) {
            return Reach.UNAVAILABLE;
        }
    }

    /** Every holder is asked even if one fails; the first failure is returned. */
    private static RuntimeException evictEach(List<ProjectCacheEvictor> holders, String projectId, RuntimeException failure) {
        RuntimeException first = failure;
        for (ProjectCacheEvictor evictor : holders) {
            try {
                evictor.evict(projectId);
            } catch (RuntimeException e) {
                first = first == null ? e : first;
            }
        }
        return first;
    }

    /**
     * The sockets stream under the plan worked out when each subscription opened, so only a close protects them
     * from a permission change. An event that leaves the document as the sockets hold it (a plain statement run in
     * Studio publishes one too) closes nothing. When the document cannot be read back, or anything failed on the
     * way, every socket of the project closes: they subscribe again under whatever is current.
     */
    private void settleSockets(String projectId, boolean failed) {
        OptionalLong current = failed ? OptionalLong.empty() : permissionVersions.current(projectId);
        if (current.isPresent()) {
            sockets.permissionsAre(projectId, current.getAsLong());
        } else {
            sockets.closeForPermissionChange(projectId);
        }
    }

    static String parseProjectId(String subject) {
        if (subject == null) {
            return null;
        }
        String[] tokens = subject.split("\\.", -1);
        if (tokens.length != 3 || !"policies".equals(tokens[0]) || !"changed".equals(tokens[2])) {
            return null;
        }
        String projectId = tokens[1];
        if (projectId.isBlank() || projectId.contains("*") || projectId.contains(">")) {
            return null;
        }
        return projectId;
    }
}
