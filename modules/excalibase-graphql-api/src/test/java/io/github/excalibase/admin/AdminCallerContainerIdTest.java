package io.github.excalibase.admin;

import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.security.DatabaseIds;
import io.github.excalibase.security.KnownProjects;
import io.micronaut.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** A project container id (prj-) is not a database: the admin API refuses it and never guesses which database is meant. */
class AdminCallerContainerIdTest {

    private static final String PINNED = "proj-abc";
    private static final String CONTAINER = "prj-aaaaaaaaaaaa";

    private static AdminCaller pinnedCaller() {
        return new AdminCaller(mock(AccessPlans.class), KnownProjects.pinned(PINNED), new JwtEnabledSetting("true"), DatabaseIds.off());
    }

    @Test
    @DisplayName("a container id is a 404 project_not_found on the admin API")
    void containerIdIsRefused() {
        HttpResponse<Object> refusal = pinnedCaller().refuseUnknown(CONTAINER);

        assertThat(refusal).isNotNull();
        assertThat(refusal.code()).isEqualTo(404);
        assertThat(String.valueOf(refusal.body())).contains("project_not_found");
    }

    @Test
    @DisplayName("the pinned database is still served beside it")
    void pinnedDatabaseIsServed() {
        assertThat(pinnedCaller().refuseUnknown(PINNED)).isNull();
    }
}
