package io.github.excalibase.rest.controller;

import io.github.excalibase.security.SecurityConstants;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;

import java.util.Objects;

/** What a failure needs to know about the request being served. */
public final class CurrentRequest {

    private CurrentRequest() {
    }

    /** The project the filters checked, or null. */
    public static String project() {
        return ServerRequestContext.currentRequest()
                .flatMap(request -> request.getAttribute(SecurityConstants.PROJECT_ATTR, String.class))
                .orElse(null);
    }

    /** Every word the caller sent that can name something: path, decoded query and body. */
    public static String text() {
        return ServerRequestContext.currentRequest().map(CurrentRequest::text).orElse("");
    }

    private static String text(HttpRequest<?> request) {
        return request.getPath() + " " + Objects.toString(request.getUri().getQuery(), "") + " "
                + request.getBody(Object.class).map(String::valueOf).orElse("");
    }
}
