#!/usr/bin/env python3
"""Keep the PMD violations that sit on lines the branch changed."""
import argparse
import csv
import io
import os
import re
import sys
from collections import namedtuple

import java_rules

Row = namedtuple("Row", "path line rule message")
LITERAL = re.compile(r"""literal ['"](.*)['"] appears""")


def parse_report(text, root):
    rows = []
    for rec in csv.DictReader(io.StringIO(text)):
        rows.append(Row(os.path.relpath(rec["File"], root), int(rec["Line"]), rec["Rule"], rec["Description"]))
    return rows


def keep(rows, changed, line_text):
    kept = []
    for row in rows:
        lines = changed.get(row.path, set())
        if row.rule == "AvoidDuplicateLiterals":
            if java_rules.is_test(row.path):
                continue  # java:S1192 does not analyse test code
            m = LITERAL.search(row.message)
            if m and any(f'"{m.group(1)}"' in line_text(row.path, n) for n in lines):
                kept.append(row)
        elif row.line in lines:
            kept.append(row)
    return kept


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--report", required=True)
    args = ap.parse_args()
    root = os.getcwd()
    with open(args.report, encoding="utf-8") as handle:
        rows = parse_report(handle.read(), root)
    cache = {}

    def line_text(path, n):
        if path not in cache:
            with open(path, encoding="utf-8") as src:
                cache[path] = src.read().splitlines()
        return cache[path][n - 1] if 0 < n <= len(cache[path]) else ""

    kept = keep(rows, java_rules.changed_lines(args.base), line_text)
    for row in kept:
        print(f"{row.path}:{row.line}: PMD {row.rule} {row.message}")
    return 1 if kept else 0


if __name__ == "__main__":
    sys.exit(main())
