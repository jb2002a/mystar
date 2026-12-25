"""평가 리포트(`eval_report.json` 및 `eval_report.md`) 렌더링 및 저장 모듈."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any


def _escape_md_cell(value: Any) -> str:
    """Markdown 표 셀의 파이프(`|`)와 개행 문자를 이스케이프하고 `None`을 `N/A`로 변환한다."""
    if value is None:
        return "N/A"
    text = str(value).replace("\r\n", "\n").replace("\r", "\n")
    text = " ".join(part for part in text.split("\n"))
    return text.replace("|", "\\|").strip()


def _fmt_pct(value: float | None) -> str:
    """비율 값을 백분율 문자열로 포맷하며 `None`은 `N/A`를 반환한다."""
    if value is None:
        return "N/A"
    return f"{value * 100:.1f}%"


def _fmt_float(value: float | None, digits: int = 2, comma: bool = False) -> str:
    """부동소수점 값을 지정 자릿수로 포맷하며 `None`은 `N/A`를 반환한다."""
    if value is None:
        return "N/A"
    if comma:
        return f"{value:,.{digits}f}"
    return f"{value:.{digits}f}"


def _fmt_bool(value: bool | None) -> str:
    """불리언 값을 문자열로 변환하며 `None`은 `N/A`를 반환한다."""
    if value is None:
        return "N/A"
    return "True" if value else "False"


def _format_run_notes(run: dict[str, Any]) -> str:
    """개별 런의 오류 및 판정 사유를 단일 셀 요약 문자열로 결합한다."""
    parts: list[str] = []
    judge_error = run.get("judge_error")
    judge_reason = run.get("judge_reason")
    grounded_reason = run.get("grounded_reason")

    if judge_error:
        parts.append(f"[Error] {judge_error}")
    if judge_reason:
        parts.append(f"[Success] {judge_reason}")
    if grounded_reason:
        parts.append(f"[Grounded] {grounded_reason}")

    if not parts:
        return "-"
    return _escape_md_cell("; ".join(parts))


def _previous_attempt_heading(attempt_name: Any) -> str:
    """이전 Attempt 개선 반영 결과 섹션 제목을 생성한다."""
    text = _escape_md_cell(attempt_name)
    match = re.fullmatch(r"(.+?)(\d+)", text)
    if match:
        prefix, num_str = match.groups()
        num = int(num_str)
        if num > 1:
            prev_name = f"{prefix}{num - 1:0{len(num_str)}d}"
            return f"## 4. 이전 Attempt({prev_name}) 개선 반영 결과"
    return "## 4. 이전 Attempt 개선 반영 결과"


def render_markdown_report(report: dict[str, Any]) -> str:
    """집계된 리포트 딕셔너리를 Markdown(`eval_report.md`) 문자열로 렌더링한다."""
    attempt_name = report["attempt_name"]
    generated_at = report["generated_at"]
    judge_model = report["judge_model"]
    pass_k = report["pass_k"]
    total_runs = report["total_runs"]
    judged_runs = report["judged_runs"]
    summary = report["summary"]
    scenarios = report.get("scenarios", [])
    runs = report.get("runs", [])

    succeeded_runs = summary.get(
        "succeeded_runs",
        sum(1 for r in runs if r.get("judged") and r.get("success") is True),
    )
    grounded_runs = summary.get(
        "grounded_pass_runs",
        sum(1 for r in runs if r.get("judged") and r.get("grounded_pass") is True),
    )
    eligible_k = summary.get("eligible_scenarios_for_pass_pow_k", 0)

    token_usage = summary["token_usage"]
    exec_time = summary["execution_time"]

    avg_duration_ms = exec_time["avg_duration_ms"]
    avg_duration_str = (
        f"{_fmt_float(avg_duration_ms, 1, comma=True)} ms"
        if avg_duration_ms is not None
        else "N/A"
    )
    avg_duration_sec_detail = (
        f"{avg_duration_ms / 1000.0:.2f} s" if avg_duration_ms is not None else "N/A"
    )

    lines: list[str] = [
        f"# Evaluation Report: {_escape_md_cell(attempt_name)}",
        "",
        f"- Attempt: `{_escape_md_cell(attempt_name)}`",
        f"- Generated at: `{_escape_md_cell(generated_at)}`",
        f"- Judge model: `{_escape_md_cell(judge_model)}`",
        f"- `pass^k`: `{pass_k}`",
        f"- Total runs: {total_runs} (judged: {judged_runs})",
        "",
        "## 1. Core Metrics & Token/Time Summary",
        "",
        "| Metric | Value | Detail |",
        "| --- | --- | --- |",
        (
            f"| Success Rate (`pass@1`) | {_fmt_pct(summary['pass_at_1'])} "
            f"| {succeeded_runs}/{judged_runs} judged runs |"
        ),
        (
            f"| Reliability (`pass^{pass_k}`) | {_fmt_pct(summary['pass_pow_k'])} "
            f"| {eligible_k} scenarios with n>={pass_k} |"
        ),
        (
            f"| Reliability Gap (`reliability_gap`) | {_fmt_pct(summary['reliability_gap'])} "
            f"| `pass@1 - pass^{pass_k}` |"
        ),
        (
            f"| Efficiency (`step_ratio`) | {_fmt_float(summary['step_ratio'], 2)} "
            "| succeeded runs only |"
        ),
        (
            f"| Grounded (`grounded_pass`) | {_fmt_pct(summary['grounded_pass'])} "
            f"| {grounded_runs}/{judged_runs} judged runs |"
        ),
        (
            f"| Token Usage (Total) | {token_usage['total_tokens']:,} "
            f"| prompt={token_usage['total_prompt_tokens']:,}, "
            f"completion={token_usage['total_completion_tokens']:,}, "
            f"runs_with_usage={token_usage['runs_with_usage']} |"
        ),
        (
            f"| Token Usage (Avg per Usage Run) | {_fmt_float(token_usage['avg_total_tokens'], 1, comma=True)} "
            f"| prompt={_fmt_float(token_usage['avg_prompt_tokens'], 1, comma=True)}, "
            f"completion={_fmt_float(token_usage['avg_completion_tokens'], 1, comma=True)} |"
        ),
        (
            f"| Execution Time (Total) | {exec_time['total_duration_ms']:,} ms "
            f"| {exec_time['total_duration_ms'] / 1000.0:.2f} s ({total_runs} runs) |"
        ),
        (
            f"| Execution Time (Avg per Run) | {avg_duration_str} "
            f"| {avg_duration_sec_detail} |"
        ),
        "",
        "## 2. Per-Scenario Breakdown",
        "",
        (
            f"| # | Type | Goal | Runs (Judged) | `pass@1` | `pass^{pass_k}` | `reliability_gap` "
            "| Optimal | `step_ratio` | `grounded_pass` | Avg Tokens | Avg Time (ms) |"
        ),
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]

    for sc in scenarios:
        sc_tokens = sc["token_usage"]
        sc_time = sc["execution_time"]
        lines.append(
            "| "
            + " | ".join(
                [
                    str(sc["task_index"]),
                    _escape_md_cell(sc.get("eval_type")),
                    _escape_md_cell(sc.get("goal")),
                    f"{sc['total_runs']} ({sc['judged_runs']})",
                    _fmt_pct(sc["pass_at_1"]),
                    _fmt_pct(sc["pass_pow_k"]),
                    _fmt_pct(sc["reliability_gap"]),
                    _escape_md_cell(sc.get("optimal_steps")),
                    _fmt_float(sc["step_ratio"], 2),
                    _fmt_pct(sc["grounded_pass"]),
                    _fmt_float(sc_tokens["avg_total_tokens"], 1, comma=True),
                    _fmt_float(sc_time["avg_duration_ms"], 1, comma=True),
                ]
            )
            + " |"
        )

    lines.extend(
        [
            "",
            "## 3. Run-Level Details",
            "",
            (
                "| File | # | Attempt | Status | Rounds | Duration (ms) | Tokens (P/C/T) "
                "| Judged | Success | HITL | `grounded_pass` | Notes |"
            ),
            "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
        ]
    )

    for run in runs:
        if run.get("has_usage"):
            token_cell = (
                f"{run.get('prompt_tokens', 0)}/{run.get('completion_tokens', 0)}"
                f"/{run.get('total_tokens', 0)}"
            )
        else:
            token_cell = "N/A"

        dur = run.get("duration_ms")
        dur_cell = f"{int(dur):,}" if dur is not None else "N/A"

        lines.append(
            "| "
            + " | ".join(
                [
                    _escape_md_cell(run.get("file_name")),
                    _escape_md_cell(run.get("task_index")),
                    _escape_md_cell(run.get("attempt")),
                    _escape_md_cell(run.get("status")),
                    _escape_md_cell(run.get("rounds_count")),
                    dur_cell,
                    token_cell,
                    _fmt_bool(run.get("judged")),
                    _fmt_bool(run.get("success")),
                    _fmt_bool(run.get("hitl_confirm")),
                    _fmt_bool(run.get("grounded_pass")),
                    _format_run_notes(run),
                ]
            )
            + " |"
        )

    lines.extend(
        [
            "",
            _previous_attempt_heading(attempt_name),
            "",
            "## 5. 다음 Attempt 개선사항",
            "",
            "### 외부적 환경요소",
            "",
            "### 개선 시도 사항",
            "",
            "### 성공 조건",
        ]
    )

    return "\n".join(lines) + "\n"


def write_reports(attempt_dir: Path, report: dict[str, Any]) -> tuple[Path, Path]:
    """집계된 리포트를 `eval_report.json`과 `eval_report.md` 파일로 저장한다."""
    attempt_dir.mkdir(parents=True, exist_ok=True)
    json_path = attempt_dir / "eval_report.json"
    md_path = attempt_dir / "eval_report.md"

    json_text = json.dumps(report, indent=2, ensure_ascii=False) + "\n"
    md_text = render_markdown_report(report)

    json_path.write_text(json_text, encoding="utf-8")
    md_path.write_text(md_text, encoding="utf-8")
    return json_path, md_path
