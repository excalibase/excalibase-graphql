package io.github.excalibase.config.ws;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.cdc.TableRef;
import io.github.excalibase.config.datasource.DatabaseWakingException;
import io.github.excalibase.permissions.PermissionEvaluationException;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.ChangeStreamUnavailableException;
import io.github.excalibase.schema.SchemaUnavailableException;
import io.github.excalibase.schema.SubscriptionsUnsupportedException;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.ProjectWithoutDatabaseException;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentialException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Where both websocket handlers get what a subscription may deliver: the role's access plan decides
 * whether the table can be subscribed to at all, then judges and projects each change. A session with
 * no project in its path is refused: the handshake admits no such session, and none is given the unfiltered stream.
 */
final class RealtimeGate {

    private static final Logger log = LoggerFactory.getLogger(RealtimeGate.class);

    /** The code a subscription is refused under when nothing could deliver it. */
    static final String REALTIME_UNAVAILABLE = "realtime_unavailable";
    private static final String PROJECT_UNAVAILABLE = "project_unavailable";
    /** The start of the refusal for a table the role may read but whose changes never arrive. */
    static final String NOT_FOLLOWED = "Changes cannot be followed on this table: ";

    private RealtimeGate() {
    }

    /**
     * The result of opening a subscription: a delivery rule, or why there is none.
     *
     * @param unavailable the project's permissions cannot be read, so the session must close
     */
    record Opening(Delivery delivery, String refusal, boolean unavailable) {

        static Opening refused(String refusal) {
            return new Opening(null, refusal, false);
        }
    }

    /** One subscription's delivery rule; {@code access} is null for the pass-through path. */
    record Delivery(AccessPlans.RealtimeAccess access) {

        /** The permission document this subscription's plan was built from; negative when there is none. */
        long permissionsVersion() {
            return access == null ? -1 : access.permissionsVersion();
        }

        /** False for a change of another table, or of the other kind (row or document), than this subscription follows. */
        boolean isFor(CDCEvent event) {
            if (access == null) {
                return !event.document();
            }
            return access.documents() == event.document() && access.tableRef().equals(TableRef.of(event));
        }

        /** As {@link #render}, with values written the way a GraphQL query reads them. */
        Optional<Object> renderForGraphql(CDCEvent event, Object parsed) {
            return render(event, parsed)
                    .map(visible -> access == null ? visible : GraphqlChangeFormat.apply(visible, access.table(), access.view()));
        }

        /** The payload the subscriber may see, or empty when this change is not theirs. */
        Optional<Object> render(CDCEvent event, Object parsed) {
            if (access == null) {
                return Optional.of(parsed);
            }
            if (!(parsed instanceof Map<?, ?> data)) {
                return Optional.empty();
            }
            return access.filter().render(event.type(), asRow(data), access.probes())
                    .map(visible -> RestTimeFormat.apply(visible, access.table(), access.view()));
        }
    }

    /** Reads a change's JSON with fractional numbers exact, so a numeric column is judged as the database holds it. */
    static ObjectReader changeReader(ObjectMapper objectMapper) {
        return objectMapper.readerFor(Object.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    /** Writes a change with its null columns: a null value is a value, the API's non-null inclusion would drop it. */
    static ObjectMapper changeWriter(ObjectMapper objectMapper) {
        return objectMapper.copy().setDefaultPropertyInclusion(
                JsonInclude.Value.construct(JsonInclude.Include.ALWAYS, JsonInclude.Include.ALWAYS));
    }

    /**
     * The tenant a subscription is routed under. With tenant-in-subject on, changes arrive under the project in
     * the URL (the token was checked against it); otherwise under the token's tenant, as before.
     */
    static String sinkTenant(WsSession session, boolean tenantInSubject) {
        Map<String, Object> attributes = session.getAttributes();
        Object key = tenantInSubject ? GraphQLWebSocketHandler.SESSION_PROJECT_KEY
                : GraphQLWebSocketHandler.SESSION_TENANT_KEY;
        return (String) attributes.get(key);
    }

    /**
     * @param natsEnabled whether changes reach this engine at all: they come from the watcher over NATS, so without
     *                    it a subscription would be accepted and never deliver, and is refused instead
     */
    static Opening open(AccessPlans plans, WsSession session, String subscriptionKey, boolean natsEnabled) {
        if (!natsEnabled) {
            return Opening.refused(REALTIME_UNAVAILABLE + ": realtime needs NATS (app.nats.enabled=true)");
        }
        String projectId = (String) session.getAttributes().get(GraphQLWebSocketHandler.SESSION_PROJECT_KEY);
        if (projectId == null) {
            return Opening.refused("Unknown project");
        }
        // Production handlers are injected a non-null plan (a missing bean stops the start), so only a handler
        // built by a test of its own reaches the pass-through below.
        if (plans == null) {
            return new Opening(new Delivery(null), null, false);
        }
        Principal principal = GraphQLWebSocketHandler.principalOf(session);
        String orgSlug = principal != null && principal.claims() != null ? principal.claims().orgSlug() : null;
        try {
            return plans.realtime(orgSlug, projectId, principal, subscriptionKey)
                    .map(access -> followable(access)
                            ? new Opening(new Delivery(access), null, false)
                            : Opening.refused(NOT_FOLLOWED + subscriptionKey))
                    .orElseGet(() -> Opening.refused("Unknown subscription: " + subscriptionKey));
        } catch (PermissionsUnavailableException e) {
            return new Opening(null, PermissionsUnavailableException.CODE, true);
        } catch (SurfaceNotServedException _) {
            return Opening.refused(SurfaceNotServedException.CODE);
        } catch (SubscriptionsUnsupportedException e) {
            return Opening.refused(e.getMessage());
        } catch (ChangeStreamUnavailableException e) {
            // The database's settings are for the operator's log, never for whoever opened the subscription.
            log.warn("realtime_refused project={} reason={}", projectId, e.getMessage());
            return Opening.refused(ChangeStreamUnavailableException.CODE);
        } catch (ProjectPausedException | DatabaseWakingException e) {
            return new Opening(null, e.error().code(), true);
        } catch (SchemaUnavailableException e) {
            return new Opening(null, PROJECT_UNAVAILABLE, true);
        } catch (VaultCredentialException | UnknownProjectException | ProjectWithoutDatabaseException e) {
            // The project's record cannot be read just now or is gone; what kind its database is may not be known at all.
            log.warn("realtime_unreadable project={} reason={}", projectId, e.getMessage());
            return new Opening(null, PROJECT_UNAVAILABLE, true);
        } catch (PermissionEvaluationException e) {
            return Opening.refused(e.code());
        } catch (IllegalStateException e) {
            return Opening.refused("Unauthenticated: send connection_init first");
        }
    }

    /**
     * A foreign table's rows live in another server, so no change of theirs ever arrives. Asked only once the role
     * may read the table: one that may not gets the answer an unknown table gets.
     */
    private static boolean followable(AccessPlans.RealtimeAccess access) {
        return access.documents() || access.view() == null || !access.view().isForeignTable(access.table());
    }

    private static Map<String, Object> asRow(Map<?, ?> data) {
        Map<String, Object> row = new LinkedHashMap<>();
        data.forEach((key, value) -> row.put(String.valueOf(key), value));
        return row;
    }
}
