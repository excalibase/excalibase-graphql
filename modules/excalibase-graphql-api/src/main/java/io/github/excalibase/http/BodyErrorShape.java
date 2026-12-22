package io.github.excalibase.http;

import io.github.excalibase.security.PermissionErrors;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The answer to a body the framework refused before the endpoint saw it (unreadable, missing, of the wrong JSON
 * type or content type), in the error shape that endpoint answers everything else in.
 */
final class BodyErrorShape {

    private static final Set<HttpMethod> WITH_BODY = Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH);
    private static final Pattern GRAPHQL = Pattern.compile("(?:/_admin/v1/data)?/[^/]++/graphql");
    private static final Pattern REST = Pattern.compile("(?:/_admin/v1/data/[^/]++/rest|/[^/]++/api/v1)/.++");
    private static final String ADMIN = "/_admin/v1/";

    private BodyErrorShape() {
    }

    /** Empty when the error is not about a body, or the path is none of the endpoints that read one. */
    static Optional<Map<String, Object>> of(HttpRequest<?> request, HttpStatus status) {
        boolean unsupportedType = status == HttpStatus.UNSUPPORTED_MEDIA_TYPE;
        if (!WITH_BODY.contains(request.getMethod()) || status != HttpStatus.BAD_REQUEST && !unsupportedType) {
            return Optional.empty();
        }
        String code = unsupportedType ? "unsupported_media_type" : "bad_request";
        String message = unsupportedType
                ? "Content-Type is not one this endpoint reads; send application/json"
                : "Request body is missing, is not valid JSON, or is not the expected JSON type";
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
            body.put("message", unsupportedType ? message : "Request body is missing or cannot be read");
            return Optional.of(body);
        }
        return Optional.empty();
    }
}
