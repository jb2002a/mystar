"""MyStar 에이전트 평가 파이프라인 CLI(`run`, `collect`, `evaluate`, `status`, `stop`)."""

from __future__ import annotations

import argparse
from collections.abc import Callable
import json
import os
from pathlib import Path
import sys
import time
from typing import Any

from scripts.eval.adb_client import AdbClient, AdbError, find_adb_path, find_emulator_path
from scripts.eval.collector import CollectOptions, collect_runs
from scripts.eval.judge import JudgeCallError, OpenAiJudgeClient, evaluate_runs
from scripts.eval.metrics import aggregate_report
from scripts.eval.models import (
    JudgeConfig,
    ScenarioSpec,
    load_local_properties,
    load_run_records,
    load_scenario_specs,
    parse_task_selection,
    resolve_attempt_dir,
    resolve_judge_config,
)
from scripts.eval.report import write_reports

_REPO_ROOT = Path(__file__).resolve().parents[2]
_DEFAULT_SNAPSHOT = "eval_base"
_DEFAULT_RESULT_ROOT = "docs/evaluation/result"
_DEFAULT_SPECS_PATH = "docs/evaluation/scenario_specs.json"


def _default_adb_factory(repo_root: Path) -> AdbClient:
    """저장소 루트 기준으로 `adb`/`emulator` 실행 파일을 찾아 `AdbClient`를 생성한다."""
    adb_path = find_adb_path(repo_root=repo_root)
    try:
        emulator_path: str | None = find_emulator_path(repo_root=repo_root)
    except AdbError:
        emulator_path = None
    return AdbClient(adb_path, emulator_path=emulator_path)


def _default_judge_factory(
    config: JudgeConfig,
) -> Callable[[list[dict[str, str]]], str]:
    """`JudgeConfig`로 `OpenAiJudgeClient.chat_json` 호출 함수를 생성한다."""
    client = OpenAiJudgeClient(config)
    return client.chat_json


def _normalize_tree_mode(raw: str) -> str:
    """CLI `--tree-mode` 값을 Android 호환 대문자 문자열로 정규화한다."""
    cleaned = raw.strip().lower()
    if cleaned == "compressed":
        return "COMPRESSED"
    if cleaned == "raw":
        return "RAW"
    raise ValueError(f"지원하지 않는 tree-mode 값입니다: {raw!r}")


def _normalize_history_mode(raw: str) -> str:
    """CLI `--history-mode` 값을 Android Task 3 호환 대문자 문자열로 정규화한다."""
    cleaned = raw.strip().lower()
    if cleaned == "ephemeral":
        return "EPHEMERAL"
    if cleaned in ("accumulate", "accumulated"):
        return "ACCUMULATE"
    raise ValueError(f"지원하지 않는 history-mode 값입니다: {raw!r}")


def _resolve_specs_path(raw: str, repo_root: Path) -> Path:
    """시나리오 스펙 파일 경로를 현재 작업 디렉터리 또는 저장소 루트 기준으로 해석한다."""
    candidate = Path(raw)
    if candidate.is_absolute() or candidate.exists():
        return candidate
    repo_candidate = repo_root / candidate
    if repo_candidate.exists():
        return repo_candidate
    return candidate


def _resolve_result_root(raw: str, repo_root: Path) -> Path:
    """결과 루트 디렉터리 경로를 해석한다."""
    candidate = Path(raw)
    if candidate.is_absolute() or candidate.exists():
        return candidate
    if raw == _DEFAULT_RESULT_ROOT and Path.cwd() != repo_root:
        return repo_root / candidate
    return candidate


def _add_collect_arguments(parser: argparse.ArgumentParser) -> None:
    """`run`과 `collect` 서브커맨드가 공유하는 수집 옵션을 등록한다."""
    parser.add_argument(
        "--serial",
        default=None,
        help="대상 에뮬레이터 시리얼 (예: emulator-5554). 생략 시 단일 에뮬레이터 자동 선택.",
    )
    parser.add_argument(
        "--snapshot",
        default=_DEFAULT_SNAPSHOT,
        help=f"매 실행 전 복원할 AVD 스냅샷 이름 ('none' 지정 시 생략, 기본값: {_DEFAULT_SNAPSHOT}).",
    )
    parser.add_argument(
        "--tasks",
        default="all",
        help="실행할 태스크 선택 (예: all, 1,3-5) (기본값: all).",
    )
    parser.add_argument(
        "--repeat",
        type=int,
        default=1,
        help="시나리오별 반복 횟수 (기본값: 1).",
    )
    parser.add_argument(
        "--attempt-name",
        default=None,
        help="결과를 저장할 attempt 디렉터리 이름 (생략 시 attempt_XX 자동 증가).",
    )
    parser.add_argument(
        "--result-root",
        default=_DEFAULT_RESULT_ROOT,
        help=f"평가 결과 루트 디렉터리 (기본값: {_DEFAULT_RESULT_ROOT}).",
    )
    parser.add_argument(
        "--tree-mode",
        type=str.lower,
        choices=("compressed", "raw"),
        default="compressed",
        help="화면 트리 전달 모드: compressed 또는 raw (기본값: compressed).",
    )
    parser.add_argument(
        "--history-mode",
        type=str.lower,
        choices=("ephemeral", "accumulated", "accumulate"),
        default="ephemeral",
        help="대화 히스토리 모드: ephemeral, accumulated, accumulate (기본값: ephemeral).",
    )
    parser.add_argument(
        "--max-rounds",
        type=int,
        default=20,
        help="단일 실행의 최대 라운드 수 (기본값: 20).",
    )
    parser.add_argument(
        "--run-timeout",
        type=float,
        default=180.0,
        help="단일 실행 타임아웃(초) (기본값: 180).",
    )
    parser.add_argument(
        "--max-retries",
        type=int,
        default=2,
        help="인프라/ADB 오류 시 런당 최대 재시도 횟수 (0이면 재시도 비활성화, 기본값: 2).",
    )
    parser.add_argument(
        "--avd",
        default=None,
        help="에뮬레이터 재기동 시 사용할 AVD 이름 (미지정 시 실행 중인 에뮬레이터에서 자동 감지).",
    )
    parser.add_argument(
        "--no-emulator-restart",
        action="store_true",
        help="ADB 재연결 실패 시 에뮬레이터 자동 재기동을 비활성화합니다.",
    )
    parser.add_argument(
        "--emulator-boot-timeout",
        type=float,
        default=120.0,
        help="에뮬레이터 재기동 후 부팅 완료 대기 제한 시간(초) (기본값: 120).",
    )
    parser.add_argument(
        "--emulator-window",
        action="store_true",
        help="에뮬레이터 재기동 시 기본 헤드리스(-no-window) 대신 GUI 창을 표시합니다.",
    )
    parser.add_argument(
        "--emulator-audio",
        action="store_true",
        help="에뮬레이터 재기동 시 기본 무음(-no-audio) 대신 오디오를 활성화합니다.",
    )
    parser.add_argument(
        "--emulator-gpu",
        default=None,
        help="에뮬레이터 GPU 모드 (예: angle_indirect, host, auto). 미지정 시 AVD 기본값 사용.",
    )
    parser.add_argument(
        "--keep-animations",
        action="store_true",
        help="실행 전 Android 시스템 애니메이션 비활성화(scale=0)를 생략합니다.",
    )
    parser.add_argument(
        "--specs",
        default=_DEFAULT_SPECS_PATH,
        help=f"시나리오 명세 JSON 경로 (기본값: {_DEFAULT_SPECS_PATH}).",
    )


def _add_judge_arguments(parser: argparse.ArgumentParser) -> None:
    """`run`과 `evaluate` 서브커맨드가 공유하는 채점 및 리포트 옵션을 등록한다."""
    parser.add_argument(
        "--pass-k",
        type=int,
        default=3,
        help="pass^k 신뢰성 지표 계산에 사용할 k 값 (기본값: 3).",
    )
    parser.add_argument(
        "--judge-model",
        default=None,
        help="LLM Judge 모델명 (미지정 시 EVAL_JUDGE_MODEL / LLM_MODEL / local.properties 사용).",
    )
    parser.add_argument(
        "--judge-base-url",
        default=None,
        help="LLM Judge OpenAI 호환 Base URL (미지정 시 환경변수/local.properties 사용).",
    )
    parser.add_argument(
        "--judge-api-key",
        default=None,
        help="LLM Judge API 키 (미지정 시 환경변수/local.properties 사용).",
    )


def build_parser() -> argparse.ArgumentParser:
    """평가 파이프라인 CLI용 `ArgumentParser`를 생성해 반환한다."""
    parser = argparse.ArgumentParser(
        prog="python -m scripts.eval",
        description="MyStar 에이전트 에뮬레이터 스냅샷 평가 및 오프라인 LLM Judge 파이프라인",
    )
    subparsers = parser.add_subparsers(
        dest="command",
        required=True,
        title="서브커맨드",
        metavar="<command>",
    )

    run_parser = subparsers.add_parser(
        "run",
        help="에뮬레이터에서 로그를 수집한 뒤 즉시 LLM Judge 평가 및 리포트 생성까지 수행합니다.",
    )
    _add_collect_arguments(run_parser)
    _add_judge_arguments(run_parser)

    collect_parser = subparsers.add_parser(
        "collect",
        help="에뮬레이터 스냅샷 격리 모드로 실행 로그 JSON만 수집합니다.",
    )
    _add_collect_arguments(collect_parser)

    eval_parser = subparsers.add_parser(
        "evaluate",
        help="ADB 없이 로컬 실행 로그를 오프라인 재채점하고 리포트를 생성합니다.",
    )
    eval_parser.add_argument(
        "--attempt-name",
        default=None,
        help="채점할 attempt 디렉터리 이름 (--result-root 하위).",
    )
    eval_parser.add_argument(
        "--attempt-dir",
        default=None,
        help="직접 지정할 attempt 디렉터리 경로 (지정 시 --result-root/--attempt-name 조합 대신 사용).",
    )
    eval_parser.add_argument(
        "--result-root",
        default=_DEFAULT_RESULT_ROOT,
        help=f"평가 결과 루트 디렉터리 (기본값: {_DEFAULT_RESULT_ROOT}).",
    )
    eval_parser.add_argument(
        "--specs",
        default=_DEFAULT_SPECS_PATH,
        help=f"시나리오 명세 JSON 경로 (기본값: {_DEFAULT_SPECS_PATH}).",
    )
    _add_judge_arguments(eval_parser)

    status_parser = subparsers.add_parser(
        "status",
        help="에뮬레이터 내 EvalCommandReceiver 상태를 조회합니다.",
    )
    status_parser.add_argument(
        "--serial",
        default=None,
        help="대상 에뮬레이터 시리얼 (예: emulator-5554). 생략 시 단일 에뮬레이터 자동 선택.",
    )

    stop_parser = subparsers.add_parser(
        "stop",
        help="에뮬레이터에서 실행 중인 평가 작업을 중단합니다.",
    )
    stop_parser.add_argument(
        "--serial",
        default=None,
        help="대상 에뮬레이터 시리얼 (예: emulator-5554). 생략 시 단일 에뮬레이터 자동 선택.",
    )

    start_emu_parser = subparsers.add_parser(
        "start-emulator",
        help="경량화 옵션(-no-window, -no-audio, -no-boot-anim, 애니메이션 off)으로 에뮬레이터를 기동합니다.",
    )
    start_emu_parser.add_argument(
        "--avd",
        default=None,
        help="기동할 AVD 이름 (미지정 시 AVD가 1개면 자동 선택).",
    )
    start_emu_parser.add_argument(
        "--serial",
        default="emulator-5554",
        help="대상 에뮬레이터 시리얼 (기본값: emulator-5554).",
    )
    start_emu_parser.add_argument(
        "--snapshot",
        default=_DEFAULT_SNAPSHOT,
        help=f"기동 시 복원할 스냅샷 이름 ('none' 지정 시 생략, 기본값: {_DEFAULT_SNAPSHOT}).",
    )
    start_emu_parser.add_argument(
        "--emulator-gpu",
        default=None,
        help="에뮬레이터 GPU 모드 (예: angle_indirect, host, auto). 미지정 시 AVD 기본값 사용.",
    )
    start_emu_parser.add_argument(
        "--window",
        "--emulator-window",
        dest="emulator_window",
        action="store_true",
        help="기본 헤드리스(-no-window) 대신 GUI 창을 표시합니다.",
    )
    start_emu_parser.add_argument(
        "--audio",
        "--emulator-audio",
        dest="emulator_audio",
        action="store_true",
        help="기본 무음(-no-audio) 대신 오디오를 활성화합니다.",
    )
    start_emu_parser.add_argument(
        "--keep-animations",
        action="store_true",
        help="부팅 후 Android 시스템 애니메이션 비활성화(scale=0)를 생략합니다.",
    )
    start_emu_parser.add_argument(
        "--no-wait",
        action="store_true",
        help="에뮬레이터 실행 후 부팅 완료 대기를 생략하고 즉시 반환합니다.",
    )
    start_emu_parser.add_argument(
        "--boot-timeout",
        type=float,
        default=120.0,
        help="부팅 완료 대기 제한 시간(초) (기본값: 120).",
    )

    return parser


def _validate_collect_args(args: argparse.Namespace) -> None:
    """수집 관련 수치 인자의 유효 범위를 검증한다."""
    if args.repeat < 1:
        raise ValueError(f"--repeat는 1 이상이어야 합니다: {args.repeat}")
    if args.max_rounds < 1:
        raise ValueError(f"--max-rounds는 1 이상이어야 합니다: {args.max_rounds}")
    if args.run_timeout <= 0:
        raise ValueError(f"--run-timeout은 0보다 커야 합니다: {args.run_timeout}")
    if args.max_retries < 0:
        raise ValueError(f"--max-retries는 0 이상이어야 합니다: {args.max_retries}")
    if args.emulator_boot_timeout <= 0:
        raise ValueError(
            f"--emulator-boot-timeout은 0보다 커야 합니다: {args.emulator_boot_timeout}"
        )


def _select_scenarios(
    scenarios: list[ScenarioSpec],
    tasks_spec: str,
) -> list[ScenarioSpec]:
    """`--tasks` 선택 문자열에 따라 실행할 시나리오 목록을 순서대로 필터링한다."""
    by_index = {spec.task_index: spec for spec in scenarios}
    selected_indices = parse_task_selection(tasks_spec, [spec.task_index for spec in scenarios])
    return [by_index[idx] for idx in selected_indices]


def _execute_collect(
    args: argparse.Namespace,
    repo_root: Path,
    adb_factory: Callable[[Path], AdbClient],
    scenarios: list[ScenarioSpec],
    selected_scenarios: list[ScenarioSpec],
) -> tuple[str, Path, list[Path]]:
    """스냅샷 격리 수집 단계를 실행하고 `(attempt_name, attempt_dir, collected_paths)`를 반환한다."""
    result_root = _resolve_result_root(args.result_root, repo_root)
    attempt_name, attempt_dir = resolve_attempt_dir(result_root, args.attempt_name)
    options = CollectOptions(
        serial=args.serial,
        snapshot=args.snapshot,
        repeat=args.repeat,
        tree_mode=_normalize_tree_mode(args.tree_mode),
        history_mode=_normalize_history_mode(args.history_mode),
        max_rounds=args.max_rounds,
        run_timeout_sec=args.run_timeout,
        max_retries=args.max_retries,
        avd_name=args.avd,
        restart_emulator_on_failure=not args.no_emulator_restart,
        emulator_boot_timeout_sec=args.emulator_boot_timeout,
        emulator_headless=not args.emulator_window,
        emulator_no_audio=not args.emulator_audio,
        emulator_no_boot_anim=True,
        emulator_gpu=args.emulator_gpu,
        disable_animations=not args.keep_animations,
    )
    adb = adb_factory(repo_root)
    collected_paths = collect_runs(adb, selected_scenarios, attempt_dir, options)
    print(f"수집 완료 ({attempt_name}, {len(collected_paths)}건): {attempt_dir}")
    return attempt_name, attempt_dir, collected_paths


def _execute_evaluate(
    attempt_name: str,
    attempt_dir: Path,
    scenarios: list[ScenarioSpec],
    pass_k: int,
    judge_config: JudgeConfig,
    judge_factory: Callable[[JudgeConfig], Callable[[list[dict[str, str]]], str]],
) -> tuple[Path, Path]:
    """로컬 실행 로그를 오프라인 채점하고 `eval_report.json`/`.md`를 저장한다."""
    if pass_k < 1:
        raise ValueError(f"--pass-k는 1 이상이어야 합니다: {pass_k}")
    if not attempt_dir.is_dir():
        raise FileNotFoundError(f"attempt 디렉터리를 찾을 수 없습니다: {attempt_dir}")

    runs = load_run_records(attempt_dir)
    scenarios_by_index = {spec.task_index: spec for spec in scenarios}
    call_llm = judge_factory(judge_config)
    evaluations = evaluate_runs(runs, scenarios_by_index, call_llm)
    report = aggregate_report(
        attempt_name=attempt_name,
        judge_model=judge_config.model,
        pass_k=pass_k,
        scenarios=scenarios,
        evaluations=evaluations,
    )
    json_path, md_path = write_reports(attempt_dir, report)
    summary = report["summary"]
    pass_at_1 = summary["pass_at_1"]
    grounded = summary["grounded_pass"]
    pass_str = f"{pass_at_1 * 100:.1f}%" if pass_at_1 is not None else "N/A"
    grounded_str = f"{grounded * 100:.1f}%" if grounded is not None else "N/A"
    print(
        f"평가 완료 ({attempt_name}): pass@1={pass_str}, "
        f"grounded_pass={grounded_str}, 리포트={json_path}, {md_path}"
    )
    return json_path, md_path


def _resolve_eval_target(args: argparse.Namespace, repo_root: Path) -> tuple[str, Path]:
    """`evaluate` 서브커맨드 대상 `attempt_name`과 `attempt_dir`을 결정한다."""
    if args.attempt_dir:
        attempt_dir = Path(args.attempt_dir)
        attempt_name = (
            args.attempt_name.strip()
            if args.attempt_name and args.attempt_name.strip()
            else attempt_dir.name
        )
        return attempt_name, attempt_dir

    if not args.attempt_name:
        raise ValueError("evaluate 명령에는 --attempt-name 또는 --attempt-dir 중 하나가 필요합니다.")

    result_root = _resolve_result_root(args.result_root, repo_root)
    return resolve_attempt_dir(result_root, args.attempt_name)


def _load_judge_config_for_args(args: argparse.Namespace, repo_root: Path) -> JudgeConfig:
    """CLI 인자·환경변수·`local.properties`에서 Judge 연결 설정을 해석한다."""
    local_props = load_local_properties(repo_root / "local.properties")
    return resolve_judge_config(
        cli_model=args.judge_model,
        cli_base_url=args.judge_base_url,
        cli_api_key=args.judge_api_key,
        env=os.environ,
        local_props=local_props,
    )


def _execute_start_emulator(
    args: argparse.Namespace,
    adb: AdbClient,
    *,
    poll_interval_sec: float = 2.0,
) -> None:
    """경량화 기본 옵션으로 에뮬레이터를 기동하고 필요 시 부팅 대기 및 애니메이션 비활성화를 수행한다."""
    if args.boot_timeout <= 0:
        raise ValueError(f"--boot-timeout은 0보다 커야 합니다: {args.boot_timeout}")

    avd_name = (args.avd or "").strip()
    if not avd_name:
        avds = adb.list_avds()
        if not avds:
            raise AdbError("사용 가능한 AVD가 없습니다. --avd로 이름을 지정하거나 AVD를 생성하세요.")
        if len(avds) > 1:
            raise AdbError(
                f"AVD가 여러 개입니다({', '.join(avds)}). --avd로 기동할 AVD를 지정하세요."
            )
        avd_name = avds[0]

    headless = not args.emulator_window
    no_audio = not args.emulator_audio
    adb.start_emulator(
        avd_name=avd_name,
        serial=args.serial,
        snapshot_name=args.snapshot,
        headless=headless,
        no_audio=no_audio,
        no_boot_anim=True,
        gpu_mode=args.emulator_gpu,
    )

    anim_status = "skipped (--no-wait)"
    if not args.no_wait:
        deadline = time.monotonic() + args.boot_timeout
        booted = False
        while True:
            if adb.is_device_online(args.serial) and adb.is_boot_completed(args.serial):
                booted = True
                break
            if time.monotonic() >= deadline:
                break
            time.sleep(poll_interval_sec)
        if not booted:
            raise AdbError(
                f"에뮬레이터 부팅 대기 시간({args.boot_timeout}s) 초과: {args.serial}"
            )
        if args.keep_animations:
            anim_status = "kept"
        else:
            adb.disable_animations(args.serial)
            anim_status = "disabled"

    gpu_label = (args.emulator_gpu or "").strip() or "avd-default"
    snap_label = (args.snapshot or "").strip() or "none"
    print(
        f"[{args.serial}] 에뮬레이터 기동 완료: avd={avd_name}, "
        f"headless={headless}, no_audio={no_audio}, gpu={gpu_label}, "
        f"snapshot={snap_label}, animations={anim_status}"
    )


def main(
    argv: list[str] | None = None,
    *,
    adb_factory: Callable[[Path], AdbClient] | None = None,
    judge_factory: Callable[[JudgeConfig], Callable[[list[dict[str, str]]], str]] | None = None,
) -> int:
    """평가 CLI 진입점: 인자를 파싱하고 해당 서브커맨드를 실행한 뒤 종료 코드를 반환한다."""
    parser = build_parser()
    args = parser.parse_args(argv)

    resolved_adb_factory = _default_adb_factory if adb_factory is None else adb_factory
    resolved_judge_factory = (
        _default_judge_factory if judge_factory is None else judge_factory
    )
    repo_root = _REPO_ROOT

    try:
        if args.command == "status":
            adb = resolved_adb_factory(repo_root)
            serial = adb.resolve_emulator_serial(args.serial)
            st = adb.get_status(serial)
            print(
                f"[{serial}] connected={st.connected}, running={st.running}, "
                f"last_file={st.last_file or '-'}, last_status={st.last_status or '-'}"
            )
            return 0

        if args.command == "stop":
            adb = resolved_adb_factory(repo_root)
            serial = adb.resolve_emulator_serial(args.serial)
            stopped = adb.stop_eval(serial)
            print(f"[{serial}] 평가 중단 요청 결과: stopped={stopped}")
            return 0

        if args.command == "start-emulator":
            adb = resolved_adb_factory(repo_root)
            _execute_start_emulator(args, adb)
            return 0

        if args.command == "collect":
            _validate_collect_args(args)
            scenarios = load_scenario_specs(_resolve_specs_path(args.specs, repo_root))
            selected = _select_scenarios(scenarios, args.tasks)
            _execute_collect(args, repo_root, resolved_adb_factory, scenarios, selected)
            return 0

        if args.command == "evaluate":
            # 오프라인 재채점 경로이므로 adb_factory를 절대 호출하지 않는다.
            attempt_name, attempt_dir = _resolve_eval_target(args, repo_root)
            scenarios = load_scenario_specs(_resolve_specs_path(args.specs, repo_root))
            judge_config = _load_judge_config_for_args(args, repo_root)
            _execute_evaluate(
                attempt_name=attempt_name,
                attempt_dir=attempt_dir,
                scenarios=scenarios,
                pass_k=args.pass_k,
                judge_config=judge_config,
                judge_factory=resolved_judge_factory,
            )
            return 0

        if args.command == "run":
            _validate_collect_args(args)
            if args.pass_k < 1:
                raise ValueError(f"--pass-k는 1 이상이어야 합니다: {args.pass_k}")
            scenarios = load_scenario_specs(_resolve_specs_path(args.specs, repo_root))
            selected = _select_scenarios(scenarios, args.tasks)
            # 긴 수집 루프 전에 Judge 설정 누락 여부를 조기 검증한다.
            judge_config = _load_judge_config_for_args(args, repo_root)
            attempt_name, attempt_dir, _ = _execute_collect(
                args, repo_root, resolved_adb_factory, scenarios, selected
            )
            _execute_evaluate(
                attempt_name=attempt_name,
                attempt_dir=attempt_dir,
                scenarios=scenarios,
                pass_k=args.pass_k,
                judge_config=judge_config,
                judge_factory=resolved_judge_factory,
            )
            return 0

        parser.error(f"알 수 없는 서브커맨드입니다: {args.command}")
        return 2
    except (AdbError, JudgeCallError, ValueError, FileNotFoundError, json.JSONDecodeError) as exc:
        print(f"[오류] {exc}", file=sys.stderr)
        return 1
