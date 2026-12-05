package io.github.excalibase.admin;

import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.security.DatabaseIdLookupException;
import io.github.excalibase.security.DatabaseIds;
import io.github.excalibase.security.ProjectLookupThrottledException;
import io.github.excalibase.security.UnknownProjectException;
import io.micronaut.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** The admin port is addressed by internal keys: a db- id that is an alias of another key is not served there. */
class AdminCallerDatabaseIdTest {

    private static final String KEY = "proj-abc";
    private static final String ALIAS = "db-abc";

    private final List<String> required = new ArrayList<>();

    private AdminCaller callerWith(DatabaseIds ids) {
        return new AdminCaller(mock(AccessPlans.class), required::add, new JwtEnabledSetting("true"), ids);
    }

    @Test
    @DisplayName("an alias of another key is a 404 and never reaches the project check")
    void aliasIsRefused() {
        HttpResponse<Object> refusal = callerWith((id, client) -> KEY).refuseUnknown(ALIAS);

        assertThat(refusal.code()).isEqualTo(404);
        assertThat(required).isEmpty();
    }

    @Test
    @DisplayName("a key is served, and a database whose key is its own db- id too")
    void keysAreServed() {
        DatabaseIds ids = (id, client) -> id;

        assertThat(callerWith(ids).refuseUnknown(KEY)).isNull();
        assertThat(callerWith(ids).refuseUnknown(ALIAS)).isNull();
        assertThat(required).containsExactly(KEY, ALIAS);
    }

    @Test
    @DisplayName("with the switch off nothing changes")
    void switchOffChangesNothing() {
        assertThat(callerWith(DatabaseIds.off()).refuseUnknown(ALIAS)).isNull();
        assertThat(required).containsExactly(ALIAS);
    }

    @Test
    @DisplayName("an unknown db- id is a 404, a platform that cannot answer a 503, too many lookups a 429")
    void failuresAreRefused() {
        assertThat(callerWith((id, client) -> {
            throw new UnknownProjectException(id);
        }).refuseUnknown(ALIAS).code()).isEqualTo(404);
        assertThat(callerWith((id, client) -> {
            throw new DatabaseIdLookupException("down", null);
        }).refuseUnknown(ALIAS).code()).isEqualTo(503);
        assertThat(callerWith((id, client) -> {
            throw new ProjectLookupThrottledException();
        }).refuseUnknown(ALIAS).code()).isEqualTo(429);
        assertThat(required).isEmpty();
    }
}
