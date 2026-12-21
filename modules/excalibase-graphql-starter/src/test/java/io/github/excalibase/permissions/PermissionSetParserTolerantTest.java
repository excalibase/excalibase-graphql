package io.github.excalibase.permissions;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * EXC-1068: one rule the engine cannot read must not take the project down. That rule is dropped, which
 * denies it (a permission only ever allows), and everything else in the document is served.
 */
class PermissionSetParserTolerantTest {

    private static final String NOTES = "public.notes";
    private static final String ORDERS = "public.orders";
    private static final String USER = "user";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OWNED = "{\"owner_id\":{\"_eq\":\"X-Excalibase-User-Id\"}}";
    private static final String UPDATE_WITHOUT_CHECK = "\"update\":{\"filter\":" + OWNED + ",\"columns\":[\"title\"]}";
    private static final String SELECT_OWNED = "\"select\":{\"filter\":" + OWNED + ",\"columns\":\"*\"}";
    private static final String SELECT_ALL = "\"select\":{\"filter\":{},\"columns\":\"*\"}";

    private final List<String> refused = new ArrayList<>();

    private static JsonNode document(String tables, String functions, String grants) {
        try {
            return MAPPER.readTree("{\"projectId\":\"p\",\"version\":3,\"tables\":[" + tables + "],\"functions\":["
                    + functions + "],\"functionPermissions\":[" + grants + "]}");
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String entry(String table, String role, String... operations) {
        return "{\"table\":\"" + table + "\",\"role\":\"" + role + "\"," + String.join(",", operations) + "}";
    }

    private PermissionSet parse(JsonNode document) {
        return PermissionSetParser.parseTolerant(document, refused::add);
    }

    private static TablePermissions rule(PermissionSet set, String table, String role) {
        return set.tables().stream().filter(t -> t.table().equals(table) && t.role().equals(role))
                .findFirst().orElseThrow();
    }

    @Test
    void anUpdateWithoutCheck_isDeniedAndTheRestOfItsEntryStands() {
        PermissionSet set = parse(document(entry(NOTES, USER, SELECT_OWNED, UPDATE_WITHOUT_CHECK), "", ""));

        TablePermissions notes = rule(set, NOTES, USER);
        assertThat(notes.update()).isEmpty();
        assertThat(notes.select()).isPresent();
        assertThat(refused).singleElement().asString()
                .contains("table=public.notes role=user operation=update ").contains("tables[0].update.check");
    }

    @Test
    void otherTablesAndRoles_areServedAsBefore() {
        PermissionSet set = parse(document(String.join(",",
                entry(NOTES, USER, SELECT_OWNED, UPDATE_WITHOUT_CHECK),
                entry(NOTES, "anon", SELECT_ALL),
                entry(ORDERS, USER, SELECT_ALL)), "", ""));

        assertThat(rule(set, NOTES, "anon").select()).isPresent();
        assertThat(rule(set, ORDERS, USER).select()).isPresent();
        assertThat(set.forRole("anon").table(NOTES)).isPresent();
        assertThat(refused).hasSize(1);
    }

    @Test
    void aBrokenRule_neverTurnsIntoMoreAccess() {
        PermissionSet set = parse(document(entry(NOTES, USER,
                "\"select\":{\"columns\":\"*\"}", "\"delete\":{\"filter\":{\"a\":{\"_regex\":\"x\"}}}"), "", ""));

        TablePermissions notes = rule(set, NOTES, USER);
        assertThat(notes.select()).isEmpty();
        assertThat(notes.delete()).isEmpty();
        assertThat(refused).hasSize(2);
    }

    @Test
    void anEntryItsKeysCannotBeRead_isDroppedWholeAndTheOthersStand() {
        PermissionSet set = parse(document(String.join(",",
                "{\"table\":\"public.notes\",\"role\":\"Admin\"," + SELECT_ALL + "}",
                "{\"table\":\"public.notes\",\"role\":\"user\",\"truncate\":true," + SELECT_ALL + "}",
                entry(ORDERS, USER, SELECT_ALL)), "", ""));

        assertThat(set.tables()).extracting(TablePermissions::table).containsExactly(ORDERS);
        assertThat(refused).hasSize(2).anySatisfy(line -> assertThat(line).startsWith("table=public.notes role=Admin "));
    }

    @Test
    void anEntryThatIsNotAnObject_isDropped() {
        PermissionSet set = parse(document("1," + entry(ORDERS, USER, SELECT_ALL), "", ""));

        assertThat(set.tables()).extracting(TablePermissions::table).containsExactly(ORDERS);
        assertThat(refused).singleElement().asString().contains("tables[0]");
    }

    @Test
    void twoEntriesForOneTableAndRole_areBothDenied() {
        PermissionSet set = parse(document(String.join(",",
                entry(NOTES, USER, SELECT_ALL), entry(NOTES, USER, SELECT_OWNED),
                entry(ORDERS, USER, SELECT_ALL)), "", ""));

        assertThat(set.tables()).extracting(TablePermissions::table).containsExactly(ORDERS);
        assertThat(refused).singleElement().asString().contains("duplicate");
    }

    @Test
    void aBrokenFunction_isDroppedWithItsGrants_andOthersStand() {
        String good = "{\"function\":\"public.f\",\"exposedAs\":\"QUERY\",\"inferPermissions\":true,\"sessionArgument\":null}";
        String bad = "{\"function\":\"public.g\",\"exposedAs\":\"SUBSCRIPTION\",\"inferPermissions\":true,\"sessionArgument\":null}";
        String grantF = "{\"function\":\"public.f\",\"role\":\"editor\"}";
        String grantG = "{\"function\":\"public.g\",\"role\":\"editor\"}";
        String grantUntracked = "{\"function\":\"public.h\",\"role\":\"editor\"}";

        PermissionSet set = parse(document("", good + "," + bad, grantF + "," + grantG + "," + grantUntracked));

        assertThat(set.functions()).extracting(TrackedFunction::function).containsExactly("public.f");
        assertThat(set.functionPermissions()).extracting(FunctionPermission::function).containsExactly("public.f");
        assertThat(refused).hasSize(3);
    }

    @Test
    void aDocumentWhoseShapeIsUnreadable_isStillRefusedWhole() {
        JsonNode noArrays = MAPPER.createObjectNode().put("projectId", "p").put("version", 1);
        ObjectNode unknownKey = (ObjectNode) document("", "", "");
        unknownKey.put("enforced", true);
        JsonNode notAnObject = MAPPER.createArrayNode();

        assertThatThrownBy(() -> parse(noArrays)).isInstanceOf(PermissionDocumentException.class);
        assertThatThrownBy(() -> parse(unknownKey)).isInstanceOf(PermissionDocumentException.class);
        assertThatThrownBy(() -> parse(notAnObject)).isInstanceOf(PermissionDocumentException.class);
    }

    @Test
    void aValidDocument_isReadTheSameWhetherStrictOrTolerant() {
        JsonNode valid = document(entry(NOTES, USER, SELECT_OWNED,
                "\"update\":{\"filter\":{},\"check\":{},\"columns\":\"*\"}"), "", "");

        assertThat(parse(valid)).isEqualTo(PermissionSetParser.parse(valid));
        assertThat(refused).isEmpty();
    }

    @Test
    void strictParsing_stillRefusesTheWholeDocument() {
        JsonNode broken = document(entry(NOTES, USER, UPDATE_WITHOUT_CHECK), "", "");

        assertThatThrownBy(() -> PermissionSetParser.parse(broken)).isInstanceOf(PermissionDocumentException.class);
    }
}
