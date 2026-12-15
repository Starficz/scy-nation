"""Packs Scy Nation for release: release/ScyNation.zip, with a ScyNation/ folder at its root.
The zip name has no version: SCY.version's directDownloadURL is
releases/latest/download/ScyNation.zip, so every release uploads an asset of that name
(and is not marked as a GitHub prerelease, which "latest" skips).

    python release.py
    python release.py --ci

What goes in is the mod a player installs, nothing else: mod_info.json, SCY.version,
README.md, changelog.md, icon.ico, data/, graphics/, jars/, sounds/, and src/.
Left out: .idea/, .github/, out/, native-smoke/, AGENTS.md, ScyNation.iml, and release.py.

Stops when a source file is newer than jars/SCY_code.jar: rebuild the jar first.
"""
import json
import os
import re
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
MOD_FOLDER = "ScyNation"
FILES = ["mod_info.json", "SCY.version", "README.md", "changelog.md", "icon.ico"]
FOLDERS = ["data", "graphics", "jars", "sounds", "src"]
SKIP_DIRS = {"__pycache__", ".idea", "DO_NOT_USE"}
SKIP_NAMES = {"banner.png"}
SKIP_SUFFIXES = (".tmp", ".pyc", ".iml", ".psd", ".ai", ".afphoto", ".flac")
JAR = os.path.join(ROOT, "jars", "SCY_code.jar")


def fail(msg):
    print("RELEASE_FAILED: " + msg, file=sys.stderr)
    sys.exit(1)


def load_json(path):
    with open(path, encoding="utf-8") as f:
        text = "\n".join(l for l in f.read().splitlines() if not l.lstrip().startswith("#"))
    text = re.sub(r",(\s*[}\]])", r"\1", text)
    return json.loads(text)


def version():
    v = load_json(os.path.join(ROOT, "mod_info.json"))["version"]
    if isinstance(v, dict):
        return f"{v['major']}.{v['minor']}.{v['patch']}"
    return str(v)


def walk(folder):
    for dirpath, dirnames, filenames in os.walk(os.path.join(ROOT, folder)):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
        for name in sorted(filenames):
            if name in SKIP_NAMES:
                continue
            if not name.lower().endswith(SKIP_SUFFIXES):
                yield os.path.join(dirpath, name)


def check_jar_fresh(ci=False):
    if not os.path.isfile(JAR):
        fail("jars/SCY_code.jar is missing: rebuild the jar first")
    if ci:
        jar_commit = subprocess.check_output(
            ["git", "log", "-1", "--format=%H", "--", "jars/SCY_code.jar"], cwd=ROOT, text=True
        ).strip()
        src_commit = subprocess.check_output(
            ["git", "log", "-1", "--format=%H", "--", "src"], cwd=ROOT, text=True
        ).strip()
        if not jar_commit:
            fail("jars/SCY_code.jar has no git history")
        if src_commit and subprocess.call(
            ["git", "merge-base", "--is-ancestor", src_commit, jar_commit], cwd=ROOT
        ) != 0:
            fail(
                "src/ was changed in a newer commit (%s) than jars/SCY_code.jar (%s): rebuild the jar"
                % (src_commit[:7], jar_commit[:7])
            )
        return
    built = os.path.getmtime(JAR)
    newer = [p for p in walk("src") if p.endswith((".kt", ".java")) and os.path.getmtime(p) > built]
    if newer:
        fail(
            "%d source file(s) changed after jars/SCY_code.jar was built, e.g. %s: rebuild the jar"
            % (len(newer), os.path.relpath(newer[0], ROOT))
        )


def main():
    ci = "--ci" in sys.argv[1:]
    check_jar_fresh(ci=ci)
    entries = [os.path.join(ROOT, f) for f in FILES]
    for f in entries:
        if not os.path.isfile(f):
            fail("missing " + os.path.relpath(f, ROOT))
    for folder in FOLDERS:
        entries.extend(walk(folder))

    out_dir = os.path.join(ROOT, "release")
    os.makedirs(out_dir, exist_ok=True)
    out = os.path.join(out_dir, MOD_FOLDER + ".zip")
    tmp = out + ".tmp"
    with zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as z:
        for path in entries:
            name = MOD_FOLDER + "/" + os.path.relpath(path, ROOT).replace(os.sep, "/")
            z.write(path, name)
    os.replace(tmp, out)
    print(
        "%s (%s): %d files (%d KB)"
        % (out, version(), len(entries), os.path.getsize(out) // 1024)
    )


if __name__ == "__main__":
    main()
