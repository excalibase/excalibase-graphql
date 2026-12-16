package io.github.excalibase.security;

/**
 * Thrown when a bearer token cannot be trusted.
 *
 * <p>Carries a stable machine-readable {@link #code()} alongside the human
 * message so a client can tell an audience failure from an ordinary expiry
 * without parsing prose. Codes follow the same convention as
 * {@code PermissionCheckFailedException.CODE}: a constant per condition, not an enum.
 */
public class JwtVerificationException extends RuntimeException {

    /** Default code for any verification failure with no more specific cause. */
    public static final String INVALID_TOKEN = "invalid_token";

    /** The token's {@code aud} does not cover the project being addressed. */
    public static final String AUD_MISMATCH = "aud_mismatch";

    /** A refresh credential was presented where an access token is required. */
    public static final String REFRESH_TOKEN_NOT_ACCEPTED = "refresh_token_not_accepted";

    /** Any other non-access credential, such as a key-management token. */
    public static final String NOT_AN_ACCESS_TOKEN = "not_an_access_token";

    /** The {@code role} or {@code allowed_roles} claim is missing, malformed or inconsistent. */
    public static final String INVALID_ROLE_CLAIM = "invalid_role_claim";

    private final String code;
    private final boolean anotherProject;

    public JwtVerificationException(String message) {
        this(INVALID_TOKEN, message);
    }

    public JwtVerificationException(String message, Throwable cause) {
        this(INVALID_TOKEN, message, cause);
    }

    public JwtVerificationException(String code, String message) {
        super(message);
        this.code = code;
        this.anotherProject = false;
    }

    public JwtVerificationException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.anotherProject = false;
    }

    private JwtVerificationException(String code, String message, boolean anotherProject) {
        super(message);
        this.code = code;
        this.anotherProject = anotherProject;
    }

    /** A token that is otherwise valid but whose audience names a project other than the one addressed. */
    public static JwtVerificationException audienceForAnotherProject() {
        return new JwtVerificationException(AUD_MISMATCH, "JWT audience does not cover this project", true);
    }

    /**
     * True when the token's audience names some other project. The engine answers such a caller as it answers a
     * project that is not there, so a request can never tell the two apart; a token with no audience, or one under no
     * project prefix of ours, is not this and stays a plain 401.
     */
    public boolean audienceNamesAnotherProject() {
        return anotherProject;
    }

    public String code() {
        return code;
    }
}
