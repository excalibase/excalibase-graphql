package io.github.excalibase.admin;

import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.metadata.AdminMetadataView;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.schema.ReservedSchemas;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.spi.DocumentRestGateway;
import io.micronaut.http.HttpResponse;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdminControllerDocumentSchemaTest {

    private static final String PROJECT = "proj-admin";
    private static final AdminConfig.ValidationSettings VALIDATION =
            new AdminConfig.ValidationSettings(ReservedSchemas.fromConfig(""), PROJECT, false);

    private static AdminController controller(DocumentRestGateway documents) {
        GraphqlSchemaManager schemas = mock(GraphqlSchemaManager.class);
        when(schemas.documentMode()).thenReturn(true);
        return new AdminController(mock(AdminMetadataView.class), schemas, VALIDATION, documents);
    }

    @SuppressWarnings("unchecked")
    private static void assertUnavailable(HttpResponse<Map<String, Object>> answer) {
        assertThat(answer.code()).isEqualTo(503);
        assertThat((Map<String, Object>) answer.body()).containsEntry("error", "schema_unavailable");
    }

    @Test
    void noDocumentGatewayAnswersUnavailableInsteadOfFailing() {
        assertUnavailable(controller(null).schema());
    }

    @Test
    void anUnknownProjectAnswersUnavailable() {
        DocumentRestGateway documents = mock(DocumentRestGateway.class);
        when(documents.collections(PROJECT)).thenThrow(new UnknownProjectException(PROJECT));

        assertUnavailable(controller(documents).schema());
    }

    @Test
    void permissionsThatCannotBeReadAnswerUnavailable() {
        DocumentRestGateway documents = mock(DocumentRestGateway.class);
        when(documents.collections(PROJECT)).thenThrow(new PermissionsUnavailableException("down"));

        assertUnavailable(controller(documents).schema());
    }
}
