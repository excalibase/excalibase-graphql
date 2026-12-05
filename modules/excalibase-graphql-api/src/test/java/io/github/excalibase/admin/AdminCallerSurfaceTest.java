package io.github.excalibase.admin;

import io.github.excalibase.security.DatabaseIds;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.metadata.DocumentValidation;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.Principal;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdminCallerSurfaceTest {

    private static final String PROJECT = "proj-doc";
    private static final String HOST = "gw.internal:10260";

    private final AccessPlans plans = mock(AccessPlans.class);
    private final AdminCaller caller = new AdminCaller(plans, projectId -> { }, new JwtEnabledSetting("true"), DatabaseIds.off());
    private final Principal service = caller.principalFor(PROJECT, null);

    @Test
    @DisplayName("a document project on an admin SQL surface is refused 501 surface_not_served, naming no host")
    void documentProjectWithoutDraft_isNotServed() {
        when(plans.planFor(any(), any())).thenThrow(new SurfaceNotServedException(HOST));

        HttpResponse<Object> answer = caller.servedAs(PROJECT, service, HttpRequest.GET("/"), HttpResponse::ok);

        assertThat(answer.getStatus().getCode()).isEqualTo(501);
        assertThat(String.valueOf(answer.body())).contains(SurfaceNotServedException.CODE).doesNotContain(HOST);
    }

    @Test
    @DisplayName("testing a draft on a database that cannot run one is refused 409 draft_unavailable")
    void draftOnUnservedDatabase_isDraftUnavailable() {
        DocumentValidation.Draft draft = new DocumentValidation.Draft(null, List.of());
        when(plans.planForDraft(any(), any(), any())).thenThrow(new SurfaceNotServedException(HOST));

        HttpResponse<Object> answer = caller.servedAs(PROJECT, service, HttpRequest.GET("/"), draft, HttpResponse::ok);

        assertThat(answer.getStatus().getCode()).isEqualTo(409);
        assertThat(String.valueOf(answer.body())).contains("draft_unavailable").doesNotContain(HOST);
    }
}
