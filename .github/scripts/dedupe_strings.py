#!/usr/bin/env python3
"""Drop duplicate <string> keys introduced by an upstream merge.

Upstream Nagram renamed its catalogue (strings_neko.xml -> strings_nekox.xml)
and ships both for a while.  Android's resource merger rejects two files in the
same values folder that define the same key, so every key that already exists
in a file MsnGram shipped is stripped from the newly imported files.  Files
that MsnGram already had are never modified, so our translations win.
"""
import re
import subprocess
import sys
from pathlib import Path

BASE = sys.argv[1]
ROOT = "TMessagesProj/src/main/res/"
STRING_RE = re.compile(r'<string\s+name="([^"]+)"', re.S)


def tree_paths(rev):
    out = subprocess.check_output(["git", "ls-tree", "-r", "--name-only", rev])
    return out.decode().splitlines()


def blob(rev, path):
    return subprocess.check_output(["git", "show", f"{rev}:{path}"]).decode("utf-8", "replace")


def block_re(name):
    return re.compile(r'\n?[ \t]*<string\s+name="%s".*?</string>' % re.escape(name), re.S)


def main():
    ours = [p for p in tree_paths(BASE) if p.startswith(ROOT) and "/values" in p]
    ours_by_dir = {}
    for p in ours:
        d = p.rsplit("/", 1)[0]
        ours_by_dir.setdefault(d, []).append(p)

    known_keys = {}
    for d, paths in ours_by_dir.items():
        keys = set()
        for p in paths:
            if not p.endswith(".xml"):
                continue
            keys |= set(STRING_RE.findall(blob(BASE, p)))
        known_keys[d] = keys

    now = [p for p in tree_paths("HEAD") if p.startswith(ROOT) and "/values" in p]
    ours_set = set(ours)
    stripped = 0
    for p in sorted(now):
        if p in ours_set or not p.endswith(".xml"):
            continue
        d = p.rsplit("/", 1)[0]
        text = blob("HEAD", p)
        keys_here = STRING_RE.findall(text)
        drop = [k for k in keys_here if k in known_keys.get(d, set())]
        # duplicates between two newly imported catalogues: keep the first file
        new_text = text
        for k in drop:
            new_text = block_re(k).sub("", new_text, count=1)
            stripped += 1
        if new_text != text:
            Path(p).write_text(new_text, encoding="utf-8")
            known_keys.setdefault(d, set()).update(k for k in keys_here if k not in drop)
        else:
            known_keys.setdefault(d, set()).update(keys_here)
    print(f"stripped {stripped} duplicate string keys from imported catalogues")


if __name__ == "__main__":
    main()
