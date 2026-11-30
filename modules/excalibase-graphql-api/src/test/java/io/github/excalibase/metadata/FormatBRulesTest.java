package io.github.excalibase.metadata;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.schema.ReservedSchemas;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Format B: table, role, action. It must read into the same permission model as the list format. */
class FormatBRulesTest {

    private static final String PROJECT = "demo";
    private static final String USER_VARIABLE = "$user";
    private static final String WHERE = "where";
    private static final String COLUMNS = "columns";
    private static final String BLOG_YAML = """
            posts:
              anon:
                select: { where: { published: true } }
              user:
                select: { where: { author_id: $user } }
                insert: { columns: [title, body, published], set: { author_id: $user } }
                update: { where: { author_id: $user }, columns: [title, body, published] }
                delete: { where: { author_id: $user } }
              admin:
                all: true
            """;
    private static final String BLOG_JSON = """
            {
              "posts": {
                "anon":  { "select": { "where": { "published": true } } },
                "user":  { "select": { "where": { "author_id": "$user" } },
                           "insert": { "columns": ["title", "body", "published"], "set": { "author_id": "$user" } },
                           "update": { "where": { "author_id": "$user" }, "columns": ["title", "body", "published"] },
                           "delete": { "where": { "author_id": "$user" } } },
                "admin": { "all": true }
              }
            }
            """;

    private final MetadataDocumentParser parser = new MetadataDocumentParser(ReservedSchemas.fromConfig(""), PROJECT);

    private PermissionSet parse(String text) {
        return parser.parse(text, 3);
    }

    private static TablePermissions rule(PermissionSet set, String role) {
        return set.tables().stream().filter(entry -> entry.role().equals(role)).findFirst().orElseThrow();
    }

    @Test
    void yamlAndJson_giveTheSameRules() {
        assertThat(parse(BLOG_YAML)).isEqualTo(parse(BLOG_JSON));
    }

    @Test
    void theBlogRules_readAsTheListFormatWouldHaveThem() {
        PermissionSet set = parse(BLOG_YAML);
        String listFormat = """
                format: 1
                projectId: demo
                tables:
                  - table: public.posts
                    role: anon
                    select: { filter: { published: { _eq: true } }, columns: "*" }
                  - table: public.posts
                    role: user
                    select: { filter: { author_id: { _eq: X-Excalibase-User-Id } }, columns: "*" }
                    insert: { check: {}, columns: [title, body, published], set: { author_id: X-Excalibase-User-Id } }
                    update: { filter: { author_id: { _eq: X-Excalibase-User-Id } }, check: {}, columns: [title, body, published] }
                    delete: { filter: { author_id: { _eq: X-Excalibase-User-Id } } }
                  - table: public.posts
                    role: admin
                    select: { filter: {}, columns: "*", allowAggregations: true }
                    insert: { check: {}, columns: "*" }
                    update: { filter: {}, check: {}, columns: "*" }
                    delete: { filter: {} }
                """;
        assertThat(set).isEqualTo(parse(listFormat));
        assertThat(set.projectId()).isEqualTo(PROJECT);
        assertThat(set.version()).isEqualTo(3);
    }

    @Test
    void aMissingRoleOrAction_meansNothing() {
        PermissionSet set = parse(BLOG_YAML);

        assertThat(set.tables()).extracting(TablePermissions::role).containsExactlyInAnyOrder("anon", "user", "admin");
        assertThat(rule(set, "anon").insert()).isEmpty();
        assertThat(rule(set, "anon").update()).isEmpty();
        assertThat(rule(set, "anon").delete()).isEmpty();
        assertThat(rule(set, "user").select()).isPresent();
    }

    @Test
    void anEmptyFile_ofRulesGrantsNothing() {
        assertThat(parse("{}").tables()).isEmpty();
    }

    @Test
    void userIsTheAuthenticatedUserIdVariable_andNothingElse() {
        BoolExp filter = rule(parse(BLOG_YAML), "user").select().orElseThrow().filter();

        assertThat(filter.toString()).contains("x-excalibase-user-id").doesNotContain("$user");
    }

    @Test
    void userCanKeyASessionComparison() {
        PermissionSet set = parse("""
                posts:
                  anon:
                    select: { where: { $user: { _eq: "u1" } } }
                """);

        assertThat(set.tables()).hasSize(1);
    }

    @Test
    void aSchemaQualifiedTable_isKept() {
        assertThat(parse("shop.items:\n  anon:\n    select: true\n").tables().getFirst().table())
                .isEqualTo("shop.items");
        assertThat(parse("items:\n  anon:\n    select: true\n").tables().getFirst().table())
                .isEqualTo("public.items");
    }

    @Test
    void operatorsListsAndLogic_translate() {
        PermissionSet set = parse("""
                posts:
                  user:
                    select:
                      columns: [id, status]
                      limit: 50
                      aggregations: true
                      where:
                        _or:
                          - { status: [open, closed] }
                          - { rank: { _gt: 3, _lt: 9 } }
                          - { _not: { archived: true } }
                          - { deleted_at: { _is_null: true } }
                          - { author: { name: { _like: "a%" } } }
                          - _exists: { _table: other, _where: { owner_id: $user } }
                """);

        var select = rule(set, "user").select().orElseThrow();
        assertThat(select.limit()).isEqualTo(50);
        assertThat(select.allowAggregations()).isTrue();
    }

    @Test
    void trueMeansEveryRowAndEveryColumn() {
        var select = rule(parse("posts:\n  anon:\n    select: true\n"), "anon").select().orElseThrow();

        assertThat(select.filter()).isEqualTo(BoolExp.TRUE);
    }

    // ---- security: refusals ----

    @Test
    void anUnknownKeyAtAnyLevel_isRefused() {
        assertThatThrownBy(() -> parse("posts:\n  user:\n    selct: true\n"))
                .isInstanceOf(MetadataDocumentException.class).hasMessageContaining("selct");
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { were: { a: 1 } }\n"))
                .hasMessageContaining("were");
        assertThatThrownBy(() -> parse("posts:\n  user:\n    insert: { columns: [a], sett: {} }\n"))
                .hasMessageContaining("sett");
        assertThatThrownBy(() -> parse("posts:\n  user:\n    delete: { where: {}, columns: [a] }\n"))
                .hasMessageContaining(COLUMNS);
    }

    @Test
    void aSelectUpdateOrDeleteWithoutWhere_isRefused_neverEveryRow() {
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { columns: [id] }\n")).hasMessageContaining(WHERE);
        assertThatThrownBy(() -> parse("posts:\n  user:\n    update: { columns: [id] }\n")).hasMessageContaining(WHERE);
        assertThatThrownBy(() -> parse("posts:\n  user:\n    delete: {}\n")).hasMessageContaining(WHERE);
    }

    @Test
    void anInsertOrUpdateWithoutColumns_isRefused() {
        assertThatThrownBy(() -> parse("posts:\n  user:\n    insert: { set: { a: 1 } }\n")).hasMessageContaining(COLUMNS);
        assertThatThrownBy(() -> parse("posts:\n  user:\n    update: { where: {} }\n")).hasMessageContaining(COLUMNS);
    }

    @Test
    void allCannotBeCombinedOrFalse() {
        assertThatThrownBy(() -> parse("posts:\n  admin:\n    all: true\n    select: true\n")).hasMessageContaining("all");
        assertThatThrownBy(() -> parse("posts:\n  admin:\n    all: false\n")).hasMessageContaining("all");
        assertThatThrownBy(() -> parse("posts:\n  admin:\n    all: yes please\n")).hasMessageContaining("all");
    }

    @Test
    void anActionThatIsNotTrueOrAnObject_isRefused() {
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: false\n")).hasMessageContaining("select");
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select:\n")).hasMessageContaining("select");
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: all\n")).hasMessageContaining("select");
    }

    @Test
    void onlyUserIsAVariable() {
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { where: { a: $email } }\n"))
                .hasMessageContaining("$email");
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { where: { a: $User } }\n"))
                .hasMessageContaining("$User");
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { where: { $org: { _eq: a } } }\n"))
                .hasMessageContaining("$org");
    }

    @Test
    void aFreeFormClaimVariable_isRefused() {
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { where: { a: X-Excalibase-Org-Id } }\n"))
                .hasMessageContaining(USER_VARIABLE);
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { where: { x-excalibase-org: { _eq: a } } }\n"))
                .hasMessageContaining(USER_VARIABLE);
        assertThatThrownBy(() -> parse("posts:\n  user:\n    insert: { columns: [a], set: { a: x-excalibase-role } }\n"))
                .hasMessageContaining(USER_VARIABLE);
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { where: { a: { _in: [x-excalibase-user-id] } } }\n"))
                .hasMessageContaining(USER_VARIABLE);
    }

    @Test
    void anUnknownOperatorOrUnderscoreKey_isRefused() {
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { where: { a: { _eqq: 1 } } }\n"))
                .hasMessageContaining("_eqq");
        assertThatThrownBy(() -> parse("posts:\n  user:\n    select: { where: { _adn: [] } }\n"))
                .hasMessageContaining("_adn");
    }

    @Test
    void theServiceRoleAndBadNames_areRefused() {
        assertThatThrownBy(() -> parse("posts:\n  service:\n    all: true\n")).hasMessageContaining("service");
        assertThatThrownBy(() -> parse("posts:\n  Admin:\n    all: true\n")).hasMessageContaining("Admin");
        assertThatThrownBy(() -> parse("Posts:\n  user:\n    all: true\n")).hasMessageContaining("Posts");
        assertThatThrownBy(() -> parse("a.b.c:\n  user:\n    all: true\n")).hasMessageContaining("a.b.c");
    }

    @Test
    void theSameTableUnderTwoSpellings_isRefused() {
        assertThatThrownBy(() -> parse("posts:\n  user:\n    all: true\npublic.posts:\n  user:\n    select: true\n"))
                .hasMessageContaining("public.posts");
    }

    @Test
    void aReservedSchema_isStillRefused() {
        assertThatThrownBy(() -> parse("shop.a:\n  anon:\n    select: true\nexcalibase_meta.docs:\n  anon:\n    select: true\n"))
                .isInstanceOf(MetadataDocumentException.class).hasMessageContaining("reserved")
                .hasMessageContaining("line 5, column 3");
    }

    @Test
    void listFormatKeysAtTheRoot_keepTheDocumentInTheListFormat() {
        assertThatThrownBy(() -> parse("projectId: demo\ntables: []\n")).hasMessageContaining("format");
        assertThatThrownBy(() -> parse("format: 1\nprojectId: demo\nposts: {}\n")).hasMessageContaining("posts");
    }

    @Test
    void aJwtBlockInARulesFile_isNotSilentlyDropped() {
        assertThatThrownBy(() -> parse("jwt:\n  secret: x\nposts:\n  anon:\n    select: true\n"))
                .isInstanceOf(MetadataDocumentException.class);
    }

    @Test
    void theRoleMustBeAnObject() {
        assertThatThrownBy(() -> parse("posts:\n  user: true\n")).hasMessageContaining("posts.user");
        assertThatThrownBy(() -> parse("posts: [user]\n")).hasMessageContaining("posts");
    }

    // ---- errors point at the line and column ----

    @Test
    void yamlErrors_carryLineAndColumn() {
        String text = "posts:\n  user:\n    select: true\n    selct: true\n";

        assertThatThrownBy(() -> parse(text)).hasMessageContaining("posts.user.selct")
                .hasMessageContaining("line 4, column 5");
    }

    @Test
    void jsonErrors_carryLineAndColumn() {
        String text = "{\n  \"posts\": {\n    \"user\": {\n      \"select\": { \"were\": {} }\n    }\n  }\n}";

        assertThatThrownBy(() -> parse(text)).hasMessageContaining("posts.user.select.were")
                .hasMessageContaining("line 4, column 19");
    }

    @Test
    void anErrorFoundByTheSharedParser_namesTheRuleInFormatBTerms() {
        String text = "posts:\n  user:\n    select:\n      where: { a: { _in: 5 } }\n";

        assertThatThrownBy(() -> parse(text)).hasMessageContaining("posts.user.select.where")
                .hasMessageNotContaining("tables[0]").hasMessageContaining("line 2, column 3");
    }

    @Test
    void aBlankValue_isRefusedWithItsPlace_andSaysToWriteIsNullExplicitly() {
        String text = "posts:\n  user:\n    delete:\n      where:\n        owner_id:\n";

        assertThatThrownBy(() -> parse(text)).hasMessageContaining("posts.user.delete.where.owner_id")
                .hasMessageContaining("_is_null: true").hasMessageContaining("line 5, column 9");
    }

    @Test
    void aTildeValue_isRefused() {
        String text = "posts:\n  user:\n    select:\n      where: { owner_id: ~ }\n";

        assertThatThrownBy(() -> parse(text)).hasMessageContaining("_is_null: true");
    }

    @Test
    void anExplicitIsNull_stillWorks() {
        var select = rule(parse("posts:\n  user:\n    select:\n      where: { owner_id: { _is_null: true } }\n"),
                "user").select().orElseThrow();

        assertThat(select.filter()).isNotEqualTo(BoolExp.TRUE);
    }

    @Test
    void yesNoOnOff_areNotBooleans_wherePermissionIsGranted() {
        for (String word : new String[] {"yes", "on", "Yes", "ON", "y"}) {
            assertThatThrownBy(() -> parse("posts:\n  user:\n    select: " + word + "\n"))
                    .hasMessageContaining("posts.user.select").hasMessageContaining("true");
            assertThatThrownBy(() -> parse("posts:\n  user:\n    all: " + word + "\n"))
                    .hasMessageContaining("posts.user.all").hasMessageContaining("true");
        }
    }

    @Test
    void trueAndFalse_areTheOnlyBooleans() {
        assertThat(rule(parse("posts:\n  user:\n    select: true\n"), "user").select()).isPresent();
        assertThat(rule(parse("posts:\n  user:\n    all: true\n"), "user").select()).isPresent();
    }

    @Test
    void aStringThatLooksLikeAYamlOneOneBoolean_staysAString() {
        var select = rule(parse("posts:\n  user:\n    select:\n      where: { country: NO }\n"), "user")
                .select().orElseThrow();
        var listFormat = rule(parse("""
                posts:
                  user:
                    select:
                      where: { country: "NO" }
                """), "user").select().orElseThrow();

        assertThat(select.filter()).isEqualTo(listFormat.filter());
    }

    @Test
    void userInsideANestedSetObject_isRefused() {
        String text = "posts:\n  user:\n    insert:\n      columns: [meta]\n      set: { meta: { owner: $user } }\n";

        assertThatThrownBy(() -> parse(text)).hasMessageContaining("posts.user.insert.set.meta")
                .hasMessageContaining("$user");
    }

    @Test
    void aSessionVariableType_isStillTheEngineOne() {
        assertThat(new SessionVariable("X-Excalibase-User-Id").name()).isEqualTo("x-excalibase-user-id");
    }
}
