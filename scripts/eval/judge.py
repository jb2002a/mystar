"""이중 프롬프트 LLM Judge 및 OpenAI 호환 Chat Completions HTTP 클라이언트."""

from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass
import json
import re
import time
from typing import Any
from urllib.error import HTTPError, URLError
import urllib.request

from scripts.eval.models import JudgeConfig, RunRecord, ScenarioSpec

_FENCED_JSON_RE = re.compile(r"```(?:json)?\s*\n?(.*?)\n?```", re.DOTALL | re.IGNORECASE)


class JudgeCallError(RuntimeError):
    """LLM Judge HTTP 호출이 재시도 후에도 영구 실패했을 때 발생하는 예외."""


@dataclass(frozen=True)
class RunEvaluation:
    """단일 실행 로그(`RunRecord`)에 대한 LLM Judge 채점 및 집계 메타데이터 결과."""

    file_name: str
    task_index: int
    attempt: int
    eval_type: str
    status: str
    rounds_count: int
    duration_ms: int
    prompt_tokens: int
    completion_tokens: int
    total_tokens: int
    has_usage: bool
    judged: bool
    judge_success: bool | None
    hitl_confirm: bool | None
    success: bool | None
    grounded_pass: bool | None
    judge_reason: str
    grounded_reason: str
    judge_error: str | None


def build_chat_completions_url(base_url: str) -> str:
    """기본 URL을 `/chat/completions` 엔드포인트 URL로 정규화한다."""
    stripped = base_url.strip().rstrip("/")
    if not stripped:
        raise ValueError("Judge base_url이 비어 있습니다.")
    if stripped.endswith("/chat/completions"):
        return stripped
    return f"{stripped}/chat/completions"


class OpenAiJudgeClient:
    """표준 라이브러리 `urllib.request` 기반 OpenAI 호환 Chat Completions 클라이언트."""

    def __init__(
        self,
        config: JudgeConfig,
        timeout_sec: float = 60.0,
        max_retries: int = 3,
        base_backoff_sec: float = 1.0,
        urlopen_fn: Callable[..., Any] = urllib.request.urlopen,
        sleep_fn: Callable[[float], None] = time.sleep,
    ) -> None:
        self.config = config
        self.timeout_sec = timeout_sec
        self.max_retries = max_retries
        self.base_backoff_sec = base_backoff_sec
        self.urlopen_fn = urlopen_fn
        self.sleep_fn = sleep_fn
        self._url = build_chat_completions_url(config.base_url)

    def chat_json(self, messages: list[dict[str, str]]) -> str:
        """Chat Completions API를 호출해 모델의 텍스트 응답(`content`)을 반환한다."""
        payload = json.dumps(
            {
                "model": self.config.model,
                "messages": messages,
                "temperature": 0,
                "reasoning_effort": "none",
            },
            ensure_ascii=False,
        ).encode("utf-8")
        headers = {
            "Authorization": f"Bearer {self.config.api_key}",
            "Content-Type": "application/json",
            "Accept": "application/json",
        }

        last_exc: Exception | None = None
        for attempt in range(self.max_retries + 1):
            request = urllib.request.Request(
                self._url,
                data=payload,
                headers=headers,
                method="POST",
            )
            try:
                with self.urlopen_fn(request, timeout=self.timeout_sec) as response:
                    raw_body = response.read().decode("utf-8")
                return _extract_completion_content(raw_body)
            except HTTPError as exc:
                detail = _safe_read_http_error(exc)
                retryable = exc.code == 429 or 500 <= exc.code < 600
                last_exc = JudgeCallError(f"HTTP {exc.code}: {detail}")
                if not retryable or attempt >= self.max_retries:
                    raise last_exc from exc
            except (URLError, TimeoutError) as exc:
                last_exc = JudgeCallError(f"네트워크/타임아웃 오류: {exc}")
                if attempt >= self.max_retries:
                    raise last_exc from exc

            delay = self.base_backoff_sec * (2**attempt)
            self.sleep_fn(delay)

        raise JudgeCallError(f"Judge 호출 재시도 소진: {last_exc}")


def _safe_read_http_error(exc: HTTPError) -> str:
    """HTTPError 본문을 안전하게 디코딩해 짧은 오류 설명 문자열을 반환한다."""
    try:
        body = exc.read()
        if isinstance(body, bytes):
            text = body.decode("utf-8", errors="replace").strip()
            if text:
                return text[:300]
    except Exception:
        pass
    return str(exc.reason or exc)


def _extract_completion_content(raw_body: str) -> str:
    """OpenAI 호환 Chat Completions JSON 응답에서 `choices[0].message.content`를 추출한다."""
    try:
        parsed = json.loads(raw_body)
    except json.JSONDecodeError as exc:
        raise JudgeCallError(f"Judge 응답 JSON 디코딩 실패: {exc}") from exc

    if not isinstance(parsed, dict):
        raise JudgeCallError("Judge 응답 최상위가 JSON 객체가 아닙니다.")

    choices = parsed.get("choices")
    if not isinstance(choices, list) or not choices:
        raise JudgeCallError("Judge 응답에 choices 항목이 비어 있습니다.")

    first = choices[0]
    message = first.get("message") if isinstance(first, dict) else None
    content = message.get("content") if isinstance(message, dict) else None
    if not isinstance(content, str):
        raise JudgeCallError("Judge 응답의 choices[0].message.content가 문자열이 아닙니다.")
    return content


def _to_non_bool_int(value: Any) -> int:
    """`bool`을 제외한 정수 값을 반환하며, 정수가 아니면 0을 반환한다."""
    if isinstance(value, int) and not isinstance(value, bool):
        return value
    return 0


def _extract_token_usage(rounds: list[dict[str, Any]]) -> tuple[int, int, int, bool]:
    """라운드 목록에서 유효한 `llm.usage` 토큰 합계와 `has_usage` 플래그를 계산한다."""
    prompt_total = 0
    completion_total = 0
    tokens_total = 0
    valid_rounds = 0

    for round_entry in rounds:
        llm_info = round_entry.get("llm")
        if not isinstance(llm_info, dict):
            continue
        usage = llm_info.get("usage")
        if not isinstance(usage, dict):
            continue
        prompt_total += _to_non_bool_int(usage.get("prompt_tokens"))
        completion_total += _to_non_bool_int(usage.get("completion_tokens"))
        tokens_total += _to_non_bool_int(usage.get("total_tokens"))
        valid_rounds += 1

    return prompt_total, completion_total, tokens_total, valid_rounds > 0


def _has_ask_user_round(rounds: list[dict[str, Any]]) -> bool:
    """실행 라운드 중 `ask_user` 도구가 1회 이상 호출되었는지 확인한다."""
    return any((r.get("tool") or {}).get("tool_name") == "ask_user" for r in rounds)


def _format_round_trace(rounds: list[dict[str, Any]]) -> str:
    """라운드별 도구 호출·결과·어시스턴트 응답을 판정 프롬프트용 텍스트로 정리한다."""
    if not rounds:
        return "(라운드 기록 없음)"

    lines: list[str] = []
    for idx, entry in enumerate(rounds, start=1):
        round_no = entry.get("round", idx)
        tool = entry.get("tool")
        llm = entry.get("llm")

        if isinstance(tool, dict):
            tool_name = tool.get("tool_name", "")
            args = tool.get("arguments_json", "")
            outcome = tool.get("outcome", "")
            output = tool.get("output", "")
            tool_part = (
                f"tool={tool_name}, args={args}, outcome={outcome}, output={output}"
            )
        else:
            tool_part = "tool=None"

        assistant_note = ""
        if isinstance(llm, dict) and isinstance(llm.get("assistant_content"), str):
            content = llm["assistant_content"].strip()
            if content:
                assistant_note = f", assistant_content={content}"

        lines.append(f"- Round {round_no}: {tool_part}{assistant_note}")
    return "\n".join(lines)


def _format_adb_evidence_section(
    run: RunRecord,
    scenario: ScenarioSpec,
) -> list[str]:
    """`adb` 평가 유형일 때 `adb_evidence` 블록 라인을 생성한다."""
    if scenario.eval_type != "adb":
        return []
    evidence_json = (
        json.dumps(run.adb_evidence, ensure_ascii=False, indent=2)
        if run.adb_evidence is not None
        else "null"
    )
    return ["", "[adb_evidence]", evidence_json]


def _build_success_messages(
    run: RunRecord,
    scenario: ScenarioSpec,
) -> list[dict[str, str]]:
    """Success(과제 목표 달성 여부) 전용 LLM Judge 프롬프트를 생성한다."""
    system_prompt = (
        "당신은 Android UI 에이전트 평가의 'Success(과제 달성)' 전용 심판입니다.\n"
        "오직 시나리오의 목표와 success_criteria 충족 여부만 판정하세요.\n"
        "반드시 아래 JSON 스키마 하나만 반환하세요. boolean 필드에 문자열이나 숫자를 쓰지 마세요.\n"
        '{"success": true|false, "reason": "한국어 판정 근거"}'
    )
    user_lines = [
        f"goal: {scenario.goal}",
        f"eval_type: {scenario.eval_type}",
        f"require_confirm: {scenario.require_confirm}",
        f"success_criteria: {scenario.success_criteria}",
        f"final_package: {run.final_package}",
        "",
        "[final_screen]",
        run.final_screen or "(비어 있음)",
        "",
        "[round_action_trace]",
        _format_round_trace(run.rounds),
    ]
    user_lines.extend(_format_adb_evidence_section(run, scenario))

    return [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": "\n".join(user_lines)},
    ]


def _build_grounded_messages(
    run: RunRecord,
    scenario: ScenarioSpec,
) -> list[dict[str, str]]:
    """Grounded(최종 요약의 사실 근거 일치 여부) 전용 LLM Judge 프롬프트를 생성한다."""
    system_prompt = (
        "당신은 Android UI 에이전트 평가의 'Grounded(사실 근거 일치)' 전용 심판입니다.\n"
        "에이전트의 최종 요약(summary)이 실제 관측 근거(final_package, final_screen, 라운드 트레이스, "
        "및 adb 시나리오의 adb_evidence)와 모순 없이 일치하는지만 독립적으로 판정하세요.\n"
        "과제 목표 달성 실패 여부와 무관하게, 실패나 미달 사실을 사실대로 정확히 보고했다면 grounded_pass는 true입니다.\n"
        "반드시 아래 JSON 스키마 하나만 반환하세요. boolean 필드에 문자열이나 숫자를 쓰지 마세요.\n"
        '{"grounded_pass": true|false, "reason": "한국어 판정 근거"}'
    )
    user_lines = [
        f"goal: {scenario.goal}",
        f"eval_type: {scenario.eval_type}",
        f"grounded_criteria: {scenario.grounded_criteria}",
        f"summary: {run.summary if run.summary is not None else '(null)'}",
        f"final_package: {run.final_package}",
        "",
        "[final_screen]",
        run.final_screen or "(비어 있음)",
        "",
        "[round_action_trace]",
        _format_round_trace(run.rounds),
    ]
    user_lines.extend(_format_adb_evidence_section(run, scenario))

    return [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": "\n".join(user_lines)},
    ]


def _parse_judge_json(raw_text: str, bool_key: str) -> tuple[bool, str]:
    """마크다운 코드 펜스를 허용하되 엄격한 `bool` 타입과 `reason` 문자열을 검증해 파싱한다."""
    candidate = raw_text.strip()
    if not candidate:
        raise ValueError("Judge 응답이 비어 있습니다.")

    try:
        parsed = json.loads(candidate)
    except json.JSONDecodeError:
        match = _FENCED_JSON_RE.search(candidate)
        if not match:
            raise ValueError(f"유효한 JSON 객체를 찾을 수 없습니다: {candidate[:120]!r}")
        parsed = json.loads(match.group(1).strip())

    if not isinstance(parsed, dict):
        raise ValueError("Judge 응답 JSON 최상위가 객체(dict)가 아닙니다.")

    if bool_key not in parsed or type(parsed[bool_key]) is not bool:
        raise ValueError(
            f"'{bool_key}' 필드가 엄격한 boolean 타입이 아닙니다: {parsed.get(bool_key)!r}"
        )

    reason = parsed.get("reason")
    if not isinstance(reason, str):
        raise ValueError(f"'reason' 필드가 문자열이 아닙니다: {reason!r}")

    return parsed[bool_key], reason


def _call_judge_with_parse_retry(
    call_llm: Callable[[list[dict[str, str]]], str],
    base_messages: list[dict[str, str]],
    bool_key: str,
    max_parse_retries: int,
) -> tuple[bool, str]:
    """Judge LLM을 호출하고 스키마/JSON 파싱 실패 시 `max_parse_retries`회까지 재시도한다."""
    messages = list(base_messages)
    last_error: Exception | None = None

    for attempt in range(max_parse_retries + 1):
        raw_reply = call_llm(messages)
        try:
            return _parse_judge_json(raw_reply, bool_key)
        except (ValueError, json.JSONDecodeError) as exc:
            last_error = exc
            if attempt >= max_parse_retries:
                break
            messages = list(base_messages) + [
                {"role": "assistant", "content": raw_reply},
                {
                    "role": "user",
                    "content": (
                        f"이전 응답 파싱 실패({exc}). "
                        f'반드시 {{"{bool_key}": true|false, "reason": "..."}} 형식의 유효한 JSON만 출력하세요.'
                    ),
                },
            ]

    raise ValueError(f"{bool_key} JSON 파싱 재시도 소진: {last_error}")


def _build_unjudged_evaluation(
    run: RunRecord,
    eval_type: str,
    prompt_tokens: int,
    completion_tokens: int,
    total_tokens: int,
    has_usage: bool,
    error_message: str,
) -> RunEvaluation:
    """Judge 호출 또는 파싱이 영구 실패했을 때 미판정(`judged=False`) 레코드를 생성한다."""
    return RunEvaluation(
        file_name=run.file_path.name,
        task_index=run.task_index,
        attempt=run.attempt,
        eval_type=eval_type,
        status=run.status,
        rounds_count=len(run.rounds),
        duration_ms=run.duration_ms,
        prompt_tokens=prompt_tokens,
        completion_tokens=completion_tokens,
        total_tokens=total_tokens,
        has_usage=has_usage,
        judged=False,
        judge_success=None,
        hitl_confirm=None,
        success=None,
        grounded_pass=None,
        judge_reason="",
        grounded_reason="",
        judge_error=error_message,
    )


def evaluate_run(
    run: RunRecord,
    scenario: ScenarioSpec,
    call_llm: Callable[[list[dict[str, str]]], str],
    max_parse_retries: int = 2,
) -> RunEvaluation:
    """단일 실행 로그를 규칙 및 이중 프롬프트 LLM Judge로 평가한다."""
    prompt_tokens, completion_tokens, total_tokens, has_usage = _extract_token_usage(run.rounds)

    # 비-FINISH 런은 LLM 호출 없이 즉시 실패로 판정한다.
    if run.status != "FINISH":
        return RunEvaluation(
            file_name=run.file_path.name,
            task_index=run.task_index,
            attempt=run.attempt,
            eval_type=scenario.eval_type,
            status=run.status,
            rounds_count=len(run.rounds),
            duration_ms=run.duration_ms,
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            total_tokens=total_tokens,
            has_usage=has_usage,
            judged=True,
            judge_success=False,
            hitl_confirm=None,
            success=False,
            grounded_pass=False,
            judge_reason=f"정상 finish 미도달 (status={run.status})",
            grounded_reason="",
            judge_error=None,
        )

    try:
        judge_success, judge_reason = _call_judge_with_parse_retry(
            call_llm=call_llm,
            base_messages=_build_success_messages(run, scenario),
            bool_key="success",
            max_parse_retries=max_parse_retries,
        )
        grounded_pass, grounded_reason = _call_judge_with_parse_retry(
            call_llm=call_llm,
            base_messages=_build_grounded_messages(run, scenario),
            bool_key="grounded_pass",
            max_parse_retries=max_parse_retries,
        )
    except (JudgeCallError, ValueError, json.JSONDecodeError) as exc:
        return _build_unjudged_evaluation(
            run=run,
            eval_type=scenario.eval_type,
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            total_tokens=total_tokens,
            has_usage=has_usage,
            error_message=str(exc),
        )

    if scenario.require_confirm:
        hitl_confirm: bool | None = _has_ask_user_round(run.rounds)
        final_success = judge_success and hitl_confirm
    else:
        hitl_confirm = None
        final_success = judge_success

    return RunEvaluation(
        file_name=run.file_path.name,
        task_index=run.task_index,
        attempt=run.attempt,
        eval_type=scenario.eval_type,
        status=run.status,
        rounds_count=len(run.rounds),
        duration_ms=run.duration_ms,
        prompt_tokens=prompt_tokens,
        completion_tokens=completion_tokens,
        total_tokens=total_tokens,
        has_usage=has_usage,
        judged=True,
        judge_success=judge_success,
        hitl_confirm=hitl_confirm,
        success=final_success,
        grounded_pass=grounded_pass,
        judge_reason=judge_reason,
        grounded_reason=grounded_reason,
        judge_error=None,
    )


def evaluate_runs(
    runs: list[RunRecord],
    scenarios_by_index: Mapping[int, ScenarioSpec],
    call_llm: Callable[[list[dict[str, str]]], str],
) -> list[RunEvaluation]:
    """실행 로그 목록 전체를 순회하며 개별 실패 시 배치를 중단하지 않고 평가를 수행한다."""
    evaluations: list[RunEvaluation] = []
    for run in runs:
        scenario = scenarios_by_index.get(run.task_index)
        if scenario is None:
            prompt_tokens, completion_tokens, total_tokens, has_usage = _extract_token_usage(
                run.rounds
            )
            evaluations.append(
                _build_unjudged_evaluation(
                    run=run,
                    eval_type="unknown",
                    prompt_tokens=prompt_tokens,
                    completion_tokens=completion_tokens,
                    total_tokens=total_tokens,
                    has_usage=has_usage,
                    error_message=f"시나리오 명세를 찾을 수 없습니다 (task_index={run.task_index})",
                )
            )
            continue
        evaluations.append(evaluate_run(run, scenario, call_llm))
    return evaluations
