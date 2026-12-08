#!/usr/bin/env python3
"""EXC-332: fail when an image reference comes back that is neither pinned by digest nor an exact version.

    python3 scripts/unpinned_images.py [--baseline FILE] [FILES...]

Reads every tracked Dockerfile, YAML, template, shell and text file (or the FILES given) for image references:
`FROM`, `image:` and `*_IMAGE` keys, `docker|podman run|create|pull`. A reference passes when it
  - carries @sha256:<64 hex>, or
  - is an excalibase/* image on an exact version (1.9.0) or a build tag (main-<sha7>, release-1.7-<sha7>), or
  - is built in the same job (its name has no registry or owner, e.g. provisioning-candidate:<sha>), or
  - names a variable or template, which this check cannot resolve.
Anything else (no tag, :latest, a floating tag on a third-party image) is a finding. Findings already known are
listed in the baseline as `path<TAB>reference`; the check fails on a finding that is not in it, and on a baseline
line that no longer matches anything, so the list can only shrink. Floating major/minor tags on first-party images
(excalibase/x:1.9, :1) are the release scheme and are published, not consumed, so they are findings only where used.
"""
import re
import shlex
import subprocess
import sys

DIGEST = re.compile(r"@sha256:[0-9a-f]{64}$")
EXACT = re.compile(r"^(?:\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?|(?:main|release-\d+\.\d+)-[0-9a-f]{7,40}(?:-[a-z0-9-]+)?)$")
FIRST_PARTY = re.compile(r"^(?:(?:docker\.io|ghcr\.io)/)?(?:excalibase)/")
DOCKERFILE = re.compile(r"(?:^|/)Dockerfile[^/]*$|\.dockerfile$")
FILE_KINDS = re.compile(r"(?:^|/)(?:Dockerfile[^/]*|[^/]*\.(?:ya?ml|tpl|sh|txt|dockerfile))$")
FROM = re.compile(r"^\s*FROM\s+(?:--\S+\s+)*(\S+)", re.I)
KEY = re.compile(r"""^\s*(?:-\s+)?(?:export\s+)?(?:[A-Za-z0-9_.-]*[iI]mage|[A-Z0-9_]*_IMAGE)\s*[:=]\s*["']?([^\s"']+)""")
RUN = re.compile(r"\b(?:docker|podman)\s+(?:container\s+|image\s+)?(?:run|create|pull)\b(.*)")
# `docker run` flags that take the next word as their value; any other flag is taken to stand alone.
VALUE_FLAGS = {
    "--name", "-p", "--publish", "-v", "--volume", "-e", "--env", "--env-file", "--network", "--net", "--entrypoint", "-w", "--workdir",
    "-u", "--user", "-l", "--label", "--label-file", "--add-host", "--cap-add", "--cap-drop", "--device", "--dns", "--dns-search", "-h",
    "--hostname", "-m", "--memory", "--cpus", "--restart", "--platform", "--pull", "--mount", "--tmpfs", "--security-opt", "--ulimit",
    "--pids-limit", "--log-driver", "--log-opt", "--stop-timeout", "--stop-signal", "--shm-size", "--group-add", "--cidfile", "--sysctl",
    "--ip", "--ip6", "--cgroupns", "--userns", "--pid", "--ipc", "--uts", "--runtime", "--gpus", "-a", "--attach", "--expose", "--link",
    "--volumes-from", "--health-cmd", "--health-interval", "--health-retries", "--health-timeout", "--health-start-period",
    "--memory-swap", "--cpu-shares", "--cpuset-cpus", "--blkio-weight", "--oom-score-adj", "--annotation", "--cgroup-parent", "--mac-address",
    "--network-alias", "--domainname", "-c", "--cpu-period", "--cpu-quota", "--kernel-memory", "--memory-reservation", "--detach-keys",
}
SEPARATORS = {"&&", "||", ";", "|", "&", ";;"}
SKIP_PATH = re.compile(r"(?:^|/)(?:docs|node_modules|testdata)/|_test\.|-test\.sh$|\.golden")


VARIABLE = re.compile(r"\$\{[A-Za-z_][A-Za-z0-9_]*:?-([^{}$]*)\}")
MIRROR_PREFIX = re.compile(r"^\$\{[A-Za-z_][A-Za-z0-9_]*\}")


def defaults_applied(ref):
    """What a reference is when every ${VAR:-default} takes its default and a leading bare ${VAR} (a mirror prefix) is empty."""
    ref = MIRROR_PREFIX.sub("", ref)
    while True:
        replaced = VARIABLE.sub(lambda match: match.group(1) or "", ref)
        if replaced == ref:
            return ref
        ref = replaced


def verdict(ref, stages):
    if ref[:1] in "&*/":
        return None
    ref = defaults_applied(ref)
    if not ref or "$" in ref or "{{" in ref or ref in stages or ref == "scratch" or DIGEST.search(ref):
        return None
    last = ref.rsplit("/", 1)[-1]
    name, _, tag = last.partition(":")
    if "/" not in ref and (name.endswith("-candidate") or name.endswith("-ci") or tag in ("ci", "build", "local")):
        return None
    if not tag:
        return "no tag"
    if tag == "latest":
        return ":latest"
    if FIRST_PARTY.match(ref) and EXACT.match(tag):
        return None
    return "tag without a digest"


def logical_lines(text):
    """(first line number, text) with a trailing backslash joined to the next line, as the shell reads it."""
    joined, start, buffer = [], 1, ""
    for number, line in enumerate(text.splitlines(), 1):
        if not buffer:
            start = number
        if line.endswith("\\"):
            buffer += line[:-1] + " "
            continue
        joined.append((start, buffer + line))
        buffer = ""
    if buffer:
        joined.append((start, buffer))
    return joined


def image_argument(rest):
    """The image of a `docker run|create|pull` command line: the first word that is neither a flag nor a flag's value."""
    try:
        words = shlex.split(rest, comments=True, posix=True)
    except ValueError:
        words = rest.split()
    words = words[: next((i for i, w in enumerate(words) if w in SEPARATORS), len(words))]
    skip = False
    for word in words:
        if skip:
            skip = False
        elif word.startswith("-"):
            skip = "=" not in word and word in VALUE_FLAGS
        else:
            return word
    return None


def refs_in(path, text):
    stages, found = set(), []
    for number, line in logical_lines(text):
        if line.lstrip().startswith("#"):
            continue
        match = FROM.match(line) if DOCKERFILE.search(path) else None
        if match:
            found.append((number, match.group(1)))
            alias = re.search(r"\sAS\s+(\S+)", line, re.I)
            if alias:
                stages.add(alias.group(1))
            continue
        match = KEY.match(line)
        if match:
            # An env value without a tag (DOCKER_IMAGE: excalibase/provisioning) is a repository name; only an `image:` key must name a tag.
            if ":" in match.group(1) or re.match(r"\s*(?:-\s+)?image\s*:", line):
                found.append((number, match.group(1)))
            continue
        match = RUN.search(line)
        if match:
            image = image_argument(match.group(1))
            # A bare word (`podman run status` in a test's own CLI) is not read as an image; a tag-less one needs a registry path.
            if image and not image.startswith("$") and ("/" in image or ":" in image):
                found.append((number, image))
    return [(n, r) for n, r in found if verdict(r, stages)], stages


def tracked():
    out = subprocess.run(["git", "ls-files"], capture_output=True, text=True, check=True).stdout.split("\n")
    return [p for p in out if p and FILE_KINDS.search(p) and not SKIP_PATH.search(p)]


def findings(paths):
    rows = []
    for path in paths:
        try:
            text = open(path, encoding="utf-8").read()
        except (OSError, UnicodeDecodeError):
            continue
        bad, stages = refs_in(path, text)
        rows += [(path, number, ref, verdict(ref, stages)) for number, ref in bad]
    return rows


def main(argv):
    baseline_file = None
    if argv[:1] == ["--baseline"]:
        baseline_file, argv = argv[1], argv[2:]
    rows = findings(argv or tracked())
    known = set()
    if baseline_file:
        known = {tuple(l.rstrip("\n").split("\t", 1)) for l in open(baseline_file) if l.strip() and not l.startswith("#")}
    current = {(path, ref) for path, _, ref, _ in rows}
    failed = False
    for path, number, ref, why in rows:
        if (path, ref) not in known:
            print(f"{path}:{number}: {ref} ({why}): pin it by digest, or an exact version for an excalibase image")
            failed = True
    for path, ref in sorted(known - current):
        print(f"baseline: {path}\t{ref} is gone or pinned now; delete the line")
        failed = True
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
