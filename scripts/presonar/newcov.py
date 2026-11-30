#!/usr/bin/env python3
"""Coverage of the lines a branch changes, the way the SonarCloud new-code gate counts it."""
import argparse
import fnmatch
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

HUNK = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
# Mirrors sonar.coverage.exclusions plus the test classification in sonar-project.properties.
EXCLUDED = ["server-go/cmd/*", "server-go/internal/testutil/*", "*_test.go", "*Test.java", "*IT.java",
            "*/src/test/*", "frontend/*", "deno-server/*", "*/resources/console/*", "*/console-ui/*", "*/testsupport/*"]


def diff_text(base, *pathspec):
    """Changes since the branch left base: diff against the merge base, so a branch behind base is not
    charged with what base changed."""
    merge_base = subprocess.run(["git", "merge-base", base, "HEAD"], capture_output=True, text=True,
                                check=True).stdout.strip()
    return subprocess.run(["git", "diff", "-U0", "--no-color", merge_base, *(["--", *pathspec] if pathspec else [])],
                          capture_output=True, text=True, check=True).stdout


def parse_diff(diff):
    changed, current = {}, None
    for line in diff.splitlines():
        if line.startswith("+++ "):
            current = None if line == "+++ /dev/null" else line[6:]
        elif current and (m := HUNK.match(line)):
            start, count = int(m.group(1)), int(m.group(2) or 1)
            if count:
                changed.setdefault(current, set()).update(range(start, start + count))
    return changed


def parse_go_profile(text, module, subdir):
    blocks = {}
    for line in text.splitlines()[1:]:
        m = re.match(r"(.+?):(\d+)\.\d+,(\d+)\.\d+ \d+ (\d+)$", line)
        if not m or not m.group(1).startswith(module + "/"):
            continue
        path = subdir + m.group(1)[len(module):]
        lines = blocks.setdefault(path, {})
        for n in range(int(m.group(2)), int(m.group(3)) + 1):
            lines[n] = lines.get(n, False) or int(m.group(4)) > 0
    return blocks


def parse_jacoco(text, src_root):
    blocks = {}
    for package in ET.fromstring(text).iter("package"):
        for source in package.iter("sourcefile"):
            path = f"{src_root}/{package.get('name')}/{source.get('name')}"
            blocks[path] = {int(n.get("nr")): int(n.get("ci")) > 0 or int(n.get("cb")) > 0
                            for n in source.iter("line")}
    return blocks


def is_excluded(path):
    return any(fnmatch.fnmatch(path, pattern) for pattern in EXCLUDED)


def measure(changed, blocks, excluded):
    covered = total = 0
    for path, lines in changed.items():
        if excluded(path):
            continue
        known = blocks.get(path, {})
        for n in lines & known.keys():
            total += 1
            covered += known[n]
    return covered, total


def passes(covered, total, threshold):
    return total == 0 or covered * 100 >= threshold * total


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--format", choices=["go", "jacoco"], required=True)
    ap.add_argument("--profile", nargs="+", required=True)
    ap.add_argument("--base", default="origin/main")
    ap.add_argument("--threshold", type=float, default=80)
    ap.add_argument("--module", default="github.com/excalibase/provisioning-poc")
    ap.add_argument("--subdir", default="server-go")
    args = ap.parse_args()
    diff = diff_text(args.base)
    blocks = {}
    for profile in args.profile:
        text = open(profile, encoding="utf-8").read()
        parsed = parse_go_profile(text, args.module, args.subdir) if args.format == "go" else \
            parse_jacoco(text, profile.rsplit("/target/", 1)[0] + "/src/main/java")
        for path, lines in parsed.items():
            merged = blocks.setdefault(path, {})
            for n, hit in lines.items():
                merged[n] = merged.get(n, False) or hit
    covered, total = measure(parse_diff(diff), blocks, is_excluded)
    pct = 100.0 if total == 0 else 100.0 * covered / total
    print(f"new-code coverage: {covered}/{total} changed lines = {pct:.1f}% (need {args.threshold:.0f}%)")
    return 0 if passes(covered, total, args.threshold) else 1


if __name__ == "__main__":
    sys.exit(main())
