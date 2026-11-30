import os
import subprocess
import tempfile
import unittest

import java_rules
import newcov


def git(cwd, *args):
    subprocess.run(["git", *args], cwd=cwd, check=True, capture_output=True,
                   env={**os.environ, "GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@t", "GIT_COMMITTER_NAME": "t",
                        "GIT_COMMITTER_EMAIL": "t@t"})


def write(root, name, text):
    with open(os.path.join(root, name), "w", encoding="utf-8") as handle:
        handle.write(text)


class BranchBehindMain(unittest.TestCase):
    """main moved on after the branch was cut: only the branch's own lines count as changed."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        root = self.dir.name
        git(root, "init", "-q", "-b", "main")
        write(root, "A.java", "class A {\n}\n")
        write(root, "M.java", "class M {\n  int old;\n}\n")
        git(root, "add", "-A")
        git(root, "commit", "-q", "-m", "base")
        git(root, "checkout", "-q", "-b", "feature")
        write(root, "A.java", "class A {\n  int x;\n}\n")
        git(root, "commit", "-qam", "branch change")
        git(root, "checkout", "-q", "main")
        write(root, "M.java", "class M {\n  int y;\n}\n")
        git(root, "commit", "-qam", "main moves on")
        git(root, "checkout", "-q", "feature")
        self.cwd = os.getcwd()
        os.chdir(root)

    def tearDown(self):
        os.chdir(self.cwd)
        self.dir.cleanup()

    def test_java_rules_ignores_what_main_changed(self):
        self.assertEqual(java_rules.changed_lines("main"), {"A.java": {2}})

    def test_newcov_ignores_what_main_changed(self):
        self.assertEqual(newcov.parse_diff(newcov.diff_text("main")), {"A.java": {2}})


if __name__ == "__main__":
    unittest.main()
