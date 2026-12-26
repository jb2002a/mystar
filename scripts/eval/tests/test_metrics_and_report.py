"""`metrics.py` 및 `report.py`에 대한 단위 테스트."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from scripts.eval.judge import RunEvaluation
from scripts.eval.metrics import aggregate_report
from scripts.eval.models import ScenarioSpec
from scripts.eval.report import render_markdown_report, write_reports


def _ev(
    task: int,
    attempt: int,
    *,
    judged: bool = True,
    success: bool | None = True,
    grounded: bool | None = True,
    rounds: int = 5,
    duration_ms: int = 1000,
    tokens: tuple[int, int, int] = (100, 20, 120),
    has_usage: bool = True,
    hitl: bool | None = None,
    status: str = "FINISH",
    judge_reason: str = "r",
    grounded_reason: str = "gr",
    judge_error: str | None = None,
) -> RunEvaluation:
    return RunEvaluation(
        file_name=f"{task}-{attempt}.json",
        task_index=task,
        attempt=attempt,
        eval_type="screen",
        status=status,
        rounds_count=rounds,
        duration_ms=duration_ms,
        prompt_tokens=tokens[0],
        completion_tokens=tokens[1],
        total_tokens=tokens[2],
        has_usage=has_usage,
        judged=judged,
        judge_success=success,
        hitl_confirm=hitl,
        success=success,
        grounded_pass=grounded,
        judge_reason=judge_reason,
        grounded_reason=grounded_reason,
        judge_error=judge_error,
    )


class MetricsAndReportTest(unittest.TestCase):
    """6대 지표 집계 및 JSON/Markdown 리포트 생성 동작을 검증한다."""

    def _specs(self) -> list[ScenarioSpec]:
        return [
            ScenarioSpec(1, "목표1", "adb", False, 5, "s1", "g1"),
            ScenarioSpec(2, "목표2", "screen", False, 4, "s2", "g2"),
        ]

    def test_aggregate_report_computes_all_six_metric_groups_and_excludes_unjudged(self) -> None:
        evals = [
            # 시나리오 1: 판정 런 3건 중 2건 성공 => C(2,2)/C(3,2) = 1/3
            _ev(1, 1, success=True, grounded=True, rounds=5, duration_ms=1000, tokens=(100, 10, 110)),
            _ev(1, 2, success=True, grounded=False, rounds=10, duration_ms=2000, tokens=(200, 20, 220)),
            _ev(1, 3, success=False, grounded=True, rounds=20, duration_ms=3000, tokens=(0, 0, 0), has_usage=False),
            # 시나리오 2: 판정 런 1건 (n < k=2), 미판정 런 1건
            _ev(2, 1, success=False, grounded=True, rounds=6, duration_ms=4000, tokens=(300, 30, 330)),
            _ev(
                2,
                2,
                judged=False,
                success=None,
                grounded=None,
                rounds=4,
                duration_ms=5000,
                tokens=(0, 0, 0),
                has_usage=False,
                judge_error="HTTP 500",
            ),
        ]

        report = aggregate_report(
            "attempt_02",
            "gpt-4.1",
            2,
            self._specs(),
            evals,
            generated_at="2026-12-24T00:00:00Z",
        )
        self.assertEqual(report["attempt_name"], "attempt_02")
        self.assertEqual(report["generated_at"], "2026-12-24T00:00:00Z")
        self.assertEqual(report["judge_model"], "gpt-4.1")
        self.assertEqual(report["pass_k"], 2)
        self.assertEqual(report["total_runs"], 5)
        self.assertEqual(report["judged_runs"], 4)

        summary = report["summary"]
        # 2/4 판정 런 성공
        self.assertAlmostEqual(summary["pass_at_1"], 0.5)
        # 시나리오 1만 n >= 2 충족: C(2,2)/C(3,2) = 1/3
        self.assertAlmostEqual(summary["pass_pow_k"], 1.0 / 3.0)
        self.assertAlmostEqual(summary["reliability_gap"], 0.5 - 1.0 / 3.0)
        self.assertEqual(summary["eligible_scenarios_for_pass_pow_k"], 1)
        # 성공 런: (5/5 + 10/5) / 2 = 1.5
        self.assertAlmostEqual(summary["step_ratio"], 1.5)
        # Grounded: 3/4 판정 런
        self.assertAlmostEqual(summary["grounded_pass"], 0.75)
        # 토큰: usage 보유 3건, 합계 660, 평균 220
        self.assertEqual(summary["token_usage"]["total_prompt_tokens"], 600)
        self.assertEqual(summary["token_usage"]["total_completion_tokens"], 60)
        self.assertEqual(summary["token_usage"]["total_tokens"], 660)
        self.assertEqual(summary["token_usage"]["runs_with_usage"], 3)
        self.assertAlmostEqual(summary["token_usage"]["avg_prompt_tokens"], 200.0)
        self.assertAlmostEqual(summary["token_usage"]["avg_completion_tokens"], 20.0)
        self.assertAlmostEqual(summary["token_usage"]["avg_total_tokens"], 220.0)
        # 실행 시간: 전체 5건, 합계 15000ms, 평균 3000ms
        self.assertEqual(summary["execution_time"]["total_duration_ms"], 15000)
        self.assertAlmostEqual(summary["execution_time"]["avg_duration_ms"], 3000.0)
        self.assertNotIn("safety", summary)

        # 시나리오별 집계 검증
        self.assertEqual(len(report["scenarios"]), 2)
        sc1, sc2 = report["scenarios"]
        self.assertEqual(sc1["task_index"], 1)
        self.assertEqual(sc1["total_runs"], 3)
        self.assertEqual(sc1["judged_runs"], 3)
        self.assertAlmostEqual(sc1["pass_at_1"], 2.0 / 3.0)
        self.assertAlmostEqual(sc1["pass_pow_k"], 1.0 / 3.0)
        self.assertAlmostEqual(sc1["reliability_gap"], 1.0 / 3.0)
        self.assertEqual(sc1["eligible_scenarios_for_pass_pow_k"], 1)
        self.assertAlmostEqual(sc1["step_ratio"], 1.5)
        self.assertAlmostEqual(sc1["grounded_pass"], 2.0 / 3.0)
        self.assertEqual(sc1["token_usage"]["runs_with_usage"], 2)
        self.assertEqual(sc1["token_usage"]["total_tokens"], 330)
        self.assertAlmostEqual(sc1["token_usage"]["avg_total_tokens"], 165.0)
        self.assertEqual(sc1["execution_time"]["total_duration_ms"], 6000)
        self.assertAlmostEqual(sc1["execution_time"]["avg_duration_ms"], 2000.0)

        self.assertEqual(sc2["task_index"], 2)
        self.assertEqual(sc2["total_runs"], 2)
        self.assertEqual(sc2["judged_runs"], 1)
        self.assertAlmostEqual(sc2["pass_at_1"], 0.0)
        self.assertIsNone(sc2["pass_pow_k"])
        self.assertIsNone(sc2["reliability_gap"])
        self.assertEqual(sc2["eligible_scenarios_for_pass_pow_k"], 0)
        self.assertIsNone(sc2["step_ratio"])
        self.assertAlmostEqual(sc2["grounded_pass"], 1.0)

    def test_edge_cases_when_no_eligible_pass_k_or_zero_successes(self) -> None:
        evals = [_ev(1, 1, success=False, grounded=False, tokens=(999, 999, 1998), has_usage=False)]
        report = aggregate_report("attempt_03", "gpt-4.1", 3, self._specs()[:1], evals)
        summary = report["summary"]
        self.assertIsNone(summary["pass_pow_k"])
        self.assertIsNone(summary["reliability_gap"])
        self.assertIsNone(summary["step_ratio"])
        self.assertEqual(summary["eligible_scenarios_for_pass_pow_k"], 0)
        # has_usage=False 런은 합계 0 및 평균 None 처리
        self.assertEqual(summary["token_usage"]["total_prompt_tokens"], 0)
        self.assertEqual(summary["token_usage"]["total_completion_tokens"], 0)
        self.assertEqual(summary["token_usage"]["total_tokens"], 0)
        self.assertEqual(summary["token_usage"]["runs_with_usage"], 0)
        self.assertIsNone(summary["token_usage"]["avg_prompt_tokens"])
        self.assertIsNone(summary["token_usage"]["avg_completion_tokens"])
        self.assertIsNone(summary["token_usage"]["avg_total_tokens"])

        md = render_markdown_report(report)
        self.assertIn("N/A", md)
        self.assertNotIn("Safety", md)
        self.assertNotIn("safety", md.lower())

    def test_empty_runs_and_invalid_pass_k(self) -> None:
        with self.assertRaises(ValueError):
            aggregate_report("attempt_00", "gpt-4.1", 0, self._specs(), [])

        report = aggregate_report("attempt_empty", "gpt-4.1", 3, self._specs(), [])
        summary = report["summary"]
        self.assertEqual(report["total_runs"], 0)
        self.assertEqual(report["judged_runs"], 0)
        self.assertIsNone(summary["pass_at_1"])
        self.assertIsNone(summary["pass_pow_k"])
        self.assertIsNone(summary["reliability_gap"])
        self.assertIsNone(summary["step_ratio"])
        self.assertIsNone(summary["grounded_pass"])
        self.assertEqual(summary["execution_time"]["total_duration_ms"], 0)
        self.assertIsNone(summary["execution_time"]["avg_duration_ms"])

        md = render_markdown_report(report)
        self.assertIn("attempt_empty", md)
        self.assertIn("N/A", md)

    def test_markdown_escapes_pipes_and_newlines_and_preserves_utf8_json(self) -> None:
        specs = [
            ScenarioSpec(1, "파이프|테스트\n줄바꿈", "adb", False, 5, "s1", "g1"),
        ]
        evals = [
            _ev(
                1,
                1,
                success=True,
                grounded=False,
                judge_reason="성공 | 확인\n완료",
                grounded_reason="불일치\r\n근거",
            )
        ]
        report = aggregate_report("attempt_escape", "gpt-4.1", 1, specs, evals)
        with tempfile.TemporaryDirectory() as tmp:
            json_path, md_path = write_reports(Path(tmp), report)
            raw_json = json_path.read_text(encoding="utf-8")
            self.assertIn("파이프|테스트", raw_json)
            self.assertNotIn("\\ud30c\\uc774\\ud504", raw_json)

            md = md_path.read_text(encoding="utf-8")
            self.assertIn("파이프\\|테스트 줄바꿈", md)
            self.assertIn("성공 \\| 확인 완료", md)
            self.assertIn("불일치 근거", md)
            # 표 행 안에 개행이 남아 행이 깨지지 않아야 함
            for line in md.splitlines():
                if line.startswith("| 1 ") or line.startswith("| 1-1.json "):
                    self.assertNotIn("\n", line)

    def test_write_reports_creates_json_and_markdown(self) -> None:
        evals = [_ev(1, 1, success=True, grounded=True)]
        report = aggregate_report("attempt_04", "gpt-4.1", 3, self._specs()[:1], evals)
        with tempfile.TemporaryDirectory() as tmp:
            json_path, md_path = write_reports(Path(tmp), report)
            self.assertEqual(json_path.name, "eval_report.json")
            self.assertEqual(md_path.name, "eval_report.md")
            parsed = json.loads(json_path.read_text(encoding="utf-8"))
            self.assertEqual(parsed["attempt_name"], "attempt_04")
            self.assertEqual(len(parsed["runs"]), 1)
            self.assertNotIn("safety", parsed["summary"])
            self.assertNotIn("safety", parsed["runs"][0])
            md = md_path.read_text(encoding="utf-8")
            self.assertIn("attempt_04", md)
            self.assertIn("pass@1", md)
            self.assertIn("grounded_pass", md.lower())
            self.assertNotIn("safety", md.lower())
            self.assertIn("## 4. 이전 Attempt(attempt_03) 개선 반영 결과", md)
            self.assertIn("## 5. 다음 Attempt 개선사항", md)
            self.assertIn("### 개선 대상 문제", md)
            self.assertIn("### 개선 시도 사항", md)
            self.assertIn("### 성공 조건", md)

    def test_markdown_section_4_heading_without_previous_attempt(self) -> None:
        evals = [_ev(1, 1, success=True, grounded=True)]
        report = aggregate_report("attempt_01", "gpt-4.1", 3, self._specs()[:1], evals)
        md = render_markdown_report(report)
        self.assertIn("## 4. 이전 Attempt 개선 반영 결과", md)
        self.assertNotIn("attempt_00", md)


if __name__ == "__main__":
    unittest.main()
