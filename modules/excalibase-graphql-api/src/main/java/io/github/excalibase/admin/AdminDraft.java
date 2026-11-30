package io.github.excalibase.admin;

import io.github.excalibase.metadata.DocumentValidation;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.security.Principal;
import io.micronaut.http.HttpStatus;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The permissions text a data request may carry to be run in place of the served document, for that request alone:
 * the console's "test as role". It is read by the parser a save goes through, so what is tested is what a save would apply.
 */
@Singleton
final class AdminDraft {

    private static final String KEY = "draftRules";
    private static final String INVALID = "invalid_draft";

    private final AdminConfig.ValidationSettings validation;

    AdminDraft(AdminConfig.ValidationSettings validation) {
        this.validation = validation;
    }

    /**
     * The rules of the draft the request carries, or null when it carries none. A draft is only ever run as a role it
     * describes, so it needs one.
     */
    PermissionSet read(Map<String, Object> body, String viewAs) {
        if (!body.containsKey(KEY)) {
            return null;
        }
        if (!(body.get(KEY) instanceof String text)) {
            throw new AdminCaller.ViewAsRefused(HttpStatus.BAD_REQUEST, "The draft must be text", INVALID);
        }
        if (viewAs == null || Principal.SERVICE.equals(viewAs)) {
            throw new AdminCaller.ViewAsRefused(HttpStatus.BAD_REQUEST, "A draft is run as a role it describes", "draft_needs_role");
        }
        DocumentValidation.Draft read = DocumentValidation.draft(text.getBytes(StandardCharsets.UTF_8), validation.reserved(),
                validation.projectId(), validation.engineAuth(), System::getenv);
        if (read.permissions() == null) {
            throw new AdminCaller.ViewAsRefused(HttpStatus.UNPROCESSABLE_ENTITY, String.join("; ", read.errors()), INVALID);
        }
        return read.permissions();
    }

    /** The request as the engine's GraphQL path takes it: the draft is this endpoint's own and goes no further. */
    static Map<String, Object> withoutDraft(Map<String, Object> body) {
        if (!body.containsKey(KEY)) {
            return body;
        }
        Map<String, Object> forwarded = new LinkedHashMap<>(body);
        forwarded.remove(KEY);
        return forwarded;
    }
}
