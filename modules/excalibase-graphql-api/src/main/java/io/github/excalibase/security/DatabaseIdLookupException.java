package io.github.excalibase.security;

/** The platform could not say which database a db- id names; the request is refused, never served under a guess. */
public class DatabaseIdLookupException extends RuntimeException {

    public DatabaseIdLookupException(String message, Throwable cause) {
        super(message, cause);
    }
}
