package io.github.excalibase.cdc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.nats.NatsOptionsFactory;
import io.nats.client.*;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.DeliverPolicy;
import io.nats.client.api.MessageGetRequest;
import io.nats.client.api.MessageInfo;
import io.nats.client.api.StreamInfo;
import io.nats.client.api.StreamState;
import io.nats.client.impl.NatsJetStreamMetaData;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.annotation.Context;

import java.io.IOException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * NATS-backed CDC consumer. Only activates when {@code app.nats.enabled=true}.
 * Subscribes to CDC events from excalibase-watcher via JetStream and routes them
 * through {@link SubscriptionService} to WebSocket subscribers.
 */
@Context
public class NatsCDCService {

    private static final Logger log = LoggerFactory.getLogger(NatsCDCService.class);
    // A failed schema reload is retried a few times, spaced out, then given up.
    private static final Duration REDELIVERY_DELAY = Duration.ofSeconds(5);
    private static final int MAX_DELIVERIES = 5;
    // JetStream's "consumer not found" (API code 10014, HTTP-style 404).
    private static final int CONSUMER_NOT_FOUND = 10014;
    private static final int NOT_FOUND = 404;
    private static final Duration COMPARE_WAIT = Duration.ofSeconds(2);

    private final SubscriptionService subscriptionService;
    private final ObjectMapper objectMapper;
    private final List<Runnable> schemaReloadCallbacks = new CopyOnWriteArrayList<>();
    private final List<Consumer<String>> changesMissedCallbacks = new CopyOnWriteArrayList<>();
    /** The server dropped our consumer and its successor is not there yet. */
    private boolean consumerLost;
    /** What was found while replacing it, kept until the successor is there: the store is another one; tell. */
    private boolean startAnew;
    private boolean missed;
    /** Drops of the connection so far: after one, the store may be an older one that lost changes never seen here. */
    private final AtomicLong dropCount = new AtomicLong();
    /** How many of them came before a moment at which everything stored had been received. */
    private long caughtUpDrops;
    /** Stream numbers of changes taken and not done: a new consumer that goes on behind them does not bring them. */
    private final Set<Long> unfinished = ConcurrentHashMap.newKeySet();
    /** The newest stream and consumer positions received; a jump past either means something did not arrive. */
    private volatile long lastStreamSequence;
    private final AtomicLong lastConsumerSequence = new AtomicLong();
    /** What had been received at the last check, when the stream already held more; -1 when it did not. */
    private long behindAt = -1;
    /** The newest change received or seen stored; its number and time of storing say which one it is. */
    private final AtomicReference<Position> newest = new AtomicReference<>();
    /** The newest change at the last check: the next one looks whether the store still holds it. */
    private Position checked;
    /** The newest one found unchanged at the last check: asked once more, one answer can be behind. */
    private Position again;
    /** That change at every drop of the connection, until each was looked up in the stream again. */
    private final Deque<Position> atDrops = new ConcurrentLinkedDeque<>();
    /** Set where a jump is seen, reported by the next check: many jumps in between are one report. */
    private final AtomicBoolean sequenceLost = new AtomicBoolean();

    private record Position(long sequence, ZonedDateTime storedAt) {
    }

    /** What the store turned out to be, compared with the changes we know. */
    private enum Store { SAME, OTHER, UNKNOWN }

    /** What the server says about our consumer. */
    private enum Served { YES, GONE, NO_ANSWER }

    @Value("${app.nats.enabled:false}")
    private boolean natsEnabled;

    @Value("${app.nats.url:nats://localhost:4222}")
    private String natsUrl;

    @Value("${app.nats.stream-name:CDC}")
    private String streamName;

    @Value("${app.nats.subject-prefix:cdc}")
    private String subjectPrefix;

    /**
     * When true, the subject shape is {@code {prefix}.{tenantId}.{schema}.{table}} and the
     * tenantId is parsed out of each event's subject. When false, subjects are the legacy
     * single-tenant shape {@code {prefix}.{schema}.{table}} and events publish with null tenant.
     */
    @Value("${app.nats.tenant-in-subject:false}")
    private boolean tenantInSubject;

    /** Bus principal for the read plane. Blank connects anonymously (local dev). */
    @Value("${app.nats.username:}")
    private String natsUsername;

    @Value("${app.nats.password:}")
    private String natsPassword;

    /** Reply-inbox prefix this principal is permitted to subscribe to. */
    @Value("${app.nats.inbox-prefix:}")
    private String natsInboxPrefix;

    @Value("${app.nats.resubscribe-interval:5s}")
    private Duration resubscribeInterval = Duration.ofSeconds(5);

    private Connection natsConnection;
    private Dispatcher dispatcher;
    private JetStreamSubscription subscription;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService watchdog;

    public NatsCDCService(SubscriptionService subscriptionService, ObjectMapper objectMapper) {
        this.subscriptionService = subscriptionService;
        this.objectMapper = objectMapper;
    }

    /**
     * Add a callback to be invoked when a DDL event is received (for schema reload).
     * Multiple callbacks are supported.
     */
    public void setSchemaReloadCallback(Runnable callback) {
        this.schemaReloadCallbacks.add(callback);
    }

    /**
     * Add a callback for changes that will never arrive. It is given the project whose changes they were, or
     * {@code null} when they were anybody's: whoever follows the changes has to read again.
     */
    public void setChangesMissedCallback(Consumer<String> callback) {
        this.changesMissedCallbacks.add(callback);
    }

    private void changesMissed(String project) {
        // A schema change may be among them. The sockets close even when the reload fails.
        try {
            schemaReloadCallbacks.forEach(Runnable::run);
        } finally {
            changesMissedCallbacks.forEach(callback -> callback.accept(project));
        }
    }

    @PostConstruct
    public void start() {
        if (!natsEnabled) {
            log.info("NATS CDC service disabled (app.nats.enabled=false)");
            return;
        }
        ensureSubscribed();
        // The stream may not exist yet, NATS may be down, or a restart may have
        // dropped this replica's consumer: check again until stopped (EXC-612).
        watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "nats-cdc-resubscribe");
            thread.setDaemon(true);
            return thread;
        });
        long period = resubscribeInterval.toMillis();
        watchdog.scheduleWithFixedDelay(this::ensureSubscribed, period, period, TimeUnit.MILLISECONDS);
    }

    void onConnectionEvent(ConnectionListener.Events type) {
        log.debug("NATS connection event: {}", type);
        if (type == ConnectionListener.Events.DISCONNECTED) {
            dropCount.incrementAndGet();
            Position position = newest.get();
            // The first may be under lookup just now, so only behind it an equal one is enough for both.
            boolean noted = atDrops.size() > 1 && atDrops.peekLast().equals(position);
            if (position != null && !noted) {
                atDrops.add(position);
            }
        }
    }

    /** Connects and subscribes when not subscribed, or when the server no longer has the consumer. */
    synchronized void ensureSubscribed() {
        try {
            if (natsConnection == null) {
                natsConnection = Nats.connect(NatsOptionsFactory
                        .builder(natsUrl, natsUsername, natsPassword, natsInboxPrefix)
                        .connectionListener((conn, type) -> onConnectionEvent(type))
                        .build());
                dispatcher = natsConnection.createDispatcher();
            }
            if (sequenceLost.getAndSet(false)) {
                log.warn("Changes did not arrive from stream '{}'; change streams close to be opened again", streamName);
                changesMissed(null);
            }
            if (subscription != null) {
                long drops = dropCount.get(); // before the questions: a drop during them stays open
                // First: the check for silence must not take another store's last change for one of ours.
                // Servers can come back older while this connection stays: no drop says so.
                Position known = newest.get();
                if (checked != null && !checked.equals(known)) {
                    atDrops.add(checked);
                }
                checked = known; // before the lookup, which may fail: the next check must not add the same one again
                startAnew = anotherStore();
                Served served = startAnew ? Served.GONE : served();
                if (served != Served.GONE && !silent(served == Served.YES, drops)) {
                    return;
                }
                log.warn("NATS CDC consumer is gone from stream '{}' or delivers nothing; subscribing again", streamName);
                dispatcher.unsubscribe(subscription);
                subscription = null;
                running.set(false);
                consumerLost = true;
            }
            subscribe();
            // Only once the new consumer is there: what is published from here on arrives.
            consumerLost = false;
            startAnew = false;
            if (missed) {
                missed = false;
                changesMissed(null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("NATS CDC service not subscribed yet, retrying in {}: {}", resubscribeInterval, e.getMessage());
        }
    }

    private void subscribe() throws IOException, JetStreamApiException, InterruptedException {
        // Realtime is live fan-out: every replica needs every event, and a
        // replica that restarts has no clients left to replay history to.
        // The server keeps the consumer's position, so a restart of it skips nothing.
        String subject = subjectPrefix + ".>";
        long dropsBefore = dropCount.get();
        List<Position> drops = List.copyOf(atDrops);
        atDrops.clear(); // before the question: a drop after it is looked up
        boolean made = false;
        try {
            subscribeAfter(subject, drops);
            made = true;
            caughtUpDrops = dropsBefore; // told now if it had to be
        } finally {
            if (!made) {
                drops.reversed().forEach(atDrops::addFirst); // still to be looked up
            }
        }
        running.set(true);
        log.info("NATS CDC service started - subscribing to '{}' on stream '{}'", subject, streamName);
    }

    private void subscribeAfter(String subject, List<Position> drops)
            throws IOException, JetStreamApiException, InterruptedException {
        StreamInfo stream = natsConnection.jetStreamManagement().getStreamInfo(streamName);
        long after = consumerLost ? goOnAfter(stream.getStreamState(), drops) : startAfter(stream.getStreamState());
        lastConsumerSequence.set(0);
        behindAt = -1;
        checked = null;
        again = null;
        // As many copies as the stream has: one copy goes silent for as long as its server is down.
        ConsumerConfiguration cc = ConsumerConfiguration.builder()
                .numReplicas(stream.getConfiguration().getReplicas())
                .deliverPolicy(DeliverPolicy.ByStartSequence)
                .startSequence(after + 1)
                .maxDeliver(MAX_DELIVERIES)
                .build();
        PushSubscribeOptions opts = PushSubscribeOptions.builder()
                .stream(streamName)
                .configuration(cc)
                .build();
        JetStream js = natsConnection.jetStream();
        subscription = js.subscribe(subject, dispatcher, this::handleMessage, false, opts);
    }

    /** A consumer with nothing before it: what the stream holds by now is nobody's to deliver. */
    private long startAfter(StreamState state) {
        lastStreamSequence = state.getLastSequence();
        newest.set(lastStreamSequence == 0 ? null : new Position(lastStreamSequence, state.getLastTime()));
        unfinished.clear();
        return lastStreamSequence;
    }

    /**
     * Where the successor of a lost consumer starts: after the last change received, so that everything stored
     * since arrives. Only another store is started new. Nothing is told when the store is shown to be the same one,
     * holds everything after that change, and no drop of the connection is left that was not caught up.
     */
    private long goOnAfter(StreamState state, List<Position> drops) throws InterruptedException {
        startAnew |= state.getLastSequence() < lastStreamSequence;
        if (!startAnew) {
            Store store = compare(drops, state.getFirstSequence());
            startAnew = store == Store.OTHER;
            missed |= store == Store.UNKNOWN || state.getFirstSequence() > lastStreamSequence + 1
                    || !unfinished.isEmpty() || dropCount.get() > caughtUpDrops;
        }
        if (startAnew) {
            missed = true;
            return startAfter(state);
        }
        unfinished.clear();
        // What was dropped is told now; a consumer behind it would look silent for good on an emptied stream.
        long after = Math.max(lastStreamSequence, state.getFirstSequence() - 1);
        lastStreamSequence = after;
        return after;
    }

    /**
     * Compares the changes noted at drops that were not looked up yet, or without any the newest one known, with
     * what the stream holds under their numbers. A store that holds that change holds the ones before it too.
     */
    private Store compare(List<Position> drops, long firstStored) throws InterruptedException {
        Position known = newest.get();
        List<Position> held = !drops.isEmpty() || known == null ? drops : List.of(known);
        Store store = held.isEmpty() ? Store.UNKNOWN : Store.SAME;
        for (Position position : held) {
            boolean dropped = position.sequence() < firstStored;
            MessageInfo found = dropped ? null : storedUnder(position.sequence());
            if (found == null && !dropped) {
                return Store.UNKNOWN; // no answer: each further question would only hold up the new consumer
            }
            if (found == null || found.hasError()) {
                store = Store.UNKNOWN;
            } else if (!found.getTime().isEqual(position.storedAt())) {
                return Store.OTHER;
            }
        }
        return store;
    }

    /**
     * True when the stream held more than was received at the last check already and nothing came since. The server
     * can keep a consumer it no longer serves, after all its copies restarted, and then does not say it is gone.
     * True at once when the stream holds less than was received: it came back with an older store, and the consumer
     * would wait for numbers that new changes reach only later.
     * With a consumer the server says it serves, and everything stored received, the drops so far are caught up.
     */
    private boolean silent(boolean served, long drops) {
        long received = lastStreamSequence;
        long stored;
        ZonedDateTime storedAt;
        try {
            StreamState state = natsConnection.jetStreamManagement().getStreamInfo(streamName).getStreamState();
            stored = state.getLastSequence();
            storedAt = state.getLastTime();
        } catch (IOException | JetStreamApiException | IllegalStateException e) {
            log.debug("Could not ask stream '{}' for its last change: {}", streamName, e.getMessage());
            behindAt = -1;
            return false;
        }
        if (stored < received) {
            return true;
        }
        // Not while a drop is still to be looked up: this may be another store's change.
        if (served && stored <= lastStreamSequence) { // read again: changes came while the stream was asked
            caughtUpDrops = drops;
        }
        if (stored > 0 && storedAt != null && atDrops.isEmpty()) { // number 0 names no change: nothing to look up
            note(new Position(stored, storedAt));
        }
        boolean nothingCame = stored > received && behindAt == received;
        behindAt = stored > received ? received : -1;
        return nothingCame;
    }

    /**
     * True when the server came back with an older store that new changes have filled past what was received: the
     * consumer goes on behind them, without a hole in its numbers. Asked once after each drop, by reading the last
     * change of before it again: under its number stands another change then.
     */
    private boolean anotherStore() throws InterruptedException {
        Position second = again;
        again = null;
        if (second != null) {
            atDrops.addFirst(second);
        }
        for (Position last = atDrops.peek(); last != null; last = atDrops.peek()) {
            if (natsConnection.getStatus() != Connection.Status.CONNECTED) {
                return false;
            }
            MessageInfo found = storedUnder(last.sequence());
            if (found == null) {
                return false; // no answer yet: the next check asks again
            }
            atDrops.poll();
            if (!found.hasError() && !found.getTime().isEqual(last.storedAt())) {
                return true;
            }
            if (!last.equals(second)) {
                again = last;
            }
        }
        return false;
    }

    /**
     * What the stream's leader holds under this number, an error when nothing; null without an answer. Asked by
     * hand: the client's own getMessage goes to any server of a stream with direct reads, also to one left behind.
     */
    private MessageInfo storedUnder(long sequence) throws InterruptedException {
        Message answer = natsConnection.request("$JS.API.STREAM.MSG.GET." + streamName,
                MessageGetRequest.seqBytes(sequence), COMPARE_WAIT);
        MessageInfo found = answer == null ? null : new MessageInfo(answer, streamName, false);
        return found == null || found.hasError() && found.getErrorCode() != NOT_FOUND ? null : found;
    }

    /** Gone only when the server answers that the consumer does not exist. */
    private Served served() {
        if (natsConnection.getStatus() != Connection.Status.CONNECTED) {
            return Served.NO_ANSWER;
        }
        try {
            // The client answers null, not an error, for a consumer the server lacks.
            return subscription.getConsumerInfo() != null ? Served.YES : Served.GONE;
        } catch (JetStreamApiException e) {
            return e.getApiErrorCode() == CONSUMER_NOT_FOUND || e.getErrorCode() == NOT_FOUND
                    ? Served.GONE : Served.NO_ANSWER;
        } catch (IOException | IllegalStateException e) {
            return Served.NO_ANSWER;
        }
    }

    @PreDestroy
    public void stop() {
        if (watchdog != null) {
            watchdog.shutdownNow();
        }
        synchronized (this) {
            if (dispatcher != null && subscription != null) {
                dispatcher.unsubscribe(subscription);
            }
            try {
                if (natsConnection != null) {
                    natsConnection.close();
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            running.set(false);
        }
        log.info("NATS CDC service stopped");
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Notes where a message stands. The consumer's numbers have no holes unless a delivery was lost on its way.
     * The stream's have one where a message is no longer stored: that matters when the store has dropped its
     * oldest past what was received, not when single messages were removed from the middle.
     */
    private void notePosition(Message msg) {
        if (!msg.isJetStream()) {
            return;
        }
        NatsJetStreamMetaData position = msg.metaData();
        long streamSequence = position.streamSequence();
        long consumerSequence = position.consumerSequence();
        if (!sequenceLost.get() && (consumerSequence > lastConsumerSequence.get() + 1
                || streamSequence > lastStreamSequence + 1 && droppedPast(lastStreamSequence))) {
            sequenceLost.set(true);
        }
        if (streamSequence >= lastStreamSequence) {
            lastStreamSequence = streamSequence;
            note(new Position(streamSequence, position.timestamp()));
        }
        lastConsumerSequence.accumulateAndGet(consumerSequence, Math::max);
    }

    private void note(Position position) {
        newest.accumulateAndGet(position,
                (known, next) -> known == null || next.sequence() >= known.sequence() ? next : known);
    }

    /** Whether the message after this position is gone from the store; an unanswered question counts as gone. */
    private boolean droppedPast(long sequence) {
        try {
            return natsConnection.jetStreamManagement().getStreamInfo(streamName)
                    .getStreamState().getFirstSequence() > sequence + 1;
        } catch (IOException | JetStreamApiException e) {
            log.warn("Could not ask stream '{}' what it still holds: {}", streamName, e.getMessage());
            return true;
        }
    }

    private void handleMessage(Message msg) {
        long sequence = msg.isJetStream() ? msg.metaData().streamSequence() : 0;
        unfinished.add(sequence); // before its number counts as received
        notePosition(msg);
        CDCEvent event;
        try {
            event = objectMapper.readValue(msg.getData(), CDCEvent.class);
        } catch (IOException e) {
            log.error("Dropping unreadable NATS CDC message: subject={}", msg.getSubject(), e);
            msg.term();
            unfinished.remove(sequence);
            return;
        }
        try {
            dispatch(msg, event);
            msg.ack();
            unfinished.remove(sequence);
        } catch (RuntimeException e) {
            log.error("Failed to process NATS CDC message, asking for redelivery: subject={}", msg.getSubject(), e);
            msg.nakWithDelay(REDELIVERY_DELAY);
        }
    }

    private void dispatch(Message msg, CDCEvent event) {
        if ("DDL".equals(event.type())) {
            log.info("DDL event received - reloading schema");
            schemaReloadCallbacks.forEach(Runnable::run);
            return;
        }
        if ("GAP".equals(event.type())) {
            String project = tenantInSubject ? parseTenantId(msg.getSubject(), event) : null;
            if (tenantInSubject && project == null) {
                log.warn("Ignoring a gap event whose subject names no project: {}", msg.getSubject());
                return;
            }
            log.warn("Changes were missed for project '{}'; its change streams close to be opened again", project);
            changesMissed(project);
            return;
        }
        if (event.table() != null && isDmlEvent(event)) {
            String tenantId = tenantInSubject ? parseTenantId(msg.getSubject(), event) : null;
            subscriptionService.publish(tenantId, event);
        }
    }

    /**
     * Extract tenantId from a CDC subject. The subject shape is
     * {@code {prefix}.[tenantTokens...].{schema}.{table}}. Since schema and table are the
     * last two tokens (watcher guarantee), everything between {@code prefix} and those two
     * tokens is the tenant identifier. Returns {@code null} when no tenant segment is present.
     */
    String parseTenantId(String subject, CDCEvent event) {
        if (subject == null || event == null) return null;
        String head = subjectPrefix + ".";
        if (!subject.startsWith(head)) {
            return null;
        }
        String afterHead = subject.substring(head.length());
        String tenant = tenantBefore(afterHead, event.schema() + "." + event.table());
        // the watcher turns a dot inside a name (a collection such as fs.files) into an underscore in the subject
        return tenant != null ? tenant
                : tenantBefore(afterHead, subjectToken(event.schema()) + "." + subjectToken(event.table()));
    }

    /** The tokens before {@code .schema.table}, or {@code null} when the subject does not end in those whole tokens. */
    private static String tenantBefore(String afterHead, String schemaTable) {
        String boundary = "." + schemaTable;
        if (!afterHead.endsWith(boundary)) {
            return null;
        }
        String tenant = afterHead.substring(0, afterHead.length() - boundary.length());
        return tenant.isEmpty() ? null : tenant;
    }

    /** A name as the watcher writes it into one subject token: separators, wildcards and whitespace become {@code _}. */
    private static String subjectToken(String name) {
        String text = String.valueOf(name);
        StringBuilder token = new StringBuilder(text.length());
        text.codePoints().forEach(point -> token.appendCodePoint(point == '.' || point == '*' || point == '>'
                || Character.isWhitespace(point) || Character.isSpaceChar(point) || Character.isISOControl(point) ? '_' : point));
        return token.toString();
    }

    private boolean isDmlEvent(CDCEvent event) {
        String type = event.type();
        return "INSERT".equals(type) || "UPDATE".equals(type) || "DELETE".equals(type);
    }
}
