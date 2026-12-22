package io.github.excalibase.http;

import io.github.excalibase.security.PermissionErrors;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpResponse;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The answer to a body the framework refused before the endpoint saw it (unreadable, missing, of the wrong JSON
 * type or content type, or too large), in the error shape that endpoint answers everything else in.
 */
final class BodyErrorShape {

    private static final Set<HttpMethod> WITH_BODY = Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH);
    private static final Pattern GRAPHQL = Pattern.compile("(?:/_admin/v1/data)?/[^/]++/graphql");
    private static final Pattern REST = Pattern.compile("(?:/_admin/v1/data/[^/]++/rest|/[^/]++/api/v1)/.++");
    private static final String ADMIN = "/_admin/v1/";
    private static final Map<HttpStatus, Refusal> REFUSALS = Map.of(
            HttpStatus.BAD_REQUEST, new Refusal("bad_request",
                    "Request body is missing, is not valid JSON, or is not the expected JSON type"),
            HttpStatus.REQUEST_ENTITY_TOO_LARGE, new Refusal("payload_too_large", "Request body is too large"),
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, new Refusal("unsupported_media_type",
                    "Content-Type is not one this endpoint reads; send application/json"));

    private record Refusal(String code, String message) {
    }

    private BodyErrorShape() {
    }

    /** The refusal as an answer: the endpoint's shape, else the framework's body. */
    static MutableHttpResponse<Map<String, Object>> response(HttpRequest<?> request, HttpStatus status) {
        MutableHttpResponse<Map<String, Object>> response = DefaultErrorBody.response(request, status);
        of(request, status).ifPresent(response::body);
        return response;
    }

    /** Empty when the error is not about a body, or the path is none of the endpoints that read one. */
    static Optional<Map<String, Object>> of(HttpRequest<?> request, HttpStatus status) {
        Refusal refusal = REFUSALS.get(status);
        if (refusal == null || !WITH_BODY.contains(request.getMethod())) {
            return Optional.empty();
        }
        String code = refusal.code();
        String message = refusal.message();
        String path = RequestTarget.rawPath(request);
        if (GRAPHQL.matcher(path).matches()) {
            return Optional.of(Map.of("errors", List.of(PermissionErrors.graphqlError(code, message))));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (REST.matcher(path).matches()) {
            body.put("code", code);
            body.put("message", message);
            body.put("error", message);
            return Optional.of(body);
        }
        if (path.startsWith(ADMIN)) {
            body.put("error", code);
            // An admin document is read as YAML too, so "not valid JSON" would be wrong of it.
            body.put("message", status == HttpStatus.BAD_REQUEST ? "Request body is missing or cannot be read" : message);
            return Optional.of(body);
        }
        return Optional.empty();
    }
}
