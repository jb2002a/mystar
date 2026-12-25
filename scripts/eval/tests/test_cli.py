"""`scripts.eval.cli`, `__main__`, `run_eval.py` 진입점 단위 테스트."""

from __future__ import annotations

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from scripts.eval.adb_client import EvalStartResponse, EvalStatus
from scripts.eval.cli import build_parser, main


class CliTest(unittest.TestCase):
    """평가 CLI 파서·서브커맨드·진입점 동작을 검증한다."""

    def test_evaluate_subcommand_runs_offline_and_generates_reports(self) -> None:
        """`evaluate`가 ADB를 전혀 초기화하지 않고 오프라인으로 리포트를 생성해야 한다."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run_file = root / "attempt_01" / "scenario_2" / "2-1.json"
            run_file.parent.mkdir(parents=True)
            run_file.write_text(
                json.dumps(
                    {
                        "run_id": "r1",
                        "task_index": 2,
                        "attempt": 1,
                        "goal": "익산역에서 원광대학교병원까지 버스타고가는법 알려줘.",
                        "duration_ms": 4200,
                        "status": "FINISH",
                        "summary": "3100번 버스를 타세요.",
                        "error_message": None,
                        "final_package": "com.nhn.android.nmap",
                        "final_screen": "3100번 21분",
                        "rounds": [
                            {
                                "round": 1,
                                "llm": {
                                    "tool_name": "finish",
                                    "usage": {
                                        "prompt_tokens": 500,
                                        "completion_tokens": 50,
                                        "total_tokens": 550,
                                    },
                                },
                                "tool": {
                                    "tool_name": "finish",
                                    "outcome": "STOP_FINISHED",
                                    "output": "finish: 3100번",
                                },
                            }
                        ],
                    },
                    ensure_ascii=False,
                ),
                encoding="utf-8",
            )

            replies = iter(
                [
                    '{"success": true, "reason": "경로 표시됨"}',
                    '{"grounded_pass": true, "reason": "화면과 일치"}',
                ]
            )

            def forbid_adb(_repo_root: Path):
                raise AssertionError("evaluate는 ADB를 초기화하면 안 됩니다.")

            rc = main(
                [
                    "evaluate",
                    "--attempt-name",
                    "attempt_01",
                    "--result-root",
                    str(root),
                    "--specs",
                    "docs/evaluation/scenario_specs.json",
                    "--judge-model",
                    "test-model",
                    "--judge-base-url",
                    "https://example.invalid/v1",
                    "--judge-api-key",
                    "test-key",
                ],
                adb_factory=forbid_adb,
                judge_factory=lambda _cfg: (lambda _msgs: next(replies)),
            )
            self.assertEqual(rc, 0)
            report_json = root / "attempt_01" / "eval_report.json"
            report_md = root / "attempt_01" / "eval_report.md"
            self.assertTrue(report_json.exists())
            self.assertTrue(report_md.exists())
            parsed = json.loads(report_json.read_text(encoding="utf-8"))
            self.assertEqual(parsed["summary"]["pass_at_1"], 1.0)
            self.assertEqual(parsed["summary"]["grounded_pass"], 1.0)
            self.assertEqual(parsed["summary"]["token_usage"]["total_tokens"], 550)

    def test_evaluate_subcommand_accepts_attempt_dir_directly(self) -> None:
        """`--attempt-dir`로 지정한 디렉터리도 오프라인으로 채점할 수 있어야 한다."""
        with tempfile.TemporaryDirectory() as tmp:
            attempt_dir = Path(tmp) / "custom_attempt"
            run_file = attempt_dir / "scenario_2" / "2-1.json"
            run_file.parent.mkdir(parents=True)
            run_file.write_text(
                json.dumps(
                    {
                        "task_index": 2,
                        "attempt": 1,
                        "goal": "익산역에서 원광대학교병원까지 버스타고가는법 알려줘.",
                        "duration_ms": 1500,
                        "status": "ERROR",
                        "summary": None,
                        "error_message": "boom",
                        "final_package": None,
                        "final_screen": "",
                        "rounds": [],
                    },
                    ensure_ascii=False,
                ),
                encoding="utf-8",
            )

            def forbid_adb(_repo_root: Path):
                raise AssertionError("evaluate는 ADB를 초기화하면 안 됩니다.")

            rc = main(
                [
                    "evaluate",
                    "--attempt-dir",
                    str(attempt_dir),
                    "--specs",
                    "docs/evaluation/scenario_specs.json",
                    "--judge-model",
                    "test-model",
                    "--judge-base-url",
                    "https://example.invalid/v1",
                    "--judge-api-key",
                    "test-key",
                ],
                adb_factory=forbid_adb,
                judge_factory=lambda _cfg: (lambda _msgs: "{}"),
            )
            self.assertEqual(rc, 0)
            self.assertTrue((attempt_dir / "eval_report.json").exists())
            self.assertTrue((attempt_dir / "eval_report.md").exists())

    def test_evaluate_returns_nonzero_when_attempt_dir_missing(self) -> None:
        """존재하지 않는 attempt 디렉터리를 지정하면 0이 아닌 종료 코드를 반환해야 한다."""
        with tempfile.TemporaryDirectory() as tmp:
            rc = main(
                [
                    "evaluate",
                    "--attempt-name",
                    "missing_attempt",
                    "--result-root",
                    tmp,
                    "--judge-model",
                    "m",
                    "--judge-base-url",
                    "https://example.invalid/v1",
                    "--judge-api-key",
                    "k",
                ],
                adb_factory=lambda _root: (_ for _ in ()).throw(
                    AssertionError("evaluate는 ADB를 초기화하면 안 됩니다.")
                ),
                judge_factory=lambda _cfg: (lambda _msgs: "{}"),
            )
            self.assertNotEqual(rc, 0)

    def test_parser_accepts_accumulated_history_mode_and_all_spec_flags(self) -> None:
        """`run` 파서가 `accumulated` 히스토리 모드와 모든 스펙 옵션을 수용해야 한다."""
        parser = build_parser()
        args = parser.parse_args(
            [
                "run",
                "--serial",
                "emulator-5554",
                "--snapshot",
                "eval_base",
                "--tasks",
                "1,3-5",
                "--repeat",
                "3",
                "--attempt-name",
                "exp_01",
                "--tree-mode",
                "raw",
                "--history-mode",
                "accumulated",
                "--max-rounds",
                "15",
                "--run-timeout",
                "120",
                "--pass-k",
                "3",
            ]
        )
        self.assertEqual(args.command, "run")
        self.assertEqual(args.history_mode, "accumulated")
        self.assertEqual(args.tree_mode, "raw")

        # --repeat 기본값은 3회로 고정되어 있어야 한다.
        default_run_args = parser.parse_args(["run"])
        default_collect_args = parser.parse_args(["collect"])
        self.assertEqual(default_run_args.repeat, 3)
        self.assertEqual(default_collect_args.repeat, 3)

    def test_collect_and_run_forward_normalized_accumulated_history_mode(self) -> None:
        """`collect`와 `run` 모두 `--history-mode accumulated`/`accumulate`를 `ACCUMULATE`로 정규화해 전달해야 한다."""

        class _StubAdb:
            def __init__(self) -> None:
                self.started_calls: list[dict[str, object]] = []
                self._status_calls = 0

            def resolve_emulator_serial(self, requested: str | None) -> str:
                return requested or "emulator-5554"

            def get_avd_name(self, serial: str) -> str | None:
                return "Medium_Phone_API_37.0"

            def load_snapshot(self, serial: str, snapshot_name: str, timeout_sec: float = 60.0) -> None:
                return None

            def disable_animations(self, serial: str) -> None:
                return None

            def get_status(self, serial: str) -> EvalStatus:
                self._status_calls += 1
                if self._status_calls % 2 == 1:
                    return EvalStatus(True, False, "", "")
                return EvalStatus(True, False, "2-1.json", "FINISH")

            def start_eval(
                self,
                serial: str,
                goal: str,
                task_index: int,
                attempt: int,
                tree_mode: str = "COMPRESSED",
                history_mode: str = "EPHEMERAL",
                max_rounds: int = 20,
            ) -> EvalStartResponse:
                self.started_calls.append(
                    {
                        "task_index": task_index,
                        "attempt": attempt,
                        "tree_mode": tree_mode,
                        "history_mode": history_mode,
                        "max_rounds": max_rounds,
                    }
                )
                return EvalStartResponse(True)

            def pull_eval_json(self, serial: str, filename: str) -> bytes:
                payload = {
                    "task_index": 2,
                    "attempt": 1,
                    "goal": "익산역에서 원광대학교병원까지 버스타고가는법 알려줘.",
                    "duration_ms": 1200,
                    "status": "FINISH",
                    "summary": "3100번 버스를 타세요.",
                    "error_message": None,
                    "final_package": "com.nhn.android.nmap",
                    "final_screen": "3100번 21분",
                    "rounds": [],
                }
                return json.dumps(payload, ensure_ascii=False).encode("utf-8")

        with tempfile.TemporaryDirectory() as tmp:
            stub_collect = _StubAdb()
            rc_collect = main(
                [
                    "collect",
                    "--serial",
                    "emulator-5554",
                    "--tasks",
                    "2",
                    "--repeat",
                    "1",
                    "--attempt-name",
                    "collect_acc",
                    "--result-root",
                    tmp,
                    "--history-mode",
                    "accumulated",
                ],
                adb_factory=lambda _root: stub_collect,
            )
            self.assertEqual(rc_collect, 0)
            self.assertEqual(len(stub_collect.started_calls), 1)
            self.assertEqual(stub_collect.started_calls[0]["history_mode"], "ACCUMULATE")
            self.assertTrue((Path(tmp) / "collect_acc" / "scenario_2" / "2-1.json").exists())

            stub_run = _StubAdb()
            replies = iter(
                [
                    '{"success": true, "reason": "경로 확인"}',
                    '{"grounded_pass": true, "reason": "일치"}',
                ]
            )
            rc_run = main(
                [
                    "run",
                    "--serial",
                    "emulator-5554",
                    "--tasks",
                    "2",
                    "--repeat",
                    "1",
                    "--attempt-name",
                    "run_acc",
                    "--result-root",
                    tmp,
                    "--history-mode",
                    "accumulate",
                    "--judge-model",
                    "test-model",
                    "--judge-base-url",
                    "https://example.invalid/v1",
                    "--judge-api-key",
                    "test-key",
                ],
                adb_factory=lambda _root: stub_run,
                judge_factory=lambda _cfg: (lambda _msgs: next(replies)),
            )
            self.assertEqual(rc_run, 0)
            self.assertEqual(len(stub_run.started_calls), 1)
            self.assertEqual(stub_run.started_calls[0]["history_mode"], "ACCUMULATE")
            self.assertTrue((Path(tmp) / "run_acc" / "eval_report.json").exists())
            self.assertTrue((Path(tmp) / "run_acc" / "eval_report.md").exists())

    def test_status_and_stop_subcommands(self) -> None:
        """`status`와 `stop` 서브커맨드가 `AdbClient`에 위임해 0을 반환해야 한다."""

        class _StubAdb:
            def resolve_emulator_serial(self, requested: str | None) -> str:
                return requested or "emulator-5554"

            def get_avd_name(self, serial: str) -> str | None:
                return "Medium_Phone_API_37.0"

            def get_status(self, serial: str) -> EvalStatus:
                return EvalStatus(True, False, "f.json", "FINISH")

            def stop_eval(self, serial: str) -> bool:
                return True

        self.assertEqual(
            main(["status", "--serial", "emulator-5554"], adb_factory=lambda _: _StubAdb()),
            0,
        )
        self.assertEqual(
            main(["stop", "--serial", "emulator-5554"], adb_factory=lambda _: _StubAdb()),
            0,
        )

    def test_module_and_script_entrypoints_help(self) -> None:
        """`python -m scripts.eval --help`와 `python scripts/eval/run_eval.py --help`가 모두 성공해야 한다."""
        r1 = subprocess.run(
            [sys.executable, "-m", "scripts.eval", "--help"],
            capture_output=True,
            text=True,
        )
        r2 = subprocess.run(
            [sys.executable, "scripts/eval/run_eval.py", "--help"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(r1.returncode, 0, r1.stderr)
        self.assertEqual(r2.returncode, 0, r2.stderr)

    def test_recovery_flags_parsing_and_validation(self) -> None:
        """복구·재시도 CLI 플래그 파싱 및 음수/0 검증을 확인한다."""
        parser = build_parser()
        args = parser.parse_args(
            [
                "collect",
                "--max-retries",
                "3",
                "--avd",
                "Medium_Phone_API_37.0",
                "--no-emulator-restart",
                "--emulator-boot-timeout",
                "90",
            ]
        )
        self.assertEqual(args.max_retries, 3)
        self.assertEqual(args.avd, "Medium_Phone_API_37.0")
        self.assertTrue(args.no_emulator_restart)
        self.assertEqual(args.emulator_boot_timeout, 90.0)

        self.assertNotEqual(main(["collect", "--max-retries", "-1"]), 0)
        self.assertNotEqual(main(["collect", "--emulator-boot-timeout", "0"]), 0)

    def test_lightweight_flags_parsing(self) -> None:
        """경량화 관련 CLI 플래그 기본값과 오버라이드 파싱을 검증한다."""
        parser = build_parser()
        default_args = parser.parse_args(["collect"])
        self.assertFalse(default_args.emulator_window)
        self.assertFalse(default_args.emulator_audio)
        self.assertIsNone(default_args.emulator_gpu)
        self.assertFalse(default_args.keep_animations)

        override_args = parser.parse_args(
            [
                "run",
                "--emulator-window",
                "--emulator-audio",
                "--emulator-gpu",
                "angle_indirect",
                "--keep-animations",
            ]
        )
        self.assertTrue(override_args.emulator_window)
        self.assertTrue(override_args.emulator_audio)
        self.assertEqual(override_args.emulator_gpu, "angle_indirect")
        self.assertTrue(override_args.keep_animations)

    def test_start_emulator_subcommand_defaults_overrides_and_avd_resolution(self) -> None:
        """`start-emulator` 기본 경량화 실행, 오버라이드, 단일/다중 AVD 자동 선택을 검증한다."""

        class _StubStartAdb:
            def __init__(self, avds: list[str], *, booted: bool = True) -> None:
                self._avds = avds
                self._booted = booted
                self.started: list[dict[str, object]] = []
                self.disabled_animations: list[str] = []

            def list_avds(self) -> list[str]:
                return list(self._avds)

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
                self.started.append(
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

            def is_device_online(self, serial: str) -> bool:
                return self._booted

            def is_boot_completed(self, serial: str) -> bool:
                return self._booted

            def disable_animations(self, serial: str) -> None:
                self.disabled_animations.append(serial)

        # 단일 AVD 자동 선택 + 기본 경량화 옵션 + 애니메이션 비활성화
        single = _StubStartAdb(["test"])
        rc1 = main(["start-emulator"], adb_factory=lambda _root: single)
        self.assertEqual(rc1, 0)
        self.assertEqual(
            single.started[0],
            {
                "avd_name": "test",
                "serial": "emulator-5554",
                "snapshot_name": "eval_base",
                "headless": True,
                "no_audio": True,
                "no_boot_anim": True,
                "gpu_mode": None,
            },
        )
        self.assertEqual(single.disabled_animations, ["emulator-5554"])

        # --window / --emulator-gpu / --no-wait 오버라이드
        override = _StubStartAdb(["test"])
        rc2 = main(
            [
                "start-emulator",
                "--avd",
                "test",
                "--serial",
                "emulator-5556",
                "--snapshot",
                "eval_base_angle",
                "--window",
                "--audio",
                "--emulator-gpu",
                "angle_indirect",
                "--no-wait",
            ],
            adb_factory=lambda _root: override,
        )
        self.assertEqual(rc2, 0)
        self.assertEqual(
            override.started[0],
            {
                "avd_name": "test",
                "serial": "emulator-5556",
                "snapshot_name": "eval_base_angle",
                "headless": False,
                "no_audio": False,
                "no_boot_anim": True,
                "gpu_mode": "angle_indirect",
            },
        )
        self.assertEqual(override.disabled_animations, [])

        # 다중 AVD에서 --avd 미지정 시 실패
        multi = _StubStartAdb(["test", "Medium_Phone_API_37.0"])
        self.assertNotEqual(main(["start-emulator"], adb_factory=lambda _root: multi), 0)
        self.assertEqual(multi.started, [])

        # --boot-timeout 검증
        self.assertNotEqual(
            main(["start-emulator", "--avd", "test", "--boot-timeout", "0"], adb_factory=lambda _root: single),
            0,
        )
