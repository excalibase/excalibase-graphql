package io.github.excalibase.mongodb;

/** A write the caller's check refuses; it carries the stable code the SQL engines answer for the same failure. */
public final class PermissionCheckException extends RequestException {

    public static final String CODE = "permission_check_failed";

    public PermissionCheckException() {
        super("The written document does not satisfy the permission check");
    }
}
