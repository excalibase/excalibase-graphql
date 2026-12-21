package io.github.excalibase.permissions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The golden list of permission shapes shared with the platform (excalibase, server-go/internal/permissions/
 * testdata/engine-contract.json; keep the two copies equal). The platform stores only what it accepts, and
 * the engine must read all of it (EXC-1068: an update with no check was stored, then refused here).
 */
class EngineContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    record Shape(String name, String op, JsonNode body) {
        @Override
        public String toString() {
            return name + " " + op;
        }
    }

    private static JsonNode golden() throws IOException {
        try (InputStream in = EngineContractTest.class.getResourceAsStream("/permissions/engine-contract.json")) {
            return MAPPER.readTree(in);
        }
    }

    private static List<Shape> shapes(String key) throws IOException {
        List<Shape> shapes = new ArrayList<>();
        int index = 0;
        for (JsonNode node : golden().get(key)) {
            String name = node.has("name") ? node.get("name").asText() : key + " #" + index;
            shapes.add(new Shape(name, node.get("op").asText(), node.get("body")));
            index++;
        }
        return shapes;
    }

    static Stream<Shape> accepted() throws IOException {
        return shapes("accepted").stream();
    }

    static Stream<Shape> refused() throws IOException {
        return shapes("refused").stream();
    }

    private static ObjectNode documentWith(Shape shape) {
        ObjectNode document = MAPPER.createObjectNode().put("projectId", "proj").put("version", 1);
        ObjectNode entry = document.putArray("tables").addObject().put("table", "public.notes").put("role", "user");
        entry.set(shape.op(), shape.body());
        document.putArray("functions");
        document.putArray("functionPermissions");
        return document;
    }

    @Test
    void goldenListHasBothKinds() throws IOException {
        assertThat(accepted().count()).isPositive();
        assertThat(refused().count()).isPositive();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("accepted")
    void everyShapeThePlatformStores_isReadByTheEngine(Shape shape) {
        PermissionSet set = PermissionSetParser.parse(documentWith(shape));

        assertThat(set.tables()).hasSize(1);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    void everyShapeThePlatformRefuses_isRefusedByTheEngineToo(Shape shape) {
        ObjectNode document = documentWith(shape);

        assertThatThrownBy(() -> PermissionSetParser.parse(document))
                .isInstanceOf(PermissionDocumentException.class);
    }
}
