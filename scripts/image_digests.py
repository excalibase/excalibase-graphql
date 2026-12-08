#!/usr/bin/env python3
"""EXC-332: keep the digests pinned in our Dockerfiles current.

    python3 scripts/image_digests.py --check [--grace-days 14]
    python3 scripts/image_digests.py --write

Reads every `image:tag@sha256:<digest>` in the Dockerfiles (FROM and COPY --from) and in the CI mirror list, and asks
the registry (anonymously) for the digest the tag points to now.
  --check  prints each pin that is behind and exits 1, unless the newer image is under --grace-days old (a tag that
           moves every day would otherwise fail every night). Nothing is written.
  --write  puts the current digest into the Dockerfiles and the mirror list together, and changes nothing else.
Exit codes: 0 current, 1 behind, 2 registry unreachable or rate limited (never read as current), 3 unknown tag.
"""
import argparse
import json
import os
import re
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
OK, BEHIND, UNREACHABLE, UNKNOWN_TAG = 0, 1, 2, 3


class Unreachable(Exception):
    pass


class UnknownTag(Exception):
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

    def created(self, repo, digest):
        """When the image was built, from the config of its linux/amd64 manifest; None when the image says nothing."""
        _, body = self.call(repo, "manifests", "sha256:" + digest)
        manifest = json.loads(body)
        if "manifests" in manifest:
            entry = next((m for m in manifest["manifests"] if m.get("platform", {}).get("os") == "linux"
                          and m["platform"].get("architecture") == "amd64"), None)
            if entry is None:
                return None
            _, body = self.call(repo, "manifests", entry["digest"])
            manifest = json.loads(body)
        _, config = self.call(repo, "blobs", manifest["config"]["digest"])
        stamp = json.loads(config).get("created")
        if not stamp:
            return None
        return datetime.fromisoformat(re.sub(r"(\.\d{6})\d+", r"\1", stamp.replace("Z", "+00:00")))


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


def judge(registry, files, mirror, now, grace_days):
    """[(repo, tag, old digests, current digest, age in days or None, code)]; a Dockerfile's image:tag is the set to look up."""
    wanted = {(r, t) for path, pins in files.items() if path != mirror for r, t, _ in pins}
    rows = []
    for repo, tag in sorted(wanted):
        old = sorted({d for pins in files.values() for r, t, d in pins if (r, t) == (repo, tag)})
        try:
            current = registry.digest(repo, tag)
            if old == [current]:
                continue
            made = registry.created(repo, current)
            age = (now - made).days if made else None
            code = BEHIND if age is None or age > grace_days else OK
            rows.append((repo, tag, old, current, age, code))
        except UnknownTag:
            rows.append((repo, tag, old, None, None, UNKNOWN_TAG))
        except Unreachable as error:
            rows.append((repo, tag, old, str(error), None, UNREACHABLE))
    return rows


def write(files, rows):
    """Replace each behind digest by the current one in every file that holds it; nothing else changes."""
    changed = []
    for repo, tag, old, current, _, code in rows:
        if code not in (BEHIND, OK) or current is None:
            continue
        for path in files:
            text = Path(path).read_text(encoding="utf-8")
            new = text
            for digest in old:
                new = new.replace(f"{repo}:{tag}@sha256:{digest}", f"{repo}:{tag}@sha256:{current}")
            if new != text:
                Path(path).write_text(new, encoding="utf-8")
                changed.append(path)
    return sorted(set(changed))


def report(rows):
    for repo, tag, old, current, age, code in rows:
        pinned = ", ".join(d[:12] for d in old)
        if code == UNREACHABLE:
            print(f"unreachable: {repo}:{tag}: {current}")
        elif code == UNKNOWN_TAG:
            print(f"unknown tag: {repo}:{tag} is not in the registry")
        else:
            when = "age unknown" if age is None else f"published {age} days ago"
            note = "" if code == BEHIND else " (inside the grace period)"
            print(f"behind: {repo}:{tag} pinned {pinned}, registry has {current[:12]}, {when}{note}")


def exit_code(rows):
    codes = {row[5] for row in rows}
    return next((c for c in (UNREACHABLE, UNKNOWN_TAG, BEHIND) if c in codes), OK)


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
    rows = judge(registry or Registry(), files, mirror, now or datetime.now(timezone.utc), -1 if args.write else args.grace_days)
    report(rows)
    if args.write:
        changed = write(files, rows)
        for path in changed:
            print("updated", path)
        if changed:
            print("Run the Mirror images workflow before merging, so the mirror holds the new digests.")
        return UNREACHABLE if UNREACHABLE in {r[5] for r in rows} else (UNKNOWN_TAG if UNKNOWN_TAG in {r[5] for r in rows} else OK)
    return exit_code(rows)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
