#!/usr/bin/env python3
"""Compare two TripStar L2 end-to-end eval JSON reports and output a Markdown or text diff table."""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any


def load_report(path: Path) -> dict[str, Any]:
    if not path.is_file():
        raise FileNotFoundError(f"Report file not found: {path}")
    return json.loads(path.read_text(encoding="utf-8"))


def fmt_delta(base: float, curr: float, unit: str = "", precision: int = 2, invert_good: bool = False) -> str:
    diff = curr - base
    sign = "+" if diff > 0 else ""
    tag = ""
    if abs(diff) > 1e-9:
        improved = diff < 0 if invert_good else diff > 0
        tag = " (IMPROVED)" if improved else " (REGRESSED)"
    return f"{sign}{diff:.{precision}f}{unit}{tag}"


def build_diff_markdown(base: dict[str, Any], curr: dict[str, Any], base_name: str, curr_name: str) -> str:
    lines: list[str] = []
    lines.append("# TripStar L2 端到端真模型评测对比报告\n")
    lines.append(f"- Baseline: `{base_name}` (`{base.get('generatedAt', '-')}`, model=`{base.get('model', '-')}`)")
    lines.append(f"- Current:  `{curr_name}` (`{curr.get('generatedAt', '-')}`, model=`{curr.get('model', '-')}`)\n")

    lines.append("## 核心指标对比\n")
    lines.append("| 指标 | Baseline | Current | 变化 (Delta) |")
    lines.append("|---|---:|---:|---|")

    metrics = [
        ("平均分 (avgScore)", float(base.get("avgScore", 0.0)), float(curr.get("avgScore", 0.0)), "", 2, False),
        ("通过率 (passRate)", float(base.get("passRate", 0.0)), float(curr.get("passRate", 0.0)), "%", 2, False),
        ("平均耗时 (avgElapsedMs)", float(base.get("avgElapsedMs", 0.0)), float(curr.get("avgElapsedMs", 0.0)), " ms", 1, True),
        ("总 Token (totalTokens)", float(base.get("totalTokens", 0)), float(curr.get("totalTokens", 0)), "", 0, True),
        ("预估费用 (totalCostCny)", float(base.get("totalCostCny", 0.0)), float(curr.get("totalCostCny", 0.0)), " CNY", 5, True),
        ("阻塞缺陷数 (blockingDefectCount)", float(base.get("blockingDefectCount", 0)), float(curr.get("blockingDefectCount", 0)), "", 0, True),
    ]
    for label, bv, cv, unit, prec, inv in metrics:
        b_str = f"{bv:.{prec}f}{unit}"
        c_str = f"{cv:.{prec}f}{unit}"
        d_str = fmt_delta(bv, cv, unit=unit, precision=prec, invert_good=inv)
        lines.append(f"| {label} | {b_str} | {c_str} | {d_str} |")

    lines.append("\n## 策略分布对比\n")
    base_strat = base.get("strategyDistribution", {}) or {}
    curr_strat = curr.get("strategyDistribution", {}) or {}
    all_strats = sorted(set(base_strat.keys()) | set(curr_strat.keys()))
    if all_strats:
        lines.append("| 策略 | Baseline | Current | Delta |")
        lines.append("|---|---:|---:|---:|")
        for s in all_strats:
            b_cnt = int(base_strat.get(s, 0))
            c_cnt = int(curr_strat.get(s, 0))
            lines.append(f"| `{s}` | {b_cnt} | {c_cnt} | {c_cnt - b_cnt:+d} |")
    else:
        lines.append("无策略分布数据。")

    lines.append("\n## 6 城场景明细对比\n")
    base_scenarios = {s.get("id"): s for s in (base.get("scenarios") or []) if s.get("id")}
    curr_scenarios = {s.get("id"): s for s in (curr.get("scenarios") or []) if s.get("id")}
    all_ids = list(dict.fromkeys(list(base_scenarios.keys()) + list(curr_scenarios.keys())))

    lines.append("| 场景 ID | 城市 | 得分 (Base -> Curr) | 耗时 ms (Base -> Curr) | Token (Base -> Curr) | 阻塞缺陷 | 状态 |")
    lines.append("|---|---|---:|---:|---:|---:|---|")
    for sid in all_ids:
        bs = base_scenarios.get(sid, {})
        cs = curr_scenarios.get(sid, {})
        city = cs.get("city") or bs.get("city") or "-"
        b_score = bs.get("score", "-")
        c_score = cs.get("score", "-")
        b_ms = bs.get("elapsedMs", "-")
        c_ms = cs.get("elapsedMs", "-")
        b_tok = bs.get("totalTokens", "-")
        c_tok = cs.get("totalTokens", "-")
        b_blk = bs.get("blockingDefectCount", "-")
        c_blk = cs.get("blockingDefectCount", "-")
        status_flag = "PASS" if cs.get("passed") else ("FAIL" if cs else "REMOVED")
        if bs.get("passed") and cs and not cs.get("passed"):
            status_flag = "REGRESSED"
        elif bs and not bs.get("passed") and cs.get("passed"):
            status_flag = "FIXED"
        lines.append(
            f"| {sid} | {city} | {b_score} -> {c_score} | {b_ms} -> {c_ms} | {b_tok} -> {c_tok} | {b_blk} -> {c_blk} | {status_flag} |"
        )

    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="对比两份 L2 端到端评测报告 (l2-eval-report*.json) 并输出 Diff 摘要"
    )
    parser.add_argument("baseline", help="基线报告路径")
    parser.add_argument("current", help="当前报告路径")
    parser.add_argument("--output", default="", help="输出文件路径（省略则打印到 stdout）")
    args = parser.parse_args(argv)

    try:
        base_data = load_report(Path(args.baseline))
        curr_data = load_report(Path(args.current))
    except Exception as exc:
        print(f"[diff_l2_reports] 读取报告失败: {exc}", file=sys.stderr)
        return 1

    md = build_diff_markdown(base_data, curr_data, args.baseline, args.current)
    if args.output:
        out = Path(args.output)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(md, encoding="utf-8")
    else:
        print(md)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
