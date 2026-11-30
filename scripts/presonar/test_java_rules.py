import textwrap
import unittest

import java_rules


def findings(src, path="src/test/java/FooTest.java"):
    return sorted((f.line, f.rule) for f in java_rules.check_source(path, textwrap.dedent(src)))


class Rules(unittest.TestCase):
    def test_s5778_two_calls_in_assert_throws_lambda(self):
        self.assertEqual(findings("""\
            void t() {
                assertThrows(IllegalArgumentException.class, () -> parse(build("x")));
            }
        """), [(2, "java:S5778")])

    def test_s5778_single_call_is_fine(self):
        self.assertEqual(findings("""\
            void t() {
                var in = build("x");
                assertThrows(IllegalArgumentException.class, () -> parse(in));
                assertThatThrownBy(() -> parse(in)).isInstanceOf(X.class);
            }
        """), [])

    def test_s5778_block_lambda_with_two_statements(self):
        self.assertEqual(findings("""\
            void t() {
                assertThatThrownBy(() -> {
                    var a = make();
                    run(a);
                }).isInstanceOf(X.class);
            }
        """), [(2, "java:S5778")])

    def test_s5838_boolean_assert_on_collection_call(self):
        self.assertEqual(findings("""\
            void t() {
                assertThat(list.isEmpty()).isTrue();
                assertThat(list.size()).isEqualTo(3);
                assertThat(text.contains("a")).isFalse();
            }
        """), [(2, "java:S5838"), (3, "java:S5838"), (4, "java:S5838")])

    def test_s5838_map_get_with_literal_key(self):
        self.assertEqual(findings("""\
            void t() {
                assertThat(answer.get("role")).isEqualTo("user");
                assertThat(answer.get("role")).isNull();
                assertThat(items.get(0)).isEqualTo("user");
            }
        """), [(2, "java:S5838")])

    def test_s5838_specific_assertion_is_fine(self):
        self.assertEqual(findings("""\
            void t() {
                assertThat(list).isEmpty();
                assertThat(flag).isTrue();
            }
        """), [])

    def test_s6126_concatenated_lines_with_newlines(self):
        self.assertEqual(findings("""\
            String s = "a\\n" +
                "b\\n";
        """, "src/main/java/Foo.java"), [(1, "java:S6126")])

    def test_s3358_nested_ternary(self):
        self.assertEqual(findings("""\
            int f(int a) {
                return a > 1 ? 1 : a > 0 ? 2 : 3;
            }
        """, "src/main/java/Foo.java"), [(2, "java:S3358")])

    def test_s3358_single_ternary_is_fine(self):
        self.assertEqual(findings("""\
            int f(int a) {
                return a > 1 ? 1 : 3;
            }
        """, "src/main/java/Foo.java"), [])

    def test_s7467_unused_catch_parameter(self):
        self.assertEqual(findings("""\
            void f() {
                try { run(); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        """, "src/main/java/Foo.java"), [(2, "java:S7467")])

    def test_s7467_used_catch_parameter_is_fine(self):
        self.assertEqual(findings("""\
            void f() {
                try { run(); } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        """, "src/main/java/Foo.java"), [])

    def test_s7467_underscore_is_already_unnamed(self):
        self.assertEqual(findings("""\
            void f() {
                try { run(); } catch (IOException _) {
                    log();
                }
            }
        """, "src/main/java/Foo.java"), [])

    def test_s1488_local_returned_at_once(self):
        self.assertEqual(findings("""\
            int f() {
                int result = compute();
                return result;
            }
        """, "src/main/java/Foo.java"), [(2, "java:S1488")])

    def test_s1488_local_used_again_is_fine(self):
        self.assertEqual(findings("""\
            int f() {
                int result = compute();
                log(result);
                return result;
            }
        """, "src/main/java/Foo.java"), [])

    def test_s2925_thread_sleep_in_tests_only(self):
        src = """\
            void t() throws Exception {
                Thread.sleep(100);
            }
        """
        self.assertEqual(findings(src), [(2, "java:S2925")])
        self.assertEqual(findings(src, "src/main/java/Foo.java"), [])

    def test_only_changed_lines_are_kept(self):
        found = java_rules.check_source("src/test/java/FooTest.java", "a\nThread.sleep(1);\nThread.sleep(2);\n")
        kept = java_rules.keep_changed(found, {2})
        self.assertEqual([f.line for f in kept], [2])


if __name__ == "__main__":
    unittest.main()
