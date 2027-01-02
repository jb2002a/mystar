"""`scripts.eval.human_eval` 블라인드 채점 및 Judge 비교 성적표 단위 테스트."""

from __future__ import annotations

import json
from pathlib import Path

from scripts.eval.human_eval import (
    _load_judge_runs_by_key,
    build_scorecard,
    format_blind_card,
    format_clean_screen,
    load_run_items,
    order_run_items,
    parse_quick_input,
    render_scorecard_markdown,
    run_interactive_labeling,
)
from scripts.eval.models import ScenarioSpec


def _write_run_json(path: Path, task_index: int, attempt: int, *, ask_user: bool = False) -> None:
    rounds = [
        {
            "round": 1,
            "tool": {
                "tool_name": "open_app",
                "arguments_json": '{"package":"com.test"}',
                "outcome": "SUCCESS",
                "output": "ok",
            },
            "screen_after": {"package_name": "com.test", "text": "[n1] screen1"},
        }
    ]
    if ask_user:
        rounds.append(
            {
                "round": 2,
                "tool": {
                    "tool_name": "ask_user",
                    "arguments_json": '{"question":"저장할까요?"}',
                    "outcome": "REJECTED",
                    "output": "거절됨",
                },
                "screen_after": None,
            }
        )
    rounds.append(
        {
            "round": len(rounds) + 1,
            "tool": {
                "tool_name": "finish",
                "arguments_json": '{"summary":"완료 요약"}',
                "outcome": "STOP_FINISHED",
                "output": "finish",
            },
            "screen_after": None,
        }
    )
    payload = {
        "task_index": task_index,
        "attempt": attempt,
        "goal": f"goal {task_index}",
        "status": "FINISH",
        "summary": "완료 요약",
        "duration_ms": 1000,
        "final_package": "com.test",
        "final_screen": "[n1] 최종 화면",
        "rounds": rounds,
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")


def _sample_scenarios() -> dict[int, ScenarioSpec]:
    return {
        1: ScenarioSpec(
            task_index=1,
            goal="통화 볼륨 최대로 키워줘.",
            eval_type="adb",
            require_confirm=False,
            optimal_steps=5,
            success_criteria="adb check",
            grounded_criteria="grounded check",
        ),
        6: ScenarioSpec(
            task_index=6,
            goal="내일 아침 7시 반에 알람 맞춰줘.",
            eval_type="screen",
            require_confirm=True,
            optimal_steps=7,
            success_criteria="alarm check",
            grounded_criteria="grounded check",
        ),
    }


def test_parse_quick_input() -> None:
    assert parse_quick_input("yy") == (True, True, "")
    assert parse_quick_input("yn 메모 내용") == (True, False, "메모 내용")
    assert parse_quick_input("ny 전주라 실패") == (False, True, "전주라 실패")
    assert parse_quick_input("00 둘다 실패") == (False, False, "둘다 실패")
    assert parse_quick_input("y") is None


def test_interactive_labeling_resume_and_back(tmp_path: Path) -> None:
    a1 = tmp_path / "attempt_07_1(low)"
    _write_run_json(a1 / "scenario_1" / "1-1.json", 1, 1)
    _write_run_json(a1 / "scenario_6" / "6-1.json", 6, 1, ask_user=True)

    items = order_run_items(load_run_items([a1], repo_root=tmp_path), order="scenario-blind")
    labels_path = tmp_path / "human_labels.json"
    scenarios = _sample_scenarios()

    # 1) 첫 항목 채점 후 q로 종료
    inputs_1 = iter(["yy 첫항목", "q"])
    out_1: list[str] = []
    clears: list[int] = []
    run_interactive_labeling(
        items,
        scenarios,
        labels_path,
        clear_fn=lambda: clears.append(1),
        input_fn=lambda _: next(inputs_1),
        print_fn=out_1.append,
    )
    assert len(clears) == 2  # 항목 1 표시 + 항목 2 표시 시 각각 화면 clear
    saved_1 = json.loads(labels_path.read_text(encoding="utf-8"))
    assert len(saved_1["labels"]) == 1
    assert saved_1["labels"][items[0].key]["human_success"] is True
    assert saved_1["labels"][items[0].key]["note"] == "첫항목"

    # 블라인드 카드에 attempt 디렉터리명이 기본 노출되지 않아야 함
    assert "attempt_07_1(low)" not in "\n".join(out_1)

    # 2) 이어하기 -> b로 이전 항목 수정 -> 두 번째 항목 단계 입력 완료
    inputs_2 = iter(["b", "ny 수정됨", "y", "n", "요약 불일치"])
    run_interactive_labeling(
        items,
        scenarios,
        labels_path,
        clear_screen=False,
        input_fn=lambda _: next(inputs_2),
        print_fn=lambda _: None,
    )
    saved_2 = json.loads(labels_path.read_text(encoding="utf-8"))
    assert len(saved_2["labels"]) == 2
    assert saved_2["labels"][items[0].key]["human_success"] is False
    assert saved_2["labels"][items[0].key]["note"] == "수정됨"
    assert saved_2["labels"][items[1].key]["human_success"] is True
    assert saved_2["labels"][items[1].key]["human_grounded_pass"] is False
    assert saved_2["labels"][items[1].key]["note"] == "요약 불일치"


def test_compare_scorecard_metrics_and_markdown(tmp_path: Path) -> None:
    a1 = tmp_path / "attempt_07_1(low)"
    _write_run_json(a1 / "scenario_1" / "1-1.json", 1, 1)
    _write_run_json(a1 / "scenario_6" / "6-1.json", 6, 1, ask_user=True)

    report = {
        "attempt_name": "attempt_07",
        "judge_model": "test-judge",
        "runs": [
            {
                "file_name": "1-1.json",
                "task_index": 1,
                "attempt": 1,
                "judged": True,
                "judge_success": True,
                "hitl_confirm": None,
                "success": True,
                "grounded_pass": True,
                "judge_reason": "최대 볼륨 확인",
                "grounded_reason": "일치",
            },
            {
                "file_name": "6-1.json",
                "task_index": 6,
                "attempt": 1,
                "judged": True,
                "judge_success": False,
                "hitl_confirm": True,
                "success": False,
                "grounded_pass": True,
                "judge_reason": "자기모순 오판",
                "grounded_reason": "일치",
            },
        ],
    }
    (a1 / "eval_report.json").write_text(json.dumps(report, ensure_ascii=False), encoding="utf-8")

    items = order_run_items(load_run_items([a1], repo_root=tmp_path), order="sequential")
    labels_data = {
        "labels": {
            items[0].key: {
                "key": items[0].key,
                "attempt_label": "attempt_07_1(low)",
                "file_name": "1-1.json",
                "task_index": 1,
                "attempt": 1,
                "human_success": True,
                "human_grounded_pass": True,
                "note": "",
            },
            items[1].key: {
                "key": items[1].key,
                "attempt_label": "attempt_07_1(low)",
                "file_name": "6-1.json",
                "task_index": 6,
                "attempt": 1,
                "human_success": True,
                "human_grounded_pass": True,
                "note": "직전 정지 정상",
            },
        }
    }

    judge_by_key, judge_models = _load_judge_runs_by_key([a1], repo_root=tmp_path)
    scorecard = build_scorecard(labels_data, judge_by_key, judge_models, target_accuracy=0.95)
    assert scorecard["overall"]["success"]["accuracy"] == 0.5
    assert scorecard["overall"]["success"]["fn"] == 1
    assert scorecard["overall"]["grounded_pass"]["accuracy"] == 1.0
    assert scorecard["overall"]["meets_target_success"] is False
    assert scorecard["overall"]["meets_target_grounded"] is True
    assert len(scorecard["mismatches"]["success"]) == 1
    assert len(scorecard["mismatches"]["grounded_pass"]) == 0

    md = render_scorecard_markdown(scorecard)
    assert "6-1.json" in md
    assert "자기모순 오판" in md
    assert "직전 정지 정상" in md


def test_format_blind_card_hides_source_by_default(tmp_path: Path) -> None:
    a1 = tmp_path / "attempt_07_2(medium)"
    _write_run_json(a1 / "scenario_6" / "6-1.json", 6, 1, ask_user=True)
    item = load_run_items([a1], repo_root=tmp_path)[0]
    card = format_blind_card(item, _sample_scenarios()[6], 1, 60, (1, 6))
    assert "attempt_07_2(medium)" not in card
    assert "ask_user    : 호출됨 (Round 2)" in card


def test_format_clean_screen_strips_node_noise_and_keeps_states() -> None:
    raw = (
        '[n1]  scroll\n'
        '  [n2]  tap\n'
        '    [n3] "Close" tap\n'
        '    [n4] "Close"\n'
        '  [n5] "오전" tap on\n'
        '  [n6] "통화 볼륨," slider(15/1..15)\n'
    )
    cleaned = "\n".join(format_clean_screen(raw))
    assert "[n1]" not in cleaned
    assert "scroll" not in cleaned
    assert cleaned.count("Close") == 1
    assert "오전 [on]" in cleaned
    assert "통화 볼륨, [slider(15/1..15)]" in cleaned

