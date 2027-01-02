package io.github.excalibase.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Session variables per docs/features/permissions.md §2. */
class PrincipalTest {

    private static final String PROJECT = "proj-a";

    private static JwtClaims passwordToken(Map<String, Object> rawClaims) {
        return new JwtClaims(String.valueOf(rawClaims.get("sub")), PROJECT,
                "org", "app", "Org", (String) rawClaims.get("role"), (String) rawClaims.get("email"),
                (String) rawClaims.get("scope"), 0L, rawClaims, Set.of((String) rawClaims.get("role")));
    }

    private static Map<String, Object> userClaims() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("sub", "42");
        raw.put("email", "alice@test.com");
        raw.put("role", "user");
        raw.put("projectId", PROJECT);
        raw.put("orgSlug", "org");
        raw.put("iss", "excalibase");
        raw.put("aud", List.of("excalibase:" + PROJECT));
        raw.put("exp", 4_000_000_000L);
        raw.put("iat", 1_700_000_000L);
        raw.put("nbf", 1_700_000_000L);
        raw.put("jti", "jti-1");
        raw.put("token_use", "access");
        return raw;
    }

    @Test
    void anonymous_carriesOnlyRoleAndProject() {
        Map<String, String> variables = Principal.anonymous().sessionVariables(PROJECT);

        assertThat(variables).containsOnly(
                Map.entry("x-excalibase-role", "anon"),
                Map.entry("x-excalibase-project-id", PROJECT));
    }

    @Test
    void signedInUser_carriesUserIdEmailAndEveryOtherClaim() {
        Map<String, Object> raw = userClaims();
        raw.put("plan", "gold");
        raw.put("Region", "eu");
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        Map<String, String> variables = principal.sessionVariables(PROJECT);

        assertThat(variables)
                .containsEntry("x-excalibase-role", "user")
                .containsEntry("x-excalibase-project-id", PROJECT)
                .containsEntry("x-excalibase-user-id", "42")
                .containsEntry("x-excalibase-email", "alice@test.com")
                .containsEntry("x-excalibase-plan", "gold")
                .containsEntry("x-excalibase-region", "eu")
                .containsEntry("x-excalibase-sub", "42")
                .containsEntry("x-excalibase-orgslug", "org");
    }

    @Test
    void standardJwtClaimsAndTokenUse_areNotSessionVariables() {
        Principal principal = new Principal("user", false, passwordToken(userClaims()), Map.of());

        assertThat(principal.sessionVariables(PROJECT).keySet()).isNotEmpty().doesNotContain(
                "x-excalibase-iss", "x-excalibase-aud", "x-excalibase-exp", "x-excalibase-iat",
                "x-excalibase-nbf", "x-excalibase-jti", "x-excalibase-token_use",
                "x-excalibase-userid", "x-excalibase-projectid");
    }

    @Test
    void activeRole_winsOverTheRoleClaim() {
        Map<String, Object> raw = userClaims();
        raw.put("allowed_roles", List.of("user", "editor"));
        Principal principal = new Principal("editor", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).containsEntry("x-excalibase-role", "editor");
    }

    @Test
    void userId_isTheSubject() {
        Principal principal = new Principal("user", false, passwordToken(userClaims()), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).containsEntry("x-excalibase-user-id", "42");
    }

    @ParameterizedTest
    @ValueSource(strings = {"user-id", "User-Id", "USER-ID", "user_id", "USER_ID", "userId", "userid", "user"})
    void userId_neverComesFromACustomClaim(String claimName) {
        Map<String, Object> raw = userClaims();
        raw.put(claimName, "forged");
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).containsEntry("x-excalibase-user-id", "42")
                .doesNotContainValue("forged");
    }

    @ParameterizedTest
    @ValueSource(strings = {"public", "service"})
    void apiKeyScopes_haveNoUserId(String scope) {
        Map<String, Object> raw = userClaims();
        raw.put("sub", "apikey:9");
        raw.put("scope", scope);
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).doesNotContainKey("x-excalibase-user-id");
    }

    @Test
    void aTokenWithAKeyId_hasNoUserId() {
        JwtClaims keyed = new JwtClaims("apikey:9", PROJECT, "org", "app", "Org", "user", null, null, 9L,
                Map.of("sub", "apikey:9"), Set.of("user"));

        assertThat(new Principal("user", false, keyed, Map.of()).sessionVariables(PROJECT))
                .doesNotContainKey("x-excalibase-user-id");
    }

    @Test
    void anon_hasNoUserEvenWhenItsTokenCarriesASubject() {
        Map<String, Object> raw = userClaims();
        raw.put("role", "anon");
        Principal principal = new Principal("anon", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).doesNotContainKey("x-excalibase-user-id");
    }

    @Test
    void isUserIdName_ignoresCaseAndDashVersusUnderscore() {
        assertThat(Principal.isUserIdName("User_ID")).isTrue();
        assertThat(Principal.isUserIdName("USER")).isTrue();
        assertThat(Principal.isUserIdName("userId")).isTrue();
        assertThat(Principal.isUserIdName("user-name")).isFalse();
        assertThat(Principal.isUserIdName(null)).isFalse();
    }

    @Test
    void email_comesOnlyFromTheEmailClaim_neverFromSub() {
        Map<String, Object> raw = userClaims();
        raw.remove("email");
        raw.put("sub", "alice@test.com");
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT))
                .doesNotContainKey("x-excalibase-email")
                .containsEntry("x-excalibase-sub", "alice@test.com");
    }

    @Test
    void guestToken_carriesIsGuestAndNoEmail() {
        Map<String, Object> raw = userClaims();
        raw.remove("email");
        raw.put("role", "guest");
        raw.put("is_guest", true);
        Principal principal = new Principal("guest", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT))
                .containsEntry("x-excalibase-is-guest", "true")
                .containsEntry("x-excalibase-role", "guest")
                .containsEntry("x-excalibase-user-id", "42")
                .doesNotContainKey("x-excalibase-email")
                .doesNotContainKey("x-excalibase-is_guest");
    }

    @Test
    void fullAccount_carriesIsGuestFalse() {
        Map<String, Object> raw = userClaims();
        raw.put("is_guest", false);
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).containsEntry("x-excalibase-is-guest", "false");
    }

    @ParameterizedTest
    @ValueSource(strings = {"aal1", "aal2"})
    void aal_surfacesOnlyAKnownLevel(String level) {
        Map<String, Object> raw = userClaims();
        raw.put("aal", level);
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).containsEntry("x-excalibase-aal", level);
    }

    @ParameterizedTest
    @MethodSource("unknownAssuranceLevels")
    void aal_dropsAnyOtherValue(Object level) {
        Map<String, Object> raw = userClaims();
        raw.put("aal", level);
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT).keySet()).noneMatch(name -> name.contains("aal"));
    }

    static List<Object> unknownAssuranceLevels() {
        return List.of("AAL2", "aal3", "", " aal2", 2, 2L, true, List.of("aal2"), Map.of("level", "aal2"));
    }

    @Test
    void aal_underAnotherCase_isNeverSurfaced() {
        Map<String, Object> raw = userClaims();
        raw.put("AAL", "aal2");
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT).keySet()).noneMatch(name -> name.contains("aal"));
    }

    @Test
    void aal_readsOnlyTheLowerCaseClaim() {
        Map<String, Object> raw = userClaims();
        raw.put("aal", "aal1");
        raw.put("AAL", "aal2");
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).containsEntry("x-excalibase-aal", "aal1");
    }

    @Test
    void impersonation_takesAalFromTheHeadersNotTheServiceToken() {
        Map<String, Object> raw = new HashMap<>(Map.of(
                "sub", "apikey:9", "role", "service", "scope", "service", "keyId", 9L, "aal", "aal2"));
        Principal withHeader = new Principal("user", false, passwordToken(raw), Map.of("X-Excalibase-Aal", "aal1"));
        Principal withoutHeader = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(withHeader.sessionVariables(PROJECT)).containsEntry("x-excalibase-aal", "aal1");
        assertThat(withoutHeader.sessionVariables(PROJECT)).doesNotContainKey("x-excalibase-aal");
    }

    @Test
    void amr_isAnArrayLiteral() {
        Map<String, Object> raw = userClaims();
        raw.put("amr", List.of("password", "totp"));
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).containsEntry("x-excalibase-amr", "{\"password\",\"totp\"}");
    }

    @Test
    void apiKeyToken_doesNotTurnSubIntoAnEmail() {
        Map<String, Object> raw = new HashMap<>(Map.of(
                "sub", "apikey:7", "role", "anon", "scope", "public", "keyId", 7L));
        Principal principal = new Principal("anon", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT)).doesNotContainKey("x-excalibase-email");
    }

    @Test
    void arrayClaim_isRenderedAsAnArrayLiteral() {
        Map<String, Object> raw = userClaims();
        raw.put("teams", List.of("red", "blue \"b\""));
        Principal principal = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(principal.sessionVariables(PROJECT))
                .containsEntry("x-excalibase-teams", "{\"red\",\"blue \\\"b\\\"\"}");
    }

    @Test
    void impersonation_takesSessionVariablesFromTheHeadersNotTheServiceToken() {
        Map<String, Object> raw = new HashMap<>(Map.of(
                "sub", "apikey:9", "role", "service", "scope", "service", "keyId", 9L));
        Principal principal = new Principal("user", false, passwordToken(raw),
                Map.of("X-Excalibase-User-Id", "77", "x-excalibase-plan", "gold"));

        assertThat(principal.sessionVariables(PROJECT)).containsOnly(
                Map.entry("x-excalibase-role", "user"),
                Map.entry("x-excalibase-project-id", PROJECT),
                Map.entry("x-excalibase-user-id", "77"),
                Map.entry("x-excalibase-plan", "gold"));
    }

    @Test
    void sessionVariables_areImmutable() {
        Map<String, String> variables = Principal.anonymous().sessionVariables(PROJECT);

        assertThatThrownBy(() -> variables.put("x-excalibase-role", "service"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void bypass_isHeldByTheServiceRoleAndNothingElse() {
        assertThatThrownBy(() -> new Principal("user", true, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Principal(Principal.SERVICE, false, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roleName_mustBeALowercaseIdentifier() {
        assertThat(Principal.isValidRoleName("editor_2")).isTrue();
        assertThat(Principal.isValidRoleName("Editor")).isFalse();
        assertThat(Principal.isValidRoleName(null)).isFalse();
        assertThatThrownBy(() -> new Principal("Bad-Role", false, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void permissionsSeeAListOrAnObjectAsItIs_functionsSeeItsText() {
        Map<String, Object> raw = userClaims();
        raw.put("teams", List.of("a", "b"));
        raw.put("profile", Map.of("k", 1));
        raw.put("level", 5);
        Principal user = new Principal("user", false, passwordToken(raw), Map.of());

        assertThat(user.sessionValues(PROJECT))
                .containsEntry("x-excalibase-teams", List.of("a", "b"))
                .containsEntry("x-excalibase-profile", Map.of("k", 1))
                .containsEntry("x-excalibase-level", "5");
        assertThat(user.sessionVariables(PROJECT))
                .containsEntry("x-excalibase-teams", "{\"a\",\"b\"}")
                .containsEntry("x-excalibase-profile", "{k=1}")
                .containsEntry("x-excalibase-level", "5");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{a}", "{550e8400-e29b}", "{", "a", "{\"a\", \"b\"}", ""})
    void aHeaderThatIsNotExactlyAListStaysText(String header) {
        Principal acting = acting(header);

        assertThat(acting.sessionValues(PROJECT)).containsEntry("x-excalibase-c", header);
    }

    @Test
    void aHeaderWrittenAsAListClaimIsThatList() {
        Principal acting = acting("{\"a\",\"x\"}");

        assertThat(acting.sessionValues(PROJECT)).containsEntry("x-excalibase-c", List.of("a", "x"));
    }

    /** A service-key holder acting as {@code user}, who describes the caller by a header. */
    private static Principal acting(String header) {
        Map<String, Object> raw = userClaims();
        raw.put("role", "service");
        raw.put("scope", "service");
        return new Principal("user", false, passwordToken(raw), Map.of("x-excalibase-c", header));
    }
}
