"""스냅샷 격리 평가 수집기(`collector.py`) 단위 테스트."""

from __future__ import annotations

import json
from pathlib import Path
import tempfile
import unittest

from scripts.eval.adb_client import AdbError, EvalStartResponse, EvalStatus
from scripts.eval.collector import CollectOptions, collect_runs
from scripts.eval.models import AdbCheckSpec, ScenarioSpec, load_run_records


class FakeAdbClient:
    """`AdbClient` 인터페이스를 모방하는 테스트용 가짜 클라이언트."""

    def __init__(self) -> None:
        self.events: list[str] = []
        self.status_queue: list[EvalStatus | Exception] = []
        self.start_responses: list[EvalStartResponse] = []
        self.snapshot_errors: dict[int, Exception] = {}
        self.snapshot_count = 0
        self.pulled_payloads: dict[str, bytes] = {}
        self.resolve_error: Exception | None = None
        self.stop_result = True
        self.avd_name: str | None = "Medium_Phone_API_37.0"
        self.online_queue: list[bool] = []
        self.default_online = True
        self.boot_queue: list[bool] = []
        self.default_boot = True
        self.start_emulator_error: Exception | None = None
        self.restart_server_error: Exception | None = None
        self.start_emulator_calls: list[dict[str, object]] = []

    def resolve_emulator_serial(self, requested_serial: str | None) -> str:
        """에뮬레이터 시리얼 검증을 모방한다."""
        self.events.append(f"resolve:{requested_serial}")
        if self.resolve_error is not None:
            raise self.resolve_error
        return requested_serial or "emulator-5554"

    def load_snapshot(self, serial: str, snapshot_name: str, timeout_sec: float = 60.0) -> None:
        """스냅샷 로드 이벤트를 기록하고 설정된 예외를 발생시킨다."""
        self.snapshot_count += 1
        self.events.append(f"snapshot:{snapshot_name}")
        if self.snapshot_count in self.snapshot_errors:
            raise self.snapshot_errors[self.snapshot_count]

    def get_status(self, serial: str) -> EvalStatus:
        """상태 폴링 이벤트를 기록하고 큐에서 상태 또는 예외를 꺼낸다."""
        self.events.append("status")
        item = self.status_queue.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    def start_eval(
        self,
        serial: str,
        goal: str,
        task_index: int,
        attempt: int,
        **kwargs,
    ) -> EvalStartResponse:
        """평가 시작 이벤트를 기록하고 설정된 응답을 반환한다."""
        self.events.append(f"start:t{task_index}_a{attempt}")
        return self.start_responses.pop(0)

    def stop_eval(self, serial: str) -> bool:
        """평가 중단 이벤트를 기록한다."""
        self.events.append("stop")
        return self.stop_result

    def capture_adb_state(self, serial: str, adb_check: AdbCheckSpec) -> tuple[str, str]:
        """ADB 상태 캡처 이벤트를 기록하고 before/after 값을 번갈아 반환한다."""
        self.events.append(f"adb_capture:{adb_check.kind}")
        count = self.events.count(f"adb_capture:{adb_check.kind}")
        return (
            "settings get system font_scale",
            "1.0" if count % 2 == 1 else "1.15",
        )

    def pull_eval_json(self, serial: str, filename: str) -> bytes:
        """결과 JSON 추출 이벤트를 기록하고 바이트를 반환한다."""
        self.events.append(f"pull:{filename}")
        return self.pulled_payloads[filename]

    def get_avd_name(self, serial: str) -> str | None:
        self.events.append(f"avd_name:{serial}")
        return self.avd_name

    def is_device_online(self, serial: str) -> bool:
        result = self.online_queue.pop(0) if self.online_queue else self.default_online
        self.events.append(f"online:{result}")
        return result

    def reconnect_offline(self) -> None:
        self.events.append("reconnect_offline")

    def restart_adb_server(self) -> None:
        self.events.append("restart_adb_server")
        if self.restart_server_error is not None:
            raise self.restart_server_error

    def kill_emulator(self, serial: str) -> None:
        self.events.append(f"kill_emulator:{serial}")

    def start_emulator(
        self,
        avd_name: str,
        serial: str,
        snapshot_name: str | None = None,
        *,
        headless: bool = True,
        no_audio: bool = True,
        no_boot_anim: bool = True,
        gpu_mode: str | None = None,
    ) -> None:
        self.events.append(f"start_emulator:{avd_name}:{snapshot_name}")
        self.start_emulator_calls.append(
            {
                "avd_name": avd_name,
                "serial": serial,
                "snapshot_name": snapshot_name,
                "headless": headless,
                "no_audio": no_audio,
                "no_boot_anim": no_boot_anim,
                "gpu_mode": gpu_mode,
            }
        )
        if self.start_emulator_error is not None:
            raise self.start_emulator_error

    def disable_animations(self, serial: str) -> None:
        self.events.append("disable_animations")

    def is_boot_completed(self, serial: str) -> bool:
        result = self.boot_queue.pop(0) if self.boot_queue else self.default_boot
        self.events.append(f"boot:{result}")
        return result


class CollectorTest(unittest.TestCase):
    """`scripts.eval.collector` 동작 검증 테스트."""

    def _adb_scenario(self) -> ScenarioSpec:
        return ScenarioSpec(
            task_index=7,
            goal="화면 글씨 크기 키워줘.",
            eval_type="adb",
            require_confirm=False,
            optimal_steps=5,
            success_criteria="font_scale > 1.0",
            grounded_criteria="grounded",
            adb_check=AdbCheckSpec("font_scale_gt", {"kind": "font_scale_gt"}),
        )

    def _llm_scenario(self) -> ScenarioSpec:
        return ScenarioSpec(
            task_index=3,
            goal="유튜브 열어줘.",
            eval_type="screen",
            require_confirm=False,
            optimal_steps=2,
            success_criteria="유튜브 실행",
            grounded_criteria="grounded",
            adb_check=None,
        )

    def test_adb_scenario_follows_strict_snapshot_before_run_after_pull_order(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            # 1회차: 준비 완료, 실행 중, 완료
            EvalStatus(True, False, "", ""),
            EvalStatus(True, True, "", ""),
            EvalStatus(True, False, "eval_t7_a1.json", "FINISH"),
            # 2회차: 준비 완료, 완료
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t7_a2.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, ""), EvalStartResponse(True, "")]
        for attempt in (1, 2):
            fake.pulled_payloads[f"eval_t7_a{attempt}.json"] = json.dumps(
                {
                    "task_index": 7,
                    "attempt": attempt,
                    "goal": "화면 글씨 크기 키워줘.",
                    "status": "FINISH",
                    "summary": "키웠습니다",
                    "error_message": None,
                    "duration_ms": 5000,
                    "final_package": "com.android.settings",
                    "final_screen": "tree",
                    "rounds": [],
                }
            ).encode("utf-8")

        with tempfile.TemporaryDirectory() as tmp:
            attempt_dir = Path(tmp) / "attempt_01"
            paths = collect_runs(
                fake,
                [self._adb_scenario()],
                attempt_dir,
                CollectOptions(serial="emulator-5554", repeat=2),
                sleep_fn=lambda _: None,
            )

            self.assertEqual(len(paths), 2)
            self.assertEqual(
                paths[0],
                attempt_dir / "scenario_7" / "7-1.json",
            )
            self.assertEqual(
                paths[1],
                attempt_dir / "scenario_7" / "7-2.json",
            )
            # 1회차의 전/후 캡처 및 파일 추출이 2회차 스냅샷 복원보다 먼저 수행되어야 한다.
            expected_events = [
                "resolve:emulator-5554",
                "avd_name:emulator-5554",
                "snapshot:eval_base",
                "status",
                "disable_animations",
                "adb_capture:font_scale_gt",
                "start:t7_a1",
                "status",
                "status",
                "adb_capture:font_scale_gt",
                "pull:eval_t7_a1.json",
                "snapshot:eval_base",
                "status",
                "disable_animations",
                "adb_capture:font_scale_gt",
                "start:t7_a2",
                "status",
                "adb_capture:font_scale_gt",
                "pull:eval_t7_a2.json",
            ]
            self.assertEqual(fake.events, expected_events)

            saved1 = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(saved1["adb_evidence"]["kind"], "font_scale_gt")
            self.assertEqual(
                saved1["adb_evidence"]["command"],
                "settings get system font_scale",
            )
            self.assertEqual(saved1["adb_evidence"]["before"], "1.0")
            self.assertEqual(saved1["adb_evidence"]["after"], "1.15")

    def test_collection_failure_writes_synthetic_error_json_and_continues_batch(self) -> None:
        fake = FakeAdbClient()
        fake.snapshot_errors = {2: AdbError("KO: snapshot load failed")}
        fake.status_queue = [
            EvalStatus(True, False, "", ""),  # 1회차 준비 완료 (start_eval 거절)
            EvalStatus(True, False, "", ""),  # 3회차 준비 완료
            EvalStatus(True, False, "eval_t7_a3.json", "FINISH"),
        ]
        fake.start_responses = [
            EvalStartResponse(False, "already_running"),
            EvalStartResponse(True, ""),
        ]
        fake.pulled_payloads["eval_t7_a3.json"] = json.dumps(
            {
                "task_index": 7,
                "attempt": 3,
                "goal": "화면 글씨 크기 키워줘.",
                "status": "FINISH",
                "summary": "ok",
                "error_message": None,
                "duration_ms": 100,
                "final_package": "pkg",
                "final_screen": "tree",
                "rounds": [],
            }
        ).encode("utf-8")

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._adb_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=3, max_retries=0),
                sleep_fn=lambda _: None,
            )
            self.assertEqual(len(paths), 3)
            for idx, expected_attempt in ((0, 1), (1, 2)):
                err_doc = json.loads(paths[idx].read_text(encoding="utf-8"))
                self.assertEqual(err_doc["task_index"], 7)
                self.assertEqual(err_doc["attempt"], expected_attempt)
                self.assertEqual(err_doc["status"], "ERROR")
                self.assertIsNone(err_doc["summary"])
                self.assertTrue(err_doc["error_message"].startswith("collect_error:"))
                self.assertEqual(err_doc["rounds"], [])
                self.assertEqual(err_doc["duration_ms"], 0)
                self.assertEqual(err_doc["final_screen"], "")
                self.assertIsNone(err_doc["final_package"])

            ok_doc = json.loads(paths[2].read_text(encoding="utf-8"))
            self.assertEqual(ok_doc["status"], "FINISH")

            records = load_run_records(Path(tmp) / "attempt_01")
            self.assertEqual([r.attempt for r in records], [1, 2, 3])
            self.assertEqual([r.status for r in records], ["ERROR", "ERROR", "FINISH"])

    def test_run_timeout_sends_stop_and_recovers_partial_file_or_writes_error(self) -> None:
        # 1) 타임아웃 후 stop_eval 전송 뒤 부분 결과 파일(last_file)이 생성된 경우 복구
        fake_recover = FakeAdbClient()
        fake_recover.status_queue = [
            EvalStatus(True, False, "", ""),  # 준비 완료
            EvalStatus(True, True, "", ""),   # 실행 중 -> 타임아웃 발생
            EvalStatus(True, False, "eval_t7_a1.json", "STOPPED"),  # 중단 유예 기간 내 부분 파일 확인
        ]
        fake_recover.start_responses = [EvalStartResponse(True, "")]
        fake_recover.pulled_payloads["eval_t7_a1.json"] = json.dumps(
            {
                "task_index": 7,
                "attempt": 1,
                "goal": "화면 글씨 크기 키워줘.",
                "status": "STOPPED",
                "summary": None,
                "error_message": "stopped by eval",
                "duration_ms": 180000,
                "final_package": "com.android.settings",
                "final_screen": "partial_tree",
                "rounds": [{"round": 1}],
            }
        ).encode("utf-8")
        recover_times = iter([0.0, 0.0, 0.0, 200.0, 200.0, 200.0])

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake_recover,
                [self._adb_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=1, run_timeout_sec=180.0),
                sleep_fn=lambda _: None,
                clock_fn=lambda: next(recover_times, 999.0),
            )
            self.assertIn("stop", fake_recover.events)
            self.assertIn("pull:eval_t7_a1.json", fake_recover.events)
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "STOPPED")
            self.assertEqual(doc["adb_evidence"]["after"], "1.15")

        # 2) 타임아웃 후 stop_eval 전송 뒤에도 파일이 없으면 합성 ERROR JSON 저장
        fake_empty = FakeAdbClient()
        fake_empty.status_queue = [
            EvalStatus(True, False, "", ""),  # 준비 완료
            EvalStatus(True, True, "", ""),   # 실행 중 -> 타임아웃 발생
            EvalStatus(True, False, "", ""),  # 중단 유예 기간 종료 시에도 파일 없음
        ]
        fake_empty.start_responses = [EvalStartResponse(True, "")]
        empty_times = iter([0.0, 0.0, 0.0, 200.0, 200.0, 200.0])

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake_empty,
                [self._adb_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(
                    serial="emulator-5554",
                    repeat=1,
                    run_timeout_sec=180.0,
                    max_retries=0,
                ),
                sleep_fn=lambda _: None,
                clock_fn=lambda: next(empty_times, 999.0),
            )
            self.assertIn("stop", fake_empty.events)
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "ERROR")
            self.assertIn("collect_error:", doc["error_message"])

    def test_fails_fast_when_serial_resolution_rejects_real_device(self) -> None:
        fake = FakeAdbClient()
        fake.resolve_error = AdbError("에뮬레이터 시리얼(emulator-*)만 허용됩니다: 'R3CM12345'")

        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(AdbError):
                collect_runs(
                    fake,
                    [self._llm_scenario()],
                    Path(tmp) / "attempt_01",
                    CollectOptions(serial="R3CM12345", repeat=1),
                    sleep_fn=lambda _: None,
                )
        self.assertEqual(fake.snapshot_count, 0)

    def test_invalid_pulled_json_or_utf8_writes_synthetic_error_and_non_adb_skips_capture(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "bad.json", "FINISH"),
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "good.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, ""), EvalStartResponse(True, "")]
        fake.pulled_payloads["bad.json"] = b"\xff\xfe{invalid"
        fake.pulled_payloads["good.json"] = json.dumps(
            {
                "task_index": 3,
                "attempt": 2,
                "goal": "유튜브 열어줘.",
                "status": "FINISH",
                "summary": "열었습니다",
                "error_message": None,
                "duration_ms": 1200,
                "final_package": "com.google.android.youtube",
                "final_screen": "tree",
                "rounds": [],
            }
        ).encode("utf-8")

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=2),
                sleep_fn=lambda _: None,
            )
            self.assertEqual(len(paths), 2)
            err_doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(err_doc["status"], "ERROR")
            self.assertTrue(err_doc["error_message"].startswith("collect_error:"))

            ok_doc = json.loads(paths[1].read_text(encoding="utf-8"))
            self.assertEqual(ok_doc["status"], "FINISH")
            self.assertNotIn("adb_evidence", ok_doc)
            self.assertFalse(any(e.startswith("adb_capture:") for e in fake.events))

    def test_ready_timeout_writes_synthetic_error_json(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            EvalStatus(False, False, "", ""),  # 미연결 상태
        ]
        times = iter([0.0, 100.0])

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(
                    serial="emulator-5554",
                    repeat=1,
                    ready_timeout_sec=60.0,
                    max_retries=0,
                ),
                sleep_fn=lambda _: None,
                clock_fn=lambda: next(times, 999.0),
            )
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "ERROR")
            self.assertIn("collect_error:", doc["error_message"])
            self.assertIn("준비 대기 시간", doc["error_message"])

    def test_wait_until_ready_retries_transient_adb_errors_until_ready(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            AdbError("device offline after snapshot"),
            AdbError("EVAL_STATUS 응답에서 data 필드를 찾을 수 없습니다"),
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t3_a1.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        fake.pulled_payloads["eval_t3_a1.json"] = json.dumps(
            {
                "task_index": 3,
                "attempt": 1,
                "goal": "유튜브 열어줘.",
                "status": "FINISH",
                "summary": "열었습니다",
                "error_message": None,
                "duration_ms": 900,
                "final_package": "com.google.android.youtube",
                "final_screen": "tree",
                "rounds": [],
            }
        ).encode("utf-8")
        times = iter([0.0, 2.0, 4.0, 6.0])
        sleep_calls: list[float] = []

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(
                    serial="emulator-5554",
                    repeat=1,
                    ready_timeout_sec=60.0,
                    poll_interval_sec=2.0,
                    max_retries=0,
                ),
                sleep_fn=sleep_calls.append,
                clock_fn=lambda: next(times, 10.0),
            )
            self.assertEqual(len(paths), 1)
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "FINISH")
            self.assertEqual(sleep_calls, [3.0, 2.0, 2.0])
            self.assertEqual(fake.events.count("status"), 4)

    def test_persistent_adb_error_during_ready_wait_writes_synthetic_error_json(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            AdbError("transient failure 1"),
            AdbError("last persistent adb error"),
        ]
        times = iter([0.0, 10.0, 70.0])
        sleep_calls: list[float] = []

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(
                    serial="emulator-5554",
                    repeat=1,
                    ready_timeout_sec=60.0,
                    poll_interval_sec=2.0,
                    max_retries=0,
                ),
                sleep_fn=sleep_calls.append,
                clock_fn=lambda: next(times, 999.0),
            )
            self.assertEqual(len(paths), 1)
            self.assertEqual(sleep_calls, [3.0, 2.0])
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "ERROR")
            self.assertIn("collect_error:", doc["error_message"])
            self.assertIn("준비 대기 시간", doc["error_message"])
            self.assertIn("last persistent adb error", doc["error_message"])

    def test_snapshot_none_skips_snapshot_load(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t3_a1.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        fake.pulled_payloads = {
            "eval_t3_a1.json": json.dumps(
                {
                    "task_index": 3,
                    "attempt": 1,
                    "goal": "유튜브 열어줘.",
                    "status": "FINISH",
                    "summary": "완료",
                    "error_message": None,
                    "duration_ms": 1000,
                    "final_package": "com.google.android.youtube",
                    "final_screen": "화면",
                    "rounds": [],
                }
            ).encode("utf-8")
        }

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", snapshot="none", repeat=1),
                sleep_fn=lambda _: None,
                clock_fn=lambda: 0.0,
            )
            self.assertEqual(len(paths), 1)
            self.assertEqual(fake.snapshot_count, 0)
            self.assertFalse(any(e.startswith("snapshot:") for e in fake.events))

    def test_post_snapshot_settle_and_inter_run_cooldown_sleep_order(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t3_a1.json", "FINISH"),
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t3_a2.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, ""), EvalStartResponse(True, "")]
        for attempt in (1, 2):
            fake.pulled_payloads[f"eval_t3_a{attempt}.json"] = json.dumps(
                {
                    "task_index": 3,
                    "attempt": attempt,
                    "goal": "유튜브 열어줘.",
                    "status": "FINISH",
                    "summary": "완료",
                    "error_message": None,
                    "duration_ms": 1000,
                    "final_package": "com.google.android.youtube",
                    "final_screen": "화면",
                    "rounds": [],
                }
            ).encode("utf-8")

        def record_sleep(sec: float) -> None:
            fake.events.append(f"sleep:{sec}")

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(
                    serial="emulator-5554",
                    snapshot="eval_base",
                    repeat=2,
                    post_snapshot_settle_sec=3.0,
                    inter_run_cooldown_sec=2.0,
                ),
                sleep_fn=record_sleep,
                clock_fn=lambda: 0.0,
            )
            self.assertEqual(len(paths), 2)
            self.assertEqual(
                fake.events,
                [
                    "resolve:emulator-5554",
                    "avd_name:emulator-5554",
                    "snapshot:eval_base",
                    "sleep:3.0",
                    "status",
                    "disable_animations",
                    "start:t3_a1",
                    "status",
                    "pull:eval_t3_a1.json",
                    "sleep:2.0",
                    "snapshot:eval_base",
                    "sleep:3.0",
                    "status",
                    "disable_animations",
                    "start:t3_a2",
                    "status",
                    "pull:eval_t3_a2.json",
                ],
            )

    def _finish_payload(self, task_index: int = 3, attempt: int = 1) -> bytes:
        return json.dumps(
            {
                "task_index": task_index,
                "attempt": attempt,
                "goal": "유튜브 열어줘.",
                "status": "FINISH",
                "summary": "완료",
                "error_message": None,
                "duration_ms": 1000,
                "final_package": "com.google.android.youtube",
                "final_screen": "화면",
                "rounds": [],
            }
        ).encode("utf-8")

    def test_recover_stage1_reconnect_offline_and_retry_succeeds(self) -> None:
        fake = FakeAdbClient()
        fake.snapshot_errors = {1: AdbError("adb.exe: device offline")}
        fake.online_queue = [True]
        fake.status_queue = [
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t3_a1.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        fake.pulled_payloads["eval_t3_a1.json"] = self._finish_payload()

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=1, max_retries=2),
                sleep_fn=lambda _: None,
                clock_fn=lambda: 0.0,
            )
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "FINISH")
            self.assertIn("reconnect_offline", fake.events)
            self.assertNotIn("restart_adb_server", fake.events)
            self.assertNotIn("kill_emulator:emulator-5554", fake.events)

    def test_recover_stage2_restart_adb_server_and_retry_succeeds(self) -> None:
        fake = FakeAdbClient()
        fake.snapshot_errors = {1: AdbError("device 'emulator-5554' not found")}
        fake.online_queue = [False, True]
        fake.status_queue = [
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t3_a1.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        fake.pulled_payloads["eval_t3_a1.json"] = self._finish_payload()

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=1, max_retries=2),
                sleep_fn=lambda _: None,
                clock_fn=lambda: 0.0,
            )
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "FINISH")
            self.assertIn("reconnect_offline", fake.events)
            self.assertIn("restart_adb_server", fake.events)
            self.assertNotIn("kill_emulator:emulator-5554", fake.events)

    def test_recover_stage3_restarts_emulator_using_cached_avd_on_10061(self) -> None:
        fake = FakeAdbClient()
        fake.avd_name = "Medium_Phone_API_37.0"
        fake.snapshot_errors = {
            1: AdbError("error: could not connect to TCP port 5554: (10061)"),
        }
        # 1단계(False) -> 2단계(False) -> 3단계 부팅 대기(True, boot=False -> True, boot=True)
        fake.online_queue = [False, False, True, True]
        fake.boot_queue = [False, True]
        fake.status_queue = [
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t3_a1.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        fake.pulled_payloads["eval_t3_a1.json"] = self._finish_payload()

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=1, max_retries=2),
                sleep_fn=lambda _: None,
                clock_fn=lambda: 0.0,
            )
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "FINISH")
            self.assertIn("kill_emulator:emulator-5554", fake.events)
            self.assertIn("start_emulator:Medium_Phone_API_37.0:eval_base", fake.events)
            self.assertEqual(fake.events.count("boot:False"), 1)
            self.assertEqual(fake.events.count("boot:True"), 1)

    def test_recover_stage3_forwards_lightweight_options_and_disable_animations_opt_out(self) -> None:
        fake = FakeAdbClient()
        fake.avd_name = "test"
        fake.snapshot_errors = {
            1: AdbError("error: could not connect to TCP port 5554: (10061)"),
        }
        fake.online_queue = [False, False, True]
        fake.boot_queue = [True]
        fake.status_queue = [
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t3_a1.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        fake.pulled_payloads["eval_t3_a1.json"] = self._finish_payload()

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(
                    serial="emulator-5554",
                    repeat=1,
                    max_retries=2,
                    emulator_headless=False,
                    emulator_no_audio=False,
                    emulator_no_boot_anim=True,
                    emulator_gpu="angle_indirect",
                    disable_animations=False,
                ),
                sleep_fn=lambda _: None,
                clock_fn=lambda: 0.0,
            )
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "FINISH")
            self.assertEqual(len(fake.start_emulator_calls), 1)
            self.assertEqual(
                fake.start_emulator_calls[0],
                {
                    "avd_name": "test",
                    "serial": "emulator-5554",
                    "snapshot_name": "eval_base",
                    "headless": False,
                    "no_audio": False,
                    "no_boot_anim": True,
                    "gpu_mode": "angle_indirect",
                },
            )
            self.assertNotIn("disable_animations", fake.events)

    def test_wait_for_run_completion_tolerates_transient_adb_errors(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            EvalStatus(True, False, "", ""),  # 준비 완료
            AdbError("transient transport reset 1"),
            AdbError("transient transport reset 2"),
            EvalStatus(True, False, "eval_t3_a1.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        fake.pulled_payloads["eval_t3_a1.json"] = self._finish_payload()

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=1, max_retries=0),
                sleep_fn=lambda _: None,
                clock_fn=lambda: 0.0,
            )
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "FINISH")
            self.assertEqual(fake.events.count("reconnect_offline"), 2)

    def test_non_recoverable_snapshot_missing_fails_without_retry(self) -> None:
        fake = FakeAdbClient()
        fake.snapshot_errors = {1: AdbError("KO: snapshot 'missing' does not exist")}

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", snapshot="missing", repeat=1, max_retries=2),
                sleep_fn=lambda _: None,
                clock_fn=lambda: 0.0,
            )
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "ERROR")
            self.assertEqual(fake.snapshot_count, 1)
            self.assertNotIn("reconnect_offline", fake.events)
            self.assertNotIn("restart_adb_server", fake.events)
            self.assertNotIn("kill_emulator:emulator-5554", fake.events)

    def test_exhausted_retries_writes_error_and_continues_to_next_scenario(self) -> None:
        fake = FakeAdbClient()
        fake.snapshot_errors = {
            1: AdbError("device offline 1"),
            2: AdbError("device offline 2"),
            3: AdbError("device offline 3"),
        }
        fake.default_online = True
        fake.status_queue = [
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t7_a1.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        fake.pulled_payloads["eval_t7_a1.json"] = self._finish_payload(task_index=7, attempt=1)

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._llm_scenario(), self._adb_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=1, max_retries=2),
                sleep_fn=lambda _: None,
                clock_fn=lambda: 0.0,
            )
            self.assertEqual(len(paths), 2)
            doc1 = json.loads(paths[0].read_text(encoding="utf-8"))
            doc2 = json.loads(paths[1].read_text(encoding="utf-8"))
            self.assertEqual(doc1["status"], "ERROR")
            self.assertIn("device offline 3", doc1["error_message"])
            self.assertEqual(doc2["status"], "FINISH")
            # 2회차 재시도에서는 에뮬레이터 강제 재기동(3단계)까지 에스컬레이션되어야 한다.
            self.assertIn("kill_emulator:emulator-5554", fake.events)


if __name__ == "__main__":
    unittest.main()
