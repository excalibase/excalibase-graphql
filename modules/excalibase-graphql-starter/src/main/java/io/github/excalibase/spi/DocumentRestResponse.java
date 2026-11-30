package io.github.excalibase.spi;

/**
 * The answer to a {@link DocumentRestRequest}.
 *
 * @param status the HTTP status
 * @param body the JSON body (a list, a map or null for none)
 */
public record DocumentRestResponse(int status, Object body) {
}
