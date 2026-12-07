package io.github.excalibase.admin;

import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.security.DatabaseIds;
import io.github.excalibase.security.Principal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdminCallerViewAsUserTest {

    private static final String PROJECT = "proj-admin";
    private static final String ROLE = "user";
    private static final String USER_ID_VARIABLE = "x-excalibase-user-id";

    private final AccessPlans plans = mock(AccessPlans.class);
    private final AdminCaller caller = new AdminCaller(plans, projectId -> { }, new JwtEnabledSetting("true"), DatabaseIds.off());

    private String refusalCode(String viewAs, String userId) {
        when(plans.viewableRoles(PROJECT)).thenReturn(Set.of(ROLE));
        try {
            caller.principalFor(PROJECT, viewAs, userId, null);
            return null;
        } catch (AdminCaller.ViewAsRefused refused) {
            return String.valueOf(refused.response().body());
        }
    }

    @Test
    @DisplayName("a role and a user id give the session that user's id")
    void roleAndUser() {
        when(plans.viewableRoles(PROJECT)).thenReturn(Set.of(ROLE));

        Principal principal = caller.principalFor(PROJECT, ROLE, "ann", null);

        assertThat(principal.sessionVariables(PROJECT)).containsEntry(USER_ID_VARIABLE, "ann");
        assertThat(principal.bypass()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\u0085b", "a\u2028b", "a\u2029b", "a\u202Eb", "a\u200Bb", "tab\there"})
    @DisplayName("a user id with a control, format or line separator character is refused")
    void invisibleCharactersRefused(String userId) {
        assertThat(refusalCode(ROLE, userId)).contains("invalid_user_id");
    }

    @ParameterizedTest
    @ValueSource(strings = {" ann", "ann ", "\u00A0ann"})
    @DisplayName("a user id with whitespace around it is refused, not trimmed")
    void surroundingWhitespaceRefused(String userId) {
        assertThat(refusalCode(ROLE, userId)).contains("invalid_user_id");
    }

    @ParameterizedTest
    @ValueSource(strings = {"service", ""})
    @DisplayName("a user id without a role is refused: service would otherwise see every row")
    void userWithoutRoleRefused(String viewAs) {
        String role = viewAs.isEmpty() ? null : viewAs;

        assertThatThrownBy(() -> caller.principalFor(PROJECT, role, "ann", null))
                .isInstanceOf(AdminCaller.ViewAsRefused.class)
                .satisfies(thrown -> assertThat(((AdminCaller.ViewAsRefused) thrown).response().getStatus().getCode())
                        .isEqualTo(400))
                .satisfies(thrown -> assertThat(String.valueOf(((AdminCaller.ViewAsRefused) thrown).response().body()))
                        .contains("view_as_user_needs_role"));
    }

    @Test
    @DisplayName("service with no user id, or a blank one, is still service")
    void serviceWithoutUser() {
        assertThat(caller.principalFor(PROJECT, null, null, null).bypass()).isTrue();
        assertThat(caller.principalFor(PROJECT, Principal.SERVICE, "", null).bypass()).isTrue();
    }
}
