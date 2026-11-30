import unittest

import sonar_report as sr



def issue(rule, path, line, kind="CODE_SMELL", effort="5min", project="p"):
    return {"rule": rule, "component": f"{project}:{path}", "line": line, "type": kind, "effort": effort,
            "message": f"{rule} msg", "status": "OPEN"}


class Effort(unittest.TestCase):
    def test_effort_parsing(self):
        self.assertEqual(sr.effort_minutes("5min"), 5)
        self.assertEqual(sr.effort_minutes("1h30min"), 90)
        self.assertEqual(sr.effort_minutes("2d"), 960)
        self.assertEqual(sr.effort_minutes(None), 0)


class Tracking(unittest.TestCase):
    def test_issue_already_in_the_base_analysis_is_not_new_even_when_its_line_moved(self):
        head = [issue("java:S1", "src/Foo.java", 40), issue("java:S2", "src/Foo.java", 41)]
        base = [issue("java:S1", "src/Foo.java", 10, project="p-base")]
        self.assertEqual([i["rule"] for i in sr.track_new(head, base, "p", "p-base")], ["java:S2"])

    def test_a_second_copy_of_the_same_issue_is_new(self):
        head = [issue("java:S1", "src/Foo.java", 40), issue("java:S1", "src/Foo.java", 50)]
        base = [issue("java:S1", "src/Foo.java", 10, project="p-base")]
        self.assertEqual(len(sr.track_new(head, base, "p", "p-base")), 1)

    def test_same_rule_in_another_file_is_new(self):
        head = [issue("java:S1", "src/Bar.java", 40)]
        base = [issue("java:S1", "src/Foo.java", 40, project="p-base")]
        self.assertEqual(len(sr.track_new(head, base, "p", "p-base")), 1)


class Gate(unittest.TestCase):
    def conditions(self, **overrides):
        base = dict(issues=[], changed_code_lines=100, coverable=50, covered=50, duplicated=0, hotspots=0)
        base.update(overrides)
        return {c.metric: c for c in sr.evaluate_gate(**base)}

    def test_clean_change_passes_everything(self):
        self.assertTrue(all(c.ok for c in self.conditions().values()))

    def test_a_new_bug_fails_reliability_only(self):
        got = self.conditions(issues=[{"type": "BUG", "effort": "5min"}])
        self.assertFalse(got["new_reliability_rating"].ok)
        self.assertTrue(got["new_security_rating"].ok)

    def test_a_new_vulnerability_fails_security(self):
        self.assertFalse(self.conditions(issues=[{"type": "VULNERABILITY", "effort": "5min"}])["new_security_rating"].ok)

    def test_maintainability_fails_when_debt_ratio_exceeds_five_percent(self):
        smell = {"type": "CODE_SMELL", "effort": "1d"}
        self.assertFalse(self.conditions(issues=[smell], changed_code_lines=100)["new_maintainability_rating"].ok)
        self.assertTrue(self.conditions(issues=[smell], changed_code_lines=2000)["new_maintainability_rating"].ok)

    def test_coverage_below_eighty_fails_and_no_coverable_lines_is_skipped(self):
        self.assertFalse(self.conditions(coverable=10, covered=7)["new_coverage"].ok)
        self.assertTrue(self.conditions(coverable=10, covered=8)["new_coverage"].ok)
        self.assertEqual(self.conditions(coverable=0, covered=0)["new_coverage"].status, "skipped")

    def test_coverage_is_skipped_when_the_analysis_had_no_coverage_report(self):
        got = self.conditions(coverable=10, covered=0, coverage_reported=False)["new_coverage"]
        self.assertEqual((got.ok, got.status), (True, "skipped"))

    def test_duplication_needs_twenty_new_lines_before_it_counts(self):
        self.assertTrue(self.conditions(changed_code_lines=19, duplicated=19)["new_duplicated_lines_density"].ok)
        self.assertFalse(self.conditions(changed_code_lines=100, duplicated=4)["new_duplicated_lines_density"].ok)
        self.assertTrue(self.conditions(changed_code_lines=100, duplicated=3)["new_duplicated_lines_density"].ok)

    def test_unreviewed_hotspot_fails(self):
        self.assertFalse(self.conditions(hotspots=1)["new_security_hotspots_reviewed"].ok)


class Lines(unittest.TestCase):
    def test_line_facts_from_sources_lines(self):
        lines = [{"line": 10, "code": "x", "duplicated": True, "lineHits": 1},
                 {"line": 11, "code": "y", "lineHits": 0},
                 {"line": 12, "code": "", "duplicated": False},
                 {"line": 50, "code": "z", "lineHits": 3}]
        lines.append({"line": 13, "code": "w", "lineHits": None})
        facts = sr.line_facts(lines, {10, 11, 12, 13})
        self.assertEqual((facts.code, facts.coverable, facts.covered, facts.duplicated), (3, 2, 1, 1))


if __name__ == "__main__":
    unittest.main()
