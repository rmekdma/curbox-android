"""Runs every row of checks-*.tsv with TLC and records TLC's own verdict.

Row columns (tab separated): spec, label, constants (k=v;k=v), check, expect.
check is "INVARIANT Name" (Init/Next) or "PROPERTY Name" (needs SPECIFICATION Spec, so fairness
is honored). expect is "holds" or "violated". A violated row is a vacuity, reachability or
dependence check: TLC must find a trace.

Usage: python run_checks.py [spec-or-label filter]
Exit code 0 only when every selected row matches its expectation. A filter that selects no row
exits 2. Rows run in parallel but print in checks-*.tsv order.
Writes results/<spec>-<label>.txt (full TLC output, traces included; git-ignored) and merges the
selected rows into results/<spec>.tsv (the tracked table; other rows stay, checks-*.tsv order).
Each JVM has a bounded heap and runs TLC with -workers 1, so TLC's state counts are deterministic.
Environment overrides: TLA_JAVA, TLA_JAR, TLC_META (TLC state dir, default is a temp dir),
TLC_JOBS (rows at once), TLC_WORKERS (TLC workers per row), TLC_HEAP_MB (-Xmx per JVM).
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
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


def main():
    flt = sys.argv[1] if len(sys.argv) > 1 else ""
    selected = {}  # spec name -> [(row fields, selected)] in checks-*.tsv order
    for checks in sorted(HERE.glob("checks-*.tsv")):
        spec_name = checks.stem[len("checks-"):]
        selected[spec_name] = []
        for line in checks.read_text(encoding="utf-8").splitlines()[1:]:
            if not line.strip() or line.startswith("#"):
                continue
            spec, label, consts, check, expect = line.split("\t")
            selected[spec_name].append((spec, label, consts, check, expect, flt in spec or flt in label))
    todo = [r[:5] for rows in selected.values() for r in rows if r[5]]
    if not todo:
        print(f"no row matches filter {flt!r}", file=sys.stderr)
        sys.exit(2)
    old = {}  # (spec, label) -> columns of the tracked table
    for spec_name in selected:
        table = OUT / f"{spec_name}.tsv"
        if table.exists():
            for line in table.read_text(encoding="utf-8").splitlines()[1:]:
                cols = line.split("\t")
                old[(cols[0], cols[1])] = cols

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
