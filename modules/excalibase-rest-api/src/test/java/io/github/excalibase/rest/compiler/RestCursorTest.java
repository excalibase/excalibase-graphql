package io.github.excalibase.rest.compiler;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RestCursorTest {

    @Test
    void roundTripsOrderAndTexts() {
        String order = "c.asc.nullsfirst,label.desc";
        String pageKeys = "[[null, \"b\", \"7\"], [\"3.1000000000000000001\", \"x\", \"9007199254740993\"]]";

        List<String> last = RestCursor.valuesOfRow(pageKeys, 1).orElseThrow();
        String cursor = new RestCursor(order, last).encode();
        RestCursor read = RestCursor.decode(cursor).orElseThrow();

        // The order keeps the NULL placement the client wrote; the values stay the database's texts.
        assertThat(cursor).startsWith("ck2.").doesNotContain("=", "+", "/");
        assertThat(read.order()).isEqualTo(order);
        assertThat(read.values()).containsExactly("3.1000000000000000001", "x", "9007199254740993");
        assertThat(RestCursor.valuesOfRow(pageKeys, 0).orElseThrow()).containsExactly(null, "b", "7");
        assertThat(RestCursor.decode(new RestCursor("", Arrays.asList(null, "a")).encode()).orElseThrow().values())
                .containsExactly(null, "a");
        assertThat(RestCursor.valuesOfRow(pageKeys, 2)).isEmpty();
        assertThat(RestCursor.valuesOfRow(null, 0)).isEmpty();
        assertThat(RestCursor.valuesOfRow(pageKeys, -1)).isEmpty();
    }

    @Test
    void aBrokenCursorDecodesToNothing_andAnyOtherTextIsAPlainValue() {
        for (String json : List.of("not json", "[1,2]", "{\"o\":\"id\"}", "{\"o\":\"id\",\"v\":[1]}",
                "{\"o\":\"id\",\"v\":[{}]}", "{\"o\":\"id\",\"v\":[[\"1\"]]}", "{\"o\":1,\"v\":[]}",
                "{\"o\":\"id\",\"v\":\"1\"}", "{\"o\":\"id\",\"v\":[],\"x\":1}", "")) {
            String broken = "ck2." + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(json.getBytes(StandardCharsets.UTF_8));
            assertThat(RestCursor.decode(broken)).as(json).isEmpty();
            assertThat(RestCursor.isCursor(broken)).isTrue();
        }
        assertThat(RestCursor.decode("ck2.!!")).isEmpty();
        assertThat(RestCursor.isCursor("ck1.eyJvIjoiIiwidiI6W119")).isTrue();
        assertThat(RestCursor.decode("ck1.eyJvIjoiIiwidiI6W119")).isEmpty();
        for (String plain : List.of("1234", "abc", "2", "ck", "ck3.x", "MTIzNA==")) {
            assertThat(RestCursor.isCursor(plain)).as(plain).isFalse();
        }
    }
}
