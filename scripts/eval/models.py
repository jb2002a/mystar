"""평가 파이프라인 데이터 모델, 시나리오 스펙 로더 및 설정 리졸버."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
import json
from pathlib import Path
import re
from typing import Any

_ATTEMPT_DIR_RE = re.compile(r"^attempt_(\d+)$")
_UNSIGNED_INT_RE = re.compile(r"^\d+$")
_HEX4_RE = re.compile(r"^[0-9a-fA-F]{4}$")


@dataclass(frozen=True)
class AdbCheckSpec:
    """ADB 상태 검증 항목 명세."""

    kind: str
    raw: dict[str, Any]


@dataclass(frozen=True)
class ScenarioSpec:
    """`docs/evaluation/scenario_specs.json`의 단일 시나리오 명세."""

    task_index: int
    goal: str
    eval_type: str
    require_confirm: bool
    optimal_steps: int
    success_criteria: str
    grounded_criteria: str
    adb_check: AdbCheckSpec | None = None


@dataclass(frozen=True)
class JudgeConfig:
    """LLM 심판 호출에 필요한 연결 설정."""

    api_key: str
    base_url: str
    model: str


@dataclass(frozen=True)
class RunRecord:
    """`EvalJsonLogger`가 저장한 단일 실행 결과 JSON 레코드."""

    file_path: Path
    task_index: int
    attempt: int
    goal: str
    status: str
    summary: str | None
    error_message: str | None
    duration_ms: int
    final_package: str | None
    final_screen: str
    rounds: list[dict[str, Any]]
    adb_evidence: dict[str, Any] | None = None


def _is_strict_int(value: Any) -> bool:
    """`bool`을 제외한 순수 정수 여부를 반환한다."""
    return isinstance(value, int) and not isinstance(value, bool)


def _first_non_empty(*candidates: str | None) -> str:
    """후보 문자열 중 공백 제거 후 비어 있지 않은 첫 값을 반환한다."""
    for candidate in candidates:
        if candidate is not None:
            stripped = candidate.strip()
            if stripped:
                return stripped
    return ""


def _has_trailing_odd_backslashes(line: str) -> bool:
    """줄 끝의 연속된 백슬래시 개수가 홀수인지(줄 연속 여부) 확인한다."""
    count = 0
    for ch in reversed(line):
        if ch == "\\":
            count += 1
        else:
            break
    return count % 2 == 1


def _unescape_properties_text(text: str) -> str:
    """Java `.properties` 이스케이프 시퀀스를 단일 패스로 해제한다."""
    out: list[str] = []
    i = 0
    length = len(text)
    simple_escapes = {
        "t": "\t",
        "n": "\n",
        "r": "\r",
        "f": "\f",
    }
    while i < length:
        ch = text[i]
        if ch != "\\" or i + 1 >= length:
            out.append(ch)
            i += 1
            continue

        nxt = text[i + 1]
        if nxt in simple_escapes:
            out.append(simple_escapes[nxt])
            i += 2
        elif nxt == "u" and i + 6 <= length and _HEX4_RE.match(text[i + 2 : i + 6]):
            out.append(chr(int(text[i + 2 : i + 6], 16)))
            i += 6
        else:
            # `\\`, `\:`, `\=` 등은 다음 문자를 그대로 출력한다.
            out.append(nxt)
            i += 2
    return "".join(out)


def _split_properties_line(line: str) -> tuple[str, str]:
    """이스케이프되지 않은 첫 `=` 또는 `:`(없으면 공백) 기준으로 key/value를 분리한다."""
    i = 0
    length = len(line)
    escaped = False
    sep_index: int | None = None

    while i < length:
        ch = line[i]
        if escaped:
            escaped = False
            i += 1
            continue
        if ch == "\\":
            escaped = True
            i += 1
            continue
        if ch in ("=", ":"):
            sep_index = i
            break
        if ch.isspace():
            # 공백 뒤 `=` 또는 `:`가 이어지면 해당 구분자를 사용한다.
            j = i
            while j < length and line[j].isspace():
                j += 1
            if j < length and line[j] in ("=", ":"):
                sep_index = j
            else:
                sep_index = i
            break
        i += 1

    if sep_index is None:
        return _unescape_properties_text(line.strip()), ""

    raw_key = line[:sep_index].strip()
    raw_val = line[sep_index + 1 :].lstrip()
    return _unescape_properties_text(raw_key), _unescape_properties_text(raw_val)


def load_scenario_specs(path: Path) -> list[ScenarioSpec]:
    """시나리오 명세 JSON 파일(`docs/evaluation/scenario_specs.json`)을 로드한다."""
    payload = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(payload, dict) or not isinstance(payload.get("scenarios"), list):
        raise ValueError(f"유효하지 않은 시나리오 명세 형식입니다: {path}")

    required_fields = (
        "task_index",
        "goal",
        "eval_type",
        "require_confirm",
        "optimal_steps",
        "success_criteria",
        "grounded_criteria",
    )
    specs: list[ScenarioSpec] = []
    for idx, item in enumerate(payload["scenarios"]):
        if not isinstance(item, dict):
            raise ValueError(f"시나리오 항목({idx})이 객체가 아닙니다: {path}")
        for field_name in required_fields:
            if field_name not in item:
                raise ValueError(f"시나리오 항목({idx})에 필수 필드 '{field_name}'가 없습니다: {path}")

        eval_type = str(item["eval_type"])
        if eval_type not in ("screen", "adb"):
            raise ValueError(
                f"시나리오 항목({idx})의 eval_type은 'screen' 또는 'adb'만 허용됩니다: {eval_type!r} ({path})"
            )

        adb_raw = item.get("adb_check")
        adb_check: AdbCheckSpec | None = None
        if adb_raw is not None:
            if not isinstance(adb_raw, dict) or not isinstance(adb_raw.get("kind"), str):
                raise ValueError(f"시나리오 항목({idx})의 adb_check 형식이 잘못되었습니다: {path}")
            adb_check = AdbCheckSpec(kind=adb_raw["kind"], raw=dict(adb_raw))

        specs.append(
            ScenarioSpec(
                task_index=int(item["task_index"]),
                goal=str(item["goal"]),
                eval_type=eval_type,
                require_confirm=bool(item["require_confirm"]),
                optimal_steps=int(item["optimal_steps"]),
                success_criteria=str(item["success_criteria"]),
                grounded_criteria=str(item["grounded_criteria"]),
                adb_check=adb_check,
            )
        )
    return specs


def parse_task_selection(spec: str, available_indices: list[int]) -> list[int]:
    """`all`, 쉼표 목록(`1,3,5`), 범위(`2-4,6`) 형식의 태스크 선택 문자열을 파싱한다."""
    trimmed = spec.strip()
    if not trimmed:
        raise ValueError("태스크 선택 문자열이 비어 있습니다.")
    if trimmed.lower() == "all":
        return list(available_indices)

    available_set = set(available_indices)
    selected: list[int] = []
    seen: set[int] = set()

    for raw_token in trimmed.split(","):
        token = raw_token.strip()
        if not token:
            raise ValueError(f"빈 태스크 토큰이 포함되어 있습니다: {spec!r}")

        if "-" in token:
            parts = token.split("-")
            if len(parts) != 2:
                raise ValueError(f"잘못된 태스크 범위 형식입니다: {token!r}")
            start_str, end_str = parts[0].strip(), parts[1].strip()
            if not _UNSIGNED_INT_RE.match(start_str) or not _UNSIGNED_INT_RE.match(end_str):
                raise ValueError(f"잘못된 태스크 범위 숫자입니다: {token!r}")
            start_idx, end_idx = int(start_str), int(end_str)
            if start_idx > end_idx:
                raise ValueError(f"태스크 범위 시작값이 끝값보다 큽니다: {token!r}")
            candidates = range(start_idx, end_idx + 1)
        else:
            if not _UNSIGNED_INT_RE.match(token):
                raise ValueError(f"잘못된 태스크 번호입니다: {token!r}")
            candidates = (int(token),)

        for idx in candidates:
            if idx not in available_set:
                raise ValueError(f"존재하지 않는 task_index입니다: {idx}")
            if idx not in seen:
                seen.add(idx)
                selected.append(idx)

    return selected


def load_local_properties(path: Path) -> dict[str, str]:
    """Java `.properties` 파일을 파싱해 key/value 딕셔너리를 반환한다."""
    if not path.is_file():
        return {}

    raw_lines = path.read_text(encoding="utf-8").splitlines()
    logical_lines: list[str] = []
    continuing = False

    for raw_line in raw_lines:
        if continuing:
            stripped_cont = raw_line.lstrip()
            prev = logical_lines[-1]
            if _has_trailing_odd_backslashes(stripped_cont):
                logical_lines[-1] = prev + stripped_cont[:-1]
            else:
                logical_lines[-1] = prev + stripped_cont
                continuing = False
            continue

        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#") or stripped.startswith("!"):
            continue

        content = raw_line.lstrip()
        if _has_trailing_odd_backslashes(content):
            logical_lines.append(content[:-1])
            continuing = True
        else:
            logical_lines.append(content)

    result: dict[str, str] = {}
    for line in logical_lines:
        key, value = _split_properties_line(line)
        if key:
            result[key] = value
    return result


def resolve_judge_config(
    cli_model: str | None,
    cli_base_url: str | None,
    cli_api_key: str | None,
    env: Mapping[str, str],
    local_props: Mapping[str, str],
) -> JudgeConfig:
    """CLI 인자 -> `EVAL_JUDGE_*` -> `LLM_*` 환경변수 -> `local.properties` 순으로 심판 설정을 해석한다."""
    model = _first_non_empty(
        cli_model,
        env.get("EVAL_JUDGE_MODEL"),
        env.get("LLM_MODEL"),
        local_props.get("LLM_MODEL"),
    )
    base_url = _first_non_empty(
        cli_base_url,
        env.get("EVAL_JUDGE_BASE_URL"),
        env.get("LLM_BASE_URL"),
        local_props.get("LLM_BASE_URL"),
    )
    api_key = _first_non_empty(
        cli_api_key,
        env.get("EVAL_JUDGE_API_KEY"),
        env.get("LLM_API_KEY"),
        local_props.get("LLM_API_KEY"),
    )

    missing = [
        name
        for name, val in (("model", model), ("base_url", base_url), ("api_key", api_key))
        if not val
    ]
    if missing:
        raise ValueError(f"필수 Judge 설정이 비어 있습니다: {', '.join(missing)}")

    return JudgeConfig(api_key=api_key, base_url=base_url, model=model)


def resolve_attempt_dir(result_root: Path, attempt_name: str | None) -> tuple[str, Path]:
    """명시적 이름 또는 자동 증가(`attempt_XX`) 규칙으로 attempt 디렉터리 이름과 경로를 결정한다."""
    if attempt_name is not None:
        cleaned = attempt_name.strip()
        if not cleaned or cleaned in (".", "..") or "/" in cleaned or "\\" in cleaned:
            raise ValueError(f"유효하지 않은 attempt_name입니다: {attempt_name!r}")
        return cleaned, result_root / cleaned

    max_num = 0
    if result_root.is_dir():
        for entry in result_root.iterdir():
            if not entry.is_dir():
                continue
            match = _ATTEMPT_DIR_RE.match(entry.name)
            if match:
                max_num = max(max_num, int(match.group(1)))

    next_name = f"attempt_{max_num + 1:02d}"
    return next_name, result_root / next_name


def load_run_records(attempt_dir: Path) -> list[RunRecord]:
    """`attempt_dir/scenario_*/*.json` 실행 로그를 검증하고 정렬해 로드한다."""
    required_fields = ("task_index", "attempt", "status", "rounds", "duration_ms")
    records: list[RunRecord] = []

    for json_path in attempt_dir.glob("scenario_*/*.json"):
        if not json_path.is_file() or json_path.name == "eval_report.json":
            continue

        data = json.loads(json_path.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            raise ValueError(f"실행 로그 최상위 JSON이 객체가 아닙니다: {json_path}")

        for field_name in required_fields:
            if field_name not in data:
                raise ValueError(f"실행 로그에 필수 필드 '{field_name}'가 없습니다: {json_path}")

        task_index = data["task_index"]
        attempt = data["attempt"]
        status = data["status"]
        rounds = data["rounds"]
        duration_ms = data["duration_ms"]

        if not _is_strict_int(task_index):
            raise ValueError(f"유효하지 않은 task_index 값입니다: {json_path}")
        if not _is_strict_int(attempt):
            raise ValueError(f"유효하지 않은 attempt 값입니다: {json_path}")
        if not isinstance(status, str) or not status.strip():
            raise ValueError(f"유효하지 않은 status 값입니다: {json_path}")
        if not isinstance(rounds, list) or not all(isinstance(r, dict) for r in rounds):
            raise ValueError(f"유효하지 않은 rounds 형식입니다: {json_path}")
        if not _is_strict_int(duration_ms):
            raise ValueError(f"유효하지 않은 duration_ms 값입니다: {json_path}")

        adb_evidence = data.get("adb_evidence")
        if adb_evidence is not None and not isinstance(adb_evidence, dict):
            raise ValueError(f"유효하지 않은 adb_evidence 형식입니다: {json_path}")

        records.append(
            RunRecord(
                file_path=json_path,
                task_index=task_index,
                attempt=attempt,
                goal=str(data.get("goal") or ""),
                status=status,
                summary=data.get("summary"),
                error_message=data.get("error_message"),
                duration_ms=duration_ms,
                final_package=data.get("final_package"),
                final_screen=str(data.get("final_screen") or ""),
                rounds=rounds,
                adb_evidence=adb_evidence,
            )
        )

    records.sort(key=lambda r: (r.task_index, r.attempt, r.file_path.name))
    return records
