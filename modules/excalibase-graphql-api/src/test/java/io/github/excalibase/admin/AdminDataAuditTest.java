package io.github.excalibase.admin;

import ch.qos.logback.classic.Logger;
import io.github.excalibase.support.CapturedLogs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AdminDataAuditTest {

    private final CapturedLogs logs = new CapturedLogs();
    private final Logger audit = (Logger) LoggerFactory.getLogger(AdminDataAudit.class);

    @BeforeEach
    void attach() {
        logs.start();
        audit.addAppender(logs);
    }

    @AfterEach
    void detach() {
        audit.detachAppender(logs);
    }

    @Test
    @DisplayName("a value with a line break cannot start a second log line, on any audit line")
    void lineBreaksAreStripped() {
        String hostile = "x\r\nadmin_data_write actor=forged";

        AdminDataAudit.write(hostile, hostile, hostile, hostile, List.of(hostile));
        AdminDataAudit.refused(hostile, hostile, hostile, hostile, List.of(hostile));
        AdminDataAudit.outcome(hostile, hostile, hostile, hostile, List.of(hostile), true);

        assertThat(logs.events()).hasSize(3).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .doesNotContain("\n").doesNotContain("\r"));
    }

    @Test
    @DisplayName("an outcome says success or failure")
    void outcomeWords() {
        AdminDataAudit.outcome("a", "p", "service", null, List.of("createT"), false);

        assertThat(logs.events().getFirst().getFormattedMessage()).contains("outcome=failure");
    }

    @Test
    @DisplayName("a refused view-as write names the role and the user id it was viewed as")
    void refusedNamesRoleAndUser() {
        AdminDataAudit.refused("a", "p", "owner", "ann", List.of("createT"));

        assertThat(logs.events().getFirst().getFormattedMessage()).contains("role=owner", "user=\"ann\"");
    }

    @Test
    @DisplayName("a user id is quoted, so it cannot add a field of its own to the line")
    void userIdCannotForgeAField() {
        AdminDataAudit.refused("a", "p", "owner", "x\" role=service", List.of("createT"));

        assertThat(logs.events().getFirst().getFormattedMessage())
                .contains("user=\"x\\\" role=service\"").doesNotContain("user=\"x\" role");
    }

    @Test
    @DisplayName("without a user id the field is empty")
    void noUserIsEmpty() {
        AdminDataAudit.write("a", "p", "service", null, List.of("createT"));

        assertThat(logs.events().getFirst().getFormattedMessage()).contains("role=service user= ");
    }

    @Test
    @DisplayName("a unicode line separator or a bidi override in a value is replaced too")
    void unicodeSeparatorsAreStripped() {
        String hostile = "x\u0085a\u2028b\u2029c\u202Ed";

        AdminDataAudit.refused(hostile, hostile, hostile, hostile, List.of(hostile));

        assertThat(logs.events().getFirst().getFormattedMessage())
                .doesNotContain("\u0085", "\u2028", "\u2029", "\u202E");
    }
}
