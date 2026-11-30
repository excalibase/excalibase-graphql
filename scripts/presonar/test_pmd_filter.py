import unittest

import pmd_filter

CSV = '''"Problem","Package","File","Priority","Line","Description","Rule set","Rule"
"1","p","/repo/a/Foo.java","3","10","Avoid long parameter lists (9 parameters - threshold is 8).","Design","ExcessiveParameterList"
"2","p","/repo/a/Foo.java","3","50","Avoid long parameter lists (9 parameters - threshold is 8).","Design","ExcessiveParameterList"
"3","p","/repo/a/Foo.java","3","5","The String literal 'dup-value' appears 3 times in this file; the first occurrence is on line 5","Error Prone","AvoidDuplicateLiterals"
"4","p","/repo/a/Bar.java","3","7","The String literal 'other' appears 3 times in this file; the first occurrence is on line 7","Error Prone","AvoidDuplicateLiterals"
'''


class Filter(unittest.TestCase):
    def test_parse_rows(self):
        rows = pmd_filter.parse_report(CSV, "/repo")
        self.assertEqual([(r.path, r.line, r.rule) for r in rows][:2],
                         [("a/Foo.java", 10, "ExcessiveParameterList"), ("a/Foo.java", 50, "ExcessiveParameterList")])

    def test_keeps_only_changed_lines(self):
        rows = pmd_filter.parse_report(CSV, "/repo")
        kept = pmd_filter.keep(rows, {"a/Foo.java": {10}}, lambda path, n: "")
        self.assertEqual([(r.line, r.rule) for r in kept], [(10, "ExcessiveParameterList")])

    def test_duplicate_literal_kept_when_a_changed_line_holds_it(self):
        rows = pmd_filter.parse_report(CSV, "/repo")
        text = {"a/Foo.java": {20: 'x("dup-value")'}, "a/Bar.java": {20: 'x("unrelated")'}}
        kept = pmd_filter.keep(rows, {"a/Foo.java": {20}, "a/Bar.java": {20}},
                               lambda path, n: text[path].get(n, ""))
        self.assertEqual([(r.path, r.rule) for r in kept], [("a/Foo.java", "AvoidDuplicateLiterals")])

    def test_duplicate_literal_ignored_in_test_code(self):
        test_csv = CSV.replace("/repo/a/Foo.java", "/repo/a/src/test/java/FooTest.java")
        rows = pmd_filter.parse_report(test_csv, "/repo")
        kept = pmd_filter.keep(rows, {"a/src/test/java/FooTest.java": {20}}, lambda path, n: 'x("dup-value")')
        self.assertEqual([r.rule for r in kept], [])


if __name__ == "__main__":
    unittest.main()
