"""Scratch-fixture tests for rescue.py. Run: python3 -I -B tools/record-rescue/test_rescue.py"""
import importlib.util
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("rescue", Path(__file__).with_name("rescue.py"))
rescue = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rescue)


def snapshot(base):
    return {p.relative_to(base).as_posix(): p.read_bytes() for p in Path(base).rglob("*") if p.is_file()}


class RescueTest(unittest.TestCase):
    """Same shape as the real tree: <root>/development beside <root>/.claude/worktrees/<name>."""

    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root)
        self.dev = self.root / "development"
        self.a = self.root / ".claude/worktrees/wt-a"
        self.b = self.root / ".claude/worktrees/wt-b"
        for d in (self.dev, self.a, self.b):
            d.mkdir(parents=True)

    def put(self, tree, rel, text):
        p = tree / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(text)
        return p

    def run_tool(self, *args):
        return rescue.main(["--root", str(self.root), *args])

    def standard(self):
        self.put(self.a, "docs/superpowers/specs/new.md", "new")
        self.put(self.a, "docs/superpowers/specs/same.md", "same")
        self.put(self.dev, "docs/superpowers/specs/same.md", "same")
        # same size, different bytes: a size comparison would call these equal
        self.put(self.a, "docs/superpowers/BACKLOG.md", "AAAA")
        self.put(self.dev, "docs/superpowers/BACKLOG.md", "DDDD")
        self.put(self.a, "captures/item/deep/er/shot.png", "png")
        self.put(self.a, ".superpowers/sdd/plan/task-1-report.md", "report")

    def copies(self, rel_dir):
        return sorted(p.name for p in (self.dev / rel_dir).glob("*.from-*"))

    def test_dry_run_writes_nothing(self):
        self.standard()
        before = snapshot(self.root)
        self.assertEqual(0, self.run_tool())
        self.assertEqual(before, snapshot(self.root))

    def test_apply_preserves_paths_and_never_overwrites(self):
        self.standard()
        sources = snapshot(self.a)
        self.assertEqual(0, self.run_tool("--apply"))
        got = snapshot(self.dev)
        self.assertEqual(b"new", got["docs/superpowers/specs/new.md"])
        self.assertEqual(b"png", got["captures/item/deep/er/shot.png"])
        self.assertEqual(b"report", got[".superpowers/sdd/plan/task-1-report.md"])
        self.assertEqual(b"DDDD", got["docs/superpowers/BACKLOG.md"])
        [copy] = self.copies("docs/superpowers")
        self.assertRegex(copy, r"^BACKLOG\.from-wt-a\.[0-9a-f]{12}\.md$")
        self.assertEqual(b"AAAA", got["docs/superpowers/" + copy])
        self.assertEqual(6, len(got))
        self.assertEqual(sources, snapshot(self.a))

    def test_second_run_copies_nothing(self):
        self.standard()
        self.run_tool("--apply")
        before = snapshot(self.dev)
        self.assertEqual(0, self.run_tool("--apply"))
        self.assertEqual(before, snapshot(self.dev))

    def test_two_worktrees_with_different_bytes_at_one_new_path_both_land(self):
        self.put(self.a, "docs/superpowers/plans/p.md", "from a")
        self.put(self.b, "docs/superpowers/plans/p.md", "from b")
        self.assertEqual(0, self.run_tool("--apply"))
        got = sorted(snapshot(self.dev).values())
        self.assertEqual([b"from a", b"from b"], got)

    def test_two_worktrees_with_the_same_new_file_copy_it_once(self):
        self.put(self.a, "docs/superpowers/plans/p.md", "one")
        self.put(self.b, "docs/superpowers/plans/p.md", "one")
        self.assertEqual(0, self.run_tool("--apply"))
        self.assertEqual({"docs/superpowers/plans/p.md": b"one"}, snapshot(self.dev))

    def test_names_differing_only_in_case_do_not_clobber(self):
        self.put(self.dev, "docs/superpowers/Note.md", "old")
        self.put(self.a, "docs/superpowers/note.md", "newer")
        self.assertEqual(0, self.run_tool("--apply"))
        self.assertEqual([b"newer", b"old"], sorted(snapshot(self.dev).values()))

    def test_worktree_option_limits_the_sources(self):
        self.put(self.a, "docs/superpowers/a.md", "a")
        self.put(self.b, "docs/superpowers/b.md", "b")
        self.assertEqual(0, self.run_tool("--apply", "--worktree", "wt-b"))
        self.assertEqual({"docs/superpowers/b.md": b"b"}, snapshot(self.dev))

    def test_unknown_worktree_fails(self):
        self.assertNotEqual(0, self.run_tool("--worktree", "nope"))

    def test_no_worktrees_at_all_fails(self):
        shutil.rmtree(self.root / ".claude")
        self.assertNotEqual(0, self.run_tool())

    def test_a_copy_that_does_not_land_intact_fails(self):
        self.put(self.a, "docs/superpowers/a.md", "full content")
        real = rescue.copy_bytes
        rescue.copy_bytes = lambda src, out: out.write(b"full")
        self.addCleanup(setattr, rescue, "copy_bytes", real)
        self.assertNotEqual(0, self.run_tool("--apply"))
        self.assertEqual({}, snapshot(self.dev))

    def test_a_file_that_changes_after_copying_fails(self):
        self.put(self.a, "docs/superpowers/a.md", "one")
        real = rescue.publish

        def publish_then_corrupt(src, dst, sha):
            real(src, dst, sha)
            dst.write_text("corrupted")

        rescue.publish = publish_then_corrupt
        self.addCleanup(setattr, rescue, "publish", real)
        self.assertNotEqual(0, self.run_tool("--apply"))

    def test_publish_refuses_to_overwrite(self):
        src = self.put(self.a, "docs/superpowers/a.md", "mine")
        dst = self.put(self.dev, "docs/superpowers/a.md", "theirs")
        with self.assertRaises(rescue.RescueError):
            rescue.publish(src, dst, rescue.digest(src))
        self.assertEqual("theirs", dst.read_text())
        self.assertEqual(["a.md"], os.listdir(dst.parent))

    def test_symlink_fails_and_nothing_is_copied(self):
        self.put(self.a, "docs/superpowers/a.md", "a")
        os.symlink("a.md", self.a / "docs/superpowers/link.md")
        self.assertNotEqual(0, self.run_tool("--apply"))
        self.assertEqual({}, snapshot(self.dev))

    def test_symlinked_tree_root_fails(self):
        self.put(self.b, "elsewhere/x.md", "x")
        (self.a / "docs").mkdir()
        os.symlink(self.b / "elsewhere", self.a / "docs/superpowers")
        self.assertNotEqual(0, self.run_tool("--apply"))
        self.assertEqual({}, snapshot(self.dev))

    def test_file_where_a_directory_is_needed_fails_before_any_copy(self):
        self.put(self.a, "docs/superpowers/0-first.md", "first")
        self.put(self.a, "docs/superpowers/x/y.md", "y")
        self.put(self.dev, "docs/superpowers/x", "a file")
        self.assertNotEqual(0, self.run_tool("--apply"))
        self.assertEqual({"docs/superpowers/x": b"a file"}, snapshot(self.dev))

    def test_unreadable_directory_fails(self):
        self.put(self.a, "docs/superpowers/locked/a.md", "a")
        locked = self.a / "docs/superpowers/locked"
        locked.chmod(0)
        self.addCleanup(locked.chmod, 0o755)
        self.assertNotEqual(0, self.run_tool("--apply"))

    def test_git_worktree_outside_the_usual_folder_is_found(self):
        env = {**os.environ, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}
        git = ["git", "-C", str(self.dev), "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        for args in (["init", "-q"], ["commit", "-q", "--allow-empty", "-m", "i"],
                     ["worktree", "add", "-q", str(self.root / "far/wt-far")]):
            subprocess.run(git + args, check=True, env=env)
        self.put(self.root / "far/wt-far", "docs/superpowers/far.md", "far")
        self.assertEqual(0, self.run_tool("--apply"))
        self.assertEqual(b"far", (self.dev / "docs/superpowers/far.md").read_bytes())

    def test_finder_metadata_is_not_copied(self):
        self.put(self.a, "captures/.DS_Store", "x")
        self.assertEqual(0, self.run_tool("--apply"))
        self.assertEqual({}, snapshot(self.dev))

    def test_manifest_lists_every_source_file(self):
        self.standard()
        out = self.root / "manifest.tsv"
        self.run_tool("--manifest", str(out))
        rows = [line.split("\t") for line in out.read_text().splitlines()[1:]]
        self.assertEqual(
            {"new.md": "COPY", "same.md": "SAME", "BACKLOG.md": "COPY-BESIDE",
             "shot.png": "COPY", "task-1-report.md": "COPY"},
            {Path(r[2]).name: r[0] for r in rows},
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
