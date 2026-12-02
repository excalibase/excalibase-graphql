package io.github.excalibase.security;

public final class SecurityConstants {
    public static final String JWT_CLAIMS_ATTR = "jwt.claims";
    /** The {@link Principal} the request runs as, set by the authentication filter. */
    public static final String PRINCIPAL_ATTR = "excalibase.principal";
    /** The project a request is for, when its path does not say so (the admin console's calls). */
    public static final String PROJECT_ATTR = "excalibase.project";
    private SecurityConstants() {}
}
