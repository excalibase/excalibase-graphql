package io.github.excalibase.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * The trail of what the data browser wrote or tried to write: who (the admin secret's holder and the address
 * it came from), which project, as which role, and which operation. It names the root fields of a write and never
 * a variable, an argument or a row, since a row may hold a secret.
 */
final class AdminDataAudit {

    private static final Logger log = LoggerFactory.getLogger(AdminDataAudit.class);
    private static final String ACTOR = "admin";
    private static final String OPERATION = "mutation";

    private AdminDataAudit() {
    }

    static void write(String address, String projectId, String role, List<String> fields) {
        if (log.isInfoEnabled()) {
            log.info("admin_data_write actor={} address={} project={} role={} operation={} fields={}",
                    ACTOR, clean(address), clean(projectId), clean(role), OPERATION, clean(fields));
        }
    }

    static void refused(String address, String projectId, String role, List<String> fields) {
        if (log.isWarnEnabled()) {
            log.warn("admin_data_refused actor={} address={} project={} role={} operation={} fields={}",
                    ACTOR, clean(address), clean(projectId), clean(role), OPERATION, clean(fields));
        }
    }

    /** How a write that was let through ended: it went through, or the engine refused or failed it. No row values. */
    static void outcome(String address, String projectId, String role, List<String> fields, boolean succeeded) {
        if (log.isInfoEnabled()) {
            log.info("admin_data_outcome actor={} address={} project={} role={} operation={} fields={} outcome={}",
                    ACTOR, clean(address), clean(projectId), clean(role), OPERATION, clean(fields),
                    succeeded ? "success" : "failure");
        }
    }

    /** A value on one log line: a line break or a tab cannot start a second line. */
    private static String clean(String value) {
        return value == null ? "" : value.replaceAll("[\\r\\n\\t]", "_");
    }

    private static List<String> clean(List<String> values) {
        return values.stream().map(AdminDataAudit::clean).toList();
    }
}
