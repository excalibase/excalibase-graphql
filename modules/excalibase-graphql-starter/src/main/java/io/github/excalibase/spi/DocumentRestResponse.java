package io.github.excalibase.spi;

/**
 * The answer to a {@link DocumentRestRequest}.
 *
 * @param status the HTTP status
 * @param body the JSON body (a list, a map or null for none)
 * @param retryAfterSeconds the {@code Retry-After} of a refusal a short wait may cure; null otherwise
 */
public record DocumentRestResponse(int status, Object body, Integer retryAfterSeconds) {

    public DocumentRestResponse(int status, Object body) {
        this(status, body, null);
    }
}
