package io.github.excalibase.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.http.ControlPlaneHttpClient;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Asks the platform which internal key a db- id names: {@code GET {base}/projects/{db-id}/info}, whose
 * {@code projectId} is the key (the platform resolves its own alias table before it routes). Only an unmarked 404 means
 * "no such database"; any other answer, a failed call or an unreadable body is a failure, never a miss.
 */
public final class ProvisioningDatabaseKeys implements CachedDatabaseIds.Lookup {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String KEY_FIELD = "projectId";

    private final HttpClient http = ControlPlaneHttpClient.create(TIMEOUT);
    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;
    private final TokenFileSource tokenSource;

    public ProvisioningDatabaseKeys(String baseUrl, TokenFileSource tokenSource) {
        String base = Objects.requireNonNull(baseUrl, "baseUrl");
        this.baseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.tokenSource = Objects.requireNonNull(tokenSource, "tokenSource");
    }

    @Override
    public Optional<String> keyOf(String alias) {
        String path = "/projects/" + alias + "/info";
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .header("Authorization", "Bearer " + tokenSource.require())
                    .header("Accept", "application/json")
                    .timeout(TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return answer(response, path);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DatabaseIdLookupException("interrupted while resolving a database id", e);
        } catch (IOException | TokenUnavailableException e) {
            throw new DatabaseIdLookupException("cannot resolve a database id through provisioning", e);
        }
    }

    private Optional<String> answer(HttpResponse<String> response, String path) throws IOException {
        if (response.statusCode() == 404) {
            // A database that is down keeps its key, so it is then answered as unavailable, not as unknown.
            return response.headers().firstValue("X-Excalibase-Project-State").isPresent()
                    ? response.headers().firstValue("X-Excalibase-Project-Key")
                    : Optional.empty();
        }
        if (response.statusCode() != 200) {
            throw new DatabaseIdLookupException("provisioning returned HTTP " + response.statusCode() + " for " + path, null);
        }
        JsonNode key = mapper.readTree(response.body()).get(KEY_FIELD);
        if (key == null || !key.isTextual() || key.asText().isBlank()) {
            throw new DatabaseIdLookupException("provisioning answered no project id for " + path, null);
        }
        return Optional.of(key.asText());
    }
}
