"""에뮬레이터 스냅샷 격리 기반 평가 실행 수집기."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
import json
from pathlib import Path
import sys
import time
from typing import Any

from scripts.eval.adb_client import AdbClient, AdbError, EvalStatus
from scripts.eval.models import ScenarioSpec


@dataclass(frozen=True)
class CollectOptions:
    """평가 수집 루프의 실행 및 타임아웃 옵션."""

    serial: str | None = None
    snapshot: str | None = "eval_base"
    repeat: int = 3
    tree_mode: str = "COMPRESSED"
    history_mode: str = "EPHEMERAL"
    max_rounds: int = 20
    run_timeout_sec: float = 180.0
    ready_timeout_sec: float = 60.0
    poll_interval_sec: float = 2.0
    stop_grace_sec: float = 10.0
    post_snapshot_settle_sec: float = 3.0
    inter_run_cooldown_sec: float = 2.0
    max_retries: int = 2
    avd_name: str | None = None
    restart_emulator_on_failure: bool = True
    emulator_boot_timeout_sec: float = 120.0
    emulator_headless: bool = True
    emulator_no_audio: bool = True
    emulator_no_boot_anim: bool = True
    emulator_gpu: str | None = None
    disable_animations: bool = True


_MAX_CONSECUTIVE_POLL_ERRORS = 3
_NON_RECOVERABLE_ERROR_MARKERS = (
    "does not exist",
    "snapshot_name이 비어",
    "지원하지 않는 adb_check",
    "유효하지 않은 eval json 파일명",
    "에뮬레이터 시리얼(emulator-*)만 허용",
)


def _is_recoverable_adb_error(exc: AdbError) -> bool:
    """영구적 설정/입력 오류가 아닌 복구 가능한 ADB/에뮬레이터 장애인지 판별한다."""
    message = str(exc).lower()
    return not any(marker in message for marker in _NON_RECOVERABLE_ERROR_MARKERS)


def _wait_for_emulator_boot(
    adb: AdbClient,
    serial: str,
    options: CollectOptions,
    sleep_fn: Callable[[float], None],
    clock_fn: Callable[[], float],
) -> bool:
    """재기동한 에뮬레이터가 온라인 및 부팅 완료(`sys.boot_completed=1`) 상태가 될 때까지 대기한다."""
    deadline = clock_fn() + options.emulator_boot_timeout_sec
    while True:
        if adb.is_device_online(serial) and adb.is_boot_completed(serial):
            return True
        if clock_fn() >= deadline:
            return False
        sleep_fn(options.poll_interval_sec)


def _recover_emulator(
    adb: AdbClient,
    serial: str,
    avd_name: str | None,
    options: CollectOptions,
    retry_index: int,
    last_error: AdbError,
    sleep_fn: Callable[[float], None],
    clock_fn: Callable[[], float],
) -> bool:
    """3단계 복구(ADB 재연결 → ADB 서버 재시작 → 에뮬레이터 재기동)를 수행한다."""
    print(
        f"[복구 {retry_index}/{options.max_retries}] {serial} 오류 감지: {last_error}",
        file=sys.stderr,
    )
    force_restart = retry_index >= 2

    if not force_restart:
        # 1단계: 오프라인 transport 재연결
        print(f"[복구 1단계] adb reconnect offline 시도 ({serial})", file=sys.stderr)
        adb.reconnect_offline()
        if options.post_snapshot_settle_sec > 0:
            sleep_fn(options.post_snapshot_settle_sec)
        if adb.is_device_online(serial):
            print(f"[복구 1단계] {serial} 온라인 확인", file=sys.stderr)
            return True

        # 2단계: ADB 서버 재시작
        print(f"[복구 2단계] adb kill-server && start-server 시도 ({serial})", file=sys.stderr)
        try:
            adb.restart_adb_server()
        except AdbError as exc:
            print(f"[복구 2단계] ADB 서버 재시작 실패: {exc}", file=sys.stderr)
        if options.post_snapshot_settle_sec > 0:
            sleep_fn(options.post_snapshot_settle_sec)
        if adb.is_device_online(serial):
            print(f"[복구 2단계] {serial} 온라인 확인", file=sys.stderr)
            return True

    # 3단계: 에뮬레이터 프로세스 재기동
    if not options.restart_emulator_on_failure or not avd_name:
        print(
            f"[복구 3단계 생략] restart_emulator_on_failure={options.restart_emulator_on_failure}, "
            f"avd_name={avd_name!r}",
            file=sys.stderr,
        )
        return False

    snapshot_name = (options.snapshot or "").strip()
    snapshot_arg = snapshot_name if snapshot_name and snapshot_name.lower() != "none" else None
    print(
        f"[복구 3단계] 에뮬레이터 재기동 시도 "
        f"(avd={avd_name}, serial={serial}, snapshot={snapshot_arg})",
        file=sys.stderr,
    )
    adb.kill_emulator(serial)
    sleep_fn(2.0)
    try:
        adb.start_emulator(
            avd_name=avd_name,
            serial=serial,
            snapshot_name=snapshot_arg,
            headless=options.emulator_headless,
            no_audio=options.emulator_no_audio,
            no_boot_anim=options.emulator_no_boot_anim,
            gpu_mode=options.emulator_gpu,
        )
    except AdbError as exc:
        print(f"[복구 3단계] 에뮬레이터 실행 실패: {exc}", file=sys.stderr)
        return False

    booted = _wait_for_emulator_boot(adb, serial, options, sleep_fn, clock_fn)
    print(
        f"[복구 3단계] 부팅 {'완료' if booted else '시간 초과'} ({serial})",
        file=sys.stderr,
    )
    return booted


def _wait_until_ready(
    adb: AdbClient,
    serial: str,
    options: CollectOptions,
    sleep_fn: Callable[[float], None],
    clock_fn: Callable[[], float],
) -> EvalStatus:
    """에뮬레이터 앱이 연결되고 유휴(`connected and not running`) 상태가 될 때까지 대기한다."""
    deadline = clock_fn() + options.ready_timeout_sec
    consecutive_errors = 0
    while True:
        try:
            status = adb.get_status(serial)
        except AdbError as exc:
            consecutive_errors += 1
            if clock_fn() >= deadline:
                raise AdbError(
                    f"에뮬레이터 준비 대기 시간({options.ready_timeout_sec}s) 초과: {exc}"
                ) from exc
            if consecutive_errors >= 2 and consecutive_errors % 2 == 0:
                adb.reconnect_offline()
        else:
            consecutive_errors = 0
            if status.connected and not status.running:
                return status
            if clock_fn() >= deadline:
                raise AdbError(
                    f"에뮬레이터 준비 대기 시간({options.ready_timeout_sec}s) 초과: "
                    f"connected={status.connected}, running={status.running}"
                )
        sleep_fn(options.poll_interval_sec)


def _wait_after_stop(
    adb: AdbClient,
    serial: str,
    options: CollectOptions,
    sleep_fn: Callable[[float], None],
    clock_fn: Callable[[], float],
) -> EvalStatus:
    """`EVAL_STOP` 전송 후 유예 시간 내에 실행 종료(`not running`) 여부를 확인한다."""
    deadline = clock_fn() + options.stop_grace_sec
    last_status: EvalStatus | None = None
    while clock_fn() < deadline:
        status = adb.get_status(serial)
        last_status = status
        if not status.running:
            return status
        sleep_fn(options.poll_interval_sec)

    raise AdbError(
        f"평가 중단 유예 시간({options.stop_grace_sec}s) 초과: "
        f"last_status={last_status}"
    )


def _wait_for_run_completion(
    adb: AdbClient,
    serial: str,
    options: CollectOptions,
    sleep_fn: Callable[[float], None],
    clock_fn: Callable[[], float],
) -> EvalStatus:
    """평가 실행 완료를 폴링하고, 제한 시간 초과 시 `stop_eval`로 중단을 요청한다."""
    deadline = clock_fn() + options.run_timeout_sec
    consecutive_errors = 0
    while clock_fn() < deadline:
        try:
            status = adb.get_status(serial)
        except AdbError:
            consecutive_errors += 1
            if consecutive_errors > _MAX_CONSECUTIVE_POLL_ERRORS:
                raise
            adb.reconnect_offline()
            sleep_fn(options.poll_interval_sec)
            continue

        consecutive_errors = 0
        if not status.running:
            return status
        sleep_fn(options.poll_interval_sec)

    adb.stop_eval(serial)
    return _wait_after_stop(adb, serial, options, sleep_fn, clock_fn)


def _build_synthetic_error_doc(
    scenario: ScenarioSpec,
    attempt: int,
    exc: Exception,
) -> dict[str, Any]:
    """수집 실패 시 배치를 중단하지 않고 기록할 `EvalJsonLogger` 호환 오류 JSON을 생성한다."""
    return {
        "task_index": scenario.task_index,
        "attempt": attempt,
        "goal": scenario.goal,
        "status": "ERROR",
        "summary": None,
        "error_message": f"collect_error: {exc}",
        "duration_ms": 0,
        "final_package": None,
        "final_screen": "",
        "rounds": [],
    }


def _collect_single_run(
    adb: AdbClient,
    serial: str,
    scenario: ScenarioSpec,
    attempt: int,
    options: CollectOptions,
    sleep_fn: Callable[[float], None],
    clock_fn: Callable[[], float],
) -> dict[str, Any]:
    """단일 `(scenario, attempt)`에 대해 스냅샷 복원부터 결과 JSON 병합까지 수행한다."""
    # 1. 매 런 시작 전 스냅샷 복원으로 기기 상태를 격리한다 (미지정 또는 none이면 건너뜀).
    snapshot_name = (options.snapshot or "").strip()
    if snapshot_name and snapshot_name.lower() != "none":
        adb.load_snapshot(serial, snapshot_name, timeout_sec=options.ready_timeout_sec)
        # 스냅샷 복원 직후 ADB transport 재연결(QEMU FdWatch 해체/재생성)이 안정화될 때까지 대기한다.
        if options.post_snapshot_settle_sec > 0:
            sleep_fn(options.post_snapshot_settle_sec)

    # 2. 앱 접근성 연결 및 유휴 상태 확인
    _wait_until_ready(adb, serial, options, sleep_fn, clock_fn)
    if options.disable_animations:
        adb.disable_animations(serial)

    # 3. ADB 기반 시나리오인 경우 실행 전 기기 상태 캡처
    is_adb_check = scenario.eval_type == "adb" and scenario.adb_check is not None
    before_cmd = ""
    before_val = ""
    if is_adb_check:
        assert scenario.adb_check is not None
        before_cmd, before_val = adb.capture_adb_state(serial, scenario.adb_check)

    # 4. 평가 시작 브로드캐스트 전송
    start_resp = adb.start_eval(
        serial,
        goal=scenario.goal,
        task_index=scenario.task_index,
        attempt=attempt,
        tree_mode=options.tree_mode,
        history_mode=options.history_mode,
        max_rounds=options.max_rounds,
    )
    if not start_resp.started:
        raise AdbError(f"EVAL_START 거절됨: {start_resp.reason or 'unknown'}")

    # 5. 실행 완료 대기 및 타임아웃 시 중단/부분 결과 회수
    final_status = _wait_for_run_completion(adb, serial, options, sleep_fn, clock_fn)
    if not final_status.last_file:
        raise AdbError(
            f"평가 종료 후 결과 파일(last_file)이 비어 있습니다 "
            f"(last_status={final_status.last_status!r})"
        )

    # 6. 다음 스냅샷 복원 전에 실행 후 기기 상태 캡처
    adb_evidence: dict[str, Any] | None = None
    if is_adb_check:
        assert scenario.adb_check is not None
        after_cmd, after_val = adb.capture_adb_state(serial, scenario.adb_check)
        adb_evidence = {
            "kind": scenario.adb_check.kind,
            "command": after_cmd or before_cmd,
            "before": before_val,
            "after": after_val,
        }

    # 7. 결과 JSON 추출, UTF-8/dict 검증 및 adb_evidence 병합
    raw_bytes = adb.pull_eval_json(serial, final_status.last_file)
    parsed = json.loads(raw_bytes.decode("utf-8"))
    if not isinstance(parsed, dict):
        raise AdbError(
            f"추출한 평가 JSON 최상위가 객체(dict)가 아닙니다: {type(parsed).__name__}"
        )

    if adb_evidence is not None:
        parsed["adb_evidence"] = adb_evidence
    return parsed


def collect_runs(
    adb: AdbClient,
    scenarios: list[ScenarioSpec],
    attempt_dir: Path,
    options: CollectOptions,
    sleep_fn: Callable[[float], None] = time.sleep,
    clock_fn: Callable[[], float] = time.monotonic,
) -> list[Path]:
    """모든 `(scenario, attempt)` 조합을 스냅샷 격리 순서로 실행하고 JSON 파일을 저장한다."""
    # 실기기 오조작을 막기 위해 루프 진입 전 에뮬레이터 시리얼을 한 번 검증한다.
    serial = adb.resolve_emulator_serial(options.serial)
    # 크래시(포트 연결 거부) 이후에도 재기동할 수 있도록 AVD 이름을 미리 확보해 둔다.
    resolved_avd = options.avd_name or adb.get_avd_name(serial)
    collected_paths: list[Path] = []

    for scenario in scenarios:
        for attempt in range(1, options.repeat + 1):
            if collected_paths and options.inter_run_cooldown_sec > 0:
                sleep_fn(options.inter_run_cooldown_sec)
            target_path = (
                attempt_dir
                / f"scenario_{scenario.task_index}"
                / f"{scenario.task_index}-{attempt}.json"
            )
            doc: dict[str, Any] | None = None
            for retry in range(options.max_retries + 1):
                try:
                    doc = _collect_single_run(
                        adb=adb,
                        serial=serial,
                        scenario=scenario,
                        attempt=attempt,
                        options=options,
                        sleep_fn=sleep_fn,
                        clock_fn=clock_fn,
                    )
                    break
                except (json.JSONDecodeError, UnicodeDecodeError) as exc:
                    doc = _build_synthetic_error_doc(scenario, attempt, exc)
                    break
                except AdbError as exc:
                    if retry >= options.max_retries or not _is_recoverable_adb_error(exc):
                        doc = _build_synthetic_error_doc(scenario, attempt, exc)
                        break
                    recovered = _recover_emulator(
                        adb=adb,
                        serial=serial,
                        avd_name=resolved_avd,
                        options=options,
                        retry_index=retry + 1,
                        last_error=exc,
                        sleep_fn=sleep_fn,
                        clock_fn=clock_fn,
                    )
                    if not recovered:
                        doc = _build_synthetic_error_doc(scenario, attempt, exc)
                        break

            assert doc is not None
            target_path.parent.mkdir(parents=True, exist_ok=True)
            target_path.write_text(
                json.dumps(doc, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
            collected_paths.append(target_path)

    return collected_paths
