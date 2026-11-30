#!/usr/bin/env python3
"""SonarCloud Java rules that PMD has no rule for, approximated line by line.

Heuristics, not a parser: they are tuned to flag what SonarCloud flagged on our PRs
and to stay quiet on ordinary code. Only lines the branch changed are reported."""
import argparse
import re
import subprocess
import sys
from collections import namedtuple

Finding = namedtuple("Finding", "path line rule message")

THROWS_ASSERT = re.compile(r"\b(assertThrows|assertThatThrownBy|assertThatExceptionOfType)\b")
CALL = re.compile(r"(?<![\w.])(?:[\w.]+\.)?[A-Za-z_]\w*\s*\(|\bnew\s+\w+")
SAFE_CALL = re.compile(r"\b(List|Map|Set|Optional|Objects|Arrays)\.(of|ofNullable|copyOf|asList)\(|\.class\b")
BOOLEAN_CALLS = r"(contains|containsKey|containsValue|isEmpty|startsWith|endsWith|equals|size|length)"
S5838 = re.compile(r"assertThat\(\s*[\w.\[\]]+\." + BOOLEAN_CALLS + r"\([^()]*\)\s*\)\s*\.(isTrue|isFalse|isEqualTo|isZero)\(")
S5838_MAP_GET = re.compile(r'assertThat\(\s*[\w.]+\.get\("[^"]*"\)\s*\)\s*\.isEqualTo\(')
CATCH = re.compile(r"\bcatch\s*\(\s*(?:final\s+)?[\w.|\s]+?\s+(\w+)\s*\)\s*\{")


def is_test(path):
    return "/src/test/" in path or path.endswith(("Test.java", "IT.java"))


def lambda_body(lines, index):
    """Text of the first lambda argument on lines[index]: single expression or braced block."""
    text = "\n".join(lines[index:index + 40])
    start = text.find("->")
    if start < 0:
        return None
    rest = text[start + 2:].lstrip()
    if rest.startswith("{"):
        depth = 0
        for pos, ch in enumerate(rest):
            depth += (ch == "{") - (ch == "}")
            if depth == 0:
                return rest[1:pos]
        return rest
    depth = 0
    for pos, ch in enumerate(rest):
        depth += (ch == "(") - (ch == ")")
        if depth < 0 or (depth == 0 and ch in ",;"):
            return rest[:pos]
    return rest


def count_calls(body):
    return len(CALL.findall(SAFE_CALL.sub("", body)))


def check_s5778(lines, index):
    if not THROWS_ASSERT.search(lines[index]) or "->" not in "\n".join(lines[index:index + 3]):
        return None
    body = lambda_body(lines, index)
    if body is not None and count_calls(body) > 1:
        return "Refactor the lambda to have only one invocation possibly throwing a runtime exception."
    return None


def check_s6126(lines, index):
    line, nxt = lines[index].rstrip(), lines[index + 1].strip() if index + 1 < len(lines) else ""
    if re.search(r'\\n"\s*\+\s*$', line) and nxt.startswith('"'):
        prev = lines[index - 1].rstrip() if index else ""
        if not re.search(r'\\n"\s*\+\s*$', prev):
            return "Replace this String concatenation with a text block."
    return None


def check_s3358(line):
    code = re.sub(r'"(\\.|[^"\\])*"', '""', line.split("//")[0])
    if re.search(r"\?[^?:;]*:[^;]*\?[^?]*:", code) or re.search(r"\?[^?:;]*\?[^?:;]*:[^;]*:", code):
        return "Extract this nested ternary operation into an independent statement."
    return None


def check_s7467(lines, index):
    m = CATCH.search(lines[index])
    if not m or m.group(1) == "_":
        return None
    rest = "\n".join(lines[index:index + 60])
    open_at, depth, end = rest.find("{", m.start()), 0, None
    for pos in range(open_at, len(rest)):
        depth += (rest[pos] == "{") - (rest[pos] == "}")
        if depth == 0:
            end = pos
            break
    block = rest[open_at:end] if end else rest[open_at:]
    if not re.search(r"\b" + re.escape(m.group(1)) + r"\b", block):
        return f'Replace "{m.group(1)}" with an unnamed pattern.'
    return None


def check_source(path, source):
    lines, found = source.splitlines(), []
    tests = is_test(path)
    for i, line in enumerate(lines):
        checks = [("java:S6126", check_s6126(lines, i)), ("java:S3358", check_s3358(line)),
                  ("java:S7467", check_s7467(lines, i))]
        if tests:
            checks += [("java:S5778", check_s5778(lines, i)),
                       ("java:S5838", "Use the specific AssertJ assertion." if S5838.search(line) or S5838_MAP_GET.search(line) else None),
                       ("java:S2925", "Wait on a condition, not Thread.sleep." if "Thread.sleep(" in line else None)]
        found += [Finding(path, i + 1, rule, msg) for rule, msg in checks if msg]
    return found


def keep_changed(found, changed_lines):
    return [f for f in found if f.line in changed_lines]


def changed_lines(base):
    diff = subprocess.run(["git", "diff", "-U0", "--no-color", base, "--", "*.java", ":!scripts/presonar/fixtures"],
                          capture_output=True, text=True, check=True).stdout
    changed, current = {}, None
    for line in diff.splitlines():
        if line.startswith("+++ "):
            current = None if line == "+++ /dev/null" else line[6:]
        elif current and (m := re.match(r"@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@", line)):
            start, count = int(m.group(1)), int(m.group(2) or 1)
            changed.setdefault(current, set()).update(range(start, start + count))
    return changed


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="origin/main")
    args = ap.parse_args()
    total = 0
    for path, lines in sorted(changed_lines(args.base).items()):
        with open(path, encoding="utf-8") as handle:
            for f in keep_changed(check_source(path, handle.read()), lines):
                print(f"{f.path}:{f.line}: {f.rule} {f.message}")
                total += 1
    return 1 if total else 0


if __name__ == "__main__":
    sys.exit(main())
