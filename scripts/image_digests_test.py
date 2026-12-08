#!/usr/bin/env python3
"""Tests for image_digests.py against a fake registry: python3 scripts/image_digests_test.py"""
import contextlib
import io
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import image_digests as tool  # noqa: E402

OLD, MID, NEW = "a" * 64, "c" * 64, "b" * 64
NOW = datetime(2026, 12, 8, tzinfo=timezone.utc)


class FakeRegistry:
    """tags: {"repo:tag": digest | Exception}"""

    def __init__(self, tags):
        self.tags, self.asked = tags, []

    def digest(self, repo, tag):
        self.asked.append(f"{repo}:{tag}")
        answer = self.tags.get(f"{repo}:{tag}", tool.UnknownTag(f"{repo}:{tag}"))
        if isinstance(answer, Exception):
            raise answer
        return answer


class ImageDigestsTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.root = self.dir.name
        self.addCleanup(self.dir.cleanup)
        self.git("init", "-q")

    def git(self, *args, days_ago=0):
        when = f"{(NOW - timedelta(days=days_ago)).isoformat()}"
        env = {**os.environ, "GIT_AUTHOR_DATE": when, "GIT_COMMITTER_DATE": when, "GIT_AUTHOR_NAME": "t",
               "GIT_AUTHOR_EMAIL": "t@t", "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t@t"}
        subprocess.run(["git", "-C", self.root, *args], check=True, env=env, capture_output=True)

    def put(self, name, text, days_ago=None):
        """Write a file; with days_ago, commit it as of that many days before NOW."""
        path = os.path.join(self.root, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
        if days_ago is not None:
            self.git("add", "-A")
            self.git("commit", "-q", "-m", "c", days_ago=days_ago)
        return path

    def read(self, name):
        with open(os.path.join(self.root, name), encoding="utf-8") as handle:
            return handle.read()

    def run_tool(self, args, registry):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = tool.main(args + ["--root", self.root], registry, NOW)
        return code, out.getvalue()

    def test_current_pin_exits_zero(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        code, out = self.run_tool(["--check"], FakeRegistry({"alpine:3.24": OLD}))
        self.assertEqual((code, out), (0, ""))

    def test_tag_rebuilt_yesterday_but_pin_60_days_old_fails(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n", days_ago=60)
        code, out = self.run_tool(["--check"], FakeRegistry({"alpine:3.24": NEW}))
        self.assertEqual(code, 1)
        self.assertIn("behind: alpine:3.24", out)
        self.assertIn("60 days", out)

    def test_behind_pin_only_3_days_old_passes_with_a_note(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n", days_ago=3)
        code, out = self.run_tool(["--check"], FakeRegistry({"alpine:3.24": NEW}))
        self.assertEqual(code, 0)
        self.assertIn("behind: alpine:3.24", out)
        self.assertIn("3 days", out)

    def test_moving_the_line_does_not_reset_the_pin_age(self):
        self.put("Dockerfile", f"RUN true\nFROM alpine:3.24@sha256:{OLD}\n", days_ago=60)
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\nRUN true\n", days_ago=2)
        self.assertEqual(self.run_tool(["--check"], FakeRegistry({"alpine:3.24": NEW}))[0], 1)

    def test_reformatting_the_file_does_not_reset_the_pin_age(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n", days_ago=60)
        self.put("Dockerfile", f"# base\nFROM    alpine:3.24@sha256:{OLD}   AS base\n", days_ago=1)
        self.assertEqual(self.run_tool(["--check"], FakeRegistry({"alpine:3.24": NEW}))[0], 1)

    def test_a_new_digest_in_the_file_starts_a_new_age(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n", days_ago=90)
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{MID}\n", days_ago=2)
        self.assertEqual(self.run_tool(["--check"], FakeRegistry({"alpine:3.24": NEW}))[0], 0)

    def test_a_pin_with_no_history_is_an_error_never_current(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        code, out = self.run_tool(["--check"], FakeRegistry({"alpine:3.24": NEW}))
        self.assertEqual(code, 4)
        self.assertIn("no git history", out)

    def test_shallow_history_is_an_error(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n", days_ago=60)
        clone = os.path.join(self.root, "..", os.path.basename(self.root) + "-shallow")
        subprocess.run(["git", "clone", "-q", "--depth", "1", "file://" + self.root, clone], check=True, capture_output=True)
        self.addCleanup(shutil.rmtree, clone, True)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = tool.main(["--check", "--root", clone], FakeRegistry({"alpine:3.24": NEW}), NOW)
        self.assertEqual(code, 4)
        self.assertIn("shallow", out.getvalue())

    def test_a_current_pin_needs_no_history(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        self.assertEqual(self.run_tool(["--check"], FakeRegistry({"alpine:3.24": OLD}))[0], 0)

    def test_unreachable_registry_is_its_own_exit_and_never_current(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        code, out = self.run_tool(["--check"], FakeRegistry({"alpine:3.24": tool.Unreachable("HTTP 429 (rate limited)")}))
        self.assertEqual(code, 2)
        self.assertIn("unreachable: alpine:3.24", out)

    def test_unreachable_wins_over_behind(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\nFROM node:20@sha256:{OLD}\n", days_ago=60)
        registry = FakeRegistry({"alpine:3.24": NEW, "node:20": tool.Unreachable("down")})
        self.assertEqual(self.run_tool(["--check"], registry)[0], 2)

    def test_unknown_tag_is_reported(self):
        self.put("Dockerfile", f"FROM alpine:9.9@sha256:{OLD}\n")
        code, out = self.run_tool(["--check"], FakeRegistry({}))
        self.assertEqual(code, 3)
        self.assertIn("unknown tag: alpine:9.9", out)

    def test_hub_mirror_prefix_is_read_and_kept_on_write(self):
        self.put("Dockerfile", f"ARG HUB_MIRROR=\nFROM ${{HUB_MIRROR}}node:24-alpine@sha256:{OLD} AS build\n")
        registry = FakeRegistry({"node:24-alpine": NEW})
        self.assertEqual(self.run_tool(["--write"], registry)[0], 0)
        self.assertEqual(self.read("Dockerfile"),
                         f"ARG HUB_MIRROR=\nFROM ${{HUB_MIRROR}}node:24-alpine@sha256:{NEW} AS build\n")

    def test_write_updates_dockerfile_and_list_together_and_nothing_else(self):
        dockerfile = f"# a comment\nFROM golang:1.27@sha256:{OLD} AS b\nRUN true\nCOPY --from=b /x /x\n"
        listing = f"# list\ngolang:1.27@sha256:{OLD}\npostgres:16@sha256:{OLD}\nnats:2.10\n"
        self.put("Dockerfile", dockerfile)
        self.put("ci/mirror-images.txt", listing)
        code, out = self.run_tool(["--write"], FakeRegistry({"golang:1.27": NEW, "postgres:16": NEW}))
        self.assertEqual(code, 0)
        self.assertEqual(self.read("Dockerfile"), dockerfile.replace(OLD, NEW))
        self.assertEqual(self.read("ci/mirror-images.txt"),
                         listing.replace(f"golang:1.27@sha256:{OLD}", f"golang:1.27@sha256:{NEW}"))
        self.assertIn("Mirror images workflow", out)

    def test_write_updates_a_go_file_that_shares_the_pin(self):
        self.put("Dockerfile", f"FROM nginx:1.29-alpine@sha256:{OLD}\n")
        self.put("ci/mirror-images.txt", f"nginx:1.29-alpine@sha256:{OLD}\n")
        go = f'const Nginx = "nginx:1.29-alpine@sha256:{OLD}"\n'
        self.put("server/testimages.go", go)
        self.put("deploy/c.yaml", f"image: ghcr.io/excalibase/mirror/nginx:1.29-alpine@sha256:{OLD}\n")
        code, out = self.run_tool(["--write"], FakeRegistry({"nginx:1.29-alpine": NEW}))
        self.assertEqual(code, 0)
        self.assertEqual(self.read("server/testimages.go"), go.replace(OLD, NEW))
        self.assertIn(NEW, self.read("deploy/c.yaml"))
        self.assertIn("server/testimages.go", out)

    def test_write_leaves_other_images_and_longer_names_and_its_own_tests_alone(self):
        self.put("Dockerfile", f"FROM nginx:1.29-alpine@sha256:{OLD}\n")
        keep = (f"my-nginx:1.29-alpine@sha256:{OLD}\nfoo/nginx:1.29-alpine@sha256:{OLD}\n"
                f"redis:7@sha256:{OLD}\nnginx:1.29-alpine-slim@sha256:{OLD}\nnginx:1.29-alpine@sha256:{OLD}0\n")
        self.put("other.go", keep)
        self.put("scripts/image_digests_test.py", f'"nginx:1.29-alpine@sha256:{OLD}"\n')
        self.run_tool(["--write"], FakeRegistry({"nginx:1.29-alpine": NEW}))
        self.assertEqual(self.read("other.go"), keep)
        self.assertIn(OLD, self.read("scripts/image_digests_test.py"))
        self.assertIn(NEW, self.read("Dockerfile"))

    def test_write_refuses_when_the_dockerfile_and_the_list_disagree(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        self.put("ci/mirror-images.txt", f"alpine:3.24@sha256:{MID}\n")
        code, out = self.run_tool(["--write"], FakeRegistry({"alpine:3.24": NEW}))
        self.assertEqual(code, 5)
        self.assertIn("Dockerfile", out)
        self.assertIn("mirror-images.txt", out)
        self.assertIn(OLD, self.read("Dockerfile"))
        self.assertIn(MID, self.read("ci/mirror-images.txt"))

    def test_write_ignores_the_grace_period(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        self.run_tool(["--write"], FakeRegistry({"alpine:3.24": NEW}))
        self.assertIn(NEW, self.read("Dockerfile"))

    def test_write_with_an_unreachable_registry_changes_nothing(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        code, _ = self.run_tool(["--write"], FakeRegistry({"alpine:3.24": tool.Unreachable("down")}))
        self.assertEqual(code, 2)
        self.assertIn(OLD, self.read("Dockerfile"))

    def test_two_files_sharing_an_image_ask_once_and_both_change(self):
        self.put("a/Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        self.put("b/Dockerfile", f"FROM ${{HUB_MIRROR}}alpine:3.24@sha256:{OLD}\n")
        registry = FakeRegistry({"alpine:3.24": NEW})
        self.run_tool(["--write"], registry)
        self.assertEqual(registry.asked, ["alpine:3.24"])
        self.assertIn(NEW, self.read("a/Dockerfile"))
        self.assertIn(NEW, self.read("b/Dockerfile"))

    def test_a_stage_name_and_an_unpinned_from_are_not_images(self):
        self.put("Dockerfile", f"FROM alpine:3.24@sha256:{OLD} AS runtime\nFROM runtime AS final\nFROM scratch\n"
                               "COPY --from=runtime /a /a\nFROM busybox:1\n")
        registry = FakeRegistry({"alpine:3.24": OLD})
        self.assertEqual(self.run_tool(["--check"], registry)[0], 0)
        self.assertEqual(registry.asked, ["alpine:3.24"])

    def test_copy_from_image_and_a_registry_host_are_read(self):
        self.put("Dockerfile", f"FROM x AS x\nCOPY --from=gcr.io/distroless/static:nonroot@sha256:{OLD} /a /a\n", days_ago=60)
        registry = FakeRegistry({"gcr.io/distroless/static:nonroot": NEW})
        self.assertEqual(self.run_tool(["--check"], registry)[0], 1)

    def test_testdata_and_node_modules_are_skipped(self):
        self.put("testdata/Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        self.put("node_modules/x/Dockerfile", f"FROM alpine:3.24@sha256:{OLD}\n")
        registry = FakeRegistry({})
        self.assertEqual(self.run_tool(["--check"], registry)[0], 0)
        self.assertEqual(registry.asked, [])

    def test_locate(self):
        self.assertEqual(tool.locate("node"), ("registry-1.docker.io", "library/node"))
        self.assertEqual(tool.locate("denoland/deno"), ("registry-1.docker.io", "denoland/deno"))
        self.assertEqual(tool.locate("gcr.io/distroless/static"), ("gcr.io", "distroless/static"))
        self.assertEqual(tool.locate("docker.io/library/alpine"), ("registry-1.docker.io", "alpine"))


if __name__ == "__main__":
    unittest.main()
