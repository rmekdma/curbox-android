"""Moves `ARB:NNN` style code line references from an old commit's numbering to HEAD's.

Usage: python remap_lines.py <old-commit> [--write] [--dir DIR]
Dry run by default: prints `file: old -> new  <text of the target line>` for every moved reference.
A reference whose line was changed or deleted between the commits is flagged, never guessed. With
--write the moved references are saved and flagged ones stay as they are. Exit 1 if any is flagged,
or if a prefix that SOURCES does not list is directly followed by a line number: those need a human
(and a re-read of the code, since the model may be about it).
In checks-*.tsv only the `#` comment lines are read. Line endings are preserved.
Pinned references belong to the commit they name and are skipped: SKILL.md sections in
PINNED_HEADINGS, "`<commit>` PREFIX:123", and every PREFIX named in a file's
"PREFIX: and PREFIX: line numbers are <commit>" sentence.
DIR holds the files to rewrite (default: this folder).
"""
import difflib
import re
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
TARGET_FILES = ["SettingsOwner.tla", "GuardianDismissal.tla", "GuardianConfirmation.tla", "SKILL.md",
                "checks-SettingsOwner.tsv", "checks-GuardianDismissal.tsv", "checks-GuardianConfirmation.tsv"]
# SKILL.md sections whose line numbers belong to the commit they name, not to the sync commit.
PINNED_HEADINGS = ("## 실행", "## sync commit", "## 폐기한", "## `results", "## 위치", "### GuardianDismissal sync")
# Prefix -> file under app/src/main. A file name (with or without .kt) means the same as its short key.
SOURCES = {"ARB": "AppRuleBlocker.kt", "SDW": "SerializedDecisionWorker.kt",
           "GAA": "GuardianApprovalActivity.kt", "GAC": "GuardianApprovalCoordinator.kt",
           "WF": "GuardianApprovalOfferLaunchWorkflow.kt", "DS": "DataStore.kt",
           "AppRuleDeps": "AppRuleDeps.kt", "AppUsageTracker": "AppUsageTracker.kt",
           "BootReceiver": "BootReceiver.kt",
           "GuardianApprovalLaunchAuthorization": "GuardianApprovalLaunchAuthorization.kt"}
ALIASES = {name.removesuffix(".kt"): key for key, name in SOURCES.items()}
# A known prefix switches the file a following bare number refers to. A number right after a colon
# is always a line number (any width, and "39,51" lists). A bare one needs 3 digits and must not be
# a count ("1,054,887", "103초", "99 states").
REF = r"\d{1,4}(?:-\d{1,4})?"
TOKEN = re.compile(
    r"(?P<pre>[A-Z][A-Za-z0-9_]*(?:\.kt)?)(?=`?:)"
    rf"|(?<=:)(?P<colon>{REF}(?:,{REF})*)(?![A-Za-z0-9_]|\.\d|-\d)"
    r"|(?<![\w`.\-:])(?<!\d,)(?P<bare>\d{3,4}(?:-\d{2,4})?)"
    r"(?![A-Za-z0-9_`]|\.\d|-\d|,\d{3}(?!\d)|초|번|개|분|칸| ?(?:states?|steps?|rows?)\b)")
PIN_DECL = re.compile(r"((?:\w+: and )*\w+:) line numbers are [0-9a-f]{7,10}")
PINNED_REF = re.compile(r"`[0-9a-f]{7,10}` [A-Za-z]+:$")  # e.g. "`2d8ff508` ARB:" cites that commit
COUNT = {"refs": 0, "pinned": 0}  # so a "0 moved" can be told from "found nothing"


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, check=True, cwd=HERE).stdout.decode("utf-8")


def lines_of(commit, path):
    return git("show", f"{commit}:{path}").replace("\r\n", "\n").split("\n")


def line_maps(old):
    files = git("ls-files", "--full-name", ":/app/src/main").splitlines()
    maps = {}
    for key, name in SOURCES.items():
        found = [p for p in files if p.endswith("/" + name)]
        if len(found) != 1:
            sys.exit(f"{name}: expected one file under app/src/main, found {found}")
        o, n = lines_of(old, found[0]), lines_of("HEAD", found[0])
        m = {}
        for tag, a, b, c, _ in difflib.SequenceMatcher(None, o, n, autojunk=False).get_opcodes():
            if tag == "equal":
                m.update({a + i + 1: c + i + 1 for i in range(b - a)})
        maps[key] = (m, o, n)
    return maps


def scan(text, sourced=False):
    """Yields (match, key) for every current line reference. key is None for an unknown prefix.

    sourced: bare numbers count as ARB references (true in prose that cites AppRuleBlocker.kt).
    """
    pinned = {w for d in PIN_DECL.finditer(text) for w in re.findall(r"(\w+):", d[1])}
    cur = default = "ARB" if sourced else None
    unknown, seen = None, 0
    for m in TOKEN.finditer(text):
        if re.search(r"\r?\n\r?\n", text[seen:m.start()]):  # a paragraph break ends the prefix
            cur = default
        seen = m.end()
        if m["pre"]:
            word = m["pre"].removesuffix(".kt")
            key = ALIASES.get(word, word)
            # An ordinary word before a colon ("Code:") leaves the current prefix alone.
            unknown = None
            if key in SOURCES:
                cur = key
            elif re.match(r"`?:\d", text[m.end():]):
                unknown = word
            continue
        if unknown and m["colon"]:
            cur = unknown
        if cur is None:
            continue
        if cur in pinned or PINNED_REF.search(text[:m.start()]):
            COUNT["pinned"] += 1
            continue
        COUNT["refs"] += 1
        yield m, cur if cur in SOURCES else None, cur


def remap(text, maps, name, moved, flagged, unknown, sourced=False):
    out, last = [], 0
    for m, key, prefix in scan(text, sourced):
        if key is None:
            unknown.append((name, prefix, m[0]))
            continue
        mp, o, n = maps[key]
        nums = [int(x) for x in re.findall(r"\d+", m[0])]
        if any(x not in mp for x in nums):  # a half-moved range would be wrong, so leave all of it
            flagged += [(name, key, x, o[x - 1].strip()[:70] if 0 < x <= len(o) else "(past end)")
                        for x in nums if x not in mp]
            continue
        moved += [(name, key, x, mp[x], n[mp[x] - 1].strip()[:70]) for x in nums if mp[x] != x]
        out.append(text[last:m.start()] + re.sub(r"\d+", lambda d: str(mp[int(d[0])]), m[0]))
        last = m.end()
    return "".join(out) + text[last:]


def pieces(name, text):
    """Splits a file into (chunk, scanned, sourced) so that joining the chunks gives the file back."""
    if name.endswith(".md"):
        return [(p, not p.startswith(PINNED_HEADINGS), True) for p in re.split(r"(?m)^(?=##+ )", text)]
    if name.endswith(".tsv"):  # one line at a time: a prefix must not carry across rows
        return [(line, line.startswith("#"), False) for line in text.splitlines(keepends=True)]
    return [(text, True, False)]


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
    moved, flagged, unknown = [], [], []
    for name in TARGET_FILES:
        path = folder / name
        if not path.exists():
            sys.exit(f"missing target file: {path}")
        text = path.read_bytes().decode("utf-8")  # no newline translation: keeps CRLF
        new = "".join(remap(p, maps, name, moved, flagged, unknown, sourced) if scanned else p
                      for p, scanned, sourced in pieces(name, text))
        if write and new != text:
            path.write_bytes(new.encode("utf-8"))
    for name, key, old, new, text in moved:
        print(f"{name}: {key}:{old} -> {new}  {text}")
    for name, key, old, text in flagged:
        print(f"FLAGGED {name}: {key}:{old} (old text: {text})")
    for name, prefix, ref in unknown:
        print(f"UNKNOWN PREFIX {name}: {prefix}:{ref} (add it to SOURCES or pin it)")
    print(f"{COUNT['refs']} references: {len(moved)} moved, {len(flagged)} flagged, "
          f"{len(unknown)} unknown, {COUNT['pinned']} pinned" + ("" if write else " (dry run, use --write)"))
    sys.exit(1 if flagged or unknown else 0)


if __name__ == "__main__":
    main()
