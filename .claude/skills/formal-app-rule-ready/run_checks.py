"""Runs every row of checks-*.tsv with TLC and records TLC's own verdict.

Row columns (tab separated): spec, label, constants (k=v;k=v), check, expect.
check is "INVARIANT Name" (Init/Next) or "PROPERTY Name" (needs SPECIFICATION Spec, so fairness
is honored). expect is "holds" or "violated". A violated row is a vacuity, reachability or
dependence check: TLC must find a trace.

Usage: python run_checks.py [spec-or-label filter]
       python run_checks.py --lint
Both run the static checks of lint() first and stop with exit 1 if one fails. --lint stops there: no
TLC, a few seconds. A TLC run does not ask the selected rows for a tracked result, since it writes it.
Exit code 0 only when every selected row matches its expectation. A filter that selects no row
exits 2. Rows run in parallel but print in checks-*.tsv order.
Writes results/<spec>-<label>.txt (full TLC output, traces included; git-ignored) and merges the
selected rows into results/<spec>.tsv (the tracked table; other rows stay, checks-*.tsv order).
Each JVM has a bounded heap and runs TLC with -workers 1, so TLC's state counts are deterministic.
Environment overrides: TLA_SPEC_DIR (another skill's folder with its own SKILL.md, *.tla and
checks-*.tsv; default is this folder), TLA_JAVA, TLA_JAR, TLC_META (TLC state dir, default is a temp dir),
TLC_JOBS (rows at once), TLC_WORKERS (TLC workers per row), TLC_HEAP_MB (-Xmx per JVM).
"""
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(os.environ.get("TLA_SPEC_DIR", Path(__file__).parent)).resolve()
JAVA = os.environ.get("TLA_JAVA", r"C:\Program Files\Eclipse Adoptium\jre-25.0.3.9-hotspot\bin\java.exe")
JAR = os.environ.get("TLA_JAR", r"C:\Users\DELL\.tla\tla2tools.jar")
META = Path(os.environ.get("TLC_META", str(Path(tempfile.gettempdir()) / "formal-app-rule-ready-tlc")))
OUT = HERE / "results"
JOBS = int(os.environ.get("TLC_JOBS", "4"))
WORKERS = os.environ.get("TLC_WORKERS", "1")
HEAP_MB = int(os.environ.get("TLC_HEAP_MB", "512"))
HEADER = ["spec", "label", "constants", "check", "expect", "result", "match", "distinct_states", "depth"]


def run(spec, label, consts, check, expect):
    kind, name = check.split(None, 1)
    cfg = HERE / "cfg" / f"{spec}-{label}.cfg"
    cfg.parent.mkdir(exist_ok=True)
    lines = ["SPECIFICATION Spec"] if kind == "PROPERTY" else ["INIT Init", "NEXT Next"]
    lines += ["CHECK_DEADLOCK FALSE", f"{kind} {name}"]
    for kv in filter(None, consts.split(";")):
        k, v = kv.split("=", 1)
        lines.append(f"CONSTANT {k.strip()} = {v.strip()}")
    cfg.write_text("\n".join(lines) + "\n", encoding="utf-8")
    # Own tmpdir per row: TLC unpacks Naturals.tla and friends into java.io.tmpdir, and parallel
    # JVMs would overwrite each other's copy while the other one parses it.
    work = META / f"{spec}-{label}"
    shutil.rmtree(work, ignore_errors=True)  # left by a killed run
    (work / "tmp").mkdir(parents=True)
    proc = subprocess.run(
        [JAVA, f"-Xmx{HEAP_MB}m", "-XX:+UseParallelGC", f"-Djava.io.tmpdir={work / 'tmp'}",
         "-cp", JAR, "tlc2.TLC", "-workers", WORKERS,
         "-metadir", str(work / "states"), "-config", str(cfg), str(HERE / f"{spec}.tla")],
        capture_output=True, text=True, cwd=HERE)
    text = proc.stdout + proc.stderr
    # TLC never deletes its state files, about 1 GB for the biggest rows, and each run adds new ones.
    shutil.rmtree(work, ignore_errors=True)
    # A JVM that ran out of heap must never read as a verdict, whatever TLC printed before it died.
    if "OutOfMemoryError" in text or "StackOverflowError" in text:
        result = "error"
    elif re.search(r"is violated|were violated", text) and proc.returncode in (12, 13):
        result = "violated"
    elif "No error has been found" in text and proc.returncode == 0:
        result = "holds"
    else:
        result = "error"
    # TLC prints a progress line every minute and the totals last, so take the last match.
    states = re.findall(r"([\d,]+) distinct states found", text)
    depth = re.search(r"depth of the complete state graph search is (\d+)", text)
    OUT.mkdir(exist_ok=True)
    (OUT / f"{spec}-{label}.txt").write_text(text, encoding="utf-8")
    return [spec, label, consts, check, expect, result, "PASS" if result == expect else "FAIL",
            states[-1].replace(",", "") if states else "?", depth.group(1) if depth else "?"]


def timed(*r):
    start = time.time()
    row = run(*r)
    # stdout waits for row order; this line shows the run is alive while an early row is still going.
    print(f"  finished {r[0]} {r[1]}: {row[5]} {row[6]} ({time.time() - start:.0f}s)", file=sys.stderr, flush=True)
    return row


def load_rows():
    """spec name -> [(spec, label, constants, check, expect)] in checks-*.tsv order."""
    rows = {}
    for checks in sorted(HERE.glob("checks-*.tsv")):
        lines = checks.read_text(encoding="utf-8").splitlines()[1:]
        rows[checks.stem[len("checks-"):]] = [
            tuple(line.split("\t")) for line in lines if line.strip() and not line.startswith("#")]
    return rows


def load_results(spec_name):
    """(spec, label) -> columns of the tracked table."""
    table = OUT / f"{spec_name}.tsv"
    if not table.exists():
        return {}
    split = [line.split("\t") for line in table.read_text(encoding="utf-8").splitlines()[1:]]
    return {(cols[0], cols[1]): cols for cols in split}


def lint(rows, running=frozenset()):
    """Returns "check: problem" lines. A check whose anchor text is gone is a problem, not a skip.

    running: (spec, label) keys about to be run, which may lack a current tracked result.
    """
    problems = []
    skill = (HERE / "SKILL.md").read_text(encoding="utf-8")
    every = [r for spec_rows in rows.values() for r in spec_rows]

    sync = dict(re.findall(r"(?m)^\| `(\w+)\.tla` \| `([0-9a-f]{7,40})` \|", skill))
    for tla in sorted(HERE.glob("*.tla")):
        text = tla.read_text(encoding="utf-8")
        claims = re.findall(r"(?:checked at|AppRuleBlocker\.kt at) ([0-9a-f]{7,40})", text)
        if tla.stem not in sync:
            problems.append(f"sync-commit: {tla.name} has no row in the SKILL.md sync commit table")
            continue
        if not claims and "line numbers = the sync commit in skill.md" not in text.lower():
            problems.append(f"sync-commit: {tla.name} does not say which commit it is current with")
        problems += [f"sync-commit: {tla.name} says {c}, SKILL.md says {sync[tla.stem]}"
                     for c in claims if c != sync[tla.stem]]

    total = re.search(r"모든 row를 돈다\((\d+) row", skill)
    named = re.findall(r"`(\w+)`의 (\d+) row", skill)
    rest = re.search(r"나머지 (\d+) row", skill)
    if not (total and named and rest):
        problems.append("row-count: SKILL.md no longer states the total, a spec's and the remaining row count")
    else:
        stated = [("all rows", int(total[1]), len(every))]
        stated += [(spec, int(n), len(rows.get(spec, []))) for spec, n in named]
        stated.append(("the remaining rows", int(rest[1]),
                       len(every) - sum(len(rows.get(spec, [])) for spec, _ in named)))
        problems += [f"row-count: SKILL.md says {n} for {what}, checks-*.tsv has {real}"
                     for what, n, real in stated if n != real]

    keys = {f"{r[0]}-{r[1]}" for r in every}
    problems += [f"orphan-cfg: cfg/{c.name} has no row in checks-*.tsv"
                 for c in sorted((HERE / "cfg").glob("*.cfg")) if c.stem not in keys]

    for spec_name, spec_rows in rows.items():
        tracked = load_results(spec_name)
        for r in spec_rows:
            cols = tracked.get(r[:2])
            if r[:2] in running:
                continue
            if cols is None:
                problems.append(f"results: {r[0]} {r[1]} has no entry in results/{spec_name}.tsv")
            elif tuple(cols[2:5]) != r[2:5]:
                problems.append(f"results: {r[0]} {r[1]} differs from its row in constants, check or expect")
        if not any(r[:2] in running for r in spec_rows):  # a run rewrites the table without it
            problems += [f"results: results/{spec_name}.tsv keeps {k[0]} {k[1]}, which has no row"
                         for k in tracked if k not in {r[:2] for r in spec_rows}]

    recorded = re.search(r"SHA-256은 `([0-9a-f]{64})`", skill)
    if not recorded:
        print("lint note: SKILL.md records no TLA jar SHA-256, so the jar is not checked", file=sys.stderr)
    elif not Path(JAR).is_file():
        problems.append(f"jar: {JAR} not found")
    else:
        actual = hashlib.sha256(Path(JAR).read_bytes()).hexdigest()
        if actual != recorded[1]:
            problems.append(f"jar: {JAR} is {actual}, SKILL.md records {recorded[1]}")

    # A property that no row can violate proves nothing. A violated row with several names does
    # not tell which one broke, so only a single-name one counts.
    names = [(r[0], r[3].split()[1:], r[4]) for r in every]
    broken = {(spec, n[0]) for spec, n, expect in names if expect == "violated" and len(n) == 1}
    held = {(spec, n) for spec, ns, expect in names if expect == "holds" for n in ns}
    problems += [f"never-violated: {spec} {name} holds, but no row expects it violated"
                 for spec, name in sorted(held - broken)]
    return problems


def main():
    flt = sys.argv[1] if len(sys.argv) > 1 else ""
    lint_only = flt == "--lint"
    rows = load_rows()
    selected = {spec_name: [(*r, flt in r[0] or flt in r[1]) for r in spec_rows]
                for spec_name, spec_rows in rows.items()}
    running = set() if lint_only else {r[:2] for spec_rows in selected.values() for r in spec_rows if r[5]}
    problems = lint(rows, running)
    for problem in problems:
        print(f"LINT {problem}", file=sys.stderr)
    if problems:
        sys.exit(1)
    if lint_only:
        print(f"lint ok ({sum(map(len, rows.values()))} rows)")
        return
    todo = [r[:5] for rows in selected.values() for r in rows if r[5]]
    if not todo:
        print(f"no row matches filter {flt!r}", file=sys.stderr)
        sys.exit(2)
    old = {k: v for spec_name in selected for k, v in load_results(spec_name).items()}

    def size(r):  # last known state count; unknown sorts first so a new row is not the last straggler
        cols = old.get((r[0], r[1]))
        return int(cols[7]) if cols and cols[7].isdigit() else 1 << 40

    failed = 0
    done = {}
    with ThreadPoolExecutor(max_workers=JOBS) as pool:
        # Start the biggest rows first: with one worker each, the longest row bounds the wall time.
        futures = {r[:2]: pool.submit(timed, *r) for r in sorted(todo, key=size, reverse=True)}
        for r in todo:  # print in row order, not completion order
            row = futures[r[:2]].result()
            done[(row[0], row[1])] = row
            failed += row[6] != "PASS"
            print("\t".join(row), flush=True)
    OUT.mkdir(exist_ok=True)
    for spec_name, rows in selected.items():
        if not any(r[5] for r in rows):
            continue
        table = OUT / f"{spec_name}.tsv"
        # A kept row is only valid while its spec, label, constants, check and expect are unchanged.
        kept = {k: v for k, v in old.items() if list(v[:5]) in [list(r[:5]) for r in rows]}
        merged = [done.get((r[0], r[1])) or kept.get((r[0], r[1])) for r in rows]
        merged = [m for m in merged if m]  # rows never run stay absent; removed labels are dropped
        table.write_text("\n".join("\t".join(r) for r in [HEADER] + merged) + "\n", encoding="utf-8")
    print("ALL ROWS MATCH" if not failed else f"{failed} ROW(S) DID NOT MATCH")
    sys.exit(1 if failed else 0)


main()
