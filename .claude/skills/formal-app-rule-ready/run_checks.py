"""Runs every row of checks-*.tsv with TLC and records TLC's own verdict.

Row columns (tab separated): spec, label, constants (k=v;k=v), check, expect.
check is "INVARIANT Name" (Init/Next) or "PROPERTY Name" (needs SPECIFICATION Spec, so fairness
is honored). expect is "holds" or "violated". A violated row is a vacuity, reachability or
dependence check: TLC must find a trace.

Usage: python run_checks.py [spec-or-label filter]
Exit code 0 only when every selected row matches its expectation.
Writes results/<spec>-<label>.txt (full TLC output, traces included) and results/<spec>.tsv.
Environment overrides: TLA_JAVA, TLA_JAR, TLC_META (TLC state dir, default is a temp dir).
"""
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
JAVA = os.environ.get("TLA_JAVA", r"C:\Program Files\Eclipse Adoptium\jre-25.0.3.9-hotspot\bin\java.exe")
JAR = os.environ.get("TLA_JAR", r"C:\Users\DELL\.tla\tla2tools.jar")
META = Path(os.environ.get("TLC_META", str(Path(tempfile.gettempdir()) / "formal-app-rule-ready-tlc")))
OUT = HERE / "results"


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
    proc = subprocess.run(
        [JAVA, "-XX:+UseParallelGC", "-cp", JAR, "tlc2.TLC", "-workers", "auto",
         "-metadir", str(META / f"{spec}-{label}"), "-config", str(cfg), str(HERE / f"{spec}.tla")],
        capture_output=True, text=True, cwd=HERE)
    text = proc.stdout + proc.stderr
    if re.search(r"is violated|were violated", text):
        result = "violated"
    elif "No error has been found" in text:
        result = "holds"
    else:
        result = "error"
    states = re.search(r"([\d,]+) distinct states found", text)
    depth = re.search(r"depth of the complete state graph search is (\d+)", text)
    OUT.mkdir(exist_ok=True)
    (OUT / f"{spec}-{label}.txt").write_text(text, encoding="utf-8")
    return [spec, label, consts, check, expect, result, "PASS" if result == expect else "FAIL",
            states.group(1).replace(",", "") if states else "?", depth.group(1) if depth else "?"]


def main():
    flt = sys.argv[1] if len(sys.argv) > 1 else ""
    failed = 0
    for checks in sorted(HERE.glob("checks-*.tsv")):
        spec_name = checks.stem[len("checks-"):]
        rows = []
        for line in checks.read_text(encoding="utf-8").splitlines()[1:]:
            if not line.strip() or line.startswith("#"):
                continue
            spec, label, consts, check, expect = line.split("\t")
            if flt and flt not in spec and flt not in label:
                continue
            rows.append(run(spec, label, consts, check, expect))
            failed += rows[-1][6] != "PASS"
            print("\t".join(rows[-1]), flush=True)
        if rows:
            header = "\t".join(["spec", "label", "constants", "check", "expect", "result", "match",
                                "distinct_states", "depth"])
            (OUT / f"{spec_name}.tsv").write_text(
                header + "\n" + "\n".join("\t".join(r) for r in rows) + "\n", encoding="utf-8")
    print("ALL ROWS MATCH" if not failed else f"{failed} ROW(S) DID NOT MATCH")
    sys.exit(1 if failed else 0)


main()
