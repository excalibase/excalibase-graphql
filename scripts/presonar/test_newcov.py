import textwrap
import unittest

import newcov

GO_PROFILE = textwrap.dedent("""\
    mode: atomic
    github.com/excalibase/provisioning-poc/internal/a/a.go:10.20,12.2 2 1
    github.com/excalibase/provisioning-poc/internal/a/a.go:14.20,16.2 2 0
    github.com/excalibase/provisioning-poc/cmd/server/main.go:5.1,9.2 3 0
""")

DIFF = textwrap.dedent("""\
    diff --git a/server-go/internal/a/a.go b/server-go/internal/a/a.go
    --- a/server-go/internal/a/a.go
    +++ b/server-go/internal/a/a.go
    @@ -9,0 +10,7 @@
    +x
    diff --git a/server-go/cmd/server/main.go b/server-go/cmd/server/main.go
    --- a/server-go/cmd/server/main.go
    +++ b/server-go/cmd/server/main.go
    @@ -4,0 +5,3 @@
    +y
    diff --git a/server-go/internal/a/a_test.go b/server-go/internal/a/a_test.go
    --- a/server-go/internal/a/a_test.go
    +++ b/server-go/internal/a/a_test.go
    @@ -1,0 +1,2 @@
    +z
    diff --git a/server-go/internal/a/gone.go b/server-go/internal/a/gone.go
    --- a/server-go/internal/a/gone.go
    +++ /dev/null
    @@ -1,3 +0,0 @@
    -q
""")

JACOCO = textwrap.dedent("""\
    <report name="r"><package name="com/x"><sourcefile name="Foo.java">
    <line nr="3" mi="0" ci="2" mb="0" cb="0"/>
    <line nr="4" mi="1" ci="0" mb="0" cb="0"/>
    <line nr="5" mi="0" ci="0" mb="1" cb="1"/>
    </sourcefile></package></report>
""")


class ParseDiff(unittest.TestCase):
    def test_changed_lines_per_file(self):
        changed = newcov.parse_diff(DIFF)
        self.assertEqual(changed["server-go/internal/a/a.go"], set(range(10, 17)))
        self.assertEqual(changed["server-go/cmd/server/main.go"], {5, 6, 7})
        self.assertNotIn("server-go/internal/a/gone.go", changed)


class GoCoverage(unittest.TestCase):
    def test_counts_only_coverable_changed_lines_outside_exclusions(self):
        changed = newcov.parse_diff(DIFF)
        blocks = newcov.parse_go_profile(GO_PROFILE, "github.com/excalibase/provisioning-poc", "server-go")
        covered, total = newcov.measure(changed, blocks, newcov.is_excluded)
        # a.go lines 10-12 covered (3), 14-16 uncovered (3); main.go excluded (cmd/**), test file excluded
        self.assertEqual((covered, total), (3, 6))

    def test_gate_fails_below_threshold(self):
        self.assertFalse(newcov.passes(3, 6, 80))
        self.assertTrue(newcov.passes(4, 5, 80))
        self.assertTrue(newcov.passes(0, 0, 80))


class JacocoCoverage(unittest.TestCase):
    def test_jacoco_lines(self):
        blocks = newcov.parse_jacoco(JACOCO, "modules/m/src/main/java")
        covered, total = newcov.measure({"modules/m/src/main/java/com/x/Foo.java": {3, 4, 5, 9}}, blocks, lambda p: False)
        # 3 covered, 4 missed, 5 partial counts as covered, 9 not coverable
        self.assertEqual((covered, total), (2, 3))


if __name__ == "__main__":
    unittest.main()
