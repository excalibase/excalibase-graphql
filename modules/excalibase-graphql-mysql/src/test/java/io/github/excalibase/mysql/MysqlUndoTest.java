package io.github.excalibase.mysql;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcOperations;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** An engine is judged by name when MySQL lists it, and by the server's own engine list otherwise. */
class MysqlUndoTest {

    private final List<Object> asked = new ArrayList<>();

    /** A database whose engine list holds {@code listed}: engine to transactions; every other call fails. */
    private JdbcOperations serverListing(Map<String, String> listed) {
        return (JdbcOperations) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {JdbcOperations.class},
                (proxy, method, arguments) -> {
                    if (!"queryForList".equals(method.getName()) || arguments.length != 3) {
                        throw new AssertionError("unexpected call: " + method);
                    }
                    Object engine = ((Object[]) arguments[2])[0];
                    asked.add(engine);
                    return listed.containsKey(engine) ? List.of(listed.get(engine)) : List.of();
                });
    }

    @Test
    void aKnownEngineIsJudgedWithoutAsking() {
        JdbcOperations jdbc = serverListing(Map.of());

        assertThat(MysqlUndo.undoes(jdbc, "InnoDB")).isTrue();
        assertThat(MysqlUndo.undoes(jdbc, "MEMORY")).isFalse();
        assertThat(MysqlUndo.undoes(jdbc, "MyISAM")).isFalse();
        assertThat(MysqlUndo.undoes(jdbc, "FEDERATED")).isFalse();
        assertThat(MysqlUndo.undoes(jdbc, null)).isFalse();
        assertThat(asked).isEmpty();
    }

    @Test
    void anUnknownEngineIsJudgedAsTheServerListsIt() {
        JdbcOperations jdbc = serverListing(Map.of("Aria", "NO", "ROCKSDB", "YES"));

        assertThat(MysqlUndo.undoes(jdbc, "Aria")).isFalse();
        assertThat(MysqlUndo.undoes(jdbc, "ROCKSDB")).isTrue();
        assertThat(MysqlUndo.undoes(jdbc, "Gone")).isFalse();
        assertThat(asked).containsExactly("Aria", "ROCKSDB", "Gone");
    }

    @Test
    void aGrantShowsTheTriggersOfTheTablesItCovers() {
        for (String shows : java.util.List.of("GRANT ALL PRIVILEGES ON *.* TO `u`@`%` WITH GRANT OPTION",
                "GRANT SELECT, TRIGGER ON `my\\_app`.* TO `u`@`%`", "GRANT SELECT, TRIGGER ON `my%`.* TO `u`@`%`",
                "GRANT TRIGGER ON `my_app`.`Notes` TO `u`@`%`")) {
            assertThat(MysqlUndo.showsTriggers(shows, "my_app", "notes")).as(shows).isTrue();
        }
        for (String hides : java.util.List.of("GRANT USAGE ON *.* TO `u`@`%`", "GRANT SELECT, DELETE ON `my_app`.* TO `u`@`%`",
                "GRANT TRIGGER ON `myXapp`.* TO `u`@`%`", "GRANT TRIGGER ON `my_app`.`other` TO `u`@`%`",
                "GRANT `TRIGGER`@`%` TO `u`@`%`")) {
            assertThat(MysqlUndo.showsTriggers(hides, "my_app", "notes")).as(hides).isFalse();
        }
    }

    @Test
    void aGrantedSchemaIsAPatternAsMysqlReadsIt() {
        // percent: any run, also none
        covers("my%", "my_app", "my");
        covers("%", "my_app", "other");
        hides("my%", "mx_app");
        // underscore: exactly one character
        covers("my_app", "my_app", "myXapp");
        hides("my_app", "myapp", "my__app");
        // a backslash before percent or underscore: that character itself
        covers("my\\_app", "my_app");
        hides("my\\_app", "myXapp");
        covers("my\\%", "my%");
        hides("my\\%", "my_app", "my");
        // a backslash before any other character, a backslash too: that character
        covers("a\\b", "ab");
        covers("a\\\\b", "a\\b");
        // a backslash at the end: a backslash
        covers("my_app\\", "my_app\\");
        hides("my_app\\", "my_app");
        // a doubled quote: one quote of the name
        covers("my``app", "my`app");
        hides("my``app", "my``app", "myapp");
    }

    private static void covers(String granted, String... schemas) {
        for (String schema : schemas) {
            assertThat(MysqlUndo.showsTriggers("GRANT TRIGGER ON `" + granted + "`.* TO `u`@`%`", schema, "notes"))
                    .as(granted + " covers " + schema).isTrue();
        }
    }

    private static void hides(String granted, String... schemas) {
        for (String schema : schemas) {
            assertThat(MysqlUndo.showsTriggers("GRANT TRIGGER ON `" + granted + "`.* TO `u`@`%`", schema, "notes"))
                    .as(granted + " hides " + schema).isFalse();
        }
    }

    @Test
    void aVeryLongQuotedNameIsReadWithoutRunningOutOfStack() throws InterruptedException {
        String name = "a".repeat(100_000);
        assertThat(onOneMegabyteOfStack("GRANT TRIGGER ON `" + name + "`.* TO `u`@`%`", name, "notes")).isTrue();
        assertThat(onOneMegabyteOfStack("GRANT TRIGGER ON `s`.`" + name + "` TO `u`@`%`", "s", name)).isTrue();
    }

    @Test
    void manyDoubledQuotesAreReadWithoutRunningOutOfStack() throws InterruptedException {
        String quoted = "``".repeat(50_000);
        String name = "`".repeat(50_000);
        assertThat(onOneMegabyteOfStack("GRANT TRIGGER ON `" + quoted + "`.* TO `u`@`%`", name, "notes")).isTrue();
        assertThat(onOneMegabyteOfStack("GRANT TRIGGER ON `s`.`" + quoted + "` TO `u`@`%`", "s", name)).isTrue();
    }

    /** The answer of {@link MysqlUndo#showsTriggers} on a thread with 1 MB of stack, the JVM's default, whatever it threw. */
    private static boolean onOneMegabyteOfStack(String grant, String schema, String table) throws InterruptedException {
        AtomicReference<Object> answer = new AtomicReference<>();
        Thread thread = new Thread(null, () -> answer.set(MysqlUndo.showsTriggers(grant, schema, table)),
                "grant-reader", 1024L * 1024);
        thread.setUncaughtExceptionHandler((failed, thrown) -> answer.set(thrown));
        thread.start();
        thread.join();
        assertThat(answer.get()).as("thrown while reading the grant").isInstanceOf(Boolean.class);
        return (Boolean) answer.get();
    }
}
