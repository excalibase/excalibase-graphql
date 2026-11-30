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
        log.info("admin_data_write actor={} address={} project={} role={} operation={} fields={}",
                ACTOR, address, projectId, role, OPERATION, fields);
    }

    static void refused(String address, String projectId, String role, List<String> fields) {
        log.warn("admin_data_refused actor={} address={} project={} role={} operation={} fields={}",
                ACTOR, address, projectId, role, OPERATION, fields);
    }
}
