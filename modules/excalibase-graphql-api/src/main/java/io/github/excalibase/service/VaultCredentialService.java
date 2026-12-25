package io.github.excalibase.service;

import io.github.excalibase.http.ControlPlaneHttpClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.security.TokenFileSource;
import io.github.excalibase.security.TokenUnavailableException;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.ProjectWithoutDatabaseException;
import io.github.excalibase.security.UnknownProjectException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

public class VaultCredentialService {

  private static final Logger log = LoggerFactory.getLogger(VaultCredentialService.class);
  private static final ObjectMapper mapper = new ObjectMapper();
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final String MYSQL_TLS_REQUIRED = "required";
  private static final String SSL_ROOT_CERT = "sslrootcert";
  // Rules come only from the project's permission document and the address only from host/port: a record carrying its
  // own could serve collections ungoverned or point the client elsewhere.
  private static final List<String> DOCUMENT_FOREIGN_KEYS =
      List.of("permissions", "policies", "columnPolicies", "openCollections", "uri");
  // A DNS name ends in a label that starts with a letter; every IPv4 form (dotted, short, decimal, hex, octal) and every
  // IPv6 form fails it. The driver checks an IP host against its reverse-DNS name, so a document host must be a name.
  private static final Pattern DNS_TOP_LABEL = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_-]*$");
  // One or two segments of [A-Za-z0-9_-], each 1-64 chars, separated by '/'.
  // Bounded length, no '.'/'..' — safe to interpolate into the vault path.
  private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}(/[a-zA-Z0-9_-]{1,64})?$");

  private final String provisioningUrl;
  private final TokenFileSource tokenSource;
  private final HttpClient httpClient;

  public VaultCredentialService(String provisioningUrl, String provisioningPat) {
    this(provisioningUrl, new TokenFileSource(null, provisioningPat));
  }

  public VaultCredentialService(String provisioningUrl, TokenFileSource tokenSource) {
    this.provisioningUrl = provisioningUrl;
    this.tokenSource = tokenSource;
    this.httpClient = ControlPlaneHttpClient.create(TIMEOUT);
  }

  /**
   * Fetch tenant DB credentials from the provisioner's vault by {@code projectId}.
   * {@code orgSlug} is accepted for logging only and is not part of the vault path.
   */
  public VaultCredentials fetchCredentials(String orgSlug, String projectId) {
    validateSlug(projectId, "projectId");
    String url = provisioningUrl + "/vault/secrets/projects/"
        + projectId + "/credentials/excalibase_app";
    try {
      HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
          .uri(URI.create(url))
          .GET()
          .timeout(TIMEOUT);

      // An unresolvable token is a configuration error: fetching anonymously would
      // surface as a vault 401 that reads like a revoked credential.
      try {
        reqBuilder.header("Authorization", "Bearer " + tokenSource.require());
      } catch (TokenUnavailableException e) {
        throw new VaultCredentialException("Cannot authenticate to provisioning", e);
      }

      HttpResponse<String> resp = httpClient.send(reqBuilder.build(),
          HttpResponse.BodyHandlers.ofString());

      if (resp.statusCode() == 404) {
        // Provisioning marks the 404 of a project that is there but down.
        String state = resp.headers().firstValue("X-Excalibase-Project-State").orElse("");
        if (state.equals("restoring")) {
          throw ProjectPausedException.restoring(projectId);
        }
        if (state.equals("unavailable")) {
          throw ProjectPausedException.unavailable(projectId);
        }
        throw new UnknownProjectException(projectId);
      }
      if (resp.statusCode() == 409) {
        // Provisioning's answer for a project created without a database.
        throw new ProjectWithoutDatabaseException(projectId);
      }
      if (resp.statusCode() == 423) {
        // Provisioning's answer for a paused project: its database is shut down until it is resumed.
        throw new ProjectPausedException(projectId);
      }
      if (resp.statusCode() != 200) {
        log.error("vault_credential_fetch_failed status={} tenant={}/{}", resp.statusCode(), orgSlug, projectId);
        throw new VaultCredentialException("Database not available for the requested project");
      }

      return parseRecord(mapper.readTree(resp.body()));
    } catch (VaultCredentialException | UnknownProjectException | ProjectWithoutDatabaseException
             | ProjectPausedException e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new VaultCredentialException(
          "Interrupted while fetching credentials for " + orgSlug + "/" + projectId, e);
    } catch (Exception e) {
      throw new VaultCredentialException(
          "Failed to fetch credentials for " + orgSlug + "/" + projectId, e);
    }
  }

  /** A MySQL record carries only its server CA; a Postgres record may carry a full client certificate. */
  private static VaultCredentials parseRecord(JsonNode json) {
    DatabaseEngine engine = engineOf(json);
    if (engine.isDocument()) {
      return documentRecord(json, engine);
    }
    boolean mysql = engine == DatabaseEngine.MYSQL;
    return new VaultCredentials(
        json.get("host").asText(),
        json.get("port").asText(),
        json.get("database").asText(),
        json.get("username").asText(),
        json.get("password").asText(),
        mysql ? null : tlsCredentials(json),
        engine,
        mysql ? textOrNull(json, SSL_ROOT_CERT) : null,
        null
    );
  }

  /**
   * Provisioning files no engine on a Postgres record and {@code engine: mysql} with {@code tls: required} on a
   * MySQL one (ADR 0041). Anything else is refused rather than served as some engine it may not be.
   */
  private static DatabaseEngine engineOf(JsonNode json) {
    JsonNode engine = json.get("engine");
    if (engine == null || engine.isNull()) {
      return DatabaseEngine.POSTGRES;
    }
    DatabaseEngine document = DatabaseEngine.documentOf(engine.asText());
    if (document != null) {
      return document;
    }
    if (!DatabaseEngine.MYSQL.type().equals(engine.asText())) {
      throw new VaultCredentialException("Unsupported database engine in the vault record: " + engine.asText());
    }
    if (!MYSQL_TLS_REQUIRED.equals(textOrNull(json, "tls"))) {
      throw new VaultCredentialException("A MySQL vault record must require tls");
    }
    return DatabaseEngine.MYSQL;
  }

  /**
   * A document record always verifies the server against its own CA: it must say {@code tls: required} and carry that
   * CA, and the endpoint is checked as a connection string would need it. Collections are declared, never sampled.
   */
  private static VaultCredentials documentRecord(JsonNode json, DatabaseEngine engine) {
    for (String foreign : DOCUMENT_FOREIGN_KEYS) {
      if (json.has(foreign)) {
        throw refused(engine, "not carry " + foreign);
      }
    }
    if (!MYSQL_TLS_REQUIRED.equals(textOrNull(json, "tls"))) {
      throw refused(engine, "require tls");
    }
    String serverCa = textOrNull(json, SSL_ROOT_CERT);
    if (serverCa == null || serverCa.isBlank()) {
      throw refused(engine, "carry its CA");
    }
    if (!namedByDns(json.get("host").asText())) {
      throw new VaultCredentialException("A " + engine.type() + " vault record host must be a DNS name, not an IP address");
    }
    VaultCredentials credentials = new VaultCredentials(
        json.get("host").asText(), json.get("port").asText(), json.get("database").asText(),
        json.get("username").asText(), json.get("password").asText(), null, engine, serverCa,
        collectionsOf(json.get("collections")));
    try {
      credentials.validateEndpoint();
    } catch (IllegalArgumentException e) {
      throw new VaultCredentialException(e.getMessage(), e);
    }
    return credentials;
  }

  private static boolean namedByDns(String host) {
    String name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
    return DNS_TOP_LABEL.matcher(name.substring(name.lastIndexOf('.') + 1)).matches();
  }

  private static VaultCredentialException refused(DatabaseEngine engine, String requirement) {
    return new VaultCredentialException("A " + engine.type() + " vault record must " + requirement);
  }

  /** The declared collections as JSON array text; the array may arrive as a list or as a text holding one. */
  private static String collectionsOf(JsonNode declared) {
    JsonNode list = declared;
    if (list != null && list.isTextual()) {
      try {
        list = mapper.readTree(list.asText());
      } catch (JsonProcessingException e) {
        throw new VaultCredentialException("The collections of a document vault record are not JSON", e);
      }
    }
    if (list == null || !list.isArray() || list.isEmpty()) {
      throw new VaultCredentialException("A document vault record must declare its collections");
    }
    return list.toString();
  }

  /** Null when the record has none of the certificate fields; partial records are judged by the pool. */
  private static TenantTlsCredentials tlsCredentials(JsonNode json) {
    TenantTlsCredentials tls = new TenantTlsCredentials(
        textOrNull(json, "sslcert"), textOrNull(json, "sslkey"), textOrNull(json, SSL_ROOT_CERT));
    return tls.isAbsent() ? null : tls;
  }

  private static String textOrNull(JsonNode json, String field) {
    JsonNode node = json.get(field);
    return node == null || node.isNull() ? null : node.asText();
  }

  private static void validateSlug(String value, String field) {
    if (value == null || !SLUG_PATTERN.matcher(value).matches()) {
      throw new VaultCredentialException("Invalid " + field + ": must match [a-zA-Z0-9_-]{1,64}");
    }
  }
}
