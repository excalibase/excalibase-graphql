package io.github.excalibase.admin;

import io.github.excalibase.support.EngineClient;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.FreePort;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.github.excalibase.admin.AdminTestEngine.DOCUMENT;
import static io.github.excalibase.admin.AdminTestEngine.HEADER;
import static io.github.excalibase.admin.AdminTestEngine.PROJECT;
import static io.github.excalibase.admin.AdminTestEngine.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

/** With authentication off nothing governs a role, so a view as one would show everything: it is refused, not faked. */
class AdminDataJwtOffIntegrationTest extends EngineIntegrationTest {

    private static final int ADMIN_PORT = FreePort.find();
    private final EngineClient admin = AdminTestEngine.on(ADMIN_PORT);

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = AdminTestEngine.consoleOn(AdminTestEngine.documentFile(DOCUMENT), -1, ADMIN_PORT);
        properties.put("app.security.jwt-enabled", "false");
        properties.put("app.security.insecure-dev-mode", "true");
        return properties;
    }

    @Test
    @DisplayName("view as a role is refused while permissions are not enforced")
    void viewAsRefused() {
        HttpAnswer answer = admin.graphql("/_admin/v1/data/" + PROJECT + "/graphql", "{ __typename }", HEADER, SECRET,
                "X-Excalibase-View-As", "user");

        assertThat(answer.status()).isEqualTo(409);
        assertThat(answer.body()).contains("view_as_unavailable");
    }
}
