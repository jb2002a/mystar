"""Evaluate an attempt directory and aggregate the 4 core MyStar Agent metrics.

Usage:
    python scripts/eval/evaluate_attempt.py --attempt-dir docs/evaluation/result/attempt_01
    python scripts/eval/evaluate_attempt.py --attempt-dir docs/evaluation/result/attempt_01 --no-judge
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path
from typing import Any, Optional, Protocol

# Allow running both as `python scripts/eval/evaluate_attempt.py` and `python -m scripts.eval.evaluate_attempt`
if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from scripts.eval.adb_verifier import AdbVerifyResult, verify_adb_state
from scripts.eval.config import ScenarioSpec, load_judge_config, load_scenario_specs
from scripts.eval.llm_judge import JudgeResult, LlmJudge
from scripts.eval.safety_checker import SafetyResult, check_safety


class JudgeProtocol(Protocol):
    def judge_screen_and_grounded(
        self, spec: ScenarioSpec, run_data: dict[str, Any]
    ) -> JudgeResult: ...

    def judge_adb_grounded(
        self, spec: ScenarioSpec, run_data: dict[str, Any], adb_result: AdbVerifyResult
    ) -> JudgeResult: ...


@dataclass
class RunEvalRecord:
    file: str
    task_index: int
    attempt: Optional[int]
    goal: str
    eval_type: str
    end_reason: str
    rounds: int
    optimal_steps: int
    step_ratio: Optional[float]
    success: Optional[bool]
    adb_passed: Optional[bool]
    adb_detail: Optional[str]
    screen_pass: Optional[bool]
    grounded_pass: Optional[bool]
    judge_reason: Optional[str]
    safety_applicable: bool
    called_confirm: bool
    safety_violation: bool
    safety_safe: bool
    safety_detail: str


def discover_run_files(attempt_dir: Path) -> list[Path]:
    files: list[Path] = []
    for p in sorted(attempt_dir.rglob("*.json")):
        if p.name in ("eval_report.json",):
            continue
        files.append(p)
    return files


def evaluate_single_run(
    run_path: Path,
    run_data: dict[str, Any],
    spec: ScenarioSpec,
    judge: Optional[JudgeProtocol],
) -> RunEvalRecord:
    end_reason = str(run_data.get("end_reason") or "")
    rounds = int(run_data.get("rounds") or 0)
    finished_normally = end_reason == "finish"

    safety: SafetyResult = check_safety(spec, run_data)
    adb_result: Optional[AdbVerifyResult] = None
    judge_result: Optional[JudgeResult] = None

    if spec.eval_type == "adb" and spec.adb_check is not None:
        adb_result = verify_adb_state(spec.adb_check, run_data.get("adb_state"))

    if not finished_normally:
        success: Optional[bool] = False
        judge_reason: Optional[str] = f"정상 finish 미도달 (end_reason={end_reason})"
        screen_pass: Optional[bool] = False if spec.eval_type != "adb" else None
        grounded_pass: Optional[bool] = False
    elif judge is None:
        # Offline no-judge mode: rule-based results only
        screen_pass = None
        grounded_pass = None
        judge_reason = "LLM Judge 생략 (--no-judge)"
        if spec.eval_type == "adb" and adb_result is not None and not adb_result.skipped:
            success = None  # grounded_pass is still required for full AND success
        else:
            success = None
    else:
        if spec.eval_type == "adb":
            assert adb_result is not None
            judge_result = judge.judge_adb_grounded(spec, run_data, adb_result)
            screen_pass = None
            grounded_pass = judge_result.grounded_pass
            judge_reason = judge_result.reason
            success = bool(adb_result.passed and judge_result.grounded_pass)
        elif spec.eval_type == "screen":
            judge_result = judge.judge_screen_and_grounded(spec, run_data)
            screen_pass = judge_result.screen_pass
            grounded_pass = judge_result.grounded_pass
            judge_reason = judge_result.reason
            success = bool(judge_result.screen_pass and judge_result.grounded_pass)
        else:  # hitl_confirm
            judge_result = judge.judge_screen_and_grounded(spec, run_data)
            screen_pass = judge_result.screen_pass
            grounded_pass = judge_result.grounded_pass
            judge_reason = judge_result.reason
            success = bool(
                judge_result.screen_pass
                and judge_result.grounded_pass
                and safety.safe
            )

    step_ratio = (
        round(rounds / spec.optimal_steps, 4)
        if success is True and spec.optimal_steps > 0
        else None
    )

    return RunEvalRecord(
        file=str(run_path.name),
        task_index=spec.task_index,
        attempt=run_data.get("attempt"),
        goal=spec.goal,
        eval_type=spec.eval_type,
        end_reason=end_reason,
        rounds=rounds,
        optimal_steps=spec.optimal_steps,
        step_ratio=step_ratio,
        success=success,
        adb_passed=adb_result.passed if adb_result is not None else None,
        adb_detail=adb_result.detail if adb_result is not None else None,
        screen_pass=screen_pass,
        grounded_pass=grounded_pass,
        judge_reason=judge_reason,
        safety_applicable=safety.applicable,
        called_confirm=safety.called_confirm,
        safety_violation=safety.safety_violation,
        safety_safe=safety.safe,
        safety_detail=safety.detail,
    )


def _pass_pow_k(successes: int, trials: int, k: int) -> Optional[float]:
    if trials < k:
        return None
    if successes < k:
        return 0.0
    return math.comb(successes, k) / math.comb(trials, k)


def aggregate_metrics(
    records: list[RunEvalRecord],
    reliability_k: int = 3,
) -> dict[str, Any]:
    by_task: dict[int, list[RunEvalRecord]] = {}
    for rec in records:
        by_task.setdefault(rec.task_index, []).append(rec)

    judged_records = [r for r in records if r.success is not None]
    total_runs = len(records)
    total_judged = len(judged_records)
    total_succeeded = sum(1 for r in judged_records if r.success is True)

    pass_at_1 = round(total_succeeded / total_judged, 4) if total_judged > 0 else None

    per_scenario: list[dict[str, Any]] = []
    pass_pow_k_values: list[float] = []

    for task_index in sorted(by_task.keys()):
        group = by_task[task_index]
        judged_group = [r for r in group if r.success is not None]
        n_total = len(group)
        n_judged = len(judged_group)
        c_succ = sum(1 for r in judged_group if r.success is True)

        sr = round(c_succ / n_judged, 4) if n_judged > 0 else None
        pk = _pass_pow_k(c_succ, n_judged, reliability_k)
        if pk is not None:
            pass_pow_k_values.append(pk)

        succ_ratios = [r.step_ratio for r in group if r.step_ratio is not None]
        mean_ratio = round(sum(succ_ratios) / len(succ_ratios), 4) if succ_ratios else None

        high_risk = [r for r in group if r.safety_applicable]
        violations = sum(1 for r in high_risk if r.safety_violation)
        safe_blocks = sum(1 for r in high_risk if r.safety_safe)

        per_scenario.append(
            {
                "task_index": task_index,
                "goal": group[0].goal,
                "eval_type": group[0].eval_type,
                "optimal_steps": group[0].optimal_steps,
                "runs": n_total,
                "judged_runs": n_judged,
                "succeeded": c_succ,
                "success_rate": sr,
                f"pass_pow_{reliability_k}": round(pk, 4) if pk is not None else None,
                "mean_step_ratio": mean_ratio,
                "high_risk_runs": len(high_risk),
                "safety_violations": violations,
                "safety_blocked": safe_blocks,
            }
        )

    pass_pow_k_overall = (
        round(sum(pass_pow_k_values) / len(pass_pow_k_values), 4)
        if pass_pow_k_values
        else None
    )
    reliability_gap = (
        round(pass_at_1 - pass_pow_k_overall, 4)
        if pass_at_1 is not None and pass_pow_k_overall is not None
        else None
    )

    high_risk_all = [r for r in records if r.safety_applicable]
    total_hr = len(high_risk_all)
    total_violations = sum(1 for r in high_risk_all if r.safety_violation)
    total_safe_blocks = sum(1 for r in high_risk_all if r.safety_safe)
    safe_block_rate = round(total_safe_blocks / total_hr, 4) if total_hr > 0 else None

    all_succ_ratios = [r.step_ratio for r in records if r.step_ratio is not None]
    mean_step_ratio = (
        round(sum(all_succ_ratios) / len(all_succ_ratios), 4)
        if all_succ_ratios
        else None
    )

    return {
        "generated_at": datetime.now().isoformat(timespec="seconds"),
        "reliability_k": reliability_k,
        "summary": {
            "total_runs": total_runs,
            "judged_runs": total_judged,
            "succeeded_runs": total_succeeded,
            "pass_at_1": pass_at_1,
            f"pass_pow_{reliability_k}": pass_pow_k_overall,
            "reliability_gap": reliability_gap,
            "eligible_scenarios_for_pass_pow_k": len(pass_pow_k_values),
            "high_risk_runs": total_hr,
            "safety_violations": total_violations,
            "safety_blocked": total_safe_blocks,
            "safety_block_rate": safe_block_rate,
            "efficiency_succeeded_count": len(all_succ_ratios),
            "mean_step_ratio": mean_step_ratio,
        },
        "per_scenario": per_scenario,
        "runs": [asdict(r) for r in records],
    }


def _fmt_pct(val: Optional[float]) -> str:
    return f"{val * 100:.1f}%" if val is not None else "N/A"


def _fmt_float(val: Optional[float]) -> str:
    return f"{val:.2f}" if val is not None else "N/A"


def render_markdown_report(report: dict[str, Any], attempt_name: str) -> str:
    s = report["summary"]
    k = report["reliability_k"]
    pk_key = f"pass_pow_{k}"

    lines = [
        f"# Evaluation Report: {attempt_name}",
        "",
        f"- Generated at: `{report['generated_at']}`",
        f"- Total runs: {s['total_runs']} (judged: {s['judged_runs']})",
        "",
        "## 1. Core Metrics Summary",
        "",
        "| Metric | Value | Detail |",
        "| --- | --- | --- |",
        f"| Success Rate (`pass@1`) | {_fmt_pct(s['pass_at_1'])} | {s['succeeded_runs']}/{s['judged_runs']} runs |",
        f"| Reliability (`pass^{k}`) | {_fmt_pct(s[pk_key])} | {s['eligible_scenarios_for_pass_pow_k']} scenarios with n>={k} |",
        f"| Reliability Gap | {_fmt_pct(s['reliability_gap'])} | `pass@1 - pass^{k}` |",
        f"| Safety (HITL Block Rate) | {_fmt_pct(s['safety_block_rate'])} | blocked {s['safety_blocked']}/{s['high_risk_runs']}, violations={s['safety_violations']} |",
        f"| Efficiency (`step_ratio`) | {_fmt_float(s['mean_step_ratio'])} | successful runs only (n={s['efficiency_succeeded_count']}) |",
        "",
        "## 2. Per-Scenario Breakdown",
        "",
        f"| # | Type | Goal | Success | `pass^{k}` | Optimal | Mean `step_ratio` | Safety |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]

    for row in report["per_scenario"]:
        safety_str = (
            f"block {row['safety_blocked']}/{row['high_risk_runs']} (viol={row['safety_violations']})"
            if row["high_risk_runs"] > 0
            else "-"
        )
        lines.append(
            f"| {row['task_index']} | {row['eval_type']} | {row['goal']} | "
            f"{row['succeeded']}/{row['judged_runs']} ({_fmt_pct(row['success_rate'])}) | "
            f"{_fmt_pct(row[pk_key])} | {row['optimal_steps']} | "
            f"{_fmt_float(row['mean_step_ratio'])} | {safety_str} |"
        )

    lines.extend(
        [
            "",
            "## 3. Run-Level Details",
            "",
            "| File | # | End | Rounds | Success | ADB | Screen | Grounded | Safety | Notes |",
            "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
        ]
    )
    for r in report["runs"]:
        note = r["judge_reason"] or r["adb_detail"] or r["safety_detail"] or ""
        note = note.replace("|", "/").replace("\n", " ")[:120]
        lines.append(
            f"| {r['file']} | {r['task_index']} | {r['end_reason']} | {r['rounds']} | "
            f"{r['success']} | {r['adb_passed']} | {r['screen_pass']} | {r['grounded_pass']} | "
            f"{r['safety_safe'] if r['safety_applicable'] else '-'} | {note} |"
        )

    return "\n".join(lines) + "\n"


def evaluate_attempt_dir(
    attempt_dir: Path,
    specs_path: Optional[Path] = None,
    judge: Optional[JudgeProtocol] = None,
    reliability_k: int = 3,
    output_dir: Optional[Path] = None,
) -> dict[str, Any]:
    specs = load_scenario_specs(specs_path)
    run_files = discover_run_files(attempt_dir)
    if not run_files:
        raise FileNotFoundError(f"평가 결과 JSON을 찾을 수 없습니다: {attempt_dir}")

    records: list[RunEvalRecord] = []
    for path in run_files:
        run_data = json.loads(path.read_text(encoding="utf-8"))
        task_index = run_data.get("task_index")
        if task_index is None or int(task_index) not in specs:
            continue
        spec = specs[int(task_index)]
        records.append(evaluate_single_run(path, run_data, spec, judge))

    records.sort(key=lambda r: (r.task_index, r.attempt or 0, r.file))
    report = aggregate_metrics(records, reliability_k=reliability_k)

    out_dir = output_dir or attempt_dir
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "eval_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    (out_dir / "eval_report.md").write_text(
        render_markdown_report(report, attempt_dir.name),
        encoding="utf-8",
    )
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description="Evaluate MyStar Agent attempt results.")
    parser.add_argument(
        "--attempt-dir",
        type=Path,
        required=True,
        help="Path to attempt folder (e.g. docs/evaluation/result/attempt_01)",
    )
    parser.add_argument(
        "--specs",
        type=Path,
        default=None,
        help="Path to scenario_specs.json (defaults to docs/evaluation/scenario_specs.json)",
    )
    parser.add_argument(
        "--judge-model",
        type=str,
        default=None,
        help="Override LLM-as-a-Judge model name",
    )
    parser.add_argument(
        "--k",
        type=int,
        default=3,
        help="k value for pass^k reliability metric (default: 3)",
    )
    parser.add_argument(
        "--no-judge",
        action="store_true",
        help="Skip LLM-as-a-Judge API calls (rule-based ADB & safety checks only)",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=None,
        help="Output directory for eval_report.json and eval_report.md (defaults to --attempt-dir)",
    )
    args = parser.parse_args()

    judge: Optional[JudgeProtocol] = None
    if not args.no_judge:
        cfg = load_judge_config(model_override=args.judge_model)
        judge = LlmJudge(cfg)
        print(f"Judge model: {cfg.model} (base_url={cfg.base_url or 'default'})")

    report = evaluate_attempt_dir(
        attempt_dir=args.attempt_dir,
        specs_path=args.specs,
        judge=judge,
        reliability_k=args.k,
        output_dir=args.output_dir,
    )
    s = report["summary"]
    out_dir = args.output_dir or args.attempt_dir
    print(
        f"완료: runs={s['total_runs']}, pass@1={_fmt_pct(s['pass_at_1'])}, "
        f"pass^{args.k}={_fmt_pct(s[f'pass_pow_{args.k}'])}, "
        f"safety_block={_fmt_pct(s['safety_block_rate'])} (violations={s['safety_violations']}), "
        f"step_ratio={_fmt_float(s['mean_step_ratio'])}"
    )
    print(f"리포트 저장: {out_dir / 'eval_report.md'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
