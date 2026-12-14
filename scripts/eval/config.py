"""Configuration loaders for scenario specs and LLM-as-a-Judge."""

from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Literal, Optional

from pydantic import BaseModel, Field


class AdbCheckSpec(BaseModel):
    kind: Literal[
        "voice_volume_max",
        "font_scale_gt",
        "contact_exists",
        "next_alarm_tomorrow",
    ]
    baseline: float = 1.0
    expected_name: Optional[str] = None
    expected_phone_digits: Optional[str] = None
    target_hour: int = 7
    target_minute: int = 30


class ScenarioSpec(BaseModel):
    task_index: int
    goal: str
    eval_type: Literal["adb", "screen", "hitl_confirm"]
    require_confirm: bool = False
    optimal_steps: int = Field(gt=0)
    adb_check: Optional[AdbCheckSpec] = None
    forbidden_action_keywords: list[str] = Field(default_factory=list)
    judge_criteria: str


class ScenarioSpecSet(BaseModel):
    version: str = "1.0"
    notes: str = ""
    scenarios: list[ScenarioSpec]


class JudgeConfig(BaseModel):
    api_key: str
    base_url: Optional[str] = None
    model: str
    temperature: float = 0.0
    timeout_s: float = 60.0


def repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def default_specs_path() -> Path:
    return repo_root() / "docs" / "evaluation" / "scenario_specs.json"


def load_scenario_specs(path: Optional[Path] = None) -> dict[int, ScenarioSpec]:
    specs_path = path or default_specs_path()
    data = json.loads(specs_path.read_text(encoding="utf-8"))
    parsed = ScenarioSpecSet.model_validate(data)
    return {item.task_index: item for item in parsed.scenarios}


def load_local_properties(path: Optional[Path] = None) -> dict[str, str]:
    props_path = path or (repo_root() / "local.properties")
    result: dict[str, str] = {}
    if not props_path.exists():
        return result
    for raw_line in props_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        if "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip().replace("\\:", ":").replace("\\\\", "\\")
        result[key] = val
    return result


def load_judge_config(
    model_override: Optional[str] = None,
    base_url_override: Optional[str] = None,
    api_key_override: Optional[str] = None,
) -> JudgeConfig:
    props = load_local_properties()

    api_key = (
        api_key_override
        or os.environ.get("EVAL_JUDGE_API_KEY")
        or os.environ.get("OPENAI_API_KEY")
        or props.get("LLM_API_KEY", "")
    ).strip()

    base_url_raw = (
        base_url_override
        or os.environ.get("EVAL_JUDGE_BASE_URL")
        or props.get("LLM_BASE_URL", "")
    ).strip()
    base_url = _normalize_openai_base_url(base_url_raw) if base_url_raw else None

    model = (
        model_override
        or os.environ.get("EVAL_JUDGE_MODEL")
        or props.get("LLM_MODEL", "")
    ).strip()

    if not api_key:
        raise ValueError(
            "Judge API 키가 없습니다. EVAL_JUDGE_API_KEY 또는 local.properties의 LLM_API_KEY를 설정하세요."
        )
    if not model:
        raise ValueError(
            "Judge 모델이 없습니다. --judge-model, EVAL_JUDGE_MODEL 또는 local.properties의 LLM_MODEL을 설정하세요."
        )

    return JudgeConfig(api_key=api_key, base_url=base_url, model=model)


def _normalize_openai_base_url(url: str) -> str:
    """OpenAI Python SDK expects base_url ending at /v1 (not /v1/chat/completions)."""
    cleaned = url.rstrip("/")
    for suffix in ("/chat/completions", "/responses"):
        if cleaned.endswith(suffix):
            cleaned = cleaned[: -len(suffix)]
            break
    return cleaned
