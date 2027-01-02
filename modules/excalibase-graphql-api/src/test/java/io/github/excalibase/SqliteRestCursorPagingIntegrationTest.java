package io.github.excalibase;

import io.github.excalibase.support.HttpAnswer;
import io.github.excalibase.support.SqliteFile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** SQLite has no exact form for a position, so its pages answer no cursor and say why. */
class SqliteRestCursorPagingIntegrationTest extends RestPlainAfterContract {

    private static final String TYPE_REFUSED = "Rows cannot be paged by this column's type; page with limit and offset.";
    private static final SqliteFile DATABASE = SqliteFile.create("");

    @Override
    Map<String, String> database() {
        return DATABASE.engine(PROJECT);
    }

    @Override
    void run(String sql) {
        DATABASE.run(sql);
    }

    @Override
    String schema() {
        return "main";
    }

    @ParameterizedTest
    @ValueSource(strings = {"asc", "desc"})
    void firstPage_answersItsRows_noEndCursorWithTheSentence(String direction) {
        HttpAnswer page = get("reader", "items?first=2&order=id." + direction);
        assertThat(page.status()).as(page.body()).isEqualTo(200);
        assertThat(ids(rows(page.json().get("data"))))
                .containsExactlyElementsOf("asc".equals(direction) ? List.of(1, 2) : List.of(11, 10));
        assertThat(page.json().path("pageInfo").path("endCursor").isNull()).as(page.body()).isTrue();
        assertThat(page.json().path("pageInfo").path("cursorRefused").asText()).isEqualTo(TYPE_REFUSED);
        // A cursor made for id.asc that stands after the row with id 2.
        assertRefused(get("reader", "items?first=2&order=id.asc&after=ck2.eyJvIjoiaWQuYXNjIiwidiI6WyIyIl19"), TYPE_REFUSED);
    }
}
