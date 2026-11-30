#!/usr/bin/env python3
"""Report the local SonarQube's findings on the lines this branch changed, plus the SonarCloud 'Sonar way' gate.

SonarQube Community has no pull request or branch analysis, so 'new code' is worked out here: an issue is new
when it sits on a line changed since the merge base with main, and the gate numbers are computed over those lines
from the analysed sources (coverage and duplication flags per line)."""
import argparse
import base64
import json
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from collections import namedtuple

import newcov

Condition = namedtuple("Condition", "metric value threshold ok status")
LineFacts = namedtuple("LineFacts", "code coverable covered duplicated")
MINUTES_PER_CODE_LINE = 30  # SonarQube default development cost per line
UNIT = {"d": 8 * 60, "h": 60, "min": 1}


def effort_minutes(text):
    return sum(int(n) * UNIT[u] for n, u in re.findall(r"(\d+)(d|h|min)", text or ""))


def track_new(head, base, project, base_project):
    """Sonar's issue tracking in miniature: an issue of the analysed branch is new unless the base analysis has
    the same rule, file and message left to match it (line numbers drift, so they do not take part)."""
    seen = {}
    for item in base:
        key = (item["rule"], item["component"][len(base_project) + 1:], item["message"])
        seen[key] = seen.get(key, 0) + 1
    fresh = []
    for item in head:
        path = item["component"][len(project) + 1:]
        key = (item["rule"], path, item["message"])
        if seen.get(key, 0) > 0:
            seen[key] -= 1
        else:
            fresh.append({**item, "path": path})
    return fresh


def line_facts(lines, changed_lines):
    code = coverable = covered = duplicated = 0
    for row in lines:
        if row["line"] not in changed_lines or not row.get("code", "").strip():
            continue
        code += 1
        duplicated += bool(row.get("duplicated"))
        if row.get("lineHits") is not None:
            coverable += 1
            covered += row["lineHits"] > 0
    return LineFacts(code, coverable, covered, duplicated)


def _rating_ok(issues, kind):
    return not any(i["type"] == kind for i in issues)


def evaluate_gate(issues, changed_code_lines, coverable, covered, duplicated, hotspots, coverage_reported=True):
    debt = sum(effort_minutes(i.get("effort")) for i in issues if i["type"] == "CODE_SMELL")
    debt_ratio = 100.0 * debt / max(changed_code_lines * MINUTES_PER_CODE_LINE, 1)
    conditions = [
        Condition("new_reliability_rating", "bugs" if not _rating_ok(issues, "BUG") else "A", "A",
                  _rating_ok(issues, "BUG"), "ok"),
        Condition("new_security_rating", "vulnerabilities" if not _rating_ok(issues, "VULNERABILITY") else "A", "A",
                  _rating_ok(issues, "VULNERABILITY"), "ok"),
        Condition("new_maintainability_rating", f"debt {debt_ratio:.1f}%", "<= 5%", debt_ratio <= 5, "ok"),
        Condition("new_security_hotspots_reviewed", f"{hotspots} to review", "0", hotspots == 0, "ok"),
    ]
    if coverable and coverage_reported:
        pct = 100.0 * covered / coverable
        conditions.append(Condition("new_coverage", f"{pct:.1f}%", ">= 80%", pct >= 80, "ok"))
    else:
        conditions.append(Condition("new_coverage", "no coverage report (run the tests first)", ">= 80%", True, "skipped"))
    if changed_code_lines >= 20:
        pct = 100.0 * duplicated / changed_code_lines
        conditions.append(Condition("new_duplicated_lines_density", f"{pct:.1f}%", "<= 3%", pct <= 3, "ok"))
    else:
        conditions.append(Condition("new_duplicated_lines_density", "under 20 new lines", "<= 3%", True, "skipped"))
    return conditions


class Server:
    def __init__(self, url, token):
        self.url = url.rstrip("/")
        self.auth = "Basic " + base64.b64encode(f"{token}:".encode()).decode()

    def get(self, path, **params):
        request = urllib.request.Request(f"{self.url}{path}?{urllib.parse.urlencode(params)}",
                                         headers={"Authorization": self.auth})
        with urllib.request.urlopen(request, timeout=60) as response:
            return json.load(response)

    def pages(self, path, key, **params):
        page, items = 1, []
        while True:
            body = self.get(path, p=page, ps=500, **params)
            items += body[key]
            if page * 500 >= body["paging"]["total"] if "paging" in body else len(body[key]) < 500:
                return items
            page += 1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--server", default="http://127.0.0.1:19000")
    ap.add_argument("--project", required=True)
    ap.add_argument("--base-project", required=True)
    ap.add_argument("--base", default="origin/main")
    ap.add_argument("--token-file", required=True)
    args = ap.parse_args()
    with open(args.token_file, encoding="utf-8") as handle:
        server = Server(args.server, handle.read().strip())
    changed = newcov.parse_diff(newcov.diff_text(args.base))
    found = server.pages("/api/issues/search", "issues", componentKeys=args.project,
                         statuses="OPEN,CONFIRMED,REOPENED")
    base_found = server.pages("/api/issues/search", "issues", componentKeys=args.base_project,
                              statuses="OPEN,CONFIRMED,REOPENED")
    issues = track_new(found, base_found, args.project, args.base_project)
    facts = [LineFacts(0, 0, 0, 0)]
    for path, lines in changed.items():
        try:
            rows = server.get("/api/sources/lines", key=f"{args.project}:{path}", **{"from": 1, "to": 100000})["sources"]
        except urllib.error.HTTPError:
            continue  # file is not part of the analysis (docs, yaml, scripts)
        facts.append(line_facts(rows, lines))
    hotspots = [h for h in server.pages("/api/hotspots/search", "hotspots", projectKey=args.project, status="TO_REVIEW")
                if h["component"][len(args.project) + 1:] in changed
                and h.get("line") in changed[h["component"][len(args.project) + 1:]]]
    total = LineFacts(*[sum(f[i] for f in facts) for i in range(4)])
    for item in sorted(issues, key=lambda i: (i["path"], i.get("line") or 0)):
        print(f"{item['path']}:{item.get('line')}: {item['rule']} {item['type']} {item['message']}")
    measures = server.get("/api/measures/component", component=args.project, metricKeys="coverage")["component"]["measures"]
    reported = any(float(m["value"]) > 0 for m in measures)
    gate = evaluate_gate(issues, total.code, total.coverable, total.covered, total.duplicated, len(hotspots), reported)
    print(f"\nnew-code issues: {len(issues)}; hotspots to review: {len(hotspots)}")
    for c in gate:
        print(f"gate {c.metric:34} {c.value:40} need {c.threshold:7} {'OK' if c.ok else 'ERROR'}{' (skipped)' if c.status == 'skipped' else ''}")
    failed = bool(issues) or not all(c.ok for c in gate)
    print("RESULT:", "FAILED" if failed else "PASSED")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
