import importlib.util
import pathlib
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("unpinned", pathlib.Path(__file__).parent / "unpinned_images.py")
unpinned = importlib.util.module_from_spec(spec)
spec.loader.exec_module(unpinned)

DIGEST = "@sha256:" + "ab" * 32


def found(name, text):
    with tempfile.TemporaryDirectory() as directory:
        path = pathlib.Path(directory) / name
        path.write_text(text)
        return [ref for _, _, ref, _ in unpinned.findings([str(path)])]


class UnpinnedImages(unittest.TestCase):
    def test_refused(self):
        cases = {
            "latest": ("c.yaml", "    image: nginx:latest"),
            "no tag": ("c.yaml", "    image: nginx"),
            "third party tag only": ("c.yaml", "    image: grafana/loki:3.7.8"),
            "first party floating minor": ("c.yaml", "    image: excalibase/studio:1.9"),
            "first party latest": ("c.yaml", "    image: docker.io/excalibase/studio:latest"),
            "list item": ("c.yaml", "      - image: nginx:1.29"),
            "quoted": ("c.yaml", '    image: "nginx:latest"'),
            "env key": ("c.yaml", "      TOOLS_IMAGE: alpine:3.20"),
            "dockerfile": ("Dockerfile", "FROM alpine:3.20"),
            "dockerfile with a flag": ("Dockerfile", "FROM --platform=linux/amd64 alpine:3.20"),
            "dockerfile behind a mirror variable": ("Dockerfile", "FROM ${HUB_MIRROR}alpine:3.20"),
            "docker run": ("x.sh", "docker run --rm alpine:3.20 true"),
            "default names an unpinned image": ("c.yaml", "    image: ${ENGINE_IMAGE:-excalibase/excalibase-graphql:main}"),
            "default beside a mirror prefix": ("Dockerfile", "FROM ${HUB_MIRROR:-}alpine:3.20"),
            "short digest": ("c.yaml", "    image: nginx@sha256:aa"),
        }
        for name, (file, text) in cases.items():
            with self.subTest(name):
                self.assertTrue(found(file, text), text)

    def test_allowed(self):
        cases = {
            "digest": ("c.yaml", "    image: nginx:1.29" + DIGEST),
            "digest only": ("c.yaml", "    image: nginx" + DIGEST),
            "first party exact version": ("c.yaml", "    image: excalibase/studio:1.9.0"),
            "first party prerelease": ("c.yaml", "    image: docker.io/excalibase/studio:1.9.0-rc.1"),
            "first party trunk build": ("c.yaml", "    image: excalibase/studio:main-0123abc"),
            "first party release build": ("c.yaml", "    image: excalibase/studio:release-1.9-0123abc"),
            "template": ("c.yaml", "    image: {{ .Values.image }}"),
            "variable": ("c.yaml", "    image: ${IMAGE}"),
            "variable whose default is pinned": ("c.yaml", "    image: ${IMAGE:-nginx:1.29" + DIGEST + "}"),
            "release tag default": ("c.yaml", "    image: docker.io/excalibase/studio:${TAG:-1.9.0}"),
            "scratch": ("Dockerfile", "FROM scratch"),
            "earlier stage": ("Dockerfile", "FROM alpine" + DIGEST + " AS base\nFROM base"),
            "yaml anchor": ("c.yaml", "x-image: &a docker.io/x/y:1" + DIGEST + "\nsvc:\n  image: *a"),
            "comment": ("c.yaml", "    # image: nginx:latest"),
            "repository name in an env value": ("c.yaml", "      DOCKER_IMAGE: excalibase/provisioning"),
            "sql FROM in a script": ("x.sh", "psql -c 'SELECT 1 FROM pg_class'"),
            "a path": ("x.sh", "tar -cf /work/out/image.tar x"),
        }
        for name, (file, text) in cases.items():
            with self.subTest(name):
                self.assertEqual(found(file, text), [])

    def test_baseline_only_shrinks(self):
        with tempfile.TemporaryDirectory() as directory:
            source = pathlib.Path(directory) / "c.yaml"
            source.write_text("    image: nginx:latest\n")
            baseline = pathlib.Path(directory) / "baseline.txt"
            baseline.write_text(f"{source}\tnginx:latest\n")
            self.assertEqual(unpinned.main(["--baseline", str(baseline), str(source)]), 0)
            source.write_text("    image: nginx:latest\n    image: redis:latest\n")
            self.assertEqual(unpinned.main(["--baseline", str(baseline), str(source)]), 1)
            source.write_text("    image: nginx" + DIGEST + "\n")
            self.assertEqual(unpinned.main(["--baseline", str(baseline), str(source)]), 1)


if __name__ == "__main__":
    unittest.main()
