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

        AdminDataAudit.write(hostile, hostile, hostile, List.of(hostile));
        AdminDataAudit.refused(hostile, hostile, hostile, List.of(hostile));
        AdminDataAudit.outcome(hostile, hostile, hostile, List.of(hostile), true);

        assertThat(logs.events()).hasSize(3).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .doesNotContain("\n").doesNotContain("\r"));
    }

    @Test
    @DisplayName("an outcome says success or failure")
    void outcomeWords() {
        AdminDataAudit.outcome("a", "p", "service", List.of("createT"), false);

        assertThat(logs.events().getFirst().getFormattedMessage()).contains("outcome=failure");
    }
}
