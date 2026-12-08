#!/usr/bin/env python3
"""EXC-332: keep the digests pinned in our Dockerfiles current.

    python3 scripts/image_digests.py --check [--grace-days 14]
    python3 scripts/image_digests.py --write

Reads every `image:tag@sha256:<digest>` in the Dockerfiles (FROM and COPY --from) and in the CI mirror list, and asks
the registry (anonymously) for the digest the tag points to now.
  --check  prints each pin that is behind and exits 1 once our pin has been in place for more than --grace-days (a tag
           that is rebuilt every few days is always a little ahead). The age is the date of the oldest commit that
           added this digest to the file (git log -S), so moving a line or reformatting does not reset it. Needs full
           git history (actions/checkout with fetch-depth: 0). Nothing is written.
  --write  puts the current digest into every tracked text file that holds exactly `repo:tag@sha256:<old>` (the
           Dockerfiles, the mirror list, a Go test constant), with or without the mirror prefix, and prints each file.
           It never touches the same digest under another image name or a longer name that ends the same, nor this
           script and its tests, and refuses to start when a Dockerfile and the mirror list already disagree.
Exit codes: 0 current, 1 behind, 2 registry unreachable or rate limited, 3 unknown tag, 4 a pin's age cannot be read
(shallow clone, no history), 5 (--write) the Dockerfiles and the mirror list name different digests for one image:tag;
none of them is ever read as current.
"""
import argparse
import json
import os
import re
import subprocess
import sys
from pathlib import Path
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone

PIN = re.compile(r"(?P<repo>[A-Za-z0-9][A-Za-z0-9._:/-]*?):(?P<tag>[A-Za-z0-9_][A-Za-z0-9._-]*)@sha256:(?P<digest>[0-9a-f]{64})")
VARIABLE = re.compile(r"\$\{[A-Za-z_]\w*\}")
DOCKERFILE = re.compile(r"(?:^|/)Dockerfile[^/]*$|\.dockerfile$")
SKIP_DIRS = {".git", "node_modules", "testdata"}
LISTS = ("deploy/ci/mirror-images.txt", "ci/mirror-images.txt")
ACCEPT = ", ".join([
    "application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json",
])
OK, BEHIND, UNREACHABLE, UNKNOWN_TAG, NO_HISTORY, DISAGREE = 0, 1, 2, 3, 4, 5
MIRROR_HOST = "ghcr.io/excalibase/mirror/"
OWN_FILES = re.compile(r"(?:^|/)image_digests(?:_test)?\.py$")


class Unreachable(Exception):
    pass


class UnknownTag(Exception):
    pass


class NoHistory(Exception):
    pass


class NoAuthRedirect(urllib.request.HTTPRedirectHandler):
    """A blob redirect leaves the registry for a CDN, which must not receive the registry's token."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        new = super().redirect_request(req, fp, code, msg, headers, newurl)
        if new is not None and urllib.parse.urlparse(newurl).netloc != urllib.parse.urlparse(req.full_url).netloc:
            new.remove_header("Authorization")
        return new


def fetch(url, method="GET", headers=None):
    """(status, headers, body); a network failure is Unreachable, an HTTP error status is returned."""
    request = urllib.request.Request(url, method=method, headers=headers or {})
    try:
        with urllib.request.build_opener(NoAuthRedirect).open(request, timeout=30) as response:
            return response.status, response.headers, response.read()
    except urllib.error.HTTPError as error:
        return error.code, error.headers, b""
    except (urllib.error.URLError, OSError) as error:
        raise Unreachable(f"{url}: {error}") from error


def locate(repo):
    """(registry host, repository path) of an image name; a name without a host is Docker Hub."""
    first, _, rest = repo.partition("/")
    if rest and ("." in first or ":" in first):
        return ("registry-1.docker.io" if first in ("docker.io", "index.docker.io") else first), rest.removeprefix("library/") if first == "docker.io" else rest
    return "registry-1.docker.io", repo if "/" in repo else "library/" + repo


class Registry:
    def __init__(self, http=fetch):
        self.http, self.tokens = http, {}

    def _token(self, challenge):
        fields = dict(re.findall(r'(\w+)="([^"]*)"', challenge))
        if "realm" not in fields:
            raise Unreachable(f"no token endpoint in {challenge!r}")
        query = urllib.parse.urlencode({k: fields[k] for k in ("service", "scope") if k in fields})
        status, _, body = self.http(f"{fields['realm']}?{query}")
        if status != 200:
            raise Unreachable(f"token request answered HTTP {status}")
        data = json.loads(body)
        return data.get("token") or data.get("access_token")

    def call(self, repo, kind, reference, method="GET"):
        host, path = locate(repo)
        url = f"https://{host}/v2/{path}/{kind}/{reference}"
        headers = {"Accept": ACCEPT}
        if (host, path) in self.tokens:
            headers["Authorization"] = "Bearer " + self.tokens[(host, path)]
        status, reply, body = self.http(url, method, headers)
        if status == 401 and "Authorization" not in headers:
            self.tokens[(host, path)] = self._token(reply.get("WWW-Authenticate", ""))
            headers["Authorization"] = "Bearer " + self.tokens[(host, path)]
            status, reply, body = self.http(url, method, headers)
        if status == 404:
            raise UnknownTag(f"{repo}:{reference}")
        if status != 200:
            raise Unreachable(f"{repo}: HTTP {status}" + (" (rate limited)" if status == 429 else ""))
        return reply, body

    def digest(self, repo, tag):
        reply, _ = self.call(repo, "manifests", tag, "HEAD")
        digest = reply.get("Docker-Content-Digest", "")
        if not digest.startswith("sha256:"):
            raise Unreachable(f"{repo}:{tag}: the registry sent no digest")
        return digest.removeprefix("sha256:")


def pin_age_days(root, path, digest, now):
    """Days since the oldest commit that added this digest to the file (git log -S counts occurrences, so a moved
    or reformatted line is not a commit that adds it)."""
    def git(*args):
        try:
            done = subprocess.run(["git", "-C", root, *args], capture_output=True, text=True)
        except OSError as error:
            raise NoHistory(f"git cannot run: {error}") from error
        if done.returncode != 0:
            raise NoHistory(f"{path}: no git history ({done.stderr.strip() or 'git failed'})")
        return done.stdout.strip()

    if git("rev-parse", "--is-shallow-repository") == "true":
        raise NoHistory(f"{path}: shallow clone, the pin's age is unknown (checkout with fetch-depth: 0)")
    stamps = git("log", "-S" + digest, "--format=%ct", "--", os.path.relpath(path, root)).split()
    if not stamps:
        raise NoHistory(f"{path}: no git history for sha256:{digest[:12]}, the pin's age is unknown")
    return (now - datetime.fromtimestamp(int(stamps[-1]), timezone.utc)).days


def pins_in(text, is_dockerfile):
    """[(repo, tag, digest)] of a Dockerfile's FROM and COPY --from words, or of a mirror list's entries."""
    found = []
    for line in text.splitlines():
        line = line.strip()
        if is_dockerfile:
            if line.startswith("#") or not re.match(r"(?:FROM|COPY)\s", line, re.I):
                continue
            words = [w.removeprefix("--from=") for w in VARIABLE.sub("", line).split()]
        else:
            words = line.split("#")[0].split()
        found += [(m["repo"], m["tag"], m["digest"]) for m in map(PIN.fullmatch, words) if m]
    return found


def collect(root, list_path=None):
    """{path: [(repo, tag, digest)]} for our Dockerfiles and the mirror list."""
    files = {}
    for folder, dirs, names in os.walk(root):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        for name in names:
            path = os.path.join(folder, name)
            if DOCKERFILE.search(path):
                files[path] = pins_in(Path(path).read_text(encoding="utf-8"), True)
    mirror = list_path or next((os.path.join(root, p) for p in LISTS if os.path.exists(os.path.join(root, p))), None)
    if mirror:
        files[mirror] = pins_in(Path(mirror).read_text(encoding="utf-8"), False)
    return {path: pins for path, pins in files.items() if pins}, mirror


def judge(registry, files, mirror, now, grace_days, root=None):
    """[(repo, tag, old digests, current digest, age of our pin in days, code)] for each pin that is not current.
    Without a root (--write) the age is not measured."""
    wanted = {(r, t) for path, pins in files.items() if path != mirror for r, t, _ in pins}
    rows = []
    for repo, tag in sorted(wanted):
        old = sorted({d for pins in files.values() for r, t, d in pins if (r, t) == (repo, tag)})
        try:
            current = registry.digest(repo, tag)
            if old == [current]:
                continue
            age = None if root is None else max(
                pin_age_days(root, path, digest, now)
                for path, pins in files.items() for r, t, digest in pins if (r, t) == (repo, tag) and digest != current)
            rows.append((repo, tag, old, current, age, BEHIND if age is None or age > grace_days else OK))
        except UnknownTag:
            rows.append((repo, tag, old, None, None, UNKNOWN_TAG))
        except Unreachable as error:
            rows.append((repo, tag, old, str(error), None, UNREACHABLE))
        except NoHistory as error:
            rows.append((repo, tag, old, str(error), None, NO_HISTORY))
    return rows


def tracked_text_files(root):
    """Paths of the tracked (and not ignored) text files under root, this script and its tests left out."""
    done = subprocess.run(["git", "-C", root, "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
                          capture_output=True, text=True)
    if done.returncode != 0:
        raise NoHistory(f"git ls-files failed: {done.stderr.strip()}")
    return [os.path.join(root, name) for name in done.stdout.split("\0") if name and not OWN_FILES.search(name)]


def pin_pattern(repo, tag, digest):
    """`repo:tag@sha256:digest` as a whole image reference: not the tail of a longer name, not followed by more hex."""
    start = r"(?:(?<![A-Za-z0-9._/-])|(?<=" + re.escape(MIRROR_HOST) + "))"
    return re.compile(start + re.escape(f"{repo}:{tag}@sha256:{digest}") + r"(?![0-9a-f])")


def disagreements(files, mirror):
    """[(dockerfile, mirror list, repo:tag)] where the list pins a digest that no Dockerfile pins for the same image."""
    found = []
    for path, pins in files.items():
        for repo, tag, digest in pins:
            if path == mirror:
                continue
            for other, other_pins in files.items():
                if other == mirror and any((r, t) == (repo, tag) for r, t, _ in other_pins) \
                        and not any((r, t, d) == (repo, tag, digest) for r, t, d in other_pins):
                    found.append((path, other, f"{repo}:{tag}"))
    return found


def write(root, rows):
    """Replace each behind digest by the current one in every tracked text file that holds it as that image; the
    paths changed."""
    changed = set()
    for path in tracked_text_files(root):
        try:
            text = Path(path).read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError):
            continue
        new = text
        for repo, tag, old, current, _, code in rows:
            if code in (BEHIND, OK) and current is not None:
                for digest in old:
                    new = pin_pattern(repo, tag, digest).sub(lambda _: f"{repo}:{tag}@sha256:{current}", new)
        if new != text:
            Path(path).write_text(new, encoding="utf-8")
            changed.add(path)
    return sorted(changed)


def report(rows):
    for repo, tag, old, current, age, code in rows:
        pinned = ", ".join(d[:12] for d in old)
        if code == UNREACHABLE:
            print(f"unreachable: {repo}:{tag}: {current}")
        elif code == NO_HISTORY:
            print(f"pin age unknown: {repo}:{tag}: {current}")
        elif code == UNKNOWN_TAG:
            print(f"unknown tag: {repo}:{tag} is not in the registry")
        else:
            when = "" if age is None else f", our pin is {age} days old"
            note = "" if code == BEHIND else " (inside the grace period, not failing yet)"
            print(f"behind: {repo}:{tag} pinned {pinned}, registry has {current[:12]}{when}{note}")


def exit_code(rows):
    codes = {row[5] for row in rows}
    return next((c for c in (UNREACHABLE, NO_HISTORY, UNKNOWN_TAG, BEHIND) if c in codes), OK)


def main(argv, registry=None, now=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--write", action="store_true")
    parser.add_argument("--grace-days", type=int, default=14)
    parser.add_argument("--root", default=".")
    parser.add_argument("--list", dest="list_path")
    args = parser.parse_args(argv)
    files, mirror = collect(args.root, args.list_path)
    clashes = disagreements(files, mirror) if args.write else []
    for dockerfile, listing, image in clashes:
        print(f"refusing to write: {dockerfile} and {listing} pin different digests for {image}; make them agree first")
    if clashes:
        return DISAGREE
    rows = judge(registry or Registry(), files, mirror, now or datetime.now(timezone.utc), args.grace_days, None if args.write else os.path.abspath(args.root))
    report(rows)
    if args.write:
        changed = write(args.root, rows)
        for path in changed:
            print("updated", os.path.relpath(path, args.root))
        if changed:
            print("Run the Mirror images workflow before merging, so the mirror holds the new digests.")
        return next((c for c in (UNREACHABLE, UNKNOWN_TAG) if c in {r[5] for r in rows}), OK)
    return exit_code(rows)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
