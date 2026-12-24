#!/usr/bin/env python3
"""Scan TripStar logs/ai-trace/**/*.md, detect bad cases, redact PII, and emit Golden Case JSON drafts."""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any


DEFECT_PATTERNS = [
    "TIME_LOGIC_CONFLICT",
    "OPEN_TIME_CONFLICT",
    "DAY_OVERRUN",
    "MEAL_CLOSED",
    "MEAL_WINDOW_MISS",
    "WALKING_LOAD_HIGH",
    "LEG_TOO_LONG",
    "REMOTE_DAY_OVERFLOW",
    "MUST_SEE_MISSING",
    "AVOID_INCLUDED",
    "EMPTY_DAY",
    "TOO_MANY_STOPS",
    "DUPLICATE_STOP",
    "THEME_INCONSISTENCY",
    "DIETARY_VIOLATION",
]

PII_PATTERNS: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"\bsk-[A-Za-z0-9_-]{12,}\b"), "sk-***REDACTED***"),
    (re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)"), "138****0000"),
    (re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}"), "***@***.***"),
    (re.compile(r"\b\d{17}[\dXx]\b"), "******************"),
]


def redact_text(text: str) -> str:
    result = text or ""
    for pat, repl in PII_PATTERNS:
        result = pat.sub(repl, result)
    return result


def parse_trace_markdown(path: Path) -> dict[str, Any]:
    raw = path.read_text(encoding="utf-8", errors="replace")
    meta: dict[str, str] = {}
    for line in raw.splitlines()[:25]:
        m = re.match(r"^- ([a-zA-Z0-9_]+):\s*(.*)$", line.strip())
        if m:
            meta[m.group(1)] = m.group(2).strip()

    sections: dict[str, str] = {}
    section_pat = re.compile(r"^##\s+([^\n]+)\n+(?:~~~[a-zA-Z]*\n([\s\S]*?)\n~~~|([\s\S]*?))(?=\n##\s+|\Z)", re.MULTILINE)
    for m in section_pat.finditer(raw):
        title = m.group(1).strip()
        body = m.group(2) if m.group(2) is not None else (m.group(3) or "")
        sections[title] = body.strip()

    return {
        "file": str(path),
        "meta": meta,
        "user_prompt": sections.get("User Prompt", ""),
        "model_output": sections.get("Model Output", ""),
        "error": sections.get("Error", ""),
    }


def extract_review_score_and_verdict(model_output: str) -> tuple[int | None, str]:
    if not model_output:
        return None, ""
    try:
        data = json.loads(model_output)
        if isinstance(data, dict):
            score = data.get("score")
            verdict = str(data.get("verdict") or "")
            return (int(score) if isinstance(score, (int, float)) else None), verdict
    except Exception:
        pass
    m_score = re.search(r'"score"\s*:\s*(\d+)', model_output)
    m_verdict = re.search(r'"verdict"\s*:\s*"([^"]+)"', model_output)
    return (int(m_score.group(1)) if m_score else None), (m_verdict.group(1) if m_verdict else "")


def extract_requirement_summary(user_prompt: str) -> dict[str, Any]:
    summary: dict[str, Any] = {
        "cities": [],
        "startDate": "2026-12-20",
        "budget": None,
        "transportation": "公共交通",
        "accommodation": "舒适型酒店",
        "pace": "normal",
        "preferences": [],
    }
    city_line = re.search(r"城市与天数[：:]\s*([^\n]+)", user_prompt)
    if city_line:
        cities = re.findall(r"([\u4e00-\u9fa5]{2,8})\s*\d+\s*天", city_line.group(1))
        if cities:
            summary["cities"] = list(dict.fromkeys(cities))
    date_line = re.search(r"出发日期[：:]\s*(\d{4}-\d{2}-\d{2})", user_prompt)
    if date_line:
        summary["startDate"] = date_line.group(1)
    budget_line = re.search(r"预算[：:]\s*[¥￥]?(\d+)", user_prompt)
    if budget_line:
        summary["budget"] = int(budget_line.group(1))
    trans_line = re.search(r"交通[：:]\s*([^\n]+)", user_prompt)
    if trans_line:
        summary["transportation"] = trans_line.group(1).strip()
    acc_line = re.search(r"住宿[：:]\s*([^\n]+)", user_prompt)
    if acc_line:
        summary["accommodation"] = acc_line.group(1).strip()
    pace_line = re.search(r"节奏[：:]\s*([^\n]+)", user_prompt)
    if pace_line:
        summary["pace"] = pace_line.group(1).strip()
    pref_line = re.search(r"偏好[：:]\s*([^\n]+)", user_prompt)
    if pref_line:
        prefs = [p.strip() for p in re.split(r"[,，、]", pref_line.group(1)) if p.strip()]
        summary["preferences"] = prefs
    return summary


def detect_bad_signals(parsed: dict[str, Any]) -> list[str]:
    meta = parsed["meta"]
    status = meta.get("status", "").upper()
    agent = meta.get("agent", "")
    user_prompt = parsed["user_prompt"]
    model_output = parsed["model_output"]
    error = parsed["error"]

    signals: list[str] = []
    if status and status != "SUCCESS":
        signals.append(f"STATUS_{status}")
    if agent == "trip-route-repair-agent":
        signals.append("REPAIR_TRIGGERED")
    if error:
        signals.append("HAS_ERROR")

    combined = "\n".join([user_prompt, model_output, error])
    for code in DEFECT_PATTERNS:
        if code in combined:
            signals.append(code)

    score, verdict = extract_review_score_and_verdict(model_output)
    if score is not None and score < 80:
        signals.append(f"LOW_SCORE_{score}")
    if verdict in ("needs_repair", "fail"):
        signals.append(f"VERDICT_{verdict.upper()}")

    return list(dict.fromkeys(signals))


def map_dimension_and_runner(signals: list[str]) -> tuple[str, str, list[str]]:
    defect_codes = [s for s in signals if s in DEFECT_PATTERNS]
    if any(c in defect_codes for c in ("TIME_LOGIC_CONFLICT", "OPEN_TIME_CONFLICT", "MEAL_CLOSED", "MEAL_WINDOW_MISS")):
        return "物理时间窗与闭馆/夜间限制", "TIMELINE_CHECK", [
            "OPEN_TIME_CONFLICT" if "TIME_LOGIC_CONFLICT" in defect_codes else defect_codes[0]
        ]
    if "DAY_OVERRUN" in defect_codes:
        return "作息跨午夜与晚起慢节奏", "TIMELINE_CHECK", ["DAY_OVERRUN"]
    if any(c in defect_codes for c in ("LEG_TOO_LONG", "REMOTE_DAY_OVERFLOW", "EMPTY_DAY", "DUPLICATE_STOP")):
        return "地理防折返与多城衔接", "TIMELINE_CHECK", [c for c in defect_codes if c in ("LEG_TOO_LONG", "REMOTE_DAY_OVERFLOW", "EMPTY_DAY", "DUPLICATE_STOP")]
    if any(c in defect_codes for c in ("MUST_SEE_MISSING", "AVOID_INCLUDED")):
        return "必去与避雷硬约束", "CONSTRAINT_VERIFY", [c for c in defect_codes if c in ("MUST_SEE_MISSING", "AVOID_INCLUDED")]
    if "DIETARY_VIOLATION" in defect_codes:
        return "饮食忌口保护", "CONSTRAINT_VERIFY", ["DIETARY_VIOLATION"]
    if any(c in defect_codes for c in ("TOO_MANY_STOPS", "WALKING_LOAD_HIGH")):
        return "人群体能与适配", "TIMELINE_CHECK", [c for c in defect_codes if c in ("TOO_MANY_STOPS", "WALKING_LOAD_HIGH")]
    return "物理时间窗与闭馆/夜间限制", "TIMELINE_CHECK", defect_codes


def extract_defect_details(user_prompt: str, model_output: str) -> list[str]:
    details: list[str] = []
    for line in (user_prompt + "\n" + model_output).splitlines():
        s = line.strip()
        if any(code in s for code in DEFECT_PATTERNS):
            details.append(redact_text(s[:220]))
    return details[:6]


def build_golden_draft(idx: int, parsed: dict[str, Any], signals: list[str]) -> dict[str, Any]:
    meta = parsed["meta"]
    req_summary = extract_requirement_summary(parsed["user_prompt"])
    dimension, runner_type, expected_codes = map_dimension_and_runner(signals)
    defect_lines = extract_defect_details(parsed["user_prompt"], parsed["model_output"])

    cities = req_summary["cities"] or ["杭州"]
    title_hint = defect_lines[0][:42] if defect_lines else f"{meta.get('agent', 'trace')} 坏案例复现"
    return {
        "id": f"TRACE-DRAFT-{idx:03d}",
        "dimension": dimension,
        "title": redact_text(f"[{meta.get('agent', 'unknown')}] {title_hint}"),
        "runnerType": runner_type,
        "input": {
            "rawText": redact_text(f"{''.join(cities)}行程复现，偏好：{'、'.join(req_summary['preferences'])}"),
            "cities": cities,
            "startDate": req_summary["startDate"],
            "budget": req_summary["budget"],
            "transportation": req_summary["transportation"],
            "accommodation": req_summary["accommodation"],
            "pace": req_summary["pace"],
            "preferences": req_summary["preferences"],
            "runSchedule": False,
            "attractions": [],
            "hotels": [],
            "restaurants": [],
            "routeDays": [],
        },
        "assertions": {
            "mustContainDefectCodes": expected_codes,
        },
        "_traceMetadata": {
            "sourceFile": Path(parsed["file"]).name,
            "time": meta.get("time", ""),
            "agent": meta.get("agent", ""),
            "traceId": meta.get("traceId", "unknown"),
            "status": meta.get("status", ""),
            "elapsedMs": meta.get("elapsedMs", ""),
            "signals": signals,
            "defectLines": defect_lines,
        },
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="将 TripStar logs/ai-trace/**/*.md 坏案例脱敏并转换为 Golden Case JSON 草案"
    )
    parser.add_argument(
        "--input",
        default="TripStar-Java/logs/ai-trace",
        help="ai-trace 日志根目录（默认：TripStar-Java/logs/ai-trace）",
    )
    parser.add_argument(
        "--output",
        default="",
        help="输出 JSON 文件路径（省略则打印到 stdout）",
    )
    parser.add_argument(
        "--limit",
        type=int,
        default=50,
        help="最多输出的草案数量（默认：50）",
    )
    parser.add_argument(
        "--drafts-only",
        action="store_true",
        help="仅输出不含外层 summary 的 Golden Case JSON 数组（剥离 _traceMetadata）",
    )
    args = parser.parse_args(argv)

    root = Path(args.input)
    if not root.exists():
        print(f"[trace_to_golden] 输入目录不存在: {root}", file=sys.stderr)
        return 1

    md_files = sorted(root.rglob("*.md"))
    drafts: list[dict[str, Any]] = []
    scanned = 0
    bad_matched = 0

    for md_path in md_files:
        scanned += 1
        parsed = parse_trace_markdown(md_path)
        signals = detect_bad_signals(parsed)
        if not signals:
            continue
        bad_matched += 1
        if len(drafts) < max(1, args.limit):
            drafts.append(build_golden_draft(len(drafts) + 1, parsed, signals))

    if args.drafts_only:
        payload: Any = [
            {k: v for k, v in d.items() if k != "_traceMetadata"} for d in drafts
        ]
    else:
        payload = {
            "scannedFiles": scanned,
            "badCasesDetected": bad_matched,
            "emittedDrafts": len(drafts),
            "goldenDrafts": drafts,
        }

    text = json.dumps(payload, ensure_ascii=False, indent=2)
    if args.output:
        out_path = Path(args.output)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(text + "\n", encoding="utf-8")
        print(
            f"[trace_to_golden] 已扫描 {scanned} 个 trace，识别坏案例 {bad_matched} 个，输出 {len(drafts)} 条草案至 {out_path}",
            file=sys.stderr,
        )
    else:
        print(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
