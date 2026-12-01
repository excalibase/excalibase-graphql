package io.github.excalibase.mongodb;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads the query string of a REST call on a collection: {@code column=operator.value} filters, {@code order},
 * {@code limit}, {@code offset} and {@code select}. The vocabulary is closed. A column the caller may not see, an
 * operator the field type lacks and anything this surface does not have are refused with the reason, never ignored.
 * The result is the argument map of the GraphQL field the engine already serves, so the permission path is the same.
 */
final class RestFilters {

    private static final Set<String> LOGIC = Set.of("or", "and", "not", "not.or", "not.and");
    private static final String SELECT = "select";
    private static final String ORDER = "order";
    private static final String LIMIT = "limit";
    private static final String OFFSET = "offset";
    private static final Set<String> PAGING = Set.of(SELECT, ORDER, LIMIT, OFFSET);
    private static final String IS = "is";
    private static final String NULL = "null";

    private final MongoCapabilities capabilities;
    private final Catalog catalog;

    RestFilters(MongoCapabilities capabilities, Catalog catalog) {
        this.capabilities = capabilities;
        this.catalog = catalog;
    }

    /** What a list call asks for, in the engine's own argument shapes. */
    record ListArguments(Map<String, Object> where, List<Map<String, Object>> orderBy, Integer limit, Integer offset,
                         List<String> select) {
    }

    ListArguments list(CollectionDef def, MaskView view, Map<String, List<String>> params) {
        return new ListArguments(filtersOf(def, view, params), order(def, view, single(params, ORDER)),
                paging(LIMIT, single(params, LIMIT)), paging(OFFSET, single(params, OFFSET)),
                select(def, view, single(params, SELECT)));
    }

    /**
     * The filters of an update or delete: at least one, and nothing else. Paging and selection mean nothing to a
     * write, so they are refused rather than ignored.
     */
    Map<String, Object> writeFilter(CollectionDef def, MaskView view, Map<String, List<String>> params) {
        Map<String, Object> where = filtersOf(def, view, params);
        if (where.isEmpty()) {
            throw new RequestException("At least one filter is required");
        }
        for (String name : PAGING) {
            if (params.containsKey(name)) {
                throw new RequestException("\"" + name + "\" does not apply to a change or a removal: send filters only");
            }
        }
        return where;
    }

    private Map<String, Object> filtersOf(CollectionDef def, MaskView view, Map<String, List<String>> params) {
        Map<String, Object> where = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> param : params.entrySet()) {
            if (PAGING.contains(param.getKey())) {
                continue;
            }
            if (LOGIC.contains(param.getKey())) {
                throw new RequestException("\"" + param.getKey() + "\" groups are not supported on documents: send plain column filters, which are ANDed");
            }
            filter(def, view, param.getKey(), param.getValue(), where);
        }
        return where;
    }

    /** The id of a call that {@link #isIdOnly names one document}. */
    String idOf(Map<String, List<String>> params) {
        return params.get(CollectionDef.ID_FIELD).getFirst().substring("eq.".length());
    }

    /** Whether the call names one document by {@code id=eq.<id>} and nothing else: it keeps the not-found answer. */
    boolean isIdOnly(Map<String, List<String>> params) {
        List<String> ids = params.get(CollectionDef.ID_FIELD);
        return params.size() == 1 && ids != null && ids.size() == 1 && ids.getFirst().startsWith("eq.");
    }

    private void filter(CollectionDef def, MaskView view, String column, List<String> values, Map<String, Object> where) {
        if (!def.declares(column) || !view.filterable(def).contains(column)) {
            throw unknown(column);
        }
        FieldKind kind = def.kindOf(column);
        for (String value : values) {
            int dot = value.indexOf('.');
            if (dot < 1) {
                throw new RequestException("The filter for \"" + column + "\" must look like operator.value, for example eq.5");
            }
            String operator = value.substring(0, dot);
            String rest = value.substring(dot + 1);
            boolean negated = "not".equals(operator);
            if (negated) {
                operator = IS;
                if (!(IS + "." + NULL).equals(rest)) {
                    throw new RequestException("\"not.\" is supported only as not.is.null on documents");
                }
                rest = NULL;
            }
            put(where, column, kind, operator, rest, negated);
        }
    }

    @SuppressWarnings("unchecked")
    private void put(Map<String, Object> where, String column, FieldKind kind, String operator, String rest, boolean negated) {
        Op op = op(operator);
        if (!capabilities.supports(kind, op)) {
            throw new RequestException("Operator \"" + operator + "\" is not supported on " + kind + " field \"" + column + "\"");
        }
        Object value = switch (op) {
            case IS_NULL -> isNull(column, rest, negated);
            case IN -> members(column, kind, rest);
            default -> scalar(column, kind, rest);
        };
        Map<String, Object> operators = (Map<String, Object>) where.computeIfAbsent(column, key -> new LinkedHashMap<>());
        if (operators.put(op.graphqlName(), value) != null) {
            throw new RequestException("\"" + operator + "\" is sent twice for \"" + column + "\"");
        }
    }

    private static RequestException badValue(String column, String expected) {
        return new RequestException("The value for \"" + column + "\" must be " + expected);
    }

    private static RequestException unknown(String column) {
        return new RequestException("Unknown column \"" + column + "\"");
    }

    private static Op op(String operator) {
        return switch (operator) {
            case "eq" -> Op.EQ;
            case "neq" -> Op.NEQ;
            case "gt" -> Op.GT;
            case "gte" -> Op.GTE;
            case "lt" -> Op.LT;
            case "lte" -> Op.LTE;
            case "in" -> Op.IN;
            case IS -> Op.IS_NULL;
            default -> throw new RequestException("Operator \"" + operator + "\" is not supported on documents; use eq, neq, gt, gte, lt, lte, in or is.null");
        };
    }

    private static Object isNull(String column, String rest, boolean negated) {
        if (!NULL.equals(rest)) {
            throw new RequestException("\"is\" on \"" + column + "\" takes null: is.null or not.is.null");
        }
        return !negated;
    }

    private static List<Object> members(String column, FieldKind kind, String rest) {
        if (rest.length() < 2 || rest.charAt(0) != '(' || rest.charAt(rest.length() - 1) != ')') {
            throw new RequestException("\"in\" on \"" + column + "\" takes a list in brackets: in.(a,b)");
        }
        String inner = rest.substring(1, rest.length() - 1);
        List<Object> members = new ArrayList<>();
        if (!inner.isEmpty()) {
            for (String item : split(inner)) {
                members.add(scalar(column, kind, item));
            }
        }
        return members;
    }

    /** Splits on commas outside double quotes; a quoted item may hold commas and is unquoted. */
    private static List<String> split(String text) {
        List<String> items = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (char c : text.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            } else if (c == ',' && !quoted) {
                items.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (quoted) {
            throw new RequestException("A quoted value in a list is not closed");
        }
        items.add(current.toString());
        return items;
    }

    private static Object scalar(String column, FieldKind kind, String text) {
        try {
            return switch (kind) {
                case STRING, OBJECT_ID, DATETIME -> text;
                case INT -> Integer.parseInt(text);
                case LONG -> Long.parseLong(text);
                case DOUBLE -> finite(Double.parseDouble(text), column);
                case BOOLEAN -> bool(column, text);
            };
        } catch (NumberFormatException _) {
            throw badValue(column, "a number of type " + kind);
        }
    }

    private static Double finite(double number, String column) {
        if (!Double.isFinite(number)) {
            throw badValue(column, "a finite number");
        }
        return number;
    }

    private static Boolean bool(String column, String text) {
        if ("true".equals(text) || "false".equals(text)) {
            return Boolean.valueOf(text);
        }
        throw badValue(column, "true or false");
    }

    private static List<Map<String, Object>> order(CollectionDef def, MaskView view, String order) {
        List<Map<String, Object>> terms = new ArrayList<>();
        if (order == null || order.isBlank()) {
            return terms;
        }
        for (String term : order.split(",", -1)) {
            String[] parts = term.split("\\.", -1);
            String direction = parts.length == 2 ? parts[1] : "asc";
            if (parts.length > 2 || !("asc".equals(direction) || "desc".equals(direction))) {
                throw new RequestException("Order terms look like column, column.asc or column.desc");
            }
            if (!def.declares(parts[0]) || !view.filterable(def).contains(parts[0])) {
                throw unknown(parts[0]);
            }
            terms.add(Map.of("field", parts[0], "direction", direction.toUpperCase(Locale.ROOT)));
        }
        return terms;
    }

    private static Integer paging(String name, String text) {
        if (text == null) {
            return null;
        }
        try {
            int number = Integer.parseInt(text);
            if (number < 0) {
                throw new RequestException(name + " must not be negative");
            }
            return number;
        } catch (NumberFormatException _) {
            throw new RequestException(name + " must be a whole number");
        }
    }

    private List<String> select(CollectionDef def, MaskView view, String select) {
        List<String> readable = new ArrayList<>();
        readable.add(CollectionDef.ID_FIELD);
        def.fields().keySet().stream().filter(view.selectable(def)::contains).forEach(readable::add);
        if (select == null || select.isBlank() || "*".equals(select)) {
            return readable;
        }
        List<String> chosen = new ArrayList<>();
        for (String name : topLevel(select)) {
            if (name.endsWith(")") && name.contains("(") && !name.startsWith("(")) {
                chosen.add(embed(def, view, name));
            } else if (readable.contains(name)) {
                chosen.add(name);
            } else {
                throw unknown(name);
            }
        }
        return chosen;
    }

    /** {@code relation(a,b)} as the nested GraphQL selection it asks for; the relation must be one the caller follows. */
    private String embed(CollectionDef def, MaskView view, String item) {
        int open = item.indexOf('(');
        String name = item.substring(0, open);
        Relation relation = def.relations().get(name);
        CollectionDef target = relation == null ? null : catalog.collection(relation.to()).orElse(null);
        if (target == null || !view.follows(def, target, relation)) {
            throw unknown(name);
        }
        String inner = item.substring(open + 1, item.length() - 1);
        if (inner.isBlank()) {
            throw new RequestException("\"" + name + "\" embeds nothing: name the fields to read, as in " + name + "(id)");
        }
        return name + " { " + String.join(" ", select(target, view, inner)) + " }";
    }

    private static RequestException unbalanced(String select) {
        return new RequestException("Unknown column in \"" + select + "\": the brackets of an embed must open and close");
    }

    /** Splits on the commas outside brackets, so an embed keeps its own list of fields. */
    private static List<String> topLevel(String select) {
        List<String> items = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < select.length(); i++) {
            char c = select.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth < 0) {
                throw unbalanced(select);
            } else if (c == ',' && depth == 0) {
                items.add(select.substring(start, i));
                start = i + 1;
            }
        }
        if (depth != 0) {
            throw unbalanced(select);
        }
        items.add(select.substring(start));
        return items;
    }

    private static String single(Map<String, List<String>> params, String name) {
        List<String> values = params.get(name);
        if (values == null) {
            return null;
        }
        if (values.size() > 1) {
            throw new RequestException("\"" + name + "\" may be sent once");
        }
        return values.getFirst();
    }
}
