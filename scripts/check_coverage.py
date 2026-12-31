#!/usr/bin/env python3
"""Parse JaCoCo XML and report coverage gaps for changed app/src/**/*.kt files.

Usage:
    python3 scripts/check_coverage.py
    python3 scripts/check_coverage.py --base origin/main
    python3 scripts/check_coverage.py --base HEAD~1 --min-line-pct 70
    python3 scripts/check_coverage.py --all --top 20
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

DEFAULT_XML = Path("app/build/reports/jacoco/jacocoTestReport.xml")


@dataclass
class FileCoverage:
    package: str
    sourcefile: str
    rel_path: str
    line_covered: int = 0
    line_missed: int = 0
    branch_covered: int = 0
    branch_missed: int = 0
    missed_lines: List[int] = field(default_factory=list)
    partial_lines: List[Tuple[int, int, int]] = field(default_factory=list)  # (line, mb, cb)

    @property
    def line_total(self) -> int:
        return self.line_covered + self.line_missed

    @property
    def branch_total(self) -> int:
        return self.branch_covered + self.branch_missed

    @property
    def line_pct(self) -> float:
        if self.line_total == 0:
            return 100.0
        return (self.line_covered / self.line_total) * 100.0

    @property
    def branch_pct(self) -> Optional[float]:
        if self.branch_total == 0:
            return None
        return (self.branch_covered / self.branch_total) * 100.0


def find_repo_root() -> Path:
    try:
        out = subprocess.check_output(
            ["git", "rev-parse", "--show-toplevel"],
            stderr=subprocess.DEVNULL,
            text=True,
        ).strip()
        return Path(out)
    except Exception:
        return Path.cwd()


def git_changed_kt_files(repo_root: Path, base: Optional[str]) -> Set[str]:
    """Return normalized repo-relative paths of changed app/src/**/*.kt files."""
    files: Set[str] = set()

    def run_diff(args: List[str]) -> None:
        try:
            out = subprocess.check_output(
                ["git", "diff", "--name-only", "--diff-filter=ACMR", *args],
                cwd=repo_root,
                stderr=subprocess.DEVNULL,
                text=True,
            )
            for line in out.splitlines():
                p = line.strip()
                if p.startswith("app/src/") and p.endswith(".kt"):
                    files.add(p)
        except subprocess.CalledProcessError:
            pass

    if base:
        # Compare merge-base/base against current working tree (includes staged & unstaged).
        run_diff([f"{base}...HEAD"])
        run_diff(["--cached"])
        run_diff([])
    else:
        # Working tree (staged + unstaged); if clean, fall back to HEAD~1 vs HEAD.
        run_diff(["--cached"])
        run_diff([])
        if not files:
            run_diff(["HEAD~1", "HEAD"])

    return files


def parse_jacoco(xml_path: Path) -> Dict[str, FileCoverage]:
    """Parse JaCoCo XML and return mapping of app/src/<pkg>/<file> -> FileCoverage."""
    tree = ET.parse(xml_path)
    root = tree.getroot()
    results: Dict[str, FileCoverage] = {}

    for pkg in root.findall("package"):
        pkg_name = pkg.attrib.get("name", "")
        for sf in pkg.findall("sourcefile"):
            sf_name = sf.attrib.get("name", "")
            rel_path = f"app/src/{pkg_name}/{sf_name}" if pkg_name else f"app/src/{sf_name}"
            cov = FileCoverage(package=pkg_name, sourcefile=sf_name, rel_path=rel_path)

            for counter in sf.findall("counter"):
                ctype = counter.attrib.get("type")
                missed = int(counter.attrib.get("missed", "0"))
                covered = int(counter.attrib.get("covered", "0"))
                if ctype == "LINE":
                    cov.line_missed = missed
                    cov.line_covered = covered
                elif ctype == "BRANCH":
                    cov.branch_missed = missed
                    cov.branch_covered = covered

            for line in sf.findall("line"):
                nr = int(line.attrib.get("nr", "0"))
                ci = int(line.attrib.get("ci", "0"))
                mi = int(line.attrib.get("mi", "0"))
                mb = int(line.attrib.get("mb", "0"))
                cb = int(line.attrib.get("cb", "0"))
                if ci == 0 and mi > 0:
                    cov.missed_lines.append(nr)
                elif mb > 0:
                    cov.partial_lines.append((nr, mb, cb))

            cov.missed_lines.sort()
            cov.partial_lines.sort(key=lambda t: t[0])
            results[rel_path] = cov

    return results


def compress_ranges(lines: List[int], max_ranges: int = 8) -> str:
    """Compress sorted line numbers into compact ranges like '12-18, 24, 30-42'."""
    if not lines:
        return "-"
    ranges: List[Tuple[int, int]] = []
    start = prev = lines[0]
    for n in lines[1:]:
        if n == prev + 1:
            prev = n
        else:
            ranges.append((start, prev))
            start = prev = n
    ranges.append((start, prev))

    # Show the largest ranges first, then sorted by line number for readability.
    ranges.sort(key=lambda r: (-(r[1] - r[0] + 1), r[0]))
    top = ranges[:max_ranges]
    top.sort(key=lambda r: r[0])
    parts = [f"{a}" if a == b else f"{a}-{b}" for a, b in top]
    if len(ranges) > max_ranges:
        parts.append(f"... (+{len(ranges) - max_ranges} more)")
    return ", ".join(parts)


def format_table(rows: List[FileCoverage], show_ranges: bool = True) -> str:
    if not rows:
        return "No matching covered Kotlin files found."

    name_w = max(len("File"), max(len(Path(r.rel_path).name) for r in rows))
    header = (
        f"{'File':<{name_w}}  {'Line %':>7}  {'Missed L':>8}  "
        f"{'Branch %':>8}  {'Missed B':>8}"
    )
    if show_ranges:
        header += "  Top Uncovered Line Ranges"
    sep = "-" * len(header)
    lines = [header, sep]

    total_lc = total_lm = total_bc = total_bm = 0
    for r in rows:
        total_lc += r.line_covered
        total_lm += r.line_missed
        total_bc += r.branch_covered
        total_bm += r.branch_missed
        bp = f"{r.branch_pct:6.1f}%" if r.branch_pct is not None else "    n/a"
        row = (
            f"{Path(r.rel_path).name:<{name_w}}  {r.line_pct:6.1f}%  "
            f"{r.line_missed:>4}/{r.line_total:<3}  {bp:>8}  "
            f"{r.branch_missed:>4}/{r.branch_total:<3}"
        )
        if show_ranges:
            row += f"  {compress_ranges(r.missed_lines)}"
        lines.append(row)

    total_lt = total_lc + total_lm
    total_bt = total_bc + total_bm
    total_lp = (total_lc / total_lt * 100.0) if total_lt else 100.0
    total_bp = f"{total_bc / total_bt * 100.0:6.1f}%" if total_bt else "    n/a"
    lines.append(sep)
    lines.append(
        f"{'TOTAL':<{name_w}}  {total_lp:6.1f}%  "
        f"{total_lm:>4}/{total_lt:<3}  {total_bp:>8}  "
        f"{total_bm:>4}/{total_bt:<3}"
    )
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Summarize JaCoCo line/branch coverage for changed app/src/**/*.kt files."
    )
    parser.add_argument(
        "--xml",
        type=Path,
        default=DEFAULT_XML,
        help=f"Path to JaCoCo XML report (default: {DEFAULT_XML})",
    )
    parser.add_argument(
        "--base",
        type=str,
        default=None,
        help="Git base ref to diff against (e.g. origin/main, HEAD~1). Default: working tree (falls back to HEAD~1..HEAD if clean).",
    )
    parser.add_argument(
        "--all",
        action="store_true",
        help="Show all instrumented Kotlin files instead of only git-changed files.",
    )
    parser.add_argument(
        "--top",
        type=int,
        default=0,
        help="Limit output to the N files with the most missed lines (0 = show all).",
    )
    parser.add_argument(
        "--min-line-pct",
        type=float,
        default=None,
        help="Fail with exit code 1 if any reported file (or overall) is below this line coverage percentage.",
    )
    parser.add_argument(
        "--sort",
        choices=["missed", "pct", "name"],
        default="missed",
        help="Sort order for rows (default: missed).",
    )
    args = parser.parse_args()

    repo_root = find_repo_root()
    xml_path = args.xml if args.xml.is_absolute() else (repo_root / args.xml)
    if not xml_path.exists():
        print(
            f"ERROR: JaCoCo XML report not found at {xml_path}\n"
            "Run: ./gradlew :app:testDebugUnitTest jacocoTestReport",
            file=sys.stderr,
        )
        return 2

    coverage_map = parse_jacoco(xml_path)
    if args.all:
        rows = list(coverage_map.values())
        scope_label = f"All instrumented files ({len(rows)})"
    else:
        changed = git_changed_kt_files(repo_root, args.base)
        if not changed:
            print("No changed app/src/**/*.kt files found in git diff.")
            return 0
        rows = [coverage_map[p] for p in sorted(changed) if p in coverage_map]
        excluded = sorted(p for p in changed if p not in coverage_map)
        base_label = args.base if args.base else "working tree / HEAD~1..HEAD"
        scope_label = f"Changed files vs {base_label} ({len(rows)} matched"
        if excluded:
            scope_label += f", {len(excluded)} excluded/uninstrumented"
        scope_label += ")"
        if excluded:
            print(f"Note: excluded or no bytecode for: {', '.join(Path(e).name for e in excluded)}")

    if args.sort == "missed":
        rows.sort(key=lambda r: (-r.line_missed, r.line_pct, r.rel_path))
    elif args.sort == "pct":
        rows.sort(key=lambda r: (r.line_pct, -r.line_missed, r.rel_path))
    else:
        rows.sort(key=lambda r: r.rel_path)

    if args.top and args.top > 0:
        rows = rows[: args.top]

    print(scope_label)
    print(format_table(rows))

    if args.min_line_pct is not None and rows:
        failing = [r for r in rows if r.line_pct < args.min_line_pct]
        if failing:
            print(
                f"\nFAIL: {len(failing)} file(s) below --min-line-pct={args.min_line_pct:.1f}%: "
                + ", ".join(f"{Path(r.rel_path).name} ({r.line_pct:.1f}%)" for r in failing),
                file=sys.stderr,
            )
            return 1
        print(f"\nPASS: All {len(rows)} file(s) meet --min-line-pct={args.min_line_pct:.1f}%.")

    return 0


if __name__ == "__main__":
    sys.exit(main())
