package io.github.excalibase.config.ws;

import io.github.excalibase.cdc.NatsCDCService;
import io.github.excalibase.config.ws.WsSession.CloseStatus;
import io.github.excalibase.http.SocketRestart;
import io.github.excalibase.rls.ProjectSockets;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.JwtService;
import io.github.excalibase.security.RevokedKeys;
import io.micronaut.context.annotation.Value;
import jakarta.annotation.Nullable;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Everything the two WebSocket handlers share to keep one client from hurting the rest: caps on sockets and
 * subscriptions, the {@code connection_init} deadline, closing at token expiry or when a project's permissions
 * change, and the per-session delivery queues.
 */
@Singleton
public class WsRuntime implements ProjectSockets, SocketRestart {

    private static final Logger log = LoggerFactory.getLogger(WsRuntime.class);
    static final String SESSION_CLIENT_KEY = "excalibase.clientAddress";
    private static final String ADMITTED_KEY = "excalibase.ws.admitted";
    static final String INITIALISED_KEY = "excalibase.ws.initialised";
    private static final String OUTBOX_KEY = "excalibase.ws.outbox";
    private static final String EXPIRY_KEY = "excalibase.ws.expiry";
    private static final String VERSIONS_KEY = "excalibase.ws.permissionsVersions";
    private static final Duration KEY_SWEEP_PERIOD = Duration.ofSeconds(3);

    private final WsLimits limits;
    private final ScheduledExecutorService scheduler;
    private final Executor delivery;
    private final Map<String, Integer> socketsByProject = new ConcurrentHashMap<>();
    private final Map<String, Integer> socketsByClient = new ConcurrentHashMap<>();
    private final Map<String, Integer> subscriptionsByProject = new ConcurrentHashMap<>();
    private final Map<String, Set<WsSession>> sessionsByProject = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> permissionGenerations = new ConcurrentHashMap<>();
    private final Map<String, Long> announcedVersions = new ConcurrentHashMap<>();
    private final Set<WsSession> admitted = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    /** When each project's sockets were last closed for missed changes, in {@link System#nanoTime}. */
    private final Map<String, Long> missedClosedAt = new ConcurrentHashMap<>();
    private final Set<String> missedCloseWaiting = ConcurrentHashMap.newKeySet();
    private Duration missedSpread = Duration.ofSeconds(10);
    private Duration missedInterval = Duration.ofMinutes(1);
    private volatile boolean stopping;

    @Inject
    public WsRuntime(
            @Value("${app.overload.max-connections-per-cpu:256}") int connectionsPerCpu,
            @Value("${app.websocket.max-per-project-percent:25}") int projectPercent,
            @Value("${app.websocket.max-per-client-percent:5}") int clientPercent,
            @Value("${app.websocket.init-timeout-seconds:10}") int initTimeoutSeconds,
            @Value("${app.websocket.max-subscriptions-per-session:20}") int subscriptionsPerSession,
            @Value("${app.websocket.max-subscriptions-per-project-per-cpu:250}") int subscriptionsPerProjectPerCpu,
            @Value("${app.websocket.outbox-capacity:256}") int outboxCapacity,
            @Value("${app.websocket.slow-consumer-seconds:10}") int slowConsumerSeconds) {
        this(WsLimits.of(Runtime.getRuntime().availableProcessors(), connectionsPerCpu, projectPercent,
                clientPercent, initTimeoutSeconds, subscriptionsPerSession, subscriptionsPerProjectPerCpu,
                outboxCapacity, slowConsumerSeconds), Executors.newVirtualThreadPerTaskExecutor());
    }

    WsRuntime(WsLimits limits, Executor delivery) {
        this.limits = limits;
        this.delivery = delivery;
        this.scheduler = Executors.newScheduledThreadPool(1, task -> {
            Thread thread = new Thread(task, "ws-runtime");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Limits that never get in the way and deliver on the calling thread, for tests of one handler. */
    static WsRuntime inline() {
        return new WsRuntime(WsLimits.of(1, 1_000_000, 100, 100, 10, 1_000_000, 1_000_000, 1_000_000, 10),
                Runnable::run);
    }

    WsLimits limits() {
        return limits;
    }

    // -- sockets --

    /**
     * Counts a new socket against its project and client; false (nothing counted) when either is at its cap or this
     * engine is stopping, and {@link #refusal} says which.
     */
    boolean admit(WsSession session) {
        Map<String, Object> attributes = session.getAttributes();
        String project = (String) attributes.get(GraphQLWebSocketHandler.SESSION_PROJECT_KEY);
        String client = (String) attributes.get(SESSION_CLIENT_KEY);
        if (project != null && !acquire(socketsByProject, project, limits.maxPerProject())) {
            return false;
        }
        if (client != null && !acquire(socketsByClient, client, limits.maxPerClient())) {
            drop(socketsByProject, project);
            return false;
        }
        attributes.put(ADMITTED_KEY, Boolean.TRUE);
        if (project != null) {
            sessionsByProject.computeIfAbsent(project, key -> ConcurrentHashMap.newKeySet()).add(session);
        }
        admitted.add(session);
        // Looked at after the session is listed, so a stop that starts meanwhile either closes it or is seen here.
        if (stopping) {
            release(session);
            return false;
        }
        return true;
    }

    /** What to close a socket with that {@link #admit} did not take. */
    CloseStatus refusal() {
        return stopping ? WsClose.SERVER_RESTARTING : WsClose.LIMIT;
    }

    /** Gives back what {@link #admit} counted, stops the session's timers and queue. Safe to call twice. */
    void release(WsSession session) {
        Map<String, Object> attributes = session.getAttributes();
        cancelExpiry(attributes);
        Object outbox = attributes.remove(OUTBOX_KEY);
        if (outbox instanceof SessionOutbox queue) {
            queue.close();
        }
        if (attributes.remove(ADMITTED_KEY) == null) {
            return;
        }
        forget(session);
        String project = (String) attributes.get(GraphQLWebSocketHandler.SESSION_PROJECT_KEY);
        drop(socketsByProject, project);
        drop(socketsByClient, (String) attributes.get(SESSION_CLIENT_KEY));
        if (project != null) {
            sessionsByProject.computeIfPresent(project, (key, sessions) -> {
                sessions.remove(session);
                return sessions.isEmpty() ? null : sessions;
            });
        }
    }

    /** Closes the session unless its {@code connection_init} has arrived within the deadline. */
    void expectInit(WsSession session) {
        scheduler.schedule(() -> {
            if (session.isOpen() && !isInitialised(session)) {
                close(session, WsClose.INIT_TIMEOUT);
            }
        }, limits.initTimeout().toMillis(), TimeUnit.MILLISECONDS);
    }

    void initialised(WsSession session) {
        session.getAttributes().put(INITIALISED_KEY, Boolean.TRUE);
    }

    boolean isInitialised(WsSession session) {
        return session.getAttributes().containsKey(INITIALISED_KEY);
    }

    // -- token expiry --

    /** Closes the session when its token's {@code exp} passes; tokens without one are left alone. */
    void closeAtExpiry(WsSession session) {
        Map<String, Object> attributes = session.getAttributes();
        cancelExpiry(attributes);
        Object claims = attributes.get(GraphQLWebSocketHandler.SESSION_CLAIMS_KEY);
        Instant expiry = claims instanceof JwtClaims jwt ? expiryOf(jwt) : null;
        if (expiry == null) {
            return;
        }
        long delay = Math.max(0, expiry.toEpochMilli() - System.currentTimeMillis());
        attributes.put(EXPIRY_KEY, scheduler.schedule(() -> close(session, WsClose.TOKEN_EXPIRED),
                delay, TimeUnit.MILLISECONDS));
    }

    private static void cancelExpiry(Map<String, Object> attributes) {
        if (attributes.remove(EXPIRY_KEY) instanceof ScheduledFuture<?> pending) {
            pending.cancel(false);
        }
    }

    static Instant expiryOf(JwtClaims claims) {
        return JwtService.expiresAt(claims);
    }

    // -- revoked keys and ended sign-ins --

    /** Watches the tokens behind open sockets, when there is a list of revoked ones. */
    @Inject
    void watchRevokedKeys(@Nullable JwtService jwtService) {
        RevokedKeys keys = jwtService == null ? null : jwtService.revokedKeys();
        if (keys != null) {
            long period = KEY_SWEEP_PERIOD.toMillis();
            scheduler.scheduleWithFixedDelay(() -> closeRevokedKeySockets(keys), period, period,
                    TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Closes, as for an expired token, each socket whose API key has been revoked or whose sign-in has ended: the
     * client then tries to sign in again and is refused. Every other socket stays open.
     */
    void closeRevokedKeySockets(RevokedKeys keys) {
        for (WsSession session : Set.copyOf(admitted)) {
            if (session.getAttributes().get(GraphQLWebSocketHandler.SESSION_CLAIMS_KEY) instanceof JwtClaims claims
                    && keys.revoked(claims)) {
                close(session, WsClose.TOKEN_EXPIRED);
            }
        }
    }

    // -- missed changes --

    /** Hears of changes that will never arrive, where changes arrive at all. */
    @Inject
    void watchMissedChanges(@Nullable NatsCDCService changes) {
        if (changes != null) {
            changes.setChangesMissedCallback(this::closeForMissedChanges);
        }
    }

    /** For tests: the time the closes are spread over, and the least time between two rounds for one project. */
    void missedChangesPace(Duration spread, Duration interval) {
        missedSpread = spread;
        missedInterval = interval;
    }

    /**
     * Closes the project's sockets (every project's for {@code null}) with {@link WsClose#CHANGES_MISSED}, spread
     * out so the clients do not all come back at once. At most one round per interval for a project: news that
     * arrives sooner waits for the next round, which also closes those who connected in between.
     */
    void closeForMissedChanges(@Nullable String projectId) {
        if (projectId == null) {
            projectsWithSockets().forEach(this::closeForMissedChanges);
            return;
        }
        synchronized (missedClosedAt) {
            if (missedCloseWaiting.contains(projectId)) {
                return;
            }
            Long last = missedClosedAt.get(projectId);
            long wait = last == null ? 0 : missedInterval.toNanos() - (System.nanoTime() - last);
            if (wait <= 0) {
                closeSpreadOut(projectId);
                return;
            }
            missedCloseWaiting.add(projectId);
            scheduler.schedule(() -> {
                synchronized (missedClosedAt) {
                    missedCloseWaiting.remove(projectId);
                    closeSpreadOut(projectId);
                }
            }, wait, TimeUnit.NANOSECONDS);
        }
    }

    private void closeSpreadOut(String projectId) {
        List<WsSession> sessions = new ArrayList<>(sessionsByProject.getOrDefault(projectId, Set.of()));
        if (sessions.isEmpty()) {
            return;
        }
        missedClosedAt.put(projectId, System.nanoTime());
        Collections.shuffle(sessions);
        log.info("Closing {} WebSocket sessions of project {} over {} ms: changes were missed",
                sessions.size(), projectId, missedSpread.toMillis());
        for (int i = 0; i < sessions.size(); i++) {
            WsSession session = sessions.get(i);
            scheduler.schedule(() -> close(session, WsClose.CHANGES_MISSED),
                    missedSpread.toMillis() * i / sessions.size(), TimeUnit.MILLISECONDS);
        }
    }

    // -- permissions --

    @Override
    public boolean hasSockets(String projectId) {
        Set<WsSession> sessions = sessionsByProject.get(projectId);
        return sessions != null && !sessions.isEmpty();
    }

    @Override
    public Set<String> projectsWithSockets() {
        return Set.copyOf(sessionsByProject.keySet());
    }

    /**
     * Counts the permission changes announced for the session's project; read before a subscription's plan is
     * resolved, so {@link #openedUnder} can tell that one was announced while it was being resolved.
     */
    long permissionGeneration(WsSession session) {
        String project = (String) session.getAttributes().get(GraphQLWebSocketHandler.SESSION_PROJECT_KEY);
        return project == null ? 0 : generationOf(project).get();
    }

    private AtomicLong generationOf(String projectId) {
        return permissionGenerations.computeIfAbsent(projectId, key -> new AtomicLong());
    }

    /**
     * Notes the permission document a subscription of the session was opened under; its plan never changes after.
     * When a change was announced since {@code generationBefore} was read, the plan may be of the old document
     * while the announcement skipped this socket, so the socket closes and false is returned.
     */
    boolean openedUnder(WsSession session, long permissionsVersion, long generationBefore) {
        if (permissionsVersion >= 0) {
            @SuppressWarnings("unchecked")
            Set<Long> versions = (Set<Long>) session.getAttributes()
                    .computeIfAbsent(VERSIONS_KEY, key -> ConcurrentHashMap.<Long>newKeySet());
            versions.add(permissionsVersion);
            String project = (String) session.getAttributes().get(GraphQLWebSocketHandler.SESSION_PROJECT_KEY);
            if (project != null) {
                announcedVersions.putIfAbsent(project, permissionsVersion);
            }
        }
        if (permissionGeneration(session) != generationBefore) {
            close(session, WsClose.PERMISSIONS_CHANGED);
            return false;
        }
        return true;
    }

    /**
     * The project's current permission document is {@code version}: every socket that holds a subscription
     * opened under another one closes, since the change stream filters with the plan worked out when it opened.
     */
    @Override
    public void permissionsAre(String projectId, long version) {
        // An event that finds the document already announced changes nothing for a subscription still resolving.
        Long announced = announcedVersions.put(projectId, version);
        if (announced == null || announced != version) {
            generationOf(projectId).incrementAndGet();
        }
        Set<WsSession> sessions = sessionsByProject.get(projectId);
        if (sessions == null) {
            return;
        }
        for (WsSession session : Set.copyOf(sessions)) {
            if (session.getAttributes().get(VERSIONS_KEY) instanceof Set<?> versions
                    && versions.stream().anyMatch(held -> !Long.valueOf(version).equals(held))) {
                log.info("Closing WebSocket session {} of project {}: permissions changed", session.getId(), projectId);
                close(session, WsClose.PERMISSIONS_CHANGED);
            }
        }
    }

    /** A project's permissions changed: its sockets close so clients subscribe again under the new ones. */
    @Override
    public void closeForPermissionChange(String projectId) {
        closeEverySocketOf(projectId, WsClose.PERMISSIONS_CHANGED);
    }

    /** A project stopped being served: its sockets close, on both WebSocket endpoints, and nothing resubscribes. */
    @Override
    public void closeProjectUnavailable(String projectId) {
        closeEverySocketOf(projectId, WsClose.PROJECT_UNAVAILABLE);
    }

    private void closeEverySocketOf(String projectId, CloseStatus status) {
        announcedVersions.remove(projectId);
        generationOf(projectId).incrementAndGet();
        Set<WsSession> sessions = sessionsByProject.get(projectId);
        if (sessions == null) {
            return;
        }
        log.info("Closing {} WebSocket sessions of project {}: {}", sessions.size(), projectId, status.reason());
        for (WsSession session : Set.copyOf(sessions)) {
            close(session, status);
        }
    }

    // -- subscriptions --

    /** Counts a subscription against the project; false when the project is at its cap. */
    boolean reserveSubscription(WsSession session) {
        String project = (String) session.getAttributes().get(GraphQLWebSocketHandler.SESSION_PROJECT_KEY);
        return project == null || acquire(subscriptionsByProject, project, limits.maxSubscriptionsPerProject());
    }

    /** Gives back a reservation whose subscription never started. */
    void cancelReservation(WsSession session) {
        String project = (String) session.getAttributes().get(GraphQLWebSocketHandler.SESSION_PROJECT_KEY);
        if (project != null) {
            drop(subscriptionsByProject, project);
        }
    }

    /** Wraps a reserved subscription so that disposing it, once, gives the reservation back. */
    Disposable counted(WsSession session, Disposable subscription) {
        String project = (String) session.getAttributes().get(GraphQLWebSocketHandler.SESSION_PROJECT_KEY);
        AtomicBoolean disposed = new AtomicBoolean();
        return () -> {
            if (disposed.compareAndSet(false, true)) {
                subscription.dispose();
                drop(subscriptionsByProject, project);
            }
        };
    }

    boolean atSessionCap(int subscriptions) {
        return subscriptions >= limits.maxSubscriptionsPerSession();
    }

    /** The session's delivery queue, made on first use. */
    SessionOutbox outbox(WsSession session) {
        return (SessionOutbox) session.getAttributes().computeIfAbsent(OUTBOX_KEY,
                key -> new SessionOutbox(session, this, delivery, scheduler, limits));
    }

    // -- stopping --

    @Override
    public boolean closingSockets() {
        return stopping;
    }

    /**
     * Closes every socket with {@link WsClose#SERVER_RESTARTING}, one after another over {@code spread} so that the
     * clients do not all come back at once. Changes already queued for a socket are sent before its close, unless the
     * client does not take them within {@code queueWait}. New sockets are refused from here on. The stage completes
     * when every socket has gone, and no later than a moment after the last close.
     */
    CompletionStage<Void> closeForRestart(Duration spread, Duration queueWait) {
        stopping = true;
        List<WsSession> sessions = new ArrayList<>(admitted);
        Collections.shuffle(sessions);
        if (sessions.isEmpty()) {
            drained.complete(null);
            return drained;
        }
        log.info("Closing {} WebSocket sessions over {} ms: this engine is stopping", sessions.size(), spread.toMillis());
        for (int i = 0; i < sessions.size(); i++) {
            WsSession session = sessions.get(i);
            long delay = spread.toMillis() * i / sessions.size();
            scheduler.schedule(() -> closeAfterQueued(session, queueWait), delay, TimeUnit.MILLISECONDS);
        }
        return drained.completeOnTimeout(null, spread.plus(queueWait.multipliedBy(2)).toMillis(), TimeUnit.MILLISECONDS);
    }

    private void closeAfterQueued(WsSession session, Duration queueWait) {
        Runnable close = () -> close(session, WsClose.SERVER_RESTARTING);
        if (session.getAttributes().get(OUTBOX_KEY) instanceof SessionOutbox queue) {
            queue.finish(close);
            scheduler.schedule(close, queueWait.toMillis(), TimeUnit.MILLISECONDS);
        } else {
            close.run();
        }
    }

    private void forget(WsSession session) {
        admitted.remove(session);
        if (stopping && admitted.isEmpty()) {
            drained.complete(null);
        }
    }

    // -- closing --

    void close(WsSession session, CloseStatus status) {
        try {
            synchronized (WsSession.lockOf(session)) {
                if (session.isOpen()) {
                    session.close(status);
                }
            }
        } catch (IOException | RuntimeException failure) {
            log.debug("Closing session {} failed: {}", session.getId(), failure.toString());
        }
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
        if (delivery instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception failure) {
                log.debug("Delivery executor did not stop cleanly: {}", failure.toString());
            }
        }
    }

    private static boolean acquire(Map<String, Integer> counts, String key, int max) {
        boolean[] admitted = {false};
        counts.compute(key, (name, current) -> {
            int count = current == null ? 0 : current;
            if (count >= max) {
                return current;
            }
            admitted[0] = true;
            return count + 1;
        });
        return admitted[0];
    }

    private static void drop(Map<String, Integer> counts, String key) {
        if (key != null) {
            counts.computeIfPresent(key, (name, count) -> count <= 1 ? null : count - 1);
        }
    }
}
