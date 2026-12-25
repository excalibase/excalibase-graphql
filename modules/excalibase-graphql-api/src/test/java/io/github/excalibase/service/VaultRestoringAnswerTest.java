package io.github.excalibase.service;

import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.UnknownProjectException;
import java.io.IOException;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The platform's 404 means "no such project" unless it is marked as a project being restored. */
class VaultRestoringAnswerTest {

    private static HttpServer provisioning;
    private static VaultCredentialService vault;

    @BeforeAll
    static void start() throws IOException {
        provisioning = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provisioning.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().contains("proj-back")) {
                exchange.getResponseHeaders().add("X-Excalibase-Project-State", "restoring");
            }
            if (exchange.getRequestURI().getPath().contains("proj-stopped")) {
                exchange.getResponseHeaders().add("X-Excalibase-Project-State", "unavailable");
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        provisioning.start();
        vault = new VaultCredentialService("http://127.0.0.1:" + provisioning.getAddress().getPort() + "/api", "pat");
    }

    @AfterAll
    static void stop() {
        provisioning.stop(0);
    }

    @Test
    void aMarked404_isAProjectBeingRestored() {
        assertThatThrownBy(() -> vault.fetchCredentials("org", "proj-back"))
                .isInstanceOfSatisfying(ProjectPausedException.class,
                        shut -> assertThat(shut.error().code()).isEqualTo("project_restoring"));
    }

    /** A restore that failed and stopped: down, with no promise of when (EXC-1296). */
    @Test
    void aMarked404_ofAStoppedProject_isUnavailableWithoutARetry() {
        assertThatThrownBy(() -> vault.fetchCredentials("org", "proj-stopped"))
                .isInstanceOfSatisfying(ProjectPausedException.class, shut -> {
                    assertThat(shut.error().code()).isEqualTo("project_unavailable");
                    assertThat(shut.error().retryAfterSeconds()).isEmpty();
                });
    }

    @Test
    void aPlain404_isAnUnknownProject() {
        assertThatThrownBy(() -> vault.fetchCredentials("org", "proj-gone"))
                .isInstanceOf(UnknownProjectException.class);
    }
}
