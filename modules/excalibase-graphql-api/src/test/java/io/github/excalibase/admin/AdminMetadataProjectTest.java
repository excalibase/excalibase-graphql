package io.github.excalibase.admin;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AdminMetadataProjectTest {

    private static Map<String, Object> served() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "file");
        return body;
    }

    @Test
    void namesTheProjectTheEngineServes() {
        Map<String, Object> body = AdminController.withProject(served(), "my-app");

        assertThat(body).containsEntry("projectId", "my-app").containsEntry("source", "file");
    }

    @Test
    void saysNothingWhenTheEngineNamesNoProject() {
        assertThat(AdminController.withProject(served(), "")).doesNotContainKey("projectId");
        assertThat(AdminController.withProject(served(), "  ")).doesNotContainKey("projectId");
        assertThat(AdminController.withProject(served(), null)).doesNotContainKey("projectId");
    }

    @Test
    void leavesTheMapItWasGivenAlone() {
        Map<String, Object> body = served();

        AdminController.withProject(body, "my-app");

        assertThat(body).doesNotContainKey("projectId");
    }
}
