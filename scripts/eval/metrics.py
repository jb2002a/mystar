"""평가 결과 6대 지표(pass@1, pass^k, step_ratio, grounded_pass, 토큰, 실행 시간) 집계기."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import asdict
from datetime import datetime, timezone
import math
from typing import Any

from scripts.eval.judge import RunEvaluation
from scripts.eval.models import ScenarioSpec


def _build_token_usage(evaluations: list[RunEvaluation]) -> dict[str, Any]:
    """실행 평가 목록에서 토큰 합계 및 `has_usage=True` 기준 평균을 계산한다."""
    usage_runs = [ev for ev in evaluations if ev.has_usage]
    runs_with_usage = len(usage_runs)
    total_prompt = sum(ev.prompt_tokens for ev in usage_runs)
    total_completion = sum(ev.completion_tokens for ev in usage_runs)
    total_tokens = sum(ev.total_tokens for ev in usage_runs)

    return {
        "total_prompt_tokens": total_prompt,
        "total_completion_tokens": total_completion,
        "total_tokens": total_tokens,
        "runs_with_usage": runs_with_usage,
        "avg_prompt_tokens": (total_prompt / runs_with_usage) if runs_with_usage > 0 else None,
        "avg_completion_tokens": (
            (total_completion / runs_with_usage) if runs_with_usage > 0 else None
        ),
        "avg_total_tokens": (total_tokens / runs_with_usage) if runs_with_usage > 0 else None,
    }


def _build_execution_time(evaluations: list[RunEvaluation]) -> dict[str, Any]:
    """실행 평가 목록에서 전체 및 평균 실행 시간(ms)을 계산한다."""
    total_runs = len(evaluations)
    total_duration_ms = sum(ev.duration_ms for ev in evaluations)
    return {
        "total_duration_ms": total_duration_ms,
        "avg_duration_ms": (total_duration_ms / total_runs) if total_runs > 0 else None,
    }


def _compute_metric_group(
    evaluations: list[RunEvaluation],
    scenario_counts: list[tuple[int, int]],
    scenarios_by_index: Mapping[int, ScenarioSpec],
    pass_k: int,
) -> dict[str, Any]:
    """주어진 평가 목록과 시나리오별 `(판정 수, 성공 수)` 쌍으로 6대 지표를 계산한다."""
    judged_evals = [ev for ev in evaluations if ev.judged]
    judged_runs = len(judged_evals)
    succeeded_runs = sum(1 for ev in judged_evals if ev.success is True)
    grounded_pass_runs = sum(1 for ev in judged_evals if ev.grounded_pass is True)

    pass_at_1 = (succeeded_runs / judged_runs) if judged_runs > 0 else None
    grounded_pass = (grounded_pass_runs / judged_runs) if judged_runs > 0 else None

    eligible = [(n, c) for n, c in scenario_counts if n >= pass_k]
    eligible_count = len(eligible)
    if eligible_count > 0:
        pass_pow_k: float | None = (
            sum(math.comb(c, pass_k) / math.comb(n, pass_k) for n, c in eligible)
            / eligible_count
        )
    else:
        pass_pow_k = None

    reliability_gap = (
        (pass_at_1 - pass_pow_k)
        if (pass_at_1 is not None and pass_pow_k is not None)
        else None
    )

    step_ratios: list[float] = []
    for ev in judged_evals:
        if ev.success is not True:
            continue
        spec = scenarios_by_index.get(ev.task_index)
        if spec is not None and spec.optimal_steps > 0:
            step_ratios.append(ev.rounds_count / spec.optimal_steps)

    step_ratio = (sum(step_ratios) / len(step_ratios)) if step_ratios else None

    return {
        "succeeded_runs": succeeded_runs,
        "grounded_pass_runs": grounded_pass_runs,
        "pass_at_1": pass_at_1,
        "pass_pow_k": pass_pow_k,
        "reliability_gap": reliability_gap,
        "eligible_scenarios_for_pass_pow_k": eligible_count,
        "step_ratio": step_ratio,
        "grounded_pass": grounded_pass,
        "token_usage": _build_token_usage(evaluations),
        "execution_time": _build_execution_time(evaluations),
    }


def _default_timestamp_utc() -> str:
    """UTC ISO-8601 타임스탬프 문자열(`...Z`)을 생성한다."""
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def aggregate_report(
    attempt_name: str,
    judge_model: str,
    pass_k: int,
    scenarios: list[ScenarioSpec],
    evaluations: list[RunEvaluation],
    generated_at: str | None = None,
) -> dict[str, Any]:
    """시나리오 명세와 개별 런 평가 결과를 집계해 리포트 딕셔너리를 생성한다."""
    if pass_k < 1:
        raise ValueError(f"pass_k는 1 이상의 정수여야 합니다: {pass_k}")

    timestamp = generated_at if generated_at is not None else _default_timestamp_utc()
    scenarios_by_index: dict[int, ScenarioSpec] = {
        spec.task_index: spec for spec in scenarios
    }

    evals_by_task: dict[int, list[RunEvaluation]] = {}
    for ev in evaluations:
        evals_by_task.setdefault(ev.task_index, []).append(ev)

    ordered_indices: list[int] = [spec.task_index for spec in scenarios]
    extra_indices = sorted(idx for idx in evals_by_task if idx not in scenarios_by_index)
    ordered_indices.extend(extra_indices)

    scenario_reports: list[dict[str, Any]] = []
    all_scenario_counts: list[tuple[int, int]] = []

    for task_index in ordered_indices:
        task_evals = evals_by_task.get(task_index, [])
        judged_count = sum(1 for ev in task_evals if ev.judged)
        succeeded_count = sum(1 for ev in task_evals if ev.judged and ev.success is True)
        all_scenario_counts.append((judged_count, succeeded_count))

        metrics = _compute_metric_group(
            evaluations=task_evals,
            scenario_counts=[(judged_count, succeeded_count)],
            scenarios_by_index=scenarios_by_index,
            pass_k=pass_k,
        )
        spec = scenarios_by_index.get(task_index)
        eval_type = (
            spec.eval_type
            if spec is not None
            else (task_evals[0].eval_type if task_evals else "unknown")
        )

        scenario_reports.append(
            {
                "task_index": task_index,
                "goal": spec.goal if spec is not None else "",
                "eval_type": eval_type,
                "optimal_steps": spec.optimal_steps if spec is not None else None,
                "total_runs": len(task_evals),
                "judged_runs": judged_count,
                **metrics,
            }
        )

    summary = _compute_metric_group(
        evaluations=evaluations,
        scenario_counts=all_scenario_counts,
        scenarios_by_index=scenarios_by_index,
        pass_k=pass_k,
    )

    sorted_evals = sorted(
        evaluations,
        key=lambda ev: (ev.task_index, ev.attempt, ev.file_name),
    )

    return {
        "attempt_name": attempt_name,
        "generated_at": timestamp,
        "judge_model": judge_model,
        "pass_k": pass_k,
        "total_runs": len(evaluations),
        "judged_runs": sum(1 for ev in evaluations if ev.judged),
        "summary": summary,
        "scenarios": scenario_reports,
        "runs": [asdict(ev) for ev in sorted_evals],
    }
