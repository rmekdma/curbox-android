"""Moves `ARB:NNN` style code line references from an old commit's numbering to HEAD's.

Usage: python remap_lines.py <old-commit> [--write] [--dir DIR]
Dry run by default: prints `file: old -> new  <text of the target line>` for every moved reference.
A reference whose line was changed or deleted between the commits is flagged, never guessed. With
--write the moved references are saved and flagged ones stay as they are. Exit 1 if any is flagged:
those lines need a human (and a re-read of the code, since the model may be about it).
Line endings are preserved. Sections that cite a pinned commit are skipped (PINNED_HEADINGS).
DIR holds the files to rewrite (default: this folder).
"""
import difflib
import re
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
TARGET_FILES = ["SettingsOwner.tla", "GuardianDismissal.tla", "GuardianConfirmation.tla", "SKILL.md"]
# SKILL.md sections whose line numbers belong to the commit they name, not to the sync commit.
PINNED_HEADINGS = ("## 실행", "## sync commit", "## 폐기한", "## `results", "## 위치", "### GuardianDismissal sync")
SOURCES = {"ARB": "AppRuleBlocker.kt", "SDW": "SerializedDecisionWorker.kt",
           "GAA": "GuardianApprovalActivity.kt", "GAC": "GuardianApprovalCoordinator.kt",
           "WF": "GuardianApprovalOfferLaunchWorkflow.kt"}
# A prefix switches the file a following bare number refers to. Only SOURCES are remapped.
TOKEN = re.compile(
    r"(?P<pre>[A-Z][A-Za-z]*(?:\.kt)?)(?=:)"
    r"|(?<![\w`.\-])(?P<a>\d{3,4})(?:-(?P<b>\d{2,4}))?(?![A-Za-z0-9_`]|\.\d|-\d)")
REFS = [0]  # references seen, so a "0 moved" can be told from "found nothing"
PINNED_REF = re.compile(r"`[0-9a-f]{7,10}` [A-Z]+:$")  # e.g. "`2d8ff508` ARB:" cites that commit


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, check=True, cwd=HERE).stdout.decode("utf-8")


def lines_of(commit, path):
    return git("show", f"{commit}:{path}").replace("\r\n", "\n").split("\n")


def line_maps(old):
    maps = {}
    for key, name in SOURCES.items():
        path = next(p for p in git("ls-files", "--full-name", ":/app/src/main").splitlines() if p.endswith("/" + name))
        o, n = lines_of(old, path), lines_of("HEAD", path)
        m = {}
        for tag, a, b, c, _ in difflib.SequenceMatcher(None, o, n, autojunk=False).get_opcodes():
            if tag == "equal":
                m.update({a + i + 1: c + i + 1 for i in range(b - a)})
        maps[key] = (m, o, n)
    return maps


def remap(text, maps, name, moved, flagged, sourced=False):
    """sourced: bare numbers count as ARB references (true in prose that cites AppRuleBlocker.kt)."""
    cur = "ARB" if sourced else None
    out, last, seen = [], 0, 0
    for m in TOKEN.finditer(text):
        if re.search(r"\r?\n\r?\n", text[seen:m.start()]):  # a paragraph break ends the prefix
            cur = "ARB" if sourced else None
        seen = m.end()
        if m["pre"]:
            cur = m["pre"].removesuffix(".kt")
            continue
        if cur not in maps or PINNED_REF.search(text[:m.start()]):
            continue
        mp, o, n = maps[cur]

        def move(x):
            if x in mp:
                if mp[x] != x:
                    moved.append((name, cur, x, mp[x], n[mp[x] - 1].strip()[:70]))
                return str(mp[x])
            flagged.append((name, cur, x, o[x - 1].strip()[:70] if x <= len(o) else "(past end)"))
            return str(x)

        if int(m["a"]) > len(o):
            continue  # not a line number of this file
        REFS[0] += 1
        ends = [int(m["a"])] + ([int(m["b"])] if m["b"] else [])
        if any(x not in mp for x in ends):  # a half-moved range would be wrong, so leave all of it
            for x in ends:
                if x not in mp:
                    move(x)  # records the flag
            continue
        new = "-".join(move(x) for x in ends)
        out.append(text[last:m.start()] + new)
        last = m.end()
    return "".join(out) + text[last:]


def main():
    args = sys.argv[1:]
    write = "--write" in args
    folder = HERE
    if "--dir" in args:
        i = args.index("--dir")
        folder = Path(args[i + 1])
        del args[i:i + 2]
    args = [a for a in args if a != "--write"]
    if len(args) != 1:
        sys.exit(__doc__)
    maps = line_maps(args[0])
    moved, flagged = [], []
    for name in TARGET_FILES:
        path = folder / name
        if not path.exists():
            continue
        text = path.read_bytes().decode("utf-8")  # no newline translation: keeps CRLF
        if name.endswith(".md"):
            parts = re.split(r"(?m)^(?=##+ )", text)
            new = "".join(p if p.startswith(PINNED_HEADINGS) else remap(p, maps, name, moved, flagged, True)
                          for p in parts)
        else:
            new = remap(text, maps, name, moved, flagged)
        if write and new != text:
            path.write_bytes(new.encode("utf-8"))
    for name, key, old, new, text in moved:
        print(f"{name}: {key}:{old} -> {new}  {text}")
    for name, key, old, text in flagged:
        print(f"FLAGGED {name}: {key}:{old} (old text: {text})")
    print(f"{REFS[0]} references: {len(moved)} moved, {len(flagged)} flagged" + ("" if write else " (dry run, use --write)"))
    sys.exit(1 if flagged else 0)


main()
