package io.github.excalibase.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.text.ParseException;
import java.nio.charset.StandardCharsets;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Verifies JWTs. Two modes:
 *
 *   JWKS  — ES256, fetches public keys from a /.well-known/jwks.json endpoint.
 *           Use with excalibase-auth (provisioning mode) or any OIDC provider.
 *
 *   HMAC  — HS256, shared secret between auth and graphql.
 *           Use for standalone deployments without excalibase-auth.
 *
 * Claims extracted (both modes):
 *   userId, projectId, orgSlug, projectName, orgName, role, email
 */
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);
    /** A failed fetch, and a token naming a key we do not hold, wait this long before reaching the auth service again. */
    private static final Duration JWKS_MIN_RETRY = Duration.ofSeconds(10);
    /** Held keys are trusted this long without a successful fetch; past it every token is refused (EXC-17). */
    static final Duration KEYS_MAX_STALE = Duration.ofMinutes(5);

    // JWKS mode
    private final String jwksUrl;
    private final JwksKeys keys;

    // HMAC mode
    private final byte[] hmacSecret;

    private Supplier<TokenVerifier> documentVerifier = () -> null;

    /** Null when there is no platform to read the revoked API keys from. */
    private RevokedKeys revokedKeys;

    // Expected token issuer (iss). null = don't validate (back-compat / standalone).
    // When set, a token whose `iss` claim differs is rejected — stops tokens minted
    // by a different issuer whose key happens to be trusted.
    private String expectedIssuer;

    // Audience binding (EXC-11). excalibase-auth stamps every token with
    // aud: ["<prefix><projectId>"]; requiring it stops a token minted for one
    // project from being replayed against another. On by default; the flag
    // exists so a fleet can be rolled forward in stages.
    private boolean requireAud = true;
    private String audPrefix = DEFAULT_AUD_PREFIX;

    /** Default prefix excalibase-auth puts in front of the projectId in {@code aud}. */
    public static final String DEFAULT_AUD_PREFIX = "excalibase:";

    /** Value of {@code token_use} that marks a refresh credential. */
    private static final String TOKEN_USE_REFRESH = "refresh";

    /** Value of {@code token_use} that marks an access credential. */
    private static final String TOKEN_USE_ACCESS = "access";

    // -------------------------------------------------------------------------
    // Constructors
    // -------------------------------------------------------------------------

    /** JWKS mode — fetches EC public keys from the given URL, caches with TTL. */
    public JwtService(String jwksUrl, int ttlMinutes) {
        this(jwksUrl, Duration.ofMinutes(ttlMinutes));
    }

    /**
     * JWKS mode with a TTL in any unit. The TTL is how long a retired signing key can still be trusted after the
     * auth service stops publishing it (EXC-17), so it is seconds, not the schema cache's 30 minutes.
     */
    public JwtService(String jwksUrl, Duration ttl) {
        this(jwksUrl, ttl, JWKS_MIN_RETRY);
    }

    /**
     * As above, with the gap between two fetches. A retired key is trusted for at most the larger of the TTL and
     * this gap, which is why the production TTL (30 s) already exceeds the default gap (10 s).
     */
    public JwtService(String jwksUrl, Duration ttl, Duration minRetry) {
        this(jwksUrl, ttl, minRetry, JwksKeys::monotonicMillis);
    }

    /** As above, with the clock the key cache reads, so a test can age the keys past {@link #KEYS_MAX_STALE}. */
    JwtService(String jwksUrl, Duration ttl, Duration minRetry, LongSupplier millisClock) {
        this.jwksUrl = jwksUrl;
        this.hmacSecret = null;

        try {
            this.keys = new JwksKeys(() -> JwksKeys.fetchEcKeys(jwksUrl), ttl, minRetry,
                    millisClock, JwksKeys.fetchEcKeys(jwksUrl), KEYS_MAX_STALE);
            log.info("jwt_keys_loaded jwks_url={}", jwksUrl);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot start with jwt-enabled=true — failed to load JWKS from: " + jwksUrl, e);
        }
    }

    /** HMAC mode — verifies HS256 tokens using the given secret. */
    public JwtService(String hmacSecret) {
        PublicSecret.refuse(hmacSecret);
        if (hmacSecret == null || hmacSecret.length() < 32) {
            throw new IllegalStateException("app.security.auth.hmac-secret must be at least 32 characters");
        }
        this.hmacSecret = hmacSecret.getBytes(StandardCharsets.UTF_8);
        this.jwksUrl = null;
        this.keys = null;
        log.info("jwt_service_mode=hmac");
    }

    /** When the token expires, from a claims map that holds {@code exp} as the library's Date, an Instant or epoch seconds. */
    public static Instant expiresAt(JwtClaims claims) {
        Object exp = claims.extraClaims().get("exp");
        if (exp instanceof Date date) {
            return date.toInstant();
        }
        if (exp instanceof Instant instant) {
            return instant;
        }
        return exp instanceof Number seconds ? Instant.ofEpochSecond(seconds.longValue()) : null;
    }

    /** No keys of its own: it verifies only through the verifier a metadata document supplies. */
    public static JwtService documentOnly() {
        return new JwtService();
    }

    private JwtService() {
        this.jwksUrl = null;
        this.keys = null;
        this.hmacSecret = null;
    }

    /** Test constructor — inject EC key directly, no remote fetch. */
    public JwtService(ECPublicKey publicKey) {
        this.jwksUrl = "test";
        this.keys = new JwksKeys(() -> List.of(new JwksKeys.Key(null, publicKey)), Duration.ofHours(24),
                JWKS_MIN_RETRY, JwksKeys::monotonicMillis, List.of(new JwksKeys.Key(null, publicKey)));
        this.hmacSecret = null;
    }

    /**
     * Defers to the verifier the metadata document's JWT section supplies, read per token so a reload takes
     * effect at once. While the supplier answers null the keys this service was built with decide, as before.
     */
    public JwtService documentVerifier(Supplier<TokenVerifier> verifier) {
        this.documentVerifier = verifier;
        return this;
    }

    /**
     * Sets the issuer this service will accept. When non-blank, {@link #verify}
     * rejects any token whose {@code iss} claim differs. Fluent so config can do
     * {@code new JwtService(url, ttl).expectedIssuer(cfg)}.
     */
    public JwtService expectedIssuer(String issuer) {
        this.expectedIssuer = (issuer != null && !issuer.isBlank()) ? issuer : null;
        return this;
    }

    /** Refuses the tokens of revoked API keys (EXC-1221). */
    public JwtService revokedKeys(RevokedKeys keys) {
        this.revokedKeys = keys;
        return this;
    }

    /** The revoked key list this service was given, or null. */
    public RevokedKeys revokedKeys() {
        return revokedKeys;
    }

    /** Ends the reading of the revoked key list, if there is one. */
    public void close() {
        if (revokedKeys != null) {
            revokedKeys.close();
        }
    }

    /**
     * Configures audience binding. When {@code requireAud} is true (the
     * default), {@link #verify(String, String)} rejects any token whose
     * {@code aud} does not contain {@code prefix + projectId}. A blank prefix
     * falls back to {@link #DEFAULT_AUD_PREFIX} so a missing config value can
     * never weaken the check to a bare projectId.
     */
    public JwtService requireAudience(boolean requireAud, String prefix) {
        this.requireAud = requireAud;
        this.audPrefix = (prefix != null && !prefix.isBlank()) ? prefix : DEFAULT_AUD_PREFIX;
        return this;
    }

    // -------------------------------------------------------------------------
    // Verify
    // -------------------------------------------------------------------------

    /**
     * Verifies a token without a project from the request path. The audience
     * requirement is then checked against the token's own {@code projectId}
     * claim, which still rejects a token carrying an audience for some other
     * project.
     */
    public JwtClaims verify(String token) {
        return verify(token, null);
    }

    /**
     * Verifies a token and binds it to {@code expectedProjectId} — the project
     * in the request path. Pass null when the route carries no project.
     */
    public JwtClaims verify(String token, String expectedProjectId) {
        TokenVerifier fromDocument = documentVerifier.get();
        if (fromDocument != null) {
            JwtClaims fromKeys = fromDocument.verify(token, expectedProjectId);
            refuseRevokedKey(fromKeys);
            return fromKeys;
        }
        if (keys == null && hmacSecret == null) {
            throw new JwtVerificationException("No JWT verifier is configured: the metadata document has no jwt section");
        }
        try {
            SignedJWT jwt = SignedJWT.parse(token);

            if (hmacSecret != null) {
                verifyHmac(jwt);
            } else {
                verifyEc(jwt);
            }

            JWTClaimsSet claims = jwt.getJWTClaimsSet();
            validateTemporalAndIssuer(claims);

            String projectId = (String) claims.getClaim("projectId");
            validateTokenUse(claims);
            validateAudience(claims, expectedProjectId != null ? expectedProjectId : projectId);

            JwtClaims verified = toJwtClaims(claims, projectId);
            refuseRevokedKey(verified);
            return verified;

        } catch (JwtVerificationException e) {
            throw e;
        } catch (ParseException | JOSEException e) {
            throw new JwtVerificationException("Invalid JWT: " + e.getMessage(), e);
        } catch (Exception e) {
            // Its words are about this program, such as a claim of the wrong kind; a WebSocket handshake would answer them.
            throw new JwtVerificationException("Invalid JWT", e);
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    private void refuseRevokedKey(JwtClaims claims) throws JwtVerificationException {
        if (revokedKeys != null && revokedKeys.revoked(claims)) {
            throw new JwtVerificationException("This token has been revoked");
        }
    }

    /**
     * Validates the time window ({@code exp}, {@code nbf}) and issuer binding. Every token
     * must carry {@code exp}, an API key included; the issuer check applies only when an
     * expected issuer is configured.
     */
    private void validateTemporalAndIssuer(JWTClaimsSet claims) throws JwtVerificationException {
        Date expiration = claims.getExpirationTime();
        if (expiration == null) {
            throw new JwtVerificationException("JWT missing required 'exp' claim");
        }
        if (new Date().after(expiration)) {
            throw new JwtVerificationException("JWT token expired");
        }
        Date notBefore = claims.getNotBeforeTime();
        if (notBefore != null && new Date().before(notBefore)) {
            throw new JwtVerificationException("JWT token not yet valid");
        }
        // Reject a token from another issuer whose signing key is in our trust set.
        if (expectedIssuer != null && !expectedIssuer.equals(claims.getIssuer())) {
            throw new JwtVerificationException("JWT issuer not accepted");
        }
    }

    /**
     * Accepts only access tokens: {@code token_use} of {@code access}, or absent
     * on tokens minted before the claim existed. A refresh credential or a
     * key-management token signed by the same key is refused regardless of
     * the audience setting.
     */
    private static void validateTokenUse(JWTClaimsSet claims) throws JwtVerificationException {
        Object tokenUse = claims.getClaim("token_use");
        if (tokenUse == null || TOKEN_USE_ACCESS.equals(tokenUse)) {
            return;
        }
        if (TOKEN_USE_REFRESH.equals(tokenUse)) {
            throw new JwtVerificationException(JwtVerificationException.REFRESH_TOKEN_NOT_ACCEPTED,
                    "Refresh token is not accepted on API calls");
        }
        throw new JwtVerificationException(JwtVerificationException.NOT_AN_ACCESS_TOKEN,
                "Only access tokens are accepted on API calls");
    }

    /**
     * Requires the token's {@code aud} to cover the project being addressed.
     * Nimbus normalises both shapes RFC 7519 allows — a bare string and an
     * array — into the same list, so callers need no special-casing.
     */
    private void validateAudience(JWTClaimsSet claims, String projectId) throws JwtVerificationException {
        if (!requireAud) {
            return;
        }
        String expected = audPrefix + (projectId != null ? projectId : "");
        List<String> audience = claims.getAudience();
        if (audience == null || audience.stream().noneMatch(entry -> entry.startsWith(audPrefix))) {
            // The message names neither the token's audience nor the expected
            // one: this reaches the client, and the code carries the meaning.
            throw new JwtVerificationException(JwtVerificationException.AUD_MISMATCH,
                    "JWT audience does not cover this project");
        }
        if (!audience.contains(expected)) {
            // A token for some other project (an audience under this prefix, for a different id): callers answer it as a project that is not there.
            throw JwtVerificationException.audienceForAnotherProject();
        }
    }

    private void verifyHmac(SignedJWT jwt) throws JwtVerificationException, JOSEException {
        // Pin HS256 — never let the token header pick the algorithm.
        requireAlg(jwt, JWSAlgorithm.HS256);
        if (!jwt.verify(new MACVerifier(hmacSecret))) {
            throw new JwtVerificationException("JWT signature verification failed");
        }
    }

    private void verifyEc(SignedJWT jwt) throws JwtVerificationException, JOSEException {
        // Pin ES256 explicitly. ECDSAVerifier otherwise accepts ES384/ES512/ES256K,
        // and this closes any header-driven algorithm ambiguity ("alg confusion").
        requireAlg(jwt, JWSAlgorithm.ES256);
        List<JwksKeys.Key> candidates = keys.keysFor(jwt.getHeader().getKeyID());
        // Fail closed on an empty/absent key set — never fall through to "verified".
        if (candidates.isEmpty()) {
            throw new JwtVerificationException("No JWKS verification keys available");
        }
        for (JwksKeys.Key candidate : candidates) {
            if (candidate.publicKey() instanceof ECPublicKey ecKey && jwt.verify(new ECDSAVerifier(ecKey))) {
                return;
            }
        }
        throw new JwtVerificationException("JWT signature verification failed");
    }

    /** Rejects a token whose JWS header algorithm isn't exactly {@code expected}. */
    private static void requireAlg(SignedJWT jwt, JWSAlgorithm expected) throws JwtVerificationException {
        if (!expected.equals(jwt.getHeader().getAlgorithm())) {
            throw new JwtVerificationException(
                    "Unexpected JWS algorithm: " + jwt.getHeader().getAlgorithm() + " (require " + expected + ")");
        }
    }

    /** Maps verified claims onto {@link JwtClaims}, refusing a missing or inconsistent role. */
    private JwtClaims toJwtClaims(JWTClaimsSet claims, String projectId) {
        String userId = extractUserId(claims);
        String orgSlug = (String) claims.getClaim("orgSlug");
        String projectName = (String) claims.getClaim("projectName");
        // orgName is a newer claim — older tokens issued before the auth
        // upgrade won't carry it. Default to empty string for back-compat
        // so verification still succeeds.
        String orgNameClaim = (String) claims.getClaim("orgName");
        String orgName = orgNameClaim != null ? orgNameClaim : "";
        // sub is the account id; the address is only ever the email claim.
        String email = claims.getClaim("email") instanceof String address ? address : null;
        // Optional claims emitted by excalibase-auth's api-key grant.
        // Absent on password/refresh tokens — defaulted to null / 0.
        String scope = claims.getClaim("scope") instanceof String scopeValue ? scopeValue : null;
        String role = requireRole(claims);
        Set<String> allowedRoles = requireAllowedRoles(claims, role);
        requireServiceScope(role, allowedRoles, scope);
        long keyId = 0L;
        Object keyIdClaim = claims.getClaim("keyId");
        if (keyIdClaim instanceof Number keyIdNumber) {
            keyId = keyIdNumber.longValue();
        }

        // Expose every JWT claim so RLS policies can reference arbitrary
        // custom claims ({{region}}, {{plan}}, …) — the Postgres-RLS
        // equivalent of current_setting('jwt.claims.x'). Known fields above
        // still take precedence in JwtClaimsUserContext.
        Map<String, Object> extraClaims = new HashMap<>(claims.getClaims());

        return new JwtClaims(userId, projectId, orgSlug, projectName, orgName, role, email, scope, keyId,
                extraClaims, allowedRoles);
    }

    /** The default role: required, never defaulted, and a valid role name (spec §1). */
    private static String requireRole(JWTClaimsSet claims) {
        if (claims.getClaim("role") instanceof String role && Principal.isValidRoleName(role)) {
            return role;
        }
        throw new JwtVerificationException(JwtVerificationException.INVALID_ROLE_CLAIM,
                "JWT role claim is missing or not a valid role name");
    }

    /** {@code allowed_roles}: absent means only the default role; present must list it. */
    private static Set<String> requireAllowedRoles(JWTClaimsSet claims, String role) {
        Object allowed = claims.getClaim("allowed_roles");
        if (allowed == null) {
            return Set.of(role);
        }
        if (!(allowed instanceof List<?> entries)) {
            throw invalidAllowedRoles();
        }
        Set<String> allowedRoles = new LinkedHashSet<>();
        for (Object entry : entries) {
            if (!(entry instanceof String allowedRole) || !Principal.isValidRoleName(allowedRole)) {
                throw invalidAllowedRoles();
            }
            allowedRoles.add(allowedRole);
        }
        if (!allowedRoles.contains(role)) {
            throw invalidAllowedRoles();
        }
        return Set.copyOf(allowedRoles);
    }

    /** Only a secret-key token (scope {@code service}) may name the bypass role at all. */
    private static void requireServiceScope(String role, Set<String> allowedRoles, String scope) {
        boolean namesService = Principal.SERVICE.equals(role) || allowedRoles.contains(Principal.SERVICE);
        if (namesService && !Principal.SERVICE.equals(scope)) {
            throw new JwtVerificationException(JwtVerificationException.INVALID_ROLE_CLAIM,
                    "JWT names the service role without the service scope");
        }
    }

    private static JwtVerificationException invalidAllowedRoles() {
        return new JwtVerificationException(JwtVerificationException.INVALID_ROLE_CLAIM,
                "JWT allowed_roles claim must be an array of role names that contains the role claim");
    }

    private String extractUserId(JWTClaimsSet claims) {
        // The end-user id is sub and nothing else: a custom claim must never choose who the caller is.
        String sub = claims.getSubject();
        if (sub != null && !sub.isBlank()) {
            return sub;
        }
        throw new JwtVerificationException("Missing required claim: sub");
    }
}
