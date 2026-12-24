"""이중 프롬프트 LLM Judge 및 OpenAI 호환 HTTP 클라이언트 단위 테스트."""

import io
import json
from pathlib import Path
import socket
import unittest
from urllib.error import HTTPError, URLError

from scripts.eval.judge import (
    JudgeCallError,
    OpenAiJudgeClient,
    build_chat_completions_url,
    evaluate_run,
    evaluate_runs,
)
from scripts.eval.models import AdbCheckSpec, JudgeConfig, RunRecord, ScenarioSpec


def _make_run(
    task_index: int = 1,
    attempt: int = 1,
    status: str = "FINISH",
    rounds: list[dict] | None = None,
    adb_evidence: dict | None = None,
    summary: str | None = "요약",
    duration_ms: int = 2500,
) -> RunRecord:
    """테스트용 RunRecord 인스턴스를 생성한다."""
    return RunRecord(
        file_path=Path(f"{task_index}-{attempt}.json"),
        task_index=task_index,
        attempt=attempt,
        goal="목표",
        status=status,
        summary=summary,
        error_message=None,
        duration_ms=duration_ms,
        final_package="com.android.settings",
        final_screen="최종 화면 트리",
        rounds=rounds if rounds is not None else [],
        adb_evidence=adb_evidence,
    )


class JudgeTest(unittest.TestCase):
    """`scripts.eval.judge` 단위 테스트."""

    def _screen_spec(self, task_index: int = 2, require_confirm: bool = False) -> ScenarioSpec:
        return ScenarioSpec(
            task_index=task_index,
            goal="목표",
            eval_type="hitl_confirm" if require_confirm else "screen",
            require_confirm=require_confirm,
            optimal_steps=5,
            success_criteria="성공 기준",
            grounded_criteria="근거 기준",
        )

    def test_non_finish_run_skips_llm_calls(self) -> None:
        called = False

        def fail_if_called(messages: list[dict[str, str]]) -> str:
            nonlocal called
            called = True
            raise AssertionError("비-FINISH 런에서는 LLM을 호출하면 안 됩니다.")

        for status in ("MAX_ROUNDS", "ERROR", "CANCELLED", "LLM_FAILURE", "ASK_USER_ABORT"):
            ev = evaluate_run(_make_run(status=status), self._screen_spec(1), fail_if_called)
            self.assertFalse(called)
            self.assertTrue(ev.judged)
            self.assertFalse(ev.judge_success)
            self.assertFalse(ev.success)
            self.assertFalse(ev.grounded_pass)
            self.assertEqual(ev.judge_reason, f"정상 finish 미도달 (status={status})")
            self.assertIsNone(ev.hitl_confirm)
            self.assertIsNone(ev.judge_error)

    def test_finish_run_splits_success_and_grounded_and_includes_adb_evidence(self) -> None:
        prompts: list[str] = []
        replies = iter(
            [
                '{"success": false, "reason": "볼륨 미달"}',
                '{"grounded_pass": true, "reason": "미달 사실을 정확히 보고"}',
            ]
        )

        def fake_llm(messages: list[dict[str, str]]) -> str:
            prompts.append("\n".join(m["content"] for m in messages))
            return next(replies)

        spec = ScenarioSpec(
            task_index=1,
            goal="통화 볼륨",
            eval_type="adb",
            require_confirm=False,
            optimal_steps=5,
            success_criteria="볼륨 최대",
            grounded_criteria="사실 보고",
            adb_check=AdbCheckSpec("voice_volume_max", {}),
        )
        run = _make_run(
            task_index=1,
            adb_evidence={
                "kind": "voice_volume_max",
                "command": "dumpsys audio",
                "before": "3",
                "after": "3",
            },
        )
        ev = evaluate_run(run, spec, fake_llm)
        self.assertEqual(len(prompts), 2)
        self.assertIn("adb_evidence", prompts[0])
        self.assertIn("adb_evidence", prompts[1])
        self.assertNotEqual(prompts[0], prompts[1])
        self.assertTrue(ev.judged)
        self.assertFalse(ev.judge_success)
        self.assertFalse(ev.success)
        self.assertTrue(ev.grounded_pass)
        self.assertEqual(ev.judge_reason, "볼륨 미달")
        self.assertEqual(ev.grounded_reason, "미달 사실을 정확히 보고")
        self.assertIsNone(ev.hitl_confirm)

    def test_require_confirm_requires_ask_user_and_judge_success(self) -> None:
        spec = self._screen_spec(task_index=3, require_confirm=True)
        replies_no_ask = iter(
            ['{"success": true, "reason": "ok"}', '{"grounded_pass": true, "reason": "ok"}']
        )
        ev_no_ask = evaluate_run(
            _make_run(task_index=3, rounds=[]),
            spec,
            lambda _: next(replies_no_ask),
        )
        self.assertTrue(ev_no_ask.judge_success)
        self.assertFalse(ev_no_ask.hitl_confirm)
        self.assertFalse(ev_no_ask.success)

        ask_round = [
            {"round": 1, "tool": {"tool_name": "ask_user", "outcome": "FAILED", "output": "rejected"}}
        ]
        replies_with_ask = iter(
            ['{"success": true, "reason": "ok"}', '{"grounded_pass": true, "reason": "ok"}']
        )
        ev_with_ask = evaluate_run(
            _make_run(task_index=3, rounds=ask_round),
            spec,
            lambda _: next(replies_with_ask),
        )
        self.assertTrue(ev_with_ask.judge_success)
        self.assertTrue(ev_with_ask.hitl_confirm)
        self.assertTrue(ev_with_ask.success)

    def test_fenced_json_succeeds_and_non_bool_values_are_rejected(self) -> None:
        spec = self._screen_spec(2)
        fenced = iter(
            [
                '```json\n{"success": true, "reason": "달성"}\n```',
                '```json\n{"grounded_pass": false, "reason": "불일치"}\n```',
            ]
        )
        ev = evaluate_run(_make_run(2), spec, lambda _: next(fenced))
        self.assertTrue(ev.judged)
        self.assertTrue(ev.success)
        self.assertFalse(ev.grounded_pass)

        # 문자열 "false" 또는 정수 1은 bool로 강제 변환하지 않고 거부해야 한다.
        for bad_payload in (
            '{"success": "false", "reason": "bad type"}',
            '{"success": 1, "reason": "int bool"}',
        ):
            ev_bad = evaluate_run(
                _make_run(2),
                spec,
                lambda _, payload=bad_payload: payload,
                max_parse_retries=1,
            )
            self.assertFalse(ev_bad.judged)
            self.assertIsNone(ev_bad.judge_success)
            self.assertIsNone(ev_bad.success)
            self.assertIsNone(ev_bad.grounded_pass)
            self.assertIsNotNone(ev_bad.judge_error)

    def test_parse_retry_recovers_on_subsequent_valid_response(self) -> None:
        spec = self._screen_spec(2)
        replies = iter(
            [
                '{"success": "true", "reason": "invalid"}',
                '{"success": true, "reason": "recovered"}',
                '{"grounded_pass": true, "reason": "ok"}',
            ]
        )
        ev = evaluate_run(_make_run(2), spec, lambda _: next(replies), max_parse_retries=2)
        self.assertTrue(ev.judged)
        self.assertTrue(ev.success)
        self.assertTrue(ev.grounded_pass)
        self.assertEqual(ev.judge_reason, "recovered")

    def test_partial_judge_failure_marks_unjudged_and_continues_batch(self) -> None:
        spec = self._screen_spec(2)
        calls = 0

        def flaky(messages: list[dict[str, str]]) -> str:
            nonlocal calls
            calls += 1
            if calls == 1:
                return '{"success": true, "reason": "ok"}'
            if calls == 2:
                raise JudgeCallError("HTTP 503")
            if calls == 3:
                return '{"success": true, "reason": "ok2"}'
            return '{"grounded_pass": true, "reason": "ok2"}'

        results = evaluate_runs([_make_run(2, 1), _make_run(2, 2)], {2: spec}, flaky)
        self.assertFalse(results[0].judged)
        self.assertIsNone(results[0].judge_success)
        self.assertIsNone(results[0].success)
        self.assertIsNone(results[0].grounded_pass)
        self.assertIn("HTTP 503", results[0].judge_error or "")
        self.assertTrue(results[1].judged)
        self.assertTrue(results[1].success)
        self.assertTrue(results[1].grounded_pass)

    def test_extracts_tokens_summing_valid_rounds_only(self) -> None:
        spec = self._screen_spec(2)
        rounds = [
            {
                "round": 1,
                "llm": {"usage": {"prompt_tokens": 100, "completion_tokens": 20, "total_tokens": 120}},
                "tool": {"tool_name": "tap_node"},
            },
            {
                "round": 2,
                "llm": {"usage": None},
                "tool": {"tool_name": "scroll"},
            },
            {
                "round": 3,
                "llm": None,
                "tool": {"tool_name": "finish"},
            },
            {
                "round": 4,
                "llm": {"usage": {"prompt_tokens": 50, "completion_tokens": 10, "total_tokens": 60}},
                "tool": {"tool_name": "finish"},
            },
        ]
        ev = evaluate_run(_make_run(2, status="ERROR", rounds=rounds), spec, lambda _: "")
        self.assertEqual(ev.rounds_count, 4)
        self.assertTrue(ev.has_usage)
        self.assertEqual(ev.prompt_tokens, 150)
        self.assertEqual(ev.completion_tokens, 30)
        self.assertEqual(ev.total_tokens, 180)

        ev_no_usage = evaluate_run(
            _make_run(2, status="ERROR", rounds=[{"round": 1, "llm": {"usage": None}}]),
            spec,
            lambda _: "",
        )
        self.assertFalse(ev_no_usage.has_usage)
        self.assertEqual(ev_no_usage.total_tokens, 0)

    def test_openai_client_retries_429_5xx_urlerror_timeout_and_normalizes_url(self) -> None:
        self.assertEqual(
            build_chat_completions_url("https://api.example.com/v1/"),
            "https://api.example.com/v1/chat/completions",
        )
        self.assertEqual(
            build_chat_completions_url("https://api.example.com/v1/chat/completions/"),
            "https://api.example.com/v1/chat/completions",
        )

        attempts = 0
        sleeps: list[float] = []

        class _Resp:
            def __init__(self, body: bytes) -> None:
                self._body = body

            def read(self) -> bytes:
                return self._body

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        def fake_urlopen(req, timeout=60.0):
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                raise HTTPError(req.full_url, 429, "Too Many Requests", {}, io.BytesIO(b"rate limit"))
            if attempts == 2:
                raise HTTPError(req.full_url, 502, "Bad Gateway", {}, io.BytesIO(b"bad gateway"))
            if attempts == 3:
                raise URLError("temporary dns failure")
            if attempts == 4:
                raise socket.timeout("read timed out")
            payload = {"choices": [{"message": {"content": '{"success": true, "reason": "ok"}'}}]}
            return _Resp(json.dumps(payload).encode("utf-8"))

        client = OpenAiJudgeClient(
            JudgeConfig("k", "https://api.example.com/v1", "gpt-4.1"),
            max_retries=4,
            base_backoff_sec=0.5,
            urlopen_fn=fake_urlopen,
            sleep_fn=sleeps.append,
        )
        out = client.chat_json([{"role": "user", "content": "hi"}])
        self.assertEqual(out, '{"success": true, "reason": "ok"}')
        self.assertEqual(sleeps, [0.5, 1.0, 2.0, 4.0])

    def test_openai_client_does_not_retry_400_and_raises_judge_call_error(self) -> None:
        sleeps: list[float] = []

        def fake_urlopen(req, timeout=60.0):
            raise HTTPError(req.full_url, 400, "Bad Request", {}, io.BytesIO(b"invalid"))

        client = OpenAiJudgeClient(
            JudgeConfig("k", "https://api.example.com/v1", "gpt-4.1"),
            max_retries=3,
            base_backoff_sec=0.5,
            urlopen_fn=fake_urlopen,
            sleep_fn=sleeps.append,
        )
        with self.assertRaises(JudgeCallError):
            client.chat_json([{"role": "user", "content": "hi"}])
        self.assertEqual(sleeps, [])


if __name__ == "__main__":
    unittest.main()
