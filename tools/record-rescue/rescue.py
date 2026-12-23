"""Copy untracked task records out of worktrees into the long-lived checkout, and verify them.

    python3 -I -B tools/record-rescue/rescue.py --root <bare repo dir>            # dry run
    python3 -I -B tools/record-rescue/rescue.py --root <bare repo dir> --apply
    ... --worktree <name>      only that worktree (run this before merging its branch)
    ... --manifest <file.tsv>  write one row per source file

Never overwrites and never deletes. A file whose path already holds different bytes is copied
beside it as <name>.from-<worktree>.<sha12><ext>. Paths are compared ignoring case and Unicode
form, as the macOS filesystem does. Exits non-zero unless every source file is verified, by
SHA-256, to be in the destination (after --apply), or could be planned (dry run).
"""
import argparse
import collections
import hashlib
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unicodedata
from pathlib import Path

# The prose rule names docs/superpowers; records also start life in the other two.
TREES = ("docs/superpowers", "captures", ".superpowers")
IGNORED = {".DS_Store"}


class RescueError(Exception):
    pass


def digest(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def key(rel):
    return unicodedata.normalize("NFC", rel).casefold()


def files_under(base):
    """Relative paths of every record file in one checkout. Raises on anything it cannot copy."""

    def fail(error):
        raise error

    for tree in TREES:
        parts = Path(tree).parts
        for i in range(1, len(parts) + 1):
            if base.joinpath(*parts[:i]).is_symlink():
                raise RescueError(f"symlink: {base.joinpath(*parts[:i])}")
        top = base / tree
        if not top.exists():
            continue
        if not top.is_dir():
            raise RescueError(f"not a directory: {top}")
        for folder, dirs, names in os.walk(top, onerror=fail):
            for name in sorted(dirs + names):
                path = Path(folder, name)
                mode = path.lstat().st_mode
                if stat.S_ISDIR(mode):
                    continue
                if not stat.S_ISREG(mode):
                    raise RescueError(f"not a regular file: {path}")
                rel = path.relative_to(base).as_posix()
                if "\t" in rel or "\n" in rel:
                    raise RescueError(f"tab or newline in a file name: {str(path)!r}")
                yield rel


def worktrees(root, dest):
    """{name: path} of every checkout other than the destination."""
    found = [p for p in (root / ".claude/worktrees").glob("*") if p.is_dir()]
    found += [root / "main"] if (root / "main").is_dir() else []
    if (dest / ".git").exists():
        listing = subprocess.run(
            ["git", "-C", str(dest), "worktree", "list", "--porcelain"],
            check=True, capture_output=True, text=True,
        ).stdout
        for block in listing.strip().split("\n\n"):
            lines = block.split("\n")
            path = Path(lines[0].removeprefix("worktree "))
            if "bare" not in lines and path.is_dir():
                found.append(path)
    named = {}
    for path in sorted({p.resolve() for p in found} - {dest.resolve()}):
        if path.name in named:
            raise RescueError(f"two worktrees are both called {path.name}")
        named[path.name] = path
    return named


def plan(sources, dest):
    """One row per source file: (action, worktree, relpath, dest relpath, size, sha256)."""
    held = {key(rel): digest(dest / rel) for rel in files_under(dest)} if dest.exists() else {}
    folders = {key(p.as_posix()) for rel in held for p in Path(rel).parents}
    rows = []
    for name, base in sources.items():
        for rel in sorted(files_under(base)):
            size = (base / rel).stat().st_size
            sha = digest(base / rel)
            if Path(rel).name in IGNORED:
                rows.append(("IGNORED", name, rel, "", size, sha))
                continue
            action, target = "COPY", rel
            if key(rel) in held:
                if held[key(rel)] == sha:
                    rows.append(("SAME", name, rel, rel, size, sha))
                    continue
                p = Path(rel)
                action = "COPY-BESIDE"
                target = p.with_name(f"{p.stem}.from-{name}.{sha[:12]}{p.suffix}").as_posix()
                if key(target) in held:
                    if held[key(target)] != sha:
                        raise RescueError(f"{target} exists with other content")
                    rows.append(("SAME", name, rel, target, size, sha))
                    continue
            parents = {key(p.as_posix()) for p in Path(target).parents}
            if parents & held.keys() or key(target) in folders:
                raise RescueError(f"file and directory clash at {target}")
            held[key(target)] = sha
            folders |= parents
            rows.append((action, name, rel, target, size, sha))
    return rows


def copy_bytes(src, out):
    with open(src, "rb") as f:
        shutil.copyfileobj(f, out)


def publish(src, dst, sha):
    """Put src at dst, atomically and only if dst does not exist."""
    dst.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=dst.parent, prefix=".rescue-")
    try:
        with os.fdopen(fd, "wb") as out:
            copy_bytes(src, out)
            out.flush()
            os.fsync(out.fileno())
        if digest(tmp) != sha:
            raise RescueError(f"copy of {src} does not match it")
        shutil.copystat(src, tmp)
        try:
            os.link(tmp, dst)  # unlike rename, fails if dst exists
        except FileExistsError:
            raise RescueError(f"refusing to overwrite {dst}") from None
    finally:
        os.unlink(tmp)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--dest", type=Path, help="default: <root>/development")
    parser.add_argument("--worktree", action="append", help="repeatable; default: all")
    parser.add_argument("--manifest", type=Path)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args(argv)
    root = args.root.resolve()
    dest = (args.dest or root / "development").resolve()

    try:
        if not dest.is_dir():
            raise RescueError(f"no destination: {dest}")
        sources = worktrees(root, dest)
        if args.worktree:
            unknown = set(args.worktree) - sources.keys()
            if unknown:
                raise RescueError(f"unknown worktree: {', '.join(sorted(unknown))}")
            sources = {n: p for n, p in sources.items() if n in args.worktree}
        if not sources:
            raise RescueError(f"no worktrees under {root}")
        rows = plan(sources, dest)
        if args.manifest:
            header = "action\tworktree\trelpath\tdest\tbytes\tsha256\n"
            args.manifest.write_text(header + "".join("\t".join(map(str, r)) + "\n" for r in rows))
        counts = collections.Counter(r[0] for r in rows)
        print(f"{len(sources)} worktrees, {len(rows)} files: {dict(counts)}")
        if not args.apply:
            print("dry run: nothing copied")
            return 0
        for action, name, rel, target, _, sha in rows:
            if action.startswith("COPY"):
                publish(sources[name] / rel, dest / target, sha)
        bad = []
        for action, name, rel, target, _, sha in rows:
            if action != "IGNORED" and not (digest(dest / target) == sha == digest(sources[name] / rel)):
                bad.append(f"{name}: {rel} -> {target}")
        if bad:
            raise RescueError("not verified:\n  " + "\n  ".join(bad))
        print(f"verified: {sum(counts.values()) - counts['IGNORED']} source files are in {dest}")
        return 0
    except (RescueError, OSError, subprocess.CalledProcessError) as error:
        print(f"FAILED: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
