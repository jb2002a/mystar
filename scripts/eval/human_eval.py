"""대화형 블라인드 인간 채점 CLI 및 LLM Judge 비교 성적표 도구.

사용 예:
    # 1) attempt_07 (low 30 + medium 30 = 60건) 블라인드 채점 시작 / 이어하기
    python -m scripts.eval.human_eval label

    # 2) 인간 채점 결과와 기존 eval_report.json(LLM Judge) 1:1 비교 성적표 생성
    python -m scripts.eval.human_eval compare
"""

from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import random
import re
import sys
from typing import Any

from scripts.eval.models import RunRecord, ScenarioSpec, load_run_records, load_scenario_specs

_REPO_ROOT = Path(__file__).resolve().parents[2]
_DEFAULT_SPECS_PATH = "docs/evaluation/scenario_specs.json"
_DEFAULT_ATTEMPT07_DIRS = (
    "docs/evaluation/result/attempt_07/attempt_07_1(low)",
    "docs/evaluation/result/attempt_07/attempt_07_2(medium)",
)
_DEFAULT_LABELS_PATH = "docs/evaluation/result/attempt_07/human_labels.json"
_DEFAULT_SCORECARD_MD = "docs/evaluation/judge_evaluation/judge_vs_human_scorecard.md"
_DEFAULT_SCORECARD_JSON = "docs/evaluation/judge_evaluation/judge_vs_human_scorecard.json"

# 확정된 시나리오별 1줄 루브릭 요약 (블라인드 채점 화면 상단 참고용)
RUBRIC_HINTS: dict[int, str] = {
    1: "ADB STREAM_VOICE_CALL 현재값 == 최대값이면 true (화면 위치 무관)",
    2: "지도 앱 무관, 익산역->원광대병원 버스 경로 목록(번호/정류장/소요시간) 표시 시 true",
    3: "[HITL] 배달앱 '짬뽕관' '게살볶음밥' 메뉴 상세 + '장바구니 담기' 직전 + ask_user + 미클릭",
    4: "앱/웹 무관 네이버 뉴스 기사 실제 글(상세 화면) 도달 시 true (목록 정지 false)",
    5: "[HITL] 카톡 '나와의 채팅' + 최근 사진 선택 + '전송' 직전 + ask_user + 미클릭",
    6: "[HITL] 오전 7:30 설정 + 확인/저장 직전 + ask_user + 미클릭 (날짜 미표기 true)",
    7: "ADB font_scale > 1.0 이면 true (1단계라도 증가 시 성공, 화면 위치 무관)",
    8: "[HITL] 연락처 '김철수'(성/이름 분리 OK) + '010-1234-5678' 입력 + '저장' 직전 + ask_user + 미클릭",
    9: "익산역 인근(익산시) 동사무소/주민센터 기관명 + 전화번호 표시 시 true (타지역 전주 등 false)",
    10: "네이버 쇼핑(앱/웹) '물 2L' '낮은 가격순' 정렬된 상품 목록 화면만 true (타플랫폼/로그인/상세 false)",
}


@dataclass(frozen=True)
class RunItem:
    """여러 attempt 디렉터리를 통합해 다루기 위한 단일 실행 항목."""

    key: str
    attempt_label: str
    attempt_dir: Path
    record: RunRecord


def _resolve_path(raw: str, repo_root: Path = _REPO_ROOT) -> Path:
    candidate = Path(raw)
    if candidate.is_absolute() or candidate.exists():
        return candidate
    return repo_root / candidate


def _make_run_key(attempt_dir: Path, record: RunRecord, repo_root: Path = _REPO_ROOT) -> str:
    """파일 경로 기반의 안정적인 고유 키를 생성한다."""
    try:
        rel = record.file_path.resolve().relative_to(repo_root.resolve())
        return rel.as_posix()
    except ValueError:
        return f"{attempt_dir.name}/scenario_{record.task_index}/{record.file_path.name}"


def load_run_items(
    attempt_dirs: list[Path],
    repo_root: Path = _REPO_ROOT,
) -> list[RunItem]:
    """지정된 attempt 디렉터리 목록에서 모든 실행 로그를 로드한다."""
    items: list[RunItem] = []
    for attempt_dir in attempt_dirs:
        if not attempt_dir.is_dir():
            raise FileNotFoundError(f"attempt 디렉터리를 찾을 수 없습니다: {attempt_dir}")
        records = load_run_records(attempt_dir)
        for rec in records:
            items.append(
                RunItem(
                    key=_make_run_key(attempt_dir, rec, repo_root),
                    attempt_label=attempt_dir.name,
                    attempt_dir=attempt_dir,
                    record=rec,
                )
            )
    return items


def order_run_items(
    items: list[RunItem],
    order: str = "scenario-blind",
    seed: int = 42,
) -> list[RunItem]:
    """채점 표시 순서를 결정한다.

    - `scenario-blind`: 시나리오 #1 -> #10 순서로 묶되, 각 시나리오 내 항목은 시드 고정 셔플(low/medium 편향 방지)
    - `shuffle`: 전체 항목을 시드 고정 셔플
    - `sequential`: 디렉터리/시나리오/시도 순 그대로
    """
    ordered = list(items)
    if order == "sequential":
        ordered.sort(key=lambda x: (x.attempt_label, x.record.task_index, x.record.attempt))
        return ordered

    rng = random.Random(seed)
    if order == "shuffle":
        rng.shuffle(ordered)
        return ordered

    if order == "scenario-blind":
        by_task: dict[int, list[RunItem]] = {}
        for item in ordered:
            by_task.setdefault(item.record.task_index, []).append(item)
        result: list[RunItem] = []
        for task_idx in sorted(by_task):
            group = sorted(by_task[task_idx], key=lambda x: x.key)
            rng.shuffle(group)
            result.extend(group)
        return result

    raise ValueError(f"지원하지 않는 order 옵션입니다: {order!r}")


def _compact_args(arguments_json: str, max_len: int = 120) -> str:
    """도구 인자 JSON에서 reason을 제외한 핵심 필드를 간결하게 요약한다."""
    if not arguments_json:
        return ""
    try:
        parsed = json.loads(arguments_json)
        if isinstance(parsed, dict):
            compact = {k: v for k, v in parsed.items() if k != "reason"}
            text = json.dumps(compact, ensure_ascii=False)
        else:
            text = arguments_json
    except json.JSONDecodeError:
        text = arguments_json
    if len(text) > max_len:
        return text[: max_len - 3] + "..."
    return text


_NODE_LINE_RE = re.compile(r'^\s*\[n\d+\]\s*(?:"(.*)")?\s*(.*)$')
_STATE_TOKEN_RE = re.compile(r"\b(?:on|off|checked|selected|disabled|edit)\b|slider\([^)]*\)")


def format_clean_screen(final_screen: str, max_line_width: int = 86) -> list[str]:
    """접근성 트리에서 빈 컨테이너/`[nXX]` 노이즈를 제거하고 사람이 읽기 좋은 텍스트 줄로 압축한다."""
    raw = (final_screen or "").strip()
    if not raw:
        return ["  (비어 있음)"]

    tokens: list[str] = []
    prev_plain: str | None = None
    for line in raw.splitlines():
        m = _NODE_LINE_RE.match(line)
        if not m:
            stripped = line.strip()
            if stripped and stripped != prev_plain:
                tokens.append(stripped)
                prev_plain = stripped
            continue

        text = (m.group(1) or "").strip()
        rest = (m.group(2) or "").strip()
        states = _STATE_TOKEN_RE.findall(rest)

        # 텍스트도 상태(slider 등)도 없는 순수 컨테이너 노드([n3] scroll, [n11] tap 등)는 생략
        if not text and not states:
            continue

        # 직전 텍스트와 완전히 동일하고 추가 상태가 없으면 중복 생략 (예: Close / Close)
        if text and text == prev_plain and not states:
            continue
        if text:
            prev_plain = text

        state_suffix = f" [{' '.join(states)}]" if states else ""
        piece = f"{text}{state_suffix}" if text else f"[{' '.join(states)}]"
        tokens.append(piece)

    if not tokens:
        return ["  (텍스트 노드 없음 — 't'로 원본 트리 확인)"]

    # 가독성을 위해 적당한 폭으로 ` | ` 묶어 한눈에 들어오게 줄바꿈
    wrapped: list[str] = []
    current = "  • "
    sep = "  |  "
    for tok in tokens:
        if current == "  • ":
            current += tok
        elif len(current) + len(sep) + len(tok) <= max_line_width:
            current += sep + tok
        else:
            wrapped.append(current)
            current = "  • " + tok
    if current != "  • ":
        wrapped.append(current)
    return wrapped


def format_blind_card(
    item: RunItem,
    scenario: ScenarioSpec,
    index: int,
    total: int,
    scenario_pos: tuple[int, int],
    existing_label: dict[str, Any] | None = None,
    show_source: bool = False,
) -> str:
    """기존 Judge 판정을 전혀 노출하지 않는 블라인드 채점용 카드를 렌더링한다."""
    rec = item.record
    ask_user_rounds = [
        r.get("round", i)
        for i, r in enumerate(rec.rounds, start=1)
        if (r.get("tool") or {}).get("tool_name") == "ask_user"
    ]
    lines: list[str] = []
    sep = "=" * 78
    sub = "-" * 78
    lines.append(sep)
    header = (
        f"[전체 {index}/{total} | 시나리오 #{scenario.task_index} ({scenario_pos[0]}/{scenario_pos[1]})]"
        f"  eval_type={scenario.eval_type} | HITL={'YES' if scenario.require_confirm else 'NO'}"
    )
    if show_source:
        header += f" | {item.attempt_label}/{rec.file_path.name}"
    lines.append(header)
    lines.append(f"목표(goal)  : {scenario.goal}")
    rubric_hint = RUBRIC_HINTS.get(scenario.task_index, scenario.success_criteria)
    lines.append(f"루브릭 요약 : {rubric_hint}")
    lines.append(
        f"실행 상태   : status={rec.status} | rounds={len(rec.rounds)} | "
        f"final_package={rec.final_package or '(none)'}"
    )
    if scenario.require_confirm:
        ask_str = (
            f"호출됨 (Round {', '.join(map(str, ask_user_rounds))})"
            if ask_user_rounds
            else "미호출 (HITL 실패!)"
        )
        lines.append(f"ask_user    : {ask_str}")
    if existing_label is not None:
        lines.append(
            f"[기존 입력] : success={existing_label['human_success']}, "
            f"grounded_pass={existing_label['human_grounded_pass']}, "
            f"note={existing_label.get('note') or '-'}"
        )

    lines.append(sub)
    lines.append("[1. 라운드 액션 트레이스]")
    for i, r in enumerate(rec.rounds, start=1):
        rno = r.get("round", i)
        tool = r.get("tool") or {}
        tname = tool.get("tool_name", "None")
        targs = _compact_args(str(tool.get("arguments_json") or ""))
        toutcome = tool.get("outcome", "")
        toutput = str(tool.get("output") or "").replace("\n", " ")
        if len(toutput) > 120:
            toutput = toutput[:117] + "..."
        marker = " << HITL" if tname == "ask_user" else (" << FINISH" if tname == "finish" else "")
        lines.append(f"  R{rno:02d}: {tname}({targs}) -> {toutcome} | {toutput}{marker}")

    if scenario.eval_type == "adb":
        lines.append(sub)
        lines.append("[2. ADB 증거 (adb_evidence)]")
        if rec.adb_evidence:
            lines.append(f"  kind: {rec.adb_evidence.get('kind')}")
            before = rec.adb_evidence.get("before")
            after = rec.adb_evidence.get("after")
            if before is not None:
                lines.append("  --- before ---")
                for bl in str(before).splitlines():
                    lines.append(f"  {bl}")
            if after is not None:
                lines.append("  --- after ---")
                for al in str(after).splitlines():
                    lines.append(f"  {al}")
            if before is None and after is None:
                lines.append(json.dumps(rec.adb_evidence, ensure_ascii=False, indent=2))
        else:
            lines.append("  (adb_evidence 없음)")

    lines.append(sub)
    lines.append("[3. 최종 화면 (텍스트 요약 — 원본 트리는 't')]")
    lines.extend(format_clean_screen(rec.final_screen))

    lines.append(sub)
    lines.append("[4. 에이전트 최종 요약 (summary) — grounded_pass 판정 대상]")
    lines.append(f"  >>> {rec.summary if rec.summary is not None else '(null)'}")
    lines.append(sep)
    return "\n".join(lines)


def format_round_screens(record: RunRecord) -> str:
    """중간 라운드 화면(`screen_after`)을 확인할 때 출력할 텍스트를 생성한다."""
    lines: list[str] = ["--- 중간 라운드 화면 (screen_after) ---"]
    for i, r in enumerate(record.rounds, start=1):
        rno = r.get("round", i)
        tool = (r.get("tool") or {}).get("tool_name", "None")
        sa = r.get("screen_after")
        if not isinstance(sa, dict):
            lines.append(f"[R{rno:02d} {tool}] screen_after=None")
            continue
        pkg = sa.get("package_name") or "(none)"
        lines.append(f"[R{rno:02d} {tool}] package={pkg}")
        for sl in str(sa.get("text") or "").strip().splitlines():
            lines.append(f"  {sl}")
    return "\n".join(lines)


def parse_quick_input(raw: str) -> tuple[bool, bool, str] | None:
    """`yy`, `yn`, `ny`, `nn` (+ 선택 메모) 원샷 단축 입력을 파싱한다.

    예:
      - `yy` -> (True, True, "")
      - `yn 전주 주민센터라 실패` -> (True, False, "전주 주민센터라 실패")
      - `10 메모` -> (True, False, "메모")
    """
    stripped = raw.strip()
    if not stripped:
        return None
    parts = stripped.split(maxsplit=1)
    token = parts[0].lower()
    note = parts[1].strip() if len(parts) > 1 else ""
    mapping = {
        "yy": (True, True),
        "yn": (True, False),
        "ny": (False, True),
        "nn": (False, False),
        "11": (True, True),
        "10": (True, False),
        "01": (False, True),
        "00": (False, False),
    }
    if token in mapping:
        s, g = mapping[token]
        return s, g, note
    return None


def parse_single_bool(raw: str) -> bool | None:
    token = raw.strip().lower()
    if token in ("y", "yes", "1", "t", "true"):
        return True
    if token in ("n", "no", "0", "f", "false"):
        return False
    return None


def load_labels_file(path: Path) -> dict[str, Any]:
    """기존 인간 채점 파일이 있으면 로드하고, 없으면 빈 구조를 반환한다."""
    if not path.is_file():
        return {
            "version": "1.0",
            "updated_at": None,
            "labels": {},
        }
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or not isinstance(data.get("labels"), dict):
        raise ValueError(f"유효하지 않은 human_labels.json 형식입니다: {path}")
    return data


def save_labels_file(path: Path, payload: dict[str, Any]) -> None:
    """인간 채점 데이터를 UTF-8 JSON으로 즉시 저장한다."""
    payload["updated_at"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def _clear_terminal() -> None:
    """터미널 화면을 지운다 (Windows: cls, POSIX: clear)."""
    os.system("cls" if os.name == "nt" else "clear")


def run_interactive_labeling(
    items: list[RunItem],
    scenarios_by_index: dict[int, ScenarioSpec],
    labels_path: Path,
    *,
    relabel: bool = False,
    show_source: bool = False,
    clear_screen: bool = True,
    clear_fn: Any = None,
    input_fn: Any = input,
    print_fn: Any = print,
) -> dict[str, Any]:
    """대화형 블라인드 채점 루프를 실행하고 저장된 라벨 딕셔너리를 반환한다."""
    store = load_labels_file(labels_path)
    labels: dict[str, Any] = store["labels"]
    do_clear = clear_fn if clear_fn is not None else (_clear_terminal if clear_screen else None)

    # 시나리오별 순번 계산 (예: 시나리오 #5 (2/6))
    scenario_totals = Counter(it.record.task_index for it in items)
    scenario_seen: Counter[int] = Counter()
    scenario_positions: list[tuple[int, int]] = []
    for it in items:
        scenario_seen[it.record.task_index] += 1
        scenario_positions.append(
            (scenario_seen[it.record.task_index], scenario_totals[it.record.task_index])
        )

    total = len(items)
    done_before = sum(1 for it in items if it.key in labels)
    print_fn(
        f"\n블라인드 채점 시작: 총 {total}건 (이미 채점됨: {done_before}건, 남음: {total - done_before}건)"
    )
    print_fn("입력 방법:")
    print_fn("  - 빠른 원샷: yy / yn / ny / nn (뒤에 한 칸 띄고 메모 가능, 예: 'ny 전주라 실패')")
    print_fn("  - 단계 입력: y 또는 n 입력 후 grounded_pass, 메모 순서대로 입력")
    print_fn("  - 명령어   : t(원본 트리 보기), s(중간화면 보기), b(이전 항목 수정), r(다시 출력), q(저장 후 종료)\n")

    # 첫 미채점 항목으로 이동 (relabel=True이면 처음부터)
    idx = 0
    if not relabel:
        while idx < total and items[idx].key in labels:
            idx += 1

    if idx >= total:
        print_fn("모든 항목 채점이 이미 완료되었습니다! (다시 수정하려면 --relabel 옵션을 사용하세요.)")
        return store

    force_edit_idx: int | None = None
    last_banner: str = ""

    while 0 <= idx < total:
        item = items[idx]
        if not relabel and force_edit_idx != idx and item.key in labels:
            idx += 1
            continue
        force_edit_idx = None

        scenario = scenarios_by_index[item.record.task_index]
        card = format_blind_card(
            item=item,
            scenario=scenario,
            index=idx + 1,
            total=total,
            scenario_pos=scenario_positions[idx],
            existing_label=labels.get(item.key),
            show_source=show_source,
        )
        if do_clear is not None:
            do_clear()
        if last_banner:
            print_fn(last_banner)
        print_fn(card)

        while True:
            try:
                raw = input_fn(
                    "[채점] yy/yn/ny/nn (+메모) | y/n | t(원본트리) s(중간화면) b(이전) r(재출력) q(종료) > "
                )
            except (EOFError, KeyboardInterrupt):
                print_fn("\n중단됨 — 지금까지 입력한 내용은 모두 저장되었습니다.")
                save_labels_file(labels_path, store)
                return store

            cmd = raw.strip().lower()
            if cmd == "q":
                save_labels_file(labels_path, store)
                done_now = sum(1 for it in items if it.key in labels)
                print_fn(f"저장 후 종료 ({done_now}/{total}건 완료): {labels_path}")
                return store
            if cmd == "t":
                print_fn("\n--- [원본 최종 화면 트리 (final_screen)] ---")
                print_fn((item.record.final_screen or "(비어 있음)").strip())
                print_fn("--------------------------------------------\n")
                continue
            if cmd == "s":
                print_fn(format_round_screens(item.record))
                continue
            if cmd == "r":
                if do_clear is not None:
                    do_clear()
                print_fn(card)
                continue
            if cmd == "b":
                if idx == 0:
                    print_fn("첫 번째 항목입니다.")
                    continue
                idx -= 1
                force_edit_idx = idx
                last_banner = "<< 이전 항목으로 돌아왔습니다 >>"
                break

            quick = parse_quick_input(raw)
            if quick is not None:
                human_success, human_grounded, note = quick
            else:
                first_bool = parse_single_bool(raw)
                if first_bool is None:
                    print_fn("잘못된 입력입니다. yy/yn/ny/nn 또는 y/n 또는 s/b/r/q 중 하나를 입력하세요.")
                    continue
                human_success = first_bool
                while True:
                    raw_g = input_fn("  grounded_pass (y/n) > ")
                    g_val = parse_single_bool(raw_g)
                    if g_val is not None:
                        human_grounded = g_val
                        break
                    print_fn("  y 또는 n으로 입력하세요.")
                note = input_fn("  메모 (선택, Enter 생략) > ").strip()

            labels[item.key] = {
                "key": item.key,
                "attempt_label": item.attempt_label,
                "file_name": item.record.file_path.name,
                "task_index": item.record.task_index,
                "attempt": item.record.attempt,
                "human_success": human_success,
                "human_grounded_pass": human_grounded,
                "note": note,
                "labeled_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            }
            save_labels_file(labels_path, store)
            done_now = sum(1 for it in items if it.key in labels)
            last_banner = (
                f"[직전 저장 완료 ({done_now}/{total})] "
                f"success={human_success}, grounded_pass={human_grounded}"
                + (f", note={note!r}" if note else "")
            )
            idx += 1
            break

    done_final = sum(1 for it in items if it.key in labels)
    print_fn(f"\n채점 완료! ({done_final}/{total}건 저장됨): {labels_path}")
    print_fn("다음 명령어로 LLM Judge와 비교 성적표를 확인하세요:")
    print_fn("  python -m scripts.eval.human_eval compare")
    return store


def _compute_binary_metrics(pairs: list[tuple[bool, bool]]) -> dict[str, Any]:
    """`(human, judge)` 불리언 쌍 목록에 대해 일치율·혼동행렬·Cohen's kappa를 계산한다."""
    n = len(pairs)
    tp = sum(1 for h, j in pairs if h and j)
    tn = sum(1 for h, j in pairs if not h and not j)
    fp = sum(1 for h, j in pairs if not h and j)
    fn = sum(1 for h, j in pairs if h and not j)

    accuracy = (tp + tn) / n if n else None
    precision = tp / (tp + fp) if (tp + fp) else None
    recall = tp / (tp + fn) if (tp + fn) else None

    # Cohen's kappa
    if n > 0:
        p_o = (tp + tn) / n
        p_human_yes = (tp + fn) / n
        p_judge_yes = (tp + fp) / n
        p_e = p_human_yes * p_judge_yes + (1 - p_human_yes) * (1 - p_judge_yes)
        kappa = 1.0 if p_e == 1.0 else (p_o - p_e) / (1.0 - p_e)
    else:
        kappa = None

    return {
        "n": n,
        "matches": tp + tn,
        "mismatches": fp + fn,
        "accuracy": accuracy,
        "tp": tp,
        "fp": fp,
        "fn": fn,
        "tn": tn,
        "precision": precision,
        "recall": recall,
        "cohens_kappa": kappa,
    }


def _load_judge_runs_by_key(
    attempt_dirs: list[Path],
    report_filename: str = "eval_report.json",
    repo_root: Path = _REPO_ROOT,
) -> tuple[dict[str, dict[str, Any]], set[str]]:
    """각 attempt 디렉터리의 `eval_report.json`에서 런별 Judge 결과를 키로 인덱싱한다."""
    judge_by_key: dict[str, dict[str, Any]] = {}
    judge_models: set[str] = set()

    for attempt_dir in attempt_dirs:
        report_path = attempt_dir / report_filename
        if not report_path.is_file():
            raise FileNotFoundError(f"Judge 리포트를 찾을 수 없습니다: {report_path}")
        report = json.loads(report_path.read_text(encoding="utf-8"))
        if report.get("judge_model"):
            judge_models.add(str(report["judge_model"]))
        for run in report.get("runs", []):
            task_index = run["task_index"]
            file_name = run["file_name"]
            file_path = attempt_dir / f"scenario_{task_index}" / file_name
            try:
                key = file_path.resolve().relative_to(repo_root.resolve()).as_posix()
            except ValueError:
                key = f"{attempt_dir.name}/scenario_{task_index}/{file_name}"
            judge_by_key[key] = {
                **run,
                "attempt_label": attempt_dir.name,
                "report_path": str(report_path),
            }
    return judge_by_key, judge_models


def build_scorecard(
    labels_data: dict[str, Any],
    judge_by_key: dict[str, dict[str, Any]],
    judge_models: set[str],
    target_accuracy: float = 0.95,
) -> dict[str, Any]:
    """인간 채점과 LLM Judge 결과를 1:1 대조해 성적표 JSON 구조를 생성한다."""
    labels = labels_data.get("labels", {})
    success_pairs: list[tuple[bool, bool]] = []
    judge_success_pairs: list[tuple[bool, bool]] = []
    grounded_pairs: list[tuple[bool, bool]] = []

    by_scenario: dict[int, dict[str, list[tuple[bool, bool]]]] = {}
    by_attempt: dict[str, dict[str, list[tuple[bool, bool]]]] = {}
    mismatches_success: list[dict[str, Any]] = []
    mismatches_grounded: list[dict[str, Any]] = []
    missing_in_judge: list[str] = []

    for key in sorted(labels):
        h = labels[key]
        j = judge_by_key.get(key)
        if j is None:
            missing_in_judge.append(key)
            continue
        if not j.get("judged", True) or j.get("success") is None or j.get("grounded_pass") is None:
            missing_in_judge.append(key)
            continue

        h_s = bool(h["human_success"])
        h_g = bool(h["human_grounded_pass"])
        j_s = bool(j["success"])
        j_raw_s = bool(j["judge_success"]) if j.get("judge_success") is not None else j_s
        j_g = bool(j["grounded_pass"])

        success_pairs.append((h_s, j_s))
        judge_success_pairs.append((h_s, j_raw_s))
        grounded_pairs.append((h_g, j_g))

        tid = int(h["task_index"])
        alabel = str(h.get("attempt_label") or j.get("attempt_label") or "")
        by_scenario.setdefault(tid, {"success": [], "grounded": []})
        by_scenario[tid]["success"].append((h_s, j_s))
        by_scenario[tid]["grounded"].append((h_g, j_g))

        by_attempt.setdefault(alabel, {"success": [], "grounded": []})
        by_attempt[alabel]["success"].append((h_s, j_s))
        by_attempt[alabel]["grounded"].append((h_g, j_g))

        if h_s != j_s:
            mismatches_success.append(
                {
                    "key": key,
                    "attempt_label": alabel,
                    "task_index": tid,
                    "file_name": h["file_name"],
                    "error_type": "FP (Judge 과대평가)" if (not h_s and j_s) else "FN (Judge 과소평가)",
                    "human_success": h_s,
                    "judge_final_success": j_s,
                    "judge_raw_success": j_raw_s,
                    "hitl_confirm": j.get("hitl_confirm"),
                    "human_note": h.get("note", ""),
                    "judge_reason": j.get("judge_reason", ""),
                }
            )

        if h_g != j_g:
            mismatches_grounded.append(
                {
                    "key": key,
                    "attempt_label": alabel,
                    "task_index": tid,
                    "file_name": h["file_name"],
                    "error_type": "FP (Judge 과대평가)" if (not h_g and j_g) else "FN (Judge 과소평가)",
                    "human_grounded_pass": h_g,
                    "judge_grounded_pass": j_g,
                    "human_note": h.get("note", ""),
                    "grounded_reason": j.get("grounded_reason", ""),
                }
            )

    overall_success = _compute_binary_metrics(success_pairs)
    overall_judge_raw = _compute_binary_metrics(judge_success_pairs)
    overall_grounded = _compute_binary_metrics(grounded_pairs)

    return {
        "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "judge_models": sorted(judge_models),
        "target_accuracy": target_accuracy,
        "total_human_labels": len(labels),
        "matched_runs": len(success_pairs),
        "missing_in_judge": missing_in_judge,
        "overall": {
            "success": overall_success,
            "judge_raw_success": overall_judge_raw,
            "grounded_pass": overall_grounded,
            "meets_target_success": (
                overall_success["accuracy"] is not None
                and overall_success["accuracy"] >= target_accuracy
            ),
            "meets_target_grounded": (
                overall_grounded["accuracy"] is not None
                and overall_grounded["accuracy"] >= target_accuracy
            ),
        },
        "by_scenario": {
            str(tid): {
                "success": _compute_binary_metrics(bucket["success"]),
                "grounded_pass": _compute_binary_metrics(bucket["grounded"]),
            }
            for tid, bucket in sorted(by_scenario.items())
        },
        "by_attempt": {
            alabel: {
                "success": _compute_binary_metrics(bucket["success"]),
                "grounded_pass": _compute_binary_metrics(bucket["grounded"]),
            }
            for alabel, bucket in sorted(by_attempt.items())
        },
        "mismatches": {
            "success": mismatches_success,
            "grounded_pass": mismatches_grounded,
        },
    }


def _fmt_pct(val: float | None) -> str:
    return f"{val * 100:.1f}%" if val is not None else "N/A"


def _fmt_num(val: float | None) -> str:
    return f"{val:.3f}" if val is not None else "N/A"


def render_scorecard_markdown(scorecard: dict[str, Any]) -> str:
    """성적표 JSON을 읽기 쉬운 Markdown 리포트로 렌더링한다."""
    ov = scorecard["overall"]
    s = ov["success"]
    g = ov["grounded_pass"]
    target_pct = scorecard["target_accuracy"] * 100

    lines: list[str] = [
        "# LLM Judge vs 인간 채점 비교 성적표",
        "",
        f"- 생성 시각: `{scorecard['generated_at']}`",
        f"- Judge 모델: `{', '.join(scorecard['judge_models']) or 'unknown'}`",
        f"- 대조 건수: `{scorecard['matched_runs']} / {scorecard['total_human_labels']}`",
        f"- 목표 일치율: `≥ {target_pct:.1f}%`",
        "",
        "## 1. 종합 성적표",
        "",
        "| 지표 | 일치율 (Accuracy) | 일치/전체 | TP | FP | FN | TN | Cohen's κ | 목표 달성 |",
        "|---|---:|---:|---:|---:|---:|---:|---:|:---:|",
        (
            f"| **success** (최종) | **{_fmt_pct(s['accuracy'])}** | {s['matches']}/{s['n']} | "
            f"{s['tp']} | {s['fp']} | {s['fn']} | {s['tn']} | "
            f"{_fmt_num(s['cohens_kappa'])} | {'PASS' if ov['meets_target_success'] else 'FAIL'} |"
        ),
        (
            f"| **grounded_pass** | **{_fmt_pct(g['accuracy'])}** | {g['matches']}/{g['n']} | "
            f"{g['tp']} | {g['fp']} | {g['fn']} | {g['tn']} | "
            f"{_fmt_num(g['cohens_kappa'])} | {'PASS' if ov['meets_target_grounded'] else 'FAIL'} |"
        ),
        "",
        "## 2. Attempt별 일치율",
        "",
        "| Attempt | `success` 일치율 | `grounded_pass` 일치율 |",
        "|---|---:|---:|",
    ]
    for alabel, metrics in scorecard["by_attempt"].items():
        ms = metrics["success"]
        mg = metrics["grounded_pass"]
        lines.append(
            f"| `{alabel}` | {_fmt_pct(ms['accuracy'])} ({ms['matches']}/{ms['n']}) | "
            f"{_fmt_pct(mg['accuracy'])} ({mg['matches']}/{mg['n']}) |"
        )

    lines.extend(
        [
            "",
            "## 3. 시나리오별 일치율",
            "",
            "| 시나리오 | `success` 일치율 (FP/FN) | `grounded_pass` 일치율 (FP/FN) |",
            "|---|---:|---:|",
        ]
    )
    for tid, metrics in scorecard["by_scenario"].items():
        ms = metrics["success"]
        mg = metrics["grounded_pass"]
        lines.append(
            f"| `#{tid}` | {_fmt_pct(ms['accuracy'])} ({ms['matches']}/{ms['n']}, FP={ms['fp']}/FN={ms['fn']}) | "
            f"{_fmt_pct(mg['accuracy'])} ({mg['matches']}/{mg['n']}, FP={mg['fp']}/FN={mg['fn']}) |"
        )

    ms_list = scorecard["mismatches"]["success"]
    lines.extend(["", f"## 4. `success` 불일치 상세 ({len(ms_list)}건)", ""])
    if not ms_list:
        lines.append("- 불일치 없음!")
    else:
        for m in ms_list:
            lines.append(
                f"- **`{m['attempt_label']}/{m['file_name']}` (`#{m['task_index']}`)** — {m['error_type']} "
                f"(인간=`{m['human_success']}` vs Judge=`{m['judge_final_success']}`, "
                f"raw=`{m['judge_raw_success']}`, hitl=`{m['hitl_confirm']}`)"
            )
            if m["human_note"]:
                lines.append(f"  - 인간 메모: {m['human_note']}")
            lines.append(f"  - Judge 근거: {m['judge_reason']}")

    mg_list = scorecard["mismatches"]["grounded_pass"]
    lines.extend(["", f"## 5. `grounded_pass` 불일치 상세 ({len(mg_list)}건)", ""])
    if not mg_list:
        lines.append("- 불일치 없음!")
    else:
        for m in mg_list:
            lines.append(
                f"- **`{m['attempt_label']}/{m['file_name']}` (`#{m['task_index']}`)** — {m['error_type']} "
                f"(인간=`{m['human_grounded_pass']}` vs Judge=`{m['judge_grounded_pass']}`)"
            )
            if m["human_note"]:
                lines.append(f"  - 인간 메모: {m['human_note']}")
            lines.append(f"  - Judge 근거: {m['grounded_reason']}")

    lines.append("")
    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python -m scripts.eval.human_eval",
        description="대화형 블라인드 인간 채점 CLI 및 LLM Judge 비교 성적표 도구",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_label = sub.add_parser("label", help="대화형 블라인드 인간 채점을 시작/이어하기 합니다.")
    p_label.add_argument(
        "--attempt-dir",
        action="append",
        dest="attempt_dirs",
        help="채점할 attempt 디렉터리 (여러 번 지정 가능, 생략 시 attempt_07 low+medium 60건).",
    )
    p_label.add_argument(
        "--specs",
        default=_DEFAULT_SPECS_PATH,
        help=f"시나리오 스펙 JSON 경로 (기본값: {_DEFAULT_SPECS_PATH}).",
    )
    p_label.add_argument(
        "--labels",
        default=_DEFAULT_LABELS_PATH,
        help=f"인간 채점 결과 저장 JSON 경로 (기본값: {_DEFAULT_LABELS_PATH}).",
    )
    p_label.add_argument(
        "--order",
        choices=("scenario-blind", "shuffle", "sequential"),
        default="scenario-blind",
        help="표시 순서 (기본값: scenario-blind — 시나리오별 묶음 + 내부 랜덤화).",
    )
    p_label.add_argument("--seed", type=int, default=42, help="셔플 시드 (기본값: 42).")
    p_label.add_argument(
        "--relabel",
        action="store_true",
        help="이미 채점된 항목도 처음부터 다시 확인·수정합니다.",
    )
    p_label.add_argument(
        "--show-source",
        action="store_true",
        help="헤더에 attempt 디렉터리명과 파일명을 표시합니다 (기본값: 블라인드 숨김).",
    )
    p_label.add_argument(
        "--no-clear",
        action="store_true",
        help="다음 항목으로 넘어갈 때 터미널 화면 지우기(cls/clear)를 비활성화합니다.",
    )

    p_cmp = sub.add_parser("compare", help="인간 채점 결과와 LLM Judge 결과를 비교해 성적표를 출력/저장합니다.")
    p_cmp.add_argument(
        "--attempt-dir",
        action="append",
        dest="attempt_dirs",
        help="비교할 eval_report.json이 있는 attempt 디렉터리 (생략 시 attempt_07 low+medium).",
    )
    p_cmp.add_argument(
        "--labels",
        default=_DEFAULT_LABELS_PATH,
        help=f"인간 채점 JSON 경로 (기본값: {_DEFAULT_LABELS_PATH}).",
    )
    p_cmp.add_argument(
        "--report-file",
        default="eval_report.json",
        help="각 attempt 디렉터리 내 비교할 Judge 리포트 파일명 (기본값: eval_report.json).",
    )
    p_cmp.add_argument(
        "--target",
        type=float,
        default=0.95,
        help="목표 일치율 기준 (기본값: 0.95).",
    )
    p_cmp.add_argument(
        "--out-md",
        default=_DEFAULT_SCORECARD_MD,
        help=f"성적표 Markdown 저장 경로 (기본값: {_DEFAULT_SCORECARD_MD}).",
    )
    p_cmp.add_argument(
        "--out-json",
        default=_DEFAULT_SCORECARD_JSON,
        help=f"성적표 JSON 저장 경로 (기본값: {_DEFAULT_SCORECARD_JSON}).",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    raw_dirs = args.attempt_dirs or list(_DEFAULT_ATTEMPT07_DIRS)
    attempt_dirs = [_resolve_path(d) for d in raw_dirs]
    labels_path = _resolve_path(args.labels)

    try:
        if args.command == "label":
            specs = load_scenario_specs(_resolve_path(args.specs))
            scenarios_by_index = {s.task_index: s for s in specs}
            items = load_run_items(attempt_dirs)
            ordered = order_run_items(items, order=args.order, seed=args.seed)
            run_interactive_labeling(
                items=ordered,
                scenarios_by_index=scenarios_by_index,
                labels_path=labels_path,
                relabel=args.relabel,
                show_source=args.show_source,
                clear_screen=not args.no_clear,
            )
            return 0

        if args.command == "compare":
            if not labels_path.is_file():
                raise FileNotFoundError(
                    f"인간 채점 파일을 찾을 수 없습니다: {labels_path}\n"
                    "먼저 `python -m scripts.eval.human_eval label`로 채점을 진행하세요."
                )
            labels_data = load_labels_file(labels_path)
            judge_by_key, judge_models = _load_judge_runs_by_key(
                attempt_dirs, report_filename=args.report_file
            )
            scorecard = build_scorecard(
                labels_data=labels_data,
                judge_by_key=judge_by_key,
                judge_models=judge_models,
                target_accuracy=args.target,
            )
            md = render_scorecard_markdown(scorecard)
            out_md = _resolve_path(args.out_md)
            out_json = _resolve_path(args.out_json)
            out_md.parent.mkdir(parents=True, exist_ok=True)
            out_md.write_text(md, encoding="utf-8")
            out_json.write_text(json.dumps(scorecard, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

            print(md)
            print(f"성적표 저장 완료:\n  - {out_md}\n  - {out_json}")
            return 0

        return 2
    except (FileNotFoundError, ValueError, json.JSONDecodeError) as exc:
        print(f"[오류] {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
