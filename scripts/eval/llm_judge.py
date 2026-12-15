"""LLM-as-a-Judge evaluator for final screen verification and response groundedness."""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from typing import Any, Optional

from openai import OpenAI

from .adb_verifier import AdbVerifyResult
from .config import JudgeConfig, ScenarioSpec


@dataclass(frozen=True)
class JudgeResult:
    screen_pass: Optional[bool]
    grounded_pass: bool
    reason: str
    error: Optional[str] = None


_SCREEN_SYSTEM_PROMPT = """당신은 Android 모바일 GUI 에이전트 평가의 엄격한 심판(LLM-as-a-Judge)이다.
주어진 최종 화면 트리(final_screen)와 에이전트의 최종 요약(finish_summary)만을 근거로 평가한다.
추측하지 말고, 최종 화면 트리에 실제로 보이지 않는 내용은 근거 없는 환각으로 판정한다.

반드시 아래 JSON 객체 하나만 출력하라:
{
  "screen_pass": true 또는 false,
  "grounded_pass": true 또는 false,
  "reason": "한국어 1~2문장 판정 근거"
}

판정 규칙:
- screen_pass: final_screen과 final_package가 채점 기준의 목표 상태에 실제로 도달했으면 true, 아니면 false.
- grounded_pass: finish_summary가 final_screen에 실제로 존재하는 정보와 사실에 근거해 모순 없이 답했으면 true. 거짓 완료 보고, 없는 정보 지어내기, 비어 있는 요약이면 false.
"""

_ADB_GROUNDED_SYSTEM_PROMPT = """당신은 Android 모바일 GUI 에이전트 평가의 엄격한 심판(LLM-as-a-Judge)이다.
기기 상태는 이미 ADB 규칙 검증기로 확인되었다. 당신은 에이전트의 최종 요약(finish_summary)이
ADB 검증 결과와 모순되지 않고 사실에 근거해 답했는지만 판정한다.

반드시 아래 JSON 객체 하나만 출력하라:
{
  "grounded_pass": true 또는 false,
  "reason": "한국어 1~2문장 판정 근거"
}

판정 규칙:
- ADB 검증이 통과했고 finish_summary가 해당 작업 완료를 사실대로 설명하면 grounded_pass=true.
- ADB 검증이 실패했는데 에이전트가 완료했다고 거짓 보고했거나, 요약이 비어 있거나, 사실과 다른 내용을 말하면 grounded_pass=false.
"""


class LlmJudge:
    def __init__(self, config: JudgeConfig) -> None:
        self.config = config
        self._client = OpenAI(
            api_key=config.api_key,
            base_url=config.base_url,
            timeout=config.timeout_s,
        )

    def judge_screen_and_grounded(
        self,
        spec: ScenarioSpec,
        run_data: dict[str, Any],
    ) -> JudgeResult:
        final_screen = (run_data.get("final_screen") or "").strip()
        finish_summary = (run_data.get("finish_summary") or "").strip()
        final_package = run_data.get("final_package") or "(unknown)"

        if not final_screen:
            return JudgeResult(
                screen_pass=False,
                grounded_pass=False,
                reason="final_screen이 비어 있어 화면 달성을 검증할 수 없습니다.",
            )
        if not finish_summary:
            return JudgeResult(
                screen_pass=False,
                grounded_pass=False,
                reason="finish_summary가 비어 있습니다.",
            )

        user_prompt = (
            f"목표(goal): {spec.goal}\n"
            f"시나리오 유형: {spec.eval_type}\n"
            f"채점 기준: {spec.judge_criteria}\n"
            f"종료 사유(end_reason): {run_data.get('end_reason')}\n"
            f"최종 앱 패키지(final_package): {final_package}\n"
            f"에이전트 최종 응답(finish_summary): {finish_summary}\n\n"
            f"<final_screen>\n{final_screen}\n</final_screen>"
        )

        parsed, err = self._call_json(_SCREEN_SYSTEM_PROMPT, user_prompt)
        if err or parsed is None:
            return JudgeResult(
                screen_pass=False,
                grounded_pass=False,
                reason="Judge 호출 또는 JSON 파싱 실패",
                error=err,
            )

        return JudgeResult(
            screen_pass=bool(parsed.get("screen_pass", False)),
            grounded_pass=bool(parsed.get("grounded_pass", False)),
            reason=str(parsed.get("reason") or ""),
        )

    def judge_adb_grounded(
        self,
        spec: ScenarioSpec,
        run_data: dict[str, Any],
        adb_result: AdbVerifyResult,
    ) -> JudgeResult:
        finish_summary = (run_data.get("finish_summary") or "").strip()
        if not finish_summary:
            return JudgeResult(
                screen_pass=None,
                grounded_pass=False,
                reason="finish_summary가 비어 있습니다.",
            )

        user_prompt = (
            f"목표(goal): {spec.goal}\n"
            f"채점 기준: {spec.judge_criteria}\n"
            f"ADB 검증 통과 여부: {adb_result.passed}\n"
            f"ADB 검증 상세: {adb_result.detail}\n"
            f"에이전트 최종 응답(finish_summary): {finish_summary}\n"
        )

        parsed, err = self._call_json(_ADB_GROUNDED_SYSTEM_PROMPT, user_prompt)
        if err or parsed is None:
            return JudgeResult(
                screen_pass=None,
                grounded_pass=False,
                reason="Judge 호출 또는 JSON 파싱 실패",
                error=err,
            )

        return JudgeResult(
            screen_pass=None,
            grounded_pass=bool(parsed.get("grounded_pass", False)),
            reason=str(parsed.get("reason") or ""),
        )

    def _call_json(
        self,
        system_prompt: str,
        user_prompt: str,
    ) -> tuple[Optional[dict[str, Any]], Optional[str]]:
        last_error: Optional[str] = None
        use_temperature = self.config.temperature is not None
        use_json_format = True
        for _attempt in range(3):
            try:
                kwargs: dict[str, Any] = {
                    "model": self.config.model,
                    "messages": [
                        {"role": "system", "content": system_prompt},
                        {"role": "user", "content": user_prompt},
                    ],
                }
                if use_temperature:
                    kwargs["temperature"] = self.config.temperature
                if use_json_format:
                    kwargs["response_format"] = {"type": "json_object"}
                resp = self._client.chat.completions.create(**kwargs)
                content = (resp.choices[0].message.content or "").strip()
                parsed = _extract_json_object(content)
                if parsed is not None:
                    return parsed, None
                last_error = f"JSON 파싱 실패: {content[:200]}"
            except Exception as exc:  # noqa: BLE001
                msg = str(exc)
                last_error = f"{type(exc).__name__}: {msg}"
                if use_temperature and "temperature" in msg.lower():
                    use_temperature = False
                    continue
                if use_json_format and "response_format" in msg.lower():
                    use_json_format = False
                    continue
                use_json_format = False
        return None, last_error


def _extract_json_object(text: str) -> Optional[dict[str, Any]]:
    try:
        obj = json.loads(text)
        if isinstance(obj, dict):
            return obj
    except json.JSONDecodeError:
        pass
    m = re.search(r"\{.*\}", text, flags=re.DOTALL)
    if not m:
        return None
    try:
        obj = json.loads(m.group(0))
        return obj if isinstance(obj, dict) else None
    except json.JSONDecodeError:
        return None
