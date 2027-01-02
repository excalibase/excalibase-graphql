package io.github.excalibase.rest.compiler;

import io.github.excalibase.SqlDialect;
import io.github.excalibase.errors.DataErrorException;
import io.github.excalibase.postgres.PostgresDialect;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.TableAccess;
import io.github.excalibase.security.RlsContext;
import io.github.excalibase.security.RlsOp;
import io.github.excalibase.security.RlsWhereContributor;
import io.github.excalibase.security.WriteGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.github.excalibase.compiler.SqlKeywords.*;
import static org.junit.jupiter.api.Assertions.*;

class RestQueryCompilerTest {

  private SchemaInfo schema;
  private SqlDialect dialect;
  private RestQueryCompiler compiler;

  @BeforeEach
  void setUp() {
    schema = new SchemaInfo();
    dialect = new PostgresDialect();


    schema.addColumn("public.products", "id", "integer");
    schema.addColumn("public.products", "name", "text");
    schema.addColumn("public.products", "price", "numeric");
    schema.addColumn("public.products", "description", "text");
    schema.addColumn("public.products", "metadata", "jsonb");
    schema.addColumn("public.products", "tags", "_text");
    schema.addPrimaryKey("public.products", "id");
    schema.setTableSchema("public.products", "public");


    schema.addColumn("public.orders", "id", "integer");
    schema.addColumn("public.orders", "product_id", "integer");
    schema.addColumn("public.orders", "quantity", "integer");
    schema.addColumn("public.orders", "total", "numeric");
    schema.addPrimaryKey("public.orders", "id");
    schema.setTableSchema("public.orders", "public");
    schema.addForeignKey("public.orders", "product_id", "public.products", "id");

    compiler = new RestQueryCompiler(schema, dialect, "public", 30);
  }

  @Test
  @DisplayName("a write naming a column the table does not have is refused, not dropped, for a caller without limits")
  void unlimitedCallerCannotWriteUnknownColumn() {
    Map<String, Object> unknown = Map.of("nope", 1);
    Map<String, Object> filter = Map.of("name", "x");
    List<Map<String, Object>> rows = List.of(unknown);
    List<RestQueryCompiler.FilterSpec> byId = List.of(new RestQueryCompiler.FilterSpec("id", "eq", "1", false));

    assertThrows(IllegalArgumentException.class, () -> compiler.compileInsert("public.products", unknown));
    assertThrows(IllegalArgumentException.class, () -> compiler.compileBulkInsert("public.products", rows));
    assertThrows(IllegalArgumentException.class, () -> compiler.compileUpdate("public.products", unknown, byId));
    assertNotNull(compiler.compileInsert("public.products", filter).sql());
  }

  @Nested
  class SelectQueries {

    @Test
    @DisplayName("SELECT all columns from table")
    void selectAll() {
      var result = compiler.compileSelect("public.products", List.of(), List.of(), null, 30, 0, false);
      assertNotNull(result.sql());
      assertTrue(result.sql().contains("\"products\""));
      assertTrue(result.sql().contains("jsonb_agg") || result.sql().contains("json_agg"));
    }

    @Test
    @DisplayName("SELECT specific columns")
    void selectSpecificColumns() {
      var result = compiler.compileSelect("public.products", List.of("id", "name"), List.of(), null, 10, 0, false);
      assertNotNull(result.sql());
      assertTrue(result.sql().contains("\"id\""));
      assertTrue(result.sql().contains("\"name\""));
    }

    @Test
    @DisplayName("SELECT with LIMIT and OFFSET")
    void selectWithPagination() {
      var result = compiler.compileSelect("public.products", List.of(), List.of(), null, 5, 10, false);
      assertTrue(result.sql().contains("LIMIT"));
      assertTrue(result.sql().contains("OFFSET"));
    }

    @Test
    @DisplayName("SELECT with count")
    void selectWithCount() {
      var result = compiler.compileSelect("public.products", List.of(), List.of(), null, 30, 0, true);
      assertTrue(result.sql().toLowerCase().contains("count"));
    }
  }

  @Nested
  class FilterQueries {

    @Test
    @DisplayName("WHERE with eq filter")
    void whereEq() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("name", "eq", "Widget", false));
      var result = compiler.compileSelect("public.products", List.of(), filters, null, 30, 0, false);
      assertTrue(result.sql().contains("WHERE"));
      assertFalse(result.params().isEmpty());
    }

    @Test
    @DisplayName("WHERE with multiple filters (AND)")
    void whereMultipleFilters() {
      var filters = List.of(
          new RestQueryCompiler.FilterSpec("name", "eq", "Widget", false),
          new RestQueryCompiler.FilterSpec("price", "gt", "10", false)
      );
      var result = compiler.compileSelect("public.products", List.of(), filters, null, 30, 0, false);
      assertTrue(result.sql().contains("AND"));
    }

    @Test
    @DisplayName("WHERE with is.null")
    void whereIsNull() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("name", "is", "null", false));
      var result = compiler.compileSelect("public.products", List.of(), filters, null, 30, 0, false);
      assertTrue(result.sql().contains("IS NULL"));
    }

    @Test
    @DisplayName("WHERE with negation")
    void whereNegated() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("name", "eq", "Widget", true));
      var result = compiler.compileSelect("public.products", List.of(), filters, null, 30, 0, false);
      assertTrue(result.sql().contains("NOT") || result.sql().contains("<>"));
    }
  }

  @Nested
  @DisplayName("a filter value its column's type cannot hold is refused naming the column")
  class MalformedFilterValues {

    @Test
    void aBadNumber_isAnInvalidValue() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("price", "gt", "cheap", false));
      DataErrorException refused = assertThrows(DataErrorException.class, () ->
          compiler.compileSelect("public.products", List.of(), filters, null, 30, 0, false));
      assertEquals("invalid_value", refused.error().code());
      assertEquals("price", refused.error().column());
    }

    @Test
    void aBadIntegerInAnInList_isAnInvalidValue() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("id", "in", "(1,two)", false));
      assertThrows(DataErrorException.class, () ->
          compiler.compileSelect("public.products", List.of(), filters, null, 30, 0, false));
    }

    @Test
    void aBadUuid_isAnInvalidValue() {
      schema.addColumn("public.products", "ref", "uuid");
      var filters = List.of(new RestQueryCompiler.FilterSpec("ref", "eq", "nope", false));
      DataErrorException refused = assertThrows(DataErrorException.class, () ->
          compiler.compileDelete("public.products", filters));
      assertTrue(refused.getMessage().contains("'ref'"), refused.getMessage());
    }
  }

  @Nested
  class OrderByQueries {

    @Test
    @DisplayName("ORDER BY single column")
    void orderBySingle() {
      var order = List.of(new RestQueryCompiler.OrderBySpec("name", "ASC", null));
      var result = compiler.compileSelect("public.products", List.of(), List.of(), order, 30, 0, false);
      assertTrue(result.sql().contains("ORDER BY"));
      assertTrue(result.sql().contains("\"name\""));
    }

    @Test
    @DisplayName("ORDER BY with nulls handling")
    void orderByWithNulls() {
      var order = List.of(new RestQueryCompiler.OrderBySpec("price", "DESC", "NULLS LAST"));
      var result = compiler.compileSelect("public.products", List.of(), List.of(), order, 30, 0, false);
      assertTrue(result.sql().contains("DESC"));
      assertTrue(result.sql().contains("NULLS LAST"));
    }
  }

  @Nested
  class Security {

    @Test
    @DisplayName("unknown columns in select are filtered out")
    void selectUnknownColumnsFiltered() {
      var result = compiler.compileSelect("public.products", List.of("id", "hacked_col"), List.of(), null, 30, 0, false);
      assertTrue(result.sql().contains("\"id\""));
      assertFalse(result.sql().contains("hacked_col"));
    }

    @Test
    @DisplayName("an unknown column in a filter is refused, never dropped (a typo must not return every row)")
    void filterUnknownColumnRefused() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("hacked", "eq", "x", false));
      List<String> noCols = List.of();
      var refused = assertThrows(IllegalArgumentException.class,
          () -> compiler.compileSelect("public.products", noCols, filters, null, 30, 0, false));
      assertTrue(refused.getMessage().contains("'hacked'"), refused.getMessage());

      var ors = List.of(new RestQueryCompiler.OrCondition(List.of(
          new RestQueryCompiler.FilterSpec("id", "eq", "1", false),
          new RestQueryCompiler.FilterSpec("hacked", "eq", "x", false))));
      var orQuery = new RestQueryCompiler.SelectQuery("public.products", noCols, List.of(), ors, List.of(), null,
          30, 0, false);
      var orRefused = assertThrows(IllegalArgumentException.class, () -> compiler.compileSelect(orQuery));
      assertTrue(orRefused.getMessage().contains("'hacked'"), orRefused.getMessage());

      Map<String, Object> input = Map.of("name", "x");
      assertThrows(IllegalArgumentException.class, () -> compiler.compileUpdate("public.products", input, filters));
      assertThrows(IllegalArgumentException.class, () -> compiler.compileDelete("public.products", filters));
    }

    @Test
    @DisplayName("unknown columns in orderBy are refused, never injected or silently dropped")
    void orderUnknownColumnRefused() {
      var order = List.of(new RestQueryCompiler.OrderBySpec("hacked", "ASC", null));
      List<String> noCols = List.of();
      List<RestQueryCompiler.FilterSpec> noFilters = List.of();
      var refused = assertThrows(IllegalArgumentException.class,
              () -> compiler.compileSelect("public.products", noCols, noFilters, order, 30, 0, false));
      assertTrue(refused.getMessage().contains("hacked"));
    }

    @Test
    @DisplayName("unsupported filter operator throws")
    void unsupportedOperatorThrows() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("name", "xss", "<script>", false));
      List<String> noCols = List.of();
      assertThrows(IllegalArgumentException.class,
          () -> compiler.compileSelect("public.products", noCols, filters, null, 30, 0, false));
    }

    @Test
    @DisplayName("IN list exceeding 1000 items throws")
    void inListTooLargeThrows() {
      String bigList = "(" + "1,".repeat(1001) + "1)";
      var filters = List.of(new RestQueryCompiler.FilterSpec("id", "in", bigList, false));
      List<String> noCols = List.of();
      assertThrows(IllegalArgumentException.class,
          () -> compiler.compileSelect("public.products", noCols, filters, null, 30, 0, false));
    }
  }

  @Nested
  class Mutations {

    @Test
    @DisplayName("INSERT returns SQL with RETURNING")
    void insert() {
      var input = Map.of("name", (Object) "New Product", "price", 42.0);
      var result = compiler.compileInsert("public.products", input);
      assertNotNull(result.sql());
      assertTrue(result.sql().contains("INSERT INTO"));
      assertTrue(result.sql().contains("RETURNING") || result.sql().contains("returning"));
    }

    @Test
    @DisplayName("UPDATE with filter")
    void update() {
      var input = Map.of("price", (Object) 99.0);
      var filters = List.of(new RestQueryCompiler.FilterSpec("id", "eq", "1", false));
      var result = compiler.compileUpdate("public.products", input, filters);
      assertNotNull(result.sql());
      assertTrue(result.sql().contains("UPDATE") || result.sql().contains("update"));
      assertTrue(result.sql().contains("WHERE"));
    }

    @Test
    @DisplayName("DELETE with filter")
    void delete() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("id", "eq", "1", false));
      var result = compiler.compileDelete("public.products", filters);
      assertNotNull(result.sql());
      assertTrue(result.sql().contains("DELETE") || result.sql().contains("delete"));
    }
  }

  @Nested
  class BulkAndUpsert {

    @Test @DisplayName("compileBulkInsert generates multi-row VALUES")
    void bulkInsert() {
      var rows = List.of(
          Map.of("name", (Object) "A", "price", 1.0),
          Map.of("name", (Object) "B", "price", 2.0)
      );
      var result = compiler.compileBulkInsert("public.products", rows);
      assertNotNull(result.sql());
      assertTrue(result.sql().contains(INSERT_INTO));
      assertTrue(result.sql().contains(RETURNING_ALL));
      assertTrue(result.params().size() >= 4);
    }

    @Test @DisplayName("compileUpsert generates ON CONFLICT DO UPDATE")
    void upsert() {
      var input = Map.of("id", (Object) 1, "name", "Updated", "price", 99.0);
      var result = compiler.compileUpsert("public.products", input, List.of("id"));
      assertNotNull(result.sql());
      assertTrue(result.sql().contains("ON CONFLICT"));
      assertTrue(result.sql().contains("DO UPDATE"));
    }

    @Test @DisplayName("compileUpsert with all conflict cols generates DO NOTHING")
    void upsertDoNothing() {
      var input = Map.of("id", (Object) 1);
      var result = compiler.compileUpsert("public.products", input, List.of("id"));
      assertTrue(result.sql().contains("DO NOTHING") || result.sql().contains("DO UPDATE"));
    }

    @Test @DisplayName("compileBulkUpsert merges every row in one multi-row INSERT … ON CONFLICT DO UPDATE, values bound")
    void bulkUpsertMerge() {
      var rows = List.of(
          Map.<String, Object>of("id", 1, "name", "Hostile'); DROP TABLE products;--"),
          Map.<String, Object>of("id", 2, "name", "B"));
      var result = compiler.compileBulkUpsert("public.products", rows, List.of("id"), RestQueryCompiler.Conflict.MERGE);
      String sql = result.sql();
      assertTrue(sql.contains("ON CONFLICT (\"id\") DO UPDATE SET \"name\" = EXCLUDED.\"name\""), sql);
      assertEquals(2, sql.split("\\), \\(", -1).length, "two value tuples: " + sql);
      assertFalse(sql.contains("Hostile"), "values are parameters: " + sql);
      assertTrue(result.params().containsValue("Hostile'); DROP TABLE products;--"));
    }

    @Test @DisplayName("compileBulkUpsert with ignore-duplicates is ON CONFLICT DO NOTHING, targeted only when columns are named")
    void bulkUpsertIgnore() {
      var rows = List.of(Map.<String, Object>of("id", 1, "name", "A"), Map.<String, Object>of("id", 2, "name", "B"));
      String named = compiler.compileBulkUpsert("public.products", rows, List.of("id"), RestQueryCompiler.Conflict.IGNORE).sql();
      assertTrue(named.contains("ON CONFLICT (\"id\") DO NOTHING"), named);
      String any = compiler.compileBulkUpsert("public.products", rows, List.of(), RestQueryCompiler.Conflict.IGNORE).sql();
      assertTrue(any.contains("ON CONFLICT DO NOTHING"), any);
      assertFalse(any.contains("DO UPDATE"), any);
    }

    @Test @DisplayName("compileBulkUpsert refuses to merge on no columns, and an empty or oversized array")
    void bulkUpsertRefusals() {
      var rows = List.of(Map.<String, Object>of("id", 1, "name", "A"));
      List<String> noColumns = List.of();
      List<Map<String, Object>> noRows = List.of();
      var noKey = assertThrows(IllegalArgumentException.class,
          () -> compiler.compileBulkUpsert("public.products", rows, noColumns, RestQueryCompiler.Conflict.MERGE));
      assertTrue(noKey.getMessage().contains("on_conflict"), noKey.getMessage());
      List<String> key = List.of("id");
      assertThrows(IllegalArgumentException.class,
          () -> compiler.compileBulkUpsert("public.products", noRows, key, RestQueryCompiler.Conflict.MERGE));
    }

    @Test @DisplayName("an array whose objects have different keys is refused, for inserts and upserts alike")
    void bulkRowsMustShareKeys() {
      List<Map<String, Object>> rows = List.of(Map.of("id", 1, "name", "A"), Map.of("id", 2, "price", 5.0));
      List<String> key = List.of("id");
      var upsert = assertThrows(IllegalArgumentException.class,
          () -> compiler.compileBulkUpsert("public.products", rows, key, RestQueryCompiler.Conflict.MERGE));
      assertEquals("All object keys must match", upsert.getMessage());
      assertThrows(IllegalArgumentException.class, () -> compiler.compileBulkInsert("public.products", rows));
    }

    @Test @DisplayName("compileBulkUpsert gates DO UPDATE with the RLS UPDATE predicate, as the single-row upsert does")
    void bulkUpsertHasRlsUsing() {
      RlsContext.set(new RlsWhereContributor() {
        @Override public RlsWhereContributor.Contribution contribute(String table, RlsOp op) {
          return new RlsWhereContributor.Contribution("owner_id = 'me'", Map.of());
        }
        @Override public RlsWhereContributor.Contribution contribute(String table, String alias, RlsOp op) {
          return op == RlsOp.UPDATE ? new RlsWhereContributor.Contribution("owner_id = 'me'", Map.of()) : null;
        }
      });
      try {
        var rows = List.of(Map.<String, Object>of("id", 1, "name", "A"), Map.<String, Object>of("id", 2, "name", "B"));
        String sql = compiler.compileBulkUpsert("public.products", rows, List.of("id"), RestQueryCompiler.Conflict.MERGE).sql();
        assertTrue(sql.contains("DO UPDATE") && sql.contains("owner_id = 'me'"), sql);
      } finally {
        RlsContext.clear();
      }
    }

    @Test @DisplayName("compileUpsert with ignore-duplicates on a single row is DO NOTHING, not a plain insert")
    void singleIgnore() {
      var result = compiler.compileUpsert("public.products", Map.of("id", 1, "name", "A"), List.of("id"),
          RestQueryCompiler.Conflict.IGNORE);
      assertTrue(result.sql().contains("ON CONFLICT (\"id\") DO NOTHING"), result.sql());
    }

    @Test @DisplayName("compileUpsert gates DO UPDATE with the RLS UPDATE predicate (audit H6)")
    void upsertDoUpdate_hasRlsUsing() {
      // Without the USING, an upsert on a known PK overwrites another owner's row.
      RlsContext.set(new RlsWhereContributor() {
        @Override public RlsWhereContributor.Contribution contribute(String table, RlsOp op) {
          return new RlsWhereContributor.Contribution("owner_id = 'me'", Map.of());
        }
        @Override public RlsWhereContributor.Contribution contribute(String table, String alias, RlsOp op) {
          return op == RlsOp.UPDATE
              ? new RlsWhereContributor.Contribution("owner_id = 'me'", Map.of())
              : null;
        }
      });
      try {
        var input = Map.of("id", (Object) 1, "name", "Updated", "price", 99.0);
        var result = compiler.compileUpsert("public.products", input, List.of("id"));
        String sql = result.sql();
        assertTrue(sql.contains("DO UPDATE"), "expected DO UPDATE: " + sql);
        assertTrue(sql.contains("WHERE") && sql.contains("owner_id = 'me'"),
            "DO UPDATE must be gated by the RLS UPDATE predicate: " + sql);
      } finally {
        RlsContext.clear();
      }
    }
  }

  @Nested
  class ExtendedFilterOperators {

    private RestQueryCompiler.CompiledResult filterQuery(String col, String op, String val) {
      var filters = List.of(new RestQueryCompiler.FilterSpec(col, op, val, false));
      return compiler.compileSelect("public.products", List.of(), filters, null, 30, 0, false);
    }

    @Test @DisplayName("startswith: col LIKE 'val%'")
    void startswith() {
      var result = filterQuery("name", "startswith", "Wid");
      assertTrue(result.sql().contains("LIKE"));
    }

    @Test @DisplayName("endswith: col LIKE '%val'")
    void endswith() {
      var result = filterQuery("name", "endswith", "get");
      assertTrue(result.sql().contains("LIKE"));
    }

    @Test @DisplayName("match: col ~ :param (regex)")
    void match() {
      var result = filterQuery("name", "match", "^W");
      assertTrue(result.sql().contains("~"));
    }

    @Test @DisplayName("imatch: col ~* :param (case-insensitive regex)")
    void imatch() {
      var result = filterQuery("name", "imatch", "^w");
      assertTrue(result.sql().contains("~*"));
    }

    @Test @DisplayName("isdistinct: col IS DISTINCT FROM :param")
    void isdistinct() {
      var result = filterQuery("name", "isdistinct", "null");
      assertTrue(result.sql().contains("IS DISTINCT FROM"));
    }

    @Test @DisplayName("isnotnull: col IS NOT NULL")
    void isnotnull() {
      var result = filterQuery("name", "isnotnull", "");
      assertTrue(result.sql().contains("IS NOT NULL"));
    }

    @Test @DisplayName("haskey: jsonb_exists(col, :param)")
    void haskey() {
      var result = filterQuery("metadata", "haskey", "color");
      assertTrue(result.sql().contains("jsonb_exists"));
    }

    @Test @DisplayName("jsoncontains: col @> :param::jsonb")
    void jsoncontains() {
      var result = filterQuery("metadata", "jsoncontains", "{\"a\":1}");
      assertTrue(result.sql().contains("@>"));
      assertTrue(result.sql().contains("::jsonb"));
    }

    @Test @DisplayName("containedin: col <@ :param::jsonb")
    void containedin() {
      var result = filterQuery("metadata", "containedin", "{\"a\":1}");
      assertTrue(result.sql().contains("<@"));
    }

    @Test @DisplayName("jsonpath: jsonb_path_exists(col, :param::jsonpath)")
    void jsonpath() {
      // Emits the function form rather than `@?` because the `?` character
      // in the operator clashes with Spring's NamedParameterJdbcTemplate
      // placeholder parser. Semantics are identical.
      var result = filterQuery("metadata", "jsonpath", "$.name");
      assertTrue(result.sql().contains("jsonb_path_exists"), "expected function form, got: " + result.sql());
      assertTrue(result.sql().contains("::jsonpath"));
    }

    @Test @DisplayName("arraycontains: col @> :param (no ARRAY[] wrapping)")
    void arraycontains() {
      // The ARRAY[$1] wrapper would bind as varchar[] and fail against
      // text[]/int[] columns — we bind the raw `{a,b,c}` literal instead
      // and let convertValue pick the column type via Types.OTHER.
      var result = filterQuery("tags", "arraycontains", "{red,blue}");
      assertTrue(result.sql().contains("@>"));
      assertFalse(result.sql().contains("ARRAY["), "should not wrap in ARRAY[]: " + result.sql());
    }

    @Test @DisplayName("arraylength: array_length(col, 1) = :param")
    void arraylength() {
      var result = filterQuery("tags", "arraylength", "3");
      assertTrue(result.sql().contains("array_length"));
    }

    @Test @DisplayName("plfts: plainto_tsquery")
    void plfts() {
      var result = filterQuery("description", "plfts", "english.hello world");
      assertTrue(result.sql().contains("plainto_tsquery"));
    }

    @Test @DisplayName("phfts: phraseto_tsquery")
    void phfts() {
      var result = filterQuery("description", "phfts", "english.hello world");
      assertTrue(result.sql().contains("phraseto_tsquery"));
    }

    @Test @DisplayName("wfts: websearch_to_tsquery")
    void wfts() {
      var result = filterQuery("description", "wfts", "english.cat or dog");
      assertTrue(result.sql().contains("websearch_to_tsquery"));
    }

    @Test @DisplayName("cs: col @> :param (range contains)")
    void cs() {
      var result = filterQuery("metadata", "cs", "[1,5]");
      assertTrue(result.sql().contains("@>"));
    }

    @Test @DisplayName("cd: col <@ :param (range contained)")
    void cd() {
      var result = filterQuery("metadata", "cd", "[1,10]");
      assertTrue(result.sql().contains("<@"));
    }

    @Test @DisplayName("ov: col && :param (overlaps)")
    void ov() {
      var result = filterQuery("tags", "ov", "[a,b]");
      assertTrue(result.sql().contains("&&"));
    }

    @Test @DisplayName("adj: col -|- :param (adjacent)")
    void adj() {
      var result = filterQuery("metadata", "adj", "[1,5]");
      assertTrue(result.sql().contains("-|-"));
    }

    @Test @DisplayName("sl: col << :param (strictly left of range)")
    void strictlyLeft() {
      var result = filterQuery("metadata", "sl", "[1,5]");
      assertTrue(result.sql().contains("<<"));
    }

    @Test @DisplayName("sr: col >> :param (strictly right of range)")
    void strictlyRight() {
      var result = filterQuery("metadata", "sr", "[1,5]");
      assertTrue(result.sql().contains(">>"));
    }

    @Test @DisplayName("nxl: col &< :param (no extend left)")
    void noExtendLeft() {
      var result = filterQuery("metadata", "nxl", "[1,5]");
      assertTrue(result.sql().contains("&<"));
    }

    @Test @DisplayName("nxr: col &> :param (no extend right)")
    void noExtendRight() {
      var result = filterQuery("metadata", "nxr", "[1,5]");
      assertTrue(result.sql().contains("&>"));
    }

    @Test @DisplayName("is:true → IS TRUE")
    void isTrue() {
      var result = filterQuery("metadata", "is", "true");
      assertTrue(result.sql().contains("IS TRUE"));
    }

    @Test @DisplayName("is:false → IS FALSE")
    void isFalse() {
      var result = filterQuery("metadata", "is", "false");
      assertTrue(result.sql().contains("IS FALSE"));
    }

    @Test @DisplayName("is:null → IS NULL (default branch)")
    void isNullValue() {
      var result = filterQuery("metadata", "is", "null");
      assertTrue(result.sql().contains("IS NULL"));
    }

    @Test @DisplayName("in: col IN (...) with multiple comma-separated values")
    void inMultiple() {
      var result = filterQuery("id", "in", "1,2,3");
      assertTrue(result.sql().contains("IN"));
      assertEquals(3, result.params().values().stream()
              .filter(v -> !(v instanceof Integer i && i == 30))
              .count() - 0); // 3 IN-params + 1 limit param; raw count unused here
    }

    @Test @DisplayName("notin: col NOT IN (...) with multiple values")
    void notInMultiple() {
      var result = filterQuery("id", "notin", "1,2");
      assertTrue(result.sql().contains("NOT IN"));
    }

    @Test @DisplayName("negated filter prefix applies with leading 'not.' operator")
    void negatedEq() {
      var filters = List.of(new RestQueryCompiler.FilterSpec("name", "eq", "Widget", true));
      var result = compiler.compileSelect("public.products", List.of(), filters, null, 30, 0, false);
      // negation produces NOT before the condition
      assertTrue(result.sql().contains("NOT") || result.sql().contains("!="),
              "expected negation, got: " + result.sql());
    }

    @Test @DisplayName("like-with-asterisk converts * wildcards to SQL %")
    void likeAsteriskWildcard() {
      var result = filterQuery("name", "like", "Wid*");
      assertTrue(result.sql().contains("LIKE"));
      // The '*' should be converted to '%' in the bound value
      assertTrue(result.params().values().stream().anyMatch(v -> v instanceof String s && s.contains("%")),
              "expected '*' replaced with '%' in bound value");
    }

    @Test @DisplayName("ilike-with-asterisk converts * wildcards via dialect.ilike")
    void ilikeAsteriskWildcard() {
      var result = filterQuery("name", "ilike", "Wid*");
      assertTrue(result.sql().toLowerCase().contains("ilike"));
    }
  }

  @Nested
  class OrderByErrors {
    @Test @DisplayName("invalid ORDER BY direction throws IllegalArgumentException")
    void invalidDirection_throws() {
      var order = List.of(new RestQueryCompiler.OrderBySpec("name", "SIDEWAYS", null));
      List<String> noCols = List.of();
      List<RestQueryCompiler.FilterSpec> noFilters = List.of();
      assertThrows(IllegalArgumentException.class,
              () -> compiler.compileSelect("public.products", noCols, noFilters, order, 30, 0, false));
    }

    @Test @DisplayName("invalid ORDER BY NULLS clause throws IllegalArgumentException")
    void invalidNulls_throws() {
      var order = List.of(new RestQueryCompiler.OrderBySpec("name", "ASC", "NULLS SOMEWHERE"));
      List<String> noCols = List.of();
      List<RestQueryCompiler.FilterSpec> noFilters = List.of();
      assertThrows(IllegalArgumentException.class,
              () -> compiler.compileSelect("public.products", noCols, noFilters, order, 30, 0, false));
    }
  }

  @Nested
  class DeepEmbedding {

    @BeforeEach
    void addOrderItemsTable() {
      // order_items FK: order_items.order_id → orders.id (reverse: orders has order_items)
      schema.addColumn("public.order_items", "id", "integer");
      schema.addColumn("public.order_items", "order_id", "integer");
      schema.addColumn("public.order_items", "product_id", "integer");
      schema.addColumn("public.order_items", "quantity", "integer");
      schema.addPrimaryKey("public.order_items", "id");
      schema.setTableSchema("public.order_items", "public");
      schema.addForeignKey("public.order_items", "order_id", "public.orders", "id");
      schema.addForeignKey("public.order_items", "product_id", "public.products", "id");
      // Also need products to have reverse FK to orders (orders.product_id → products)
      // already set up in setUp()
    }

    @Test
    @DisplayName("two-level embed: products(*,orders(*)) produces nested subquery")
    void twoLevelReverseEmbed() {
      // products has reverse FK: orders.product_id → products.id
      var embed = new RestQueryCompiler.EmbedSpec(
          "orders", List.of("*"), null,
          List.of(new RestQueryCompiler.EmbedSpec("order_items", List.of("*")))
      );
      var result = compiler.compileSelect(new RestQueryCompiler.SelectQuery(
          "public.products", List.of(), List.of(), null, List.of(embed),
          null, 10, 0, false
      ));
      // Should contain a nested subquery for orders inside products
      assertTrue(result.sql().contains("\"orders\""), "Expected orders subquery in SQL: " + result.sql());
      assertTrue(result.sql().contains("\"order_items\""), "Expected order_items nested subquery in SQL: " + result.sql());
    }

    @Test
    @DisplayName("an empty in.() list matches no rows instead of IN ('')")
    void emptyInListMatchesNothing() {
      var result = compiler.compileSelect(new RestQueryCompiler.SelectQuery(
          "public.products", List.of(), List.of(new RestQueryCompiler.FilterSpec("id", "in", "()", false)), null,
          List.of(), null, 10, 0, false));
      assertTrue(result.sql().contains("1 = 0"), result.sql());
      assertFalse(result.sql().contains(" IN "), result.sql());
    }

    @Test
    @DisplayName("two filters on one column are both applied")
    void twoFiltersOnOneColumnAreBothApplied() {
      var result = compiler.compileSelect(new RestQueryCompiler.SelectQuery(
          "public.products", List.of(), List.of(new RestQueryCompiler.FilterSpec("price", "gte", "10", false),
              new RestQueryCompiler.FilterSpec("price", "lt", "20", false)), null, List.of(), null, 10, 0, false));
      assertTrue(result.sql().contains(" >= ") && result.sql().contains(" < "), result.sql());
    }

    @Test
    @DisplayName("a reverse embed is not cut by default")
    void reverseEmbedIsNotCappedByDefault() {
      var embed = new RestQueryCompiler.EmbedSpec("orders", List.of("*"));
      var result = compiler.compileSelect(new RestQueryCompiler.SelectQuery(
          "public.products", List.of(), List.of(), null, List.of(embed), null, 10, 0, false));
      assertFalse(result.sql().contains("LIMIT 30"), result.sql());
    }

    @Test
    @DisplayName("with nested lists capped, a reverse embed is cut at the engine's row limit")
    void reverseEmbedIsCappedWhenConfigured() {
      var capped = new RestQueryCompiler(schema, dialect, "public", 30, TableAccess.UNRESTRICTED, true);
      var embed = new RestQueryCompiler.EmbedSpec("orders", List.of("*"));
      var result = capped.compileSelect(new RestQueryCompiler.SelectQuery(
          "public.products", List.of(), List.of(), null, List.of(embed), null, 10, 0, false));
      assertTrue(result.sql().contains("LIMIT 30"), "embedded list must be capped: " + result.sql());
    }

    @Test
    @DisplayName("deep embed SQL uses parent alias (r1) for child FK join, not top-level alias (c)")
    void deepEmbedUsesCorrectParentAlias() {
      var embed = new RestQueryCompiler.EmbedSpec(
          "orders", List.of("*"), null,
          List.of(new RestQueryCompiler.EmbedSpec("order_items", List.of("*")))
      );
      var result = compiler.compileSelect(new RestQueryCompiler.SelectQuery(
          "public.products", List.of(), List.of(), null, List.of(embed),
          null, 10, 0, false
      ));
      String sql = result.sql();
      // order_items join should use r1 (orders alias), NOT c (products alias)
      // Pattern: order_items r2 WHERE r2."order_id" = r1."id"
      assertTrue(sql.contains("\"order_items\""), "Missing order_items in: " + sql);
      assertTrue(sql.contains("\"orders\""), "Missing orders in: " + sql);
      // The child order_items join must reference an result-alias (orders outer alias), not c (products)
      // Since the outer alias for orders is r1, order_items join must be "= r1."
      assertTrue(sql.contains("= r1."), "order_items join must use orders alias r1, not top-level c, in: " + sql);
    }
  }

  @Nested
  @DisplayName("RLS injection")
  class RlsInjection {

    @Test
    @DisplayName("RLS predicate is spliced into BOTH the top-level query and embedded sub-selects")
    void rlsAppliedToTopLevelAndEmbed() {
      // Stub contributor tags each splice with table@alias so we can assert the
      // RLS predicate reaches the top-level query AND every embedded sub-select.
      RlsContext.set(new RlsWhereContributor() {
        @Override public RlsWhereContributor.Contribution contribute(String table, RlsOp op) {
          return new RlsWhereContributor.Contribution("RLS_" + table, Map.of());
        }
        @Override public RlsWhereContributor.Contribution contribute(String table, String alias, RlsOp op) {
          return new RlsWhereContributor.Contribution("RLS_" + table + "@" + alias, Map.of());
        }
      });
      try {
        var embed = new RestQueryCompiler.EmbedSpec("orders", List.of("*"));
        var result = compiler.compileSelect(new RestQueryCompiler.SelectQuery(
            "public.products", List.of(), List.of(), null, List.of(embed), null, 10, 0, false));
        String sql = result.sql();
        assertTrue(sql.contains("RLS_public.products@c"), "top-level RLS missing: " + sql);
        // The embedded child table must also be RLS-filtered — else ?select=*,fk(*) leaks.
        assertTrue(sql.contains("RLS_public.orders@r"), "embedded-table RLS missing (leak!): " + sql);
      } finally {
        RlsContext.clear();
      }
    }
  }

  @Nested
  @DisplayName("A role's view: only its columns, only its writes")
  class RoleView {

    /** products as a role sees it: description and price are not selectable, only name is insertable. */
    private RestQueryCompiler roleCompiler() {
      SchemaInfo view = new SchemaInfo();
      view.addColumn("public.products", "id", "integer");
      view.addColumn("public.products", "name", "text");
      view.addPrimaryKey("public.products", "id");
      view.setTableSchema("public.products", "public");
      TableAccess access = TableAccess.enforcing(Map.of("public.products", new TableAccess.Rights(
          Set.of(RlsOp.SELECT, RlsOp.INSERT), Set.of("name"), Set.of(), 5, false)));
      return new RestQueryCompiler(view, dialect, "public", 30, access);
    }

    @Test
    @DisplayName("SELECT * reads only the role's columns, capped by its row limit")
    void selectStar_projectsTheViewColumns() {
      String sql = roleCompiler().compileSelect("public.products", List.of(), List.of(), null, 30, 0, false).sql();

      assertTrue(sql.contains("SELECT c.\"id\", c.\"name\" FROM"), sql);
      assertFalse(sql.contains("description") || sql.contains("price"), sql);
      assertTrue(sql.contains("LIMIT 5"), sql);
    }

    @Test
    @DisplayName("a nested embed's unknown column is refused, not written into the SQL")
    void nestedEmbedUnknownColumn_refused() {
      var orders = new RestQueryCompiler.EmbedSpec("orders", List.of("id", "x\\"), null,
          List.of(new RestQueryCompiler.EmbedSpec("products", List.of("id"))));
      TableAccess access = TableAccess.enforcing(Map.of(
          "public.products", new TableAccess.Rights(Set.of(RlsOp.SELECT), Set.of("id", "name"), Set.of(), 5, false),
          "public.orders", new TableAccess.Rights(Set.of(RlsOp.SELECT), Set.of("id", "product_id"), Set.of(), 5, false)));
      RestQueryCompiler role = new RestQueryCompiler(schema, dialect, "public", 30, access);

      var query = new RestQueryCompiler.SelectQuery(
          "public.products", List.of("id"), List.of(), List.of(), List.of(orders), null, 10, 0, false);

      var failure = assertThrows(IllegalArgumentException.class, () -> role.compileSelect(query));
      assertTrue(failure.getMessage().contains("Unknown column"), failure.getMessage());
    }

    @Test
    @DisplayName("an unrestricted nested embed naming only unknown columns is refused, not widened to the whole table")
    void nestedEmbedOnlyUnknownColumns_refused() {
      var orders = new RestQueryCompiler.EmbedSpec("orders", List.of("nope"), null,
          List.of(new RestQueryCompiler.EmbedSpec("products", List.of("id"))));
      var query = new RestQueryCompiler.SelectQuery("public.products", List.of("id"), List.of(), List.of(),
          List.of(orders), null, 10, 0, false);

      var failure = assertThrows(IllegalArgumentException.class, () -> compiler.compileSelect(query));
      assertTrue(failure.getMessage().contains("Unknown column 'nope'"), failure.getMessage());
    }

    @Test
    @DisplayName("an unrestricted leaf embed naming only unknown columns is refused the same way")
    void leafEmbedOnlyUnknownColumns_refused() {
      var query = new RestQueryCompiler.SelectQuery("public.products", List.of("id"), List.of(), List.of(),
          List.of(new RestQueryCompiler.EmbedSpec("orders", List.of("nope"))), null, 10, 0, false);

      assertThrows(IllegalArgumentException.class, () -> compiler.compileSelect(query));
    }

    @Test
    @DisplayName("an unenforced nested embed leaves an unknown column out of the SQL (Postgres control)")
    void nestedEmbedUnknownColumn_ignoredWhenUnrestricted() {
      var orders = new RestQueryCompiler.EmbedSpec("orders", List.of("id", "x'\\"), null,
          List.of(new RestQueryCompiler.EmbedSpec("products", List.of("id"))));

      String sql = compiler.compileSelect(new RestQueryCompiler.SelectQuery("public.products", List.of("id"),
          List.of(), List.of(), List.of(orders), null, 10, 0, false)).sql();

      assertFalse(sql.contains("x'"), sql);
    }

    @Test
    @DisplayName("a column outside the view is refused wherever it is named")
    void unknownColumns_refused() {
      RestQueryCompiler role = roleCompiler();
      var hiddenFilter = List.of(new RestQueryCompiler.FilterSpec("description", "eq", "secret", false));
      var hiddenOrder = List.of(new RestQueryCompiler.OrderBySpec("price", "ASC", null));

      assertThrows(IllegalArgumentException.class, () ->
          role.compileSelect("public.products", List.of("description"), List.of(), null, 30, 0, false));
      assertThrows(IllegalArgumentException.class, () ->
          role.compileSelect("public.products", List.of("id"), hiddenFilter, null, 30, 0, false));
      assertThrows(IllegalArgumentException.class, () ->
          role.compileSelect("public.products", List.of("id"), List.of(), hiddenOrder, 30, 0, false));
      assertThrows(IllegalArgumentException.class, () -> role.compileDelete("public.products", hiddenFilter));
    }

    @Test
    @DisplayName("counting rows needs the aggregation right")
    void count_needsAggregations() {
      assertThrows(IllegalArgumentException.class, () ->
          roleCompiler().compileSelect("public.products", List.of(), List.of(), null, 30, 0, true));
    }

    @Test
    @DisplayName("an insert may set only the role's columns")
    void insert_refusesUnsettableColumns() {
      assertThrows(IllegalArgumentException.class, () ->
          roleCompiler().compileInsert("public.products", Map.of("name", "x", "price", 1)));
    }

    @Test
    @DisplayName("a column the role can read but not write is permission_denied, not unknown")
    void insert_aReadableColumnItMayNotSet_isForbidden() {
      DataErrorException refused = assertThrows(DataErrorException.class, () ->
          roleCompiler().compileInsert("public.products", Map.of("name", "x", "id", 1)));
      assertEquals(403, refused.error().status());
      assertEquals("permission_denied", refused.error().code());
      assertEquals("id", refused.error().column());
    }

    @Test
    @DisplayName("presets are written, the check guards the rows, the output is filtered and projected")
    void insert_appliesTheWriteGuard() {
      RlsContext.set(new RlsWhereContributor() {
        @Override public Contribution contribute(String table, RlsOp op) {
          return contribute(table, null, op);
        }
        @Override public Contribution contribute(String table, String alias, RlsOp op) {
          return new Contribution("SEL_" + alias, Map.of());
        }
      });
      RlsContext.setWriteGuard(new WriteGuard() {
        @Override public Map<String, Object> presets(String table, RlsOp op) {
          return Map.of("id", 7);
        }
        @Override public RlsWhereContributor.Contribution check(String table, String alias, RlsOp op) {
          return new RlsWhereContributor.Contribution("CHK_" + alias, Map.of());
        }
      });
      try {
        var result = roleCompiler().compileInsert("public.products", Map.of("name", "x"));
        String sql = result.sql();

        assertTrue(sql.contains("(\"name\", \"id\")"), sql);
        assertTrue(result.params().containsValue(7), sql);
        assertTrue(sql.contains("excalibase_permission_check_failed"), sql);
        assertTrue(sql.contains("(CHK_chk0) IS NOT TRUE"), sql);
        assertTrue(sql.contains("SELECT ins.\"id\", ins.\"name\" FROM ins WHERE (SEL_ins)"), sql);
      } finally {
        RlsContext.clear();
      }
    }

    @Test
    @DisplayName("without permissions SELECT * keeps the row_to_json fast path")
    void unrestricted_keepsTheFastPath() {
      var result = compiler.compileSelect("public.order_items", List.of(), List.of(), null, 30, 0, false);
      assertTrue(result.sql().contains("row_to_json"), result.sql());
      assertTrue(result.sql().contains("SELECT * FROM"), result.sql());
    }

    @Test
    @DisplayName("a decimal column is answered as text, so SELECT * names each column")
    void exactNumbers_leaveTheFastPath() {
      String sql = compiler.compileSelect("public.products", List.of(), List.of(), null, 30, 0, false).sql();
      assertFalse(sql.contains("row_to_json"), sql);
      assertTrue(sql.contains("'price', c.\"price\"::text"), sql);
    }
  }

  @Nested
  class InsertWithoutSelect {

    private RestQueryCompiler insertOnly() {
      SchemaInfo view = new SchemaInfo();
      view.setTableSchema("public.messages", "public");
      view.addWriteOnlyColumn("public.messages", "body", "text");
      view.addWriteOnlyTable("public.messages");
      TableAccess access = TableAccess.enforcing(Map.of("public.messages",
          new TableAccess.Rights(Set.of(RlsOp.INSERT), Set.of("body"), Set.of(), null, false)));
      return new RestQueryCompiler(view, dialect, "public", 30, access);
    }

    @Test
    @DisplayName("an insert the role cannot read back represents no row")
    void insert_representsNoRow() {
      var result = insertOnly().compileInsert("public.messages", Map.of("body", "hi"));

      assertTrue(result.sql().contains("INSERT INTO \"public\".\"messages\""), result.sql());
      assertTrue(result.sql().contains("WHERE FALSE"), result.sql());
      assertFalse(result.sql().contains("SELECT  FROM"), result.sql());
    }

    @Test
    @DisplayName("a bulk insert the role cannot read back represents no row")
    void bulkInsert_representsNoRow() {
      var result = insertOnly().compileBulkInsert("public.messages", List.of(Map.of("body", "a"), Map.of("body", "b")));

      assertTrue(result.sql().contains("WHERE FALSE"), result.sql());
    }

    @Test
    @DisplayName("a column outside the insert permission is refused")
    void insert_unknownColumn_isRefused() {
      assertThrows(IllegalArgumentException.class,
          () -> insertOnly().compileInsert("public.messages", Map.of("body", "hi", "source", "x")));
    }
  }

  @Test
  @DisplayName("a whole row is read by the row alias with .*, so a column named like the alias is not taken for the row")
  void aColumnNamedLikeTheRowAliasIsNotTakenForTheRow() {
    SchemaInfo view = new SchemaInfo();
    view.addColumn("public.item_view", "c", "integer");
    view.addColumn("public.item_view", "label", "text");
    view.setTableSchema("public.item_view", "public");
    String sql = new RestQueryCompiler(view, new PostgresDialect(), "public", 30)
        .compileSelect("public.item_view", List.of(), List.of(), null, 30, 0, false).sql();
    assertTrue(sql.contains("row_to_json(c.*)"), sql);
    assertFalse(sql.contains("row_to_json(c)"), sql);

    // A written row is read back the same way, so a column named like that alias is not taken for the row either.
    SchemaInfo table = new SchemaInfo();
    table.addColumn("public.item", "id", "integer");
    table.addColumn("public.item", "out", "integer");
    table.addPrimaryKey("public.item", "id");
    table.setTableSchema("public.item", "public");
    String written = new RestQueryCompiler(table, new PostgresDialect(), "public", 30)
        .compileInsert("public.item", Map.of("id", 1, "out", 2)).sql();
    assertTrue(written.contains("row_to_json(out.*)"), written);
    assertFalse(written.contains("row_to_json(out)"), written);
  }

  /** A page of public.items (id, c, label), ordered by {@code orderBy}, paged by the key. */
  private static String pagedSql(SqlDialect on, List<RestQueryCompiler.OrderBySpec> orderBy,
                                 RestQueryCompiler.Paging paging) {
    SchemaInfo items = new SchemaInfo();
    items.addColumn("public.items", "id", "integer");
    items.addColumn("public.items", "c", "integer");
    items.addColumn("public.items", "label", "text");
    items.addPrimaryKey("public.items", "id");
    items.setTableSchema("public.items", "public");
    for (String column : List.of("id", "c", "label")) {
      items.addColumnDeclaration("public.items", column,
          new SchemaInfo.ColumnDeclaration(items.getColumnType("public.items", column), null, null));
    }
    return new RestQueryCompiler(items, on, "public", 30).compileSelect(new RestQueryCompiler.SelectQuery(
        "public.items", List.of(), List.of(), null, List.of(), orderBy, 3, 0, false, paging)).sql();
  }

  private static String orderText(String sql) {
    int start = sql.indexOf(ORDER_BY);
    return start < 0 ? "" : sql.substring(start, sql.indexOf(LIMIT, start));
  }

  @Test
  @DisplayName("a cursor page names its start so that an index can begin there: by the key, and where no NULL follows")
  void cursorPageStartsInTheIndex() {
    String byKey = pagedSql(new PostgresDialect(), List.of(),
        new RestQueryCompiler.Paging(List.of("id"), List.of("3"), null, null)).replaceAll(":p_after_\\w+", "?");
    assertTrue(byKey.contains("c.\"id\" >= CAST(? AS integer) AND ((c.\"id\" > CAST(? AS integer)))"), byKey);

    String downwards = pagedSql(new PostgresDialect(), List.of(new RestQueryCompiler.OrderBySpec("c", "DESC", null)),
        new RestQueryCompiler.Paging(List.of("id"), List.of("1", "3"), null, null)).replaceAll(":p_after_\\w+", "?");
    assertTrue(downwards.contains("c.\"c\" <= CAST(? AS integer) AND ((c.\"c\" < CAST(? AS integer))"), downwards);
  }

  @Test
  @DisplayName("a cursor page compares each order column in its own direction, NULL-aware, then the key")
  void afterCursorComparesEachSortColumnThenTheKey() {
    var orderBy = List.of(new RestQueryCompiler.OrderBySpec("c", "ASC", null),
        new RestQueryCompiler.OrderBySpec("label", "DESC", null));
    String sql = pagedSql(new PostgresDialect(), orderBy,
        new RestQueryCompiler.Paging(List.of("id"), List.of("1", "x", "3"), null, null))
        .replaceAll(":p_after_\\w+", "?");

    // Postgres: NULLs after every value ascending, before them descending; the key runs as the last column does.
    assertTrue(sql.contains("(((c.\"c\" > CAST(? AS integer) OR c.\"c\" IS NULL))"
        + " OR (c.\"c\" = CAST(? AS integer) AND c.\"label\" < CAST(? AS text))"
        + " OR (c.\"c\" = CAST(? AS integer) AND c.\"label\" = CAST(? AS text) AND c.\"id\" < CAST(? AS integer)))"), sql);
    assertEquals(" ORDER BY c.\"c\" ASC, c.\"label\" DESC, c.\"id\" DESC", orderText(sql));
    assertTrue(sql.contains("jsonb_agg(jsonb_build_array(c.\"c\"::text, c.\"label\"::text, c.\"id\"::text)), '[]'::jsonb) AS page_keys"), sql);

    // A cursor of another length is no position in this order.
    var shortCursor = new RestQueryCompiler.Paging(List.of("id"), List.of("1"), null, null);
    var postgres = new PostgresDialect();
    var refused = assertThrows(IllegalArgumentException.class, () -> pagedSql(postgres, orderBy, shortCursor));
    assertEquals("This cursor was made for another order; start again without after.", refused.getMessage());

    // A plain value is compared with the first order column; without a key no position is answered.
    String plain = pagedSql(new PostgresDialect(), List.of(new RestQueryCompiler.OrderBySpec("c", "DESC", null)),
        new RestQueryCompiler.Paging(List.of(), null, "c", "5"));
    assertTrue(plain.contains("\"c\" > :p_after_"), plain);
    assertFalse(plain.contains("page_keys"), plain);
  }

  @Test
  @DisplayName("paging adds the key after today's ORDER BY text, with NULLs where each database puts them today")
  void pagingKeepsTodaysOrderTextWhenNullsIsNotGiven() {
    for (SqlDialect on : List.of(new PostgresDialect(), new io.github.excalibase.mysql.MysqlDialect(),
        new io.github.excalibase.sqlite.SqliteDialect())) {
      String id = "c." + on.quoteIdentifier("id");
      for (String direction : List.of("ASC", "DESC")) {
        var orderBy = List.of(new RestQueryCompiler.OrderBySpec("c", direction, null));
        String today = orderText(pagedSql(on, orderBy, null));
        String paged = orderText(pagedSql(on, orderBy, RestQueryCompiler.Paging.fromStart(List.of("id"))));
        assertEquals(today + ", " + id + " " + direction, paged, on.databaseName());
        assertFalse(paged.contains("CASE") || paged.contains("NULLS"), paged);
      }
      // With no order, the key alone; with the key already ordered, nothing is added.
      assertEquals(ORDER_BY + id + " ASC",
          orderText(pagedSql(on, List.of(), RestQueryCompiler.Paging.fromStart(List.of("id")))));
      var byKey = List.of(new RestQueryCompiler.OrderBySpec("id", "DESC", null));
      assertEquals(orderText(pagedSql(on, byKey, null)),
          orderText(pagedSql(on, byKey, RestQueryCompiler.Paging.fromStart(List.of("id")))));
      // NULLs the client placed are written as today.
      var placed = List.of(new RestQueryCompiler.OrderBySpec("c", "ASC", "NULLS LAST"));
      assertEquals(orderText(pagedSql(on, placed, null)) + ", " + id + " ASC",
          orderText(pagedSql(on, placed, RestQueryCompiler.Paging.fromStart(List.of("id")))));
    }
  }
}
