package io.github.excalibase.metadata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.security.Principal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads format B, the rules-only file (table, then role, then action), into the list format's tree, so the one
 * grammar in {@code PermissionSetParser} decides what is valid and enforcement is the same for both. Everything
 * here is strict: an unknown key, action, operator or variable refuses the whole document, and what the file
 * does not mention stays denied. {@code $user} is the only variable and means the authenticated user id.
 */
final class RulesFileTranslator {

    /** A root key with one of these names means the document is the list format, which the parser reads as before. */
    private static final Set<String> LIST_FORMAT_KEYS =
            Set.of("format", "projectId", "jwt", "tables", "functions", "functionPermissions");
    private static final String SELECT = "select";
    private static final String INSERT = "insert";
    private static final String UPDATE = "update";
    private static final String DELETE = "delete";
    private static final String LIMIT = "limit";
    private static final String TABLE_KEY = "_table";
    private static final String WHERE_KEY = "_where";
    private static final List<String> ACTIONS = List.of(SELECT, INSERT, UPDATE, DELETE);
    private static final String ALL = "all";
    private static final String WHERE = "where";
    private static final String CHECK = "check";
    private static final String COLUMNS = "columns";
    private static final String SET = "set";
    private static final String FILTER = "filter";
    private static final String TABLE = "table";
    private static final String ROLE = "role";
    private static final String EXISTS = "_exists";
    private static final String USER = "$user";
    private static final String USER_VARIABLE = "X-Excalibase-User-Id";
    private static final String ENGINE_PREFIX = "x-excalibase-";
    private static final String ANY_COLUMN = "*";
    private static final String DEFAULT_SCHEMA = "public";
    private static final Pattern TABLE_NAME =
            Pattern.compile("^[a-z_][a-z0-9_$]{0,62}(\\.[a-z_][a-z0-9_$]{0,62})?$");
    private static final Pattern LIST_PATH = Pattern.compile("^tables\\[(\\d+)]");
    private static final Pattern RESERVED_TABLE = Pattern.compile("^tables: (\\S+) names");
    private static final Set<String> YAML_ONE_ONE_BOOLEANS = Set.of("yes", "no", "on", "off", "y", "n");
    private static final Map<String, String> LIST_TO_B = Map.of(
            "." + FILTER, "." + WHERE, ".allowAggregations", ".aggregations");

    private final ObjectMapper json;
    private final SourcePositions positions;
    private final List<List<String>> origins = new ArrayList<>();
    private final List<String> tableNames = new ArrayList<>();

    RulesFileTranslator(ObjectMapper json, SourcePositions positions) {
        this.json = json;
        this.positions = positions;
    }

    /** True when the root is an object with none of the list format's own keys. */
    static boolean applies(JsonNode root) {
        if (root == null || !root.isObject()) {
            return false;
        }
        return root.properties().stream().noneMatch(entry -> LIST_FORMAT_KEYS.contains(entry.getKey()));
    }

    /** The same rules as a list-format document for the given project. */
    ObjectNode translate(JsonNode root, String projectId) {
        ArrayNode tables = json.createArrayNode();
        Set<String> seen = new HashSet<>();
        for (Map.Entry<String, JsonNode> table : root.properties()) {
            List<String> tablePath = List.of(table.getKey());
            String qualified = qualified(table.getKey(), tablePath);
            requireObject(table.getValue(), tablePath, "must map each role to its rules");
            for (Map.Entry<String, JsonNode> role : table.getValue().properties()) {
                List<String> rolePath = append(tablePath, role.getKey());
                requireRole(role.getKey(), rolePath);
                if (!seen.add(qualified + " " + role.getKey())) {
                    throw fail(rolePath, "repeats " + qualified + " for role " + role.getKey()
                            + " under another spelling of the table");
                }
                ObjectNode rule = json.createObjectNode();
                rule.put(TABLE, qualified);
                rule.put(ROLE, role.getKey());
                actions(rule, role.getValue(), rolePath);
                tables.add(rule);
                origins.add(rolePath);
                tableNames.add(qualified);
            }
        }
        ObjectNode document = json.createObjectNode();
        document.put("format", MetadataDocumentParser.FORMAT);
        document.put("projectId", projectId);
        document.set("tables", tables);
        return document;
    }

    /** A refusal from the shared parser, with its list-format path put back into this file's words and place. */
    String explain(String message) {
        Matcher listPath = LIST_PATH.matcher(message);
        if (listPath.find()) {
            List<String> origin = origins.get(Integer.parseInt(listPath.group(1)));
            String rest = message.substring(listPath.end());
            for (Map.Entry<String, String> rename : LIST_TO_B.entrySet()) {
                rest = rest.replace(rename.getKey(), rename.getValue());
            }
            if (rest.startsWith("." + INSERT)) {
                rest = rest.replace("." + CHECK, "." + WHERE);
            }
            return located(String.join(".", origin) + rest, origin);
        }
        Matcher reserved = RESERVED_TABLE.matcher(message);
        if (reserved.find() && tableNames.contains(reserved.group(1))) {
            return located(message, origins.get(tableNames.indexOf(reserved.group(1))));
        }
        return message;
    }

    private void actions(ObjectNode rule, JsonNode node, List<String> path) {
        requireObject(node, path, "must be an object of actions: " + String.join(", ", ACTIONS) + " or all");
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            if (!ALL.equals(entry.getKey()) && !ACTIONS.contains(entry.getKey())) {
                throw fail(append(path, entry.getKey()), "unknown action \"" + entry.getKey()
                        + "\"; use select, insert, update, delete or all");
            }
        }
        if (node.has(ALL)) {
            everything(rule, node, path);
            return;
        }
        for (String action : ACTIONS) {
            if (node.has(action)) {
                rule.set(action, action(action, node.get(action), append(path, action)));
            }
        }
    }

    private void everything(ObjectNode rule, JsonNode node, List<String> path) {
        List<String> allPath = append(path, ALL);
        if (!node.get(ALL).isBoolean() || !node.get(ALL).booleanValue()) {
            throw fail(allPath, "must be true" + notBoolean(node.get(ALL)) + "; leave a role out to give it nothing");
        }
        if (node.size() > 1) {
            throw fail(allPath, "stands for every action, so it cannot be combined with another");
        }
        ObjectNode select = full(true);
        select.put("allowAggregations", true);
        rule.set(SELECT, select);
        rule.set(INSERT, insertAll());
        rule.set(UPDATE, updateAll());
        rule.set(DELETE, filterAll());
    }

    private ObjectNode full(boolean withColumns) {
        ObjectNode node = filterAll();
        if (withColumns) {
            node.put(COLUMNS, ANY_COLUMN);
        }
        return node;
    }

    private ObjectNode filterAll() {
        ObjectNode node = json.createObjectNode();
        node.set(FILTER, json.createObjectNode());
        return node;
    }

    private ObjectNode insertAll() {
        ObjectNode node = json.createObjectNode();
        node.set(CHECK, json.createObjectNode());
        node.put(COLUMNS, ANY_COLUMN);
        return node;
    }

    private ObjectNode updateAll() {
        ObjectNode node = full(true);
        node.set(CHECK, json.createObjectNode());
        return node;
    }

    private ObjectNode action(String action, JsonNode node, List<String> path) {
        if (node.isBoolean() && node.booleanValue()) {
            return switch (action) {
                case SELECT -> full(true);
                case INSERT -> insertAll();
                case UPDATE -> updateAll();
                default -> filterAll();
            };
        }
        if (!node.isObject()) {
            throw fail(path, "must be true (every row, every column) or an object" + notBoolean(node));
        }
        return switch (action) {
            case SELECT -> select(node, path);
            case INSERT -> insert(node, path);
            case UPDATE -> update(node, path);
            default -> delete(node, path);
        };
    }

    private ObjectNode select(JsonNode node, List<String> path) {
        allowOnly(node, path, Set.of(WHERE, COLUMNS, LIMIT, "aggregations"));
        ObjectNode select = json.createObjectNode();
        select.set(FILTER, where(node, path));
        select.set(COLUMNS, node.has(COLUMNS) ? node.get(COLUMNS) : TextNode.valueOf(ANY_COLUMN));
        copyIfPresent(node, LIMIT, select, LIMIT);
        copyIfPresent(node, "aggregations", select, "allowAggregations");
        return select;
    }

    private ObjectNode insert(JsonNode node, List<String> path) {
        allowOnly(node, path, Set.of(WHERE, COLUMNS, SET));
        ObjectNode insert = json.createObjectNode();
        insert.set(CHECK, node.has(WHERE) ? condition(node.get(WHERE), append(path, WHERE)) : json.createObjectNode());
        insert.set(COLUMNS, requiredColumns(node, path));
        presets(node, path, insert);
        return insert;
    }

    private ObjectNode update(JsonNode node, List<String> path) {
        allowOnly(node, path, Set.of(WHERE, CHECK, COLUMNS, SET));
        ObjectNode update = json.createObjectNode();
        update.set(FILTER, where(node, path));
        update.set(CHECK, node.has(CHECK) ? condition(node.get(CHECK), append(path, CHECK)) : json.createObjectNode());
        update.set(COLUMNS, requiredColumns(node, path));
        presets(node, path, update);
        return update;
    }

    private ObjectNode delete(JsonNode node, List<String> path) {
        allowOnly(node, path, Set.of(WHERE));
        ObjectNode delete = json.createObjectNode();
        delete.set(FILTER, where(node, path));
        return delete;
    }

    private JsonNode where(JsonNode node, List<String> path) {
        if (!node.has(WHERE)) {
            throw fail(path, "needs a where (use where: {} for every row, or true instead of an object)");
        }
        return condition(node.get(WHERE), append(path, WHERE));
    }

    private JsonNode requiredColumns(JsonNode node, List<String> path) {
        if (!node.has(COLUMNS)) {
            throw fail(path, "needs columns (a list of names, or \"*\" for every column)");
        }
        return node.get(COLUMNS);
    }

    private void presets(JsonNode node, List<String> path, ObjectNode target) {
        if (!node.has(SET)) {
            return;
        }
        List<String> setPath = append(path, SET);
        requireObject(node.get(SET), setPath, "must map column names to values");
        ObjectNode presets = json.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : node.get(SET).properties()) {
            List<String> valuePath = append(setPath, entry.getKey());
            if (entry.getValue().isContainerNode()) {
                requireNoVariables(entry.getValue(), valuePath);
            }
            presets.set(entry.getKey(), value(entry.getValue(), valuePath));
        }
        target.set(SET, presets);
    }

    /** A variable is read only as a whole value; inside an object or list it would be stored as literal text. */
    private void requireNoVariables(JsonNode node, List<String> path) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                requireNoVariables(entry.getValue(), append(path, entry.getKey()));
            }
        } else if (node.isArray()) {
            int index = 0;
            for (JsonNode element : node) {
                requireNoVariables(element, append(path, String.valueOf(index++)));
            }
        } else if (node.isTextual() && isVariable(node.textValue())) {
            throw fail(path, "\"" + node.textValue() + "\" is not read inside a nested value; $user works only "
                    + "as the whole value of a column");
        }
    }

    private static boolean isVariable(String text) {
        return text.startsWith("$") || text.toLowerCase(Locale.ROOT).startsWith(ENGINE_PREFIX);
    }

    /** YAML 1.1 spellings of a boolean get a hint, since they read as text here. */
    private static String notBoolean(JsonNode node) {
        if (node.isTextual() && YAML_ONE_ONE_BOOLEANS.contains(node.textValue().toLowerCase(Locale.ROOT))) {
            return " (\"" + node.textValue() + "\" is text, not a boolean; write true or false)";
        }
        return "";
    }

    private void copyIfPresent(JsonNode from, String key, ObjectNode to, String as) {
        if (from.has(key)) {
            to.set(as, from.get(key));
        }
    }

    private void allowOnly(JsonNode node, List<String> path, Set<String> allowed) {
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            String key = entry.getKey();
            if (!allowed.contains(key)) {
                throw fail(append(path, key), "unknown key \"" + key + "\"; allowed here: "
                        + String.join(", ", allowed.stream().sorted().toList()));
            }
        }
    }

    // ---- row conditions ----

    private ObjectNode condition(JsonNode node, List<String> path) {
        requireObject(node, path, "must be an object of conditions");
        ObjectNode out = json.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            List<String> childPath = append(path, entry.getKey());
            String key = entry.getKey();
            switch (key) {
                case "_and", "_or" -> out.set(key, conditions(entry.getValue(), childPath));
                case "_not" -> out.set(key, condition(entry.getValue(), childPath));
                case EXISTS -> out.set(key, exists(entry.getValue(), childPath));
                case USER -> out.set(USER_VARIABLE, operators(entry.getValue(), childPath));
                default -> out.set(columnName(key, childPath), columnTerm(entry.getValue(), childPath));
            }
        }
        return out;
    }

    private ArrayNode conditions(JsonNode node, List<String> path) {
        if (!node.isArray()) {
            throw fail(path, "must be a list of conditions");
        }
        ArrayNode list = json.createArrayNode();
        int index = 0;
        for (JsonNode element : node) {
            list.add(condition(element, append(path, String.valueOf(index++))));
        }
        return list;
    }

    private ObjectNode exists(JsonNode node, List<String> path) {
        requireObject(node, path, "must hold _table and _where");
        allowOnly(node, path, Set.of(TABLE_KEY, WHERE_KEY));
        if (!node.has(TABLE_KEY) || !node.get(TABLE_KEY).isTextual() || !node.has(WHERE_KEY)) {
            throw fail(path, "needs _table (a table name) and _where (a condition)");
        }
        ObjectNode out = json.createObjectNode();
        out.put(TABLE_KEY, qualified(node.get(TABLE_KEY).textValue(), append(path, TABLE_KEY)));
        out.set(WHERE_KEY, condition(node.get(WHERE_KEY), append(path, WHERE_KEY)));
        return out;
    }

    private String columnName(String key, List<String> path) {
        if (key.startsWith("$")) {
            throw fail(path, "unknown variable \"" + key + "\"; $user is the only one");
        }
        if (key.regionMatches(true, 0, ENGINE_PREFIX, 0, ENGINE_PREFIX.length())) {
            throw fail(path, "session variables are not available here; use $user for the signed-in user");
        }
        if (key.startsWith("_")) {
            throw fail(path, "unknown key \"" + key + "\"; use _and, _or, _not, _exists, or a column name");
        }
        return key;
    }

    private JsonNode columnTerm(JsonNode node, List<String> path) {
        if (node.isObject()) {
            return !node.isEmpty() && allUnderscore(node) ? operators(node, path) : condition(node, path);
        }
        ObjectNode compare = json.createObjectNode();
        if (node.isNull()) {
            throw fail(path, "has no value; write _is_null: true to match rows where it is empty, "
                    + "or give the value (for example $user)");
        } else if (node.isArray()) {
            compare.set("_in", values(node, path));
        } else {
            compare.set("_eq", value(node, path));
        }
        return compare;
    }

    private static boolean allUnderscore(JsonNode node) {
        return node.properties().stream().allMatch(entry -> entry.getKey().startsWith("_"));
    }

    private ObjectNode operators(JsonNode node, List<String> path) {
        requireObject(node, path, "must map operators such as _eq to values");
        ObjectNode out = json.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            List<String> opPath = append(path, entry.getKey());
            if (ComparisonOperator.fromJsonName(entry.getKey()).isEmpty()) {
                throw fail(opPath, "unknown operator \"" + entry.getKey() + "\"");
            }
            out.set(entry.getKey(), entry.getValue().isArray() ? values(entry.getValue(), opPath)
                    : value(entry.getValue(), opPath));
        }
        return out;
    }

    private ArrayNode values(JsonNode list, List<String> path) {
        ArrayNode out = json.createArrayNode();
        int index = 0;
        for (JsonNode element : list) {
            out.add(value(element, append(path, String.valueOf(index++))));
        }
        return out;
    }

    /** {@code $user} becomes the user-id variable; any other variable spelling is refused rather than read as text. */
    private JsonNode value(JsonNode node, List<String> path) {
        if (!node.isTextual()) {
            return node;
        }
        String text = node.textValue();
        if (USER.equals(text)) {
            return TextNode.valueOf(USER_VARIABLE);
        }
        if (text.startsWith("$")) {
            throw fail(path, "unknown variable \"" + text + "\"; $user is the only one");
        }
        if (text.toLowerCase(Locale.ROOT).startsWith(ENGINE_PREFIX)) {
            throw fail(path, "session variables are not available here; use $user for the signed-in user");
        }
        return node;
    }

    // ---- names ----

    private String qualified(String name, List<String> path) {
        if (!TABLE_NAME.matcher(name).matches()) {
            throw fail(path, "\"" + name + "\" is not a table name: lower-case letters, digits and underscores, "
                    + "as table or schema.table");
        }
        return name.contains(".") ? name : DEFAULT_SCHEMA + "." + name;
    }

    private void requireRole(String role, List<String> path) {
        if (!Principal.isValidRoleName(role) || Principal.SERVICE.equals(role)) {
            throw fail(path, "\"" + role + "\" is not a role the rules can govern (a lower-case name; "
                    + "service is never governed)");
        }
    }

    private void requireObject(JsonNode node, List<String> path, String expectation) {
        if (node == null || !node.isObject()) {
            throw fail(path, expectation);
        }
    }

    private MetadataDocumentException fail(List<String> path, String problem) {
        return new MetadataDocumentException(located(String.join(".", path) + ": " + problem, path));
    }

    private String located(String message, List<String> path) {
        SourcePositions.Position at = positions.nearest(path);
        return at == null ? message : message + " (" + at.describe() + ")";
    }

    private static List<String> append(List<String> path, String name) {
        List<String> longer = new ArrayList<>(path);
        longer.add(name);
        return longer;
    }
}
