"""ADB 클라이언트 및 기기 원시 근거 추출기 단위 테스트."""

import base64
import subprocess
import tempfile
import unittest
from pathlib import Path

from scripts.eval.adb_client import (
    RECEIVER_COMPONENT,
    AdbClient,
    AdbError,
    find_adb_path,
)
from scripts.eval.models import AdbCheckSpec


def _cp(
    stdout: str | bytes = "",
    stderr: str | bytes = "",
    returncode: int = 0,
) -> subprocess.CompletedProcess:
    """테스트용 `CompletedProcess` 객체를 생성한다."""
    return subprocess.CompletedProcess(
        args=[],
        returncode=returncode,
        stdout=stdout,
        stderr=stderr,
    )


class AdbClientTest(unittest.TestCase):
    """`scripts.eval.adb_client` 동작 검증 테스트."""

    def test_find_adb_path_falls_back_to_local_properties_and_localappdata(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            sdk = Path(tmp) / "sdk_prop"
            adb_exe = sdk / "platform-tools" / "adb.exe"
            adb_exe.parent.mkdir(parents=True)
            adb_exe.write_text("", encoding="utf-8")
            escaped = str(sdk).replace("\\", "\\\\").replace(":", "\\:")
            (repo / "local.properties").write_text(f"sdk.dir={escaped}\n", encoding="utf-8")

            resolved = find_adb_path(repo_root=repo, env={}, which_fn=lambda _: None)
            self.assertEqual(Path(resolved), adb_exe)

        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo_no_props"
            repo.mkdir()
            local_app = Path(tmp) / "LocalAppData"
            adb_exe = local_app / "Android" / "Sdk" / "platform-tools" / "adb.exe"
            adb_exe.parent.mkdir(parents=True)
            adb_exe.write_text("", encoding="utf-8")

            resolved = find_adb_path(
                repo_root=repo,
                env={"LOCALAPPDATA": str(local_app)},
                which_fn=lambda _: None,
            )
            self.assertEqual(Path(resolved), adb_exe)

    def test_find_adb_path_raises_when_missing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(AdbError):
                find_adb_path(repo_root=Path(tmp), env={}, which_fn=lambda _: None)

    def test_resolve_emulator_serial_rejects_physical_device_and_ambiguous_emulators(self) -> None:
        def single_emulator_runner(cmd, **kwargs):
            return _cp("List of devices attached\n5200c48fbc5a550f\tdevice\nemulator-5554\tdevice\n")

        client = AdbClient("adb", runner=single_emulator_runner)
        self.assertEqual(client.resolve_emulator_serial(None), "emulator-5554")
        self.assertEqual(client.resolve_emulator_serial("emulator-5554"), "emulator-5554")
        with self.assertRaises(AdbError):
            client.resolve_emulator_serial("5200c48fbc5a550f")

        # 여러 에뮬레이터가 온라인이고 시리얼 미지정이면 모호성 오류를 발생시켜야 한다.
        multi_client = AdbClient(
            "adb",
            runner=lambda cmd, **kw: _cp(
                "List of devices attached\nemulator-5554\tdevice\nemulator-5556\tdevice\n"
            ),
        )
        with self.assertRaises(AdbError):
            multi_client.resolve_emulator_serial(None)
        self.assertEqual(multi_client.resolve_emulator_serial("emulator-5556"), "emulator-5556")

        # 온라인 에뮬레이터가 전혀 없으면 오류가 발생해야 한다.
        none_client = AdbClient(
            "adb",
            runner=lambda cmd, **kw: _cp("List of devices attached\nemulator-5554\toffline\n"),
        )
        with self.assertRaises(AdbError):
            none_client.resolve_emulator_serial(None)

    def test_load_snapshot_detects_ko_even_with_zero_exit_code(self) -> None:
        recorded: list[list[str]] = []

        def stdout_ko_runner(cmd, **kwargs):
            recorded.append(cmd)
            return _cp(stdout="KO: snapshot 'missing' does not exist\n", returncode=0)

        client = AdbClient("adb", runner=stdout_ko_runner)
        with self.assertRaises(AdbError):
            client.load_snapshot("emulator-5554", "missing", timeout_sec=30.0)
        self.assertEqual(
            recorded[0],
            ["adb", "-s", "emulator-5554", "emu", "avd", "snapshot", "load", "missing"],
        )

        # stderr에 KO:가 포함된 경우도 실패로 처리해야 한다.
        stderr_ko_client = AdbClient(
            "adb",
            runner=lambda cmd, **kw: _cp(stdout="OK\n", stderr="KO: something failed\n", returncode=0),
        )
        with self.assertRaises(AdbError):
            stderr_ko_client.load_snapshot("emulator-5554", "eval_clean")

        ok_client = AdbClient("adb", runner=lambda cmd, **kw: _cp(stdout="OK\n", returncode=0))
        ok_client.load_snapshot("emulator-5554", "eval_clean")

    def test_broadcast_commands_include_serial_and_encode_korean_goal_b64(self) -> None:
        recorded: list[list[str]] = []
        responses = iter([
            _cp('Broadcasting: Intent {}\nBroadcast completed: result=-1, data="started=true"\n'),
            _cp('Broadcast completed: result=-1, data="connected=true;running=false;last_file=eval_t1_a1.json;last_status=FINISH"\n'),
            _cp('Broadcast completed: result=-1, data="stopped=true"\n'),
            _cp('Broadcast completed: result=-1, data="started=false;reason=already_running"\n'),
        ])

        def runner(cmd, **kwargs):
            recorded.append(cmd)
            return next(responses)

        client = AdbClient("adb", runner=runner)
        resp = client.start_eval(
            serial="emulator-5554",
            goal="통화 볼륨 최대로 키워줘.",
            task_index=1,
            attempt=2,
            tree_mode="compressed",
            history_mode="accumulated",
            max_rounds=15,
        )
        self.assertTrue(resp.started)
        self.assertEqual(resp.reason, "")

        start_cmd = recorded[0]
        self.assertEqual(start_cmd[:3], ["adb", "-s", "emulator-5554"])
        self.assertIn(RECEIVER_COMPONENT, start_cmd)
        self.assertIn("com.mystar.agent.EVAL_START", start_cmd)
        b64_idx = start_cmd.index("goal_b64") + 1
        self.assertEqual(
            base64.b64decode(start_cmd[b64_idx]).decode("utf-8"),
            "통화 볼륨 최대로 키워줘.",
        )
        self.assertEqual(start_cmd[start_cmd.index("tree_mode") + 1], "COMPRESSED")
        self.assertEqual(start_cmd[start_cmd.index("history_mode") + 1], "ACCUMULATED")
        self.assertEqual(start_cmd[start_cmd.index("max_rounds") + 1], "15")

        st = client.get_status("emulator-5554")
        self.assertEqual(recorded[1][:3], ["adb", "-s", "emulator-5554"])
        self.assertTrue(st.connected)
        self.assertFalse(st.running)
        self.assertEqual(st.last_file, "eval_t1_a1.json")
        self.assertEqual(st.last_status, "FINISH")

        stopped = client.stop_eval("emulator-5554")
        self.assertEqual(recorded[2][:3], ["adb", "-s", "emulator-5554"])
        self.assertTrue(stopped)

        rejected = client.start_eval("emulator-5554", goal="테스트", task_index=2, attempt=1)
        self.assertFalse(rejected.started)
        self.assertEqual(rejected.reason, "already_running")

    def test_get_status_raises_when_required_keys_missing(self) -> None:
        responses = iter([
            _cp('Broadcast completed: result=-1, data="running=false;last_file=a.json"\n'),
            _cp('Broadcast completed: result=-1, data="connected=true;last_status=FINISH"\n'),
            _cp('Broadcast completed: result=-1, data="last_file=a.json"\n'),
        ])
        client = AdbClient("adb", runner=lambda cmd, **kw: next(responses))

        with self.assertRaises(AdbError) as missing_connected:
            client.get_status("emulator-5554")
        self.assertIn("connected", str(missing_connected.exception))

        with self.assertRaises(AdbError) as missing_running:
            client.get_status("emulator-5554")
        self.assertIn("running", str(missing_running.exception))

        with self.assertRaises(AdbError) as missing_both:
            client.get_status("emulator-5554")
        self.assertIn("connected", str(missing_both.exception))
        self.assertIn("running", str(missing_both.exception))

    def test_pull_eval_json_uses_exec_out_and_rejects_path_traversal(self) -> None:
        recorded: list[list[str]] = []
        kwargs_list: list[dict] = []

        def runner(cmd, **kwargs):
            recorded.append(cmd)
            kwargs_list.append(kwargs)
            return _cp(stdout=b'{"status":"FINISH"}')

        client = AdbClient("adb", runner=runner)
        raw = client.pull_eval_json("emulator-5554", "eval_t1_a1_20261224.json")
        self.assertEqual(raw, b'{"status":"FINISH"}')
        self.assertEqual(
            recorded[0],
            [
                "adb", "-s", "emulator-5554", "exec-out", "run-as",
                "com.mystar.agent", "cat", "files/eval/eval_t1_a1_20261224.json",
            ],
        )
        self.assertFalse(kwargs_list[0].get("text", True))

        for bad_name in ("../secret.json", "sub/file.json", "a\\b.json", "..", ".", ""):
            with self.assertRaises(AdbError):
                client.pull_eval_json("emulator-5554", bad_name)

        empty_client = AdbClient("adb", runner=lambda cmd, **kw: _cp(stdout=b"", returncode=0))
        with self.assertRaises(AdbError):
            empty_client.pull_eval_json("emulator-5554", "eval_t1_a1.json")

    def test_capture_adb_state_extracts_all_four_kinds(self) -> None:
        def runner(cmd, **kwargs):
            self.assertEqual(cmd[:3], ["adb", "-s", "emulator-5554"])
            joined = " ".join(cmd)
            if "dumpsys audio" in joined:
                return _cp(
                    "- STREAM_RING:\n  Current: 5\n"
                    "- STREAM_VOICE_CALL:\n  Min: 1\n  Max: 15\n  Current: 2 (speaker): 15\n"
                    "- STREAM_MUSIC:\n  Current: 3\n"
                )
            if cmd[-1] == "date":
                return _cp("Thu Dec 24 16:00:00 KST 2026\n")
            if "dumpsys alarm" in joined:
                return _cp("  Next alarm clock information:\n    user:0 pendingSend:false time:1798151400000\n  Other section:\n    foo\n")
            if "font_scale" in joined:
                return _cp("1.15\n")
            if "content://com.android.contacts/data/phones" in joined:
                return _cp("Row: 0 display_name=김철수, data1=010-1234-5678\n")
            raise AssertionError(f"예상치 못한 명령입니다: {cmd}")

        client = AdbClient("adb", runner=runner)

        voice_cmd, voice = client.capture_adb_state("emulator-5554", AdbCheckSpec("voice_volume_max", {}))
        self.assertIn("dumpsys audio", voice_cmd)
        self.assertIn("STREAM_VOICE_CALL", voice)
        self.assertNotIn("STREAM_MUSIC", voice)
        self.assertNotIn("STREAM_RING", voice)

        alarm_cmd, alarm = client.capture_adb_state("emulator-5554", AdbCheckSpec("next_alarm_tomorrow", {}))
        self.assertIn("date", alarm_cmd)
        self.assertIn("dumpsys alarm", alarm_cmd)
        self.assertIn("2026", alarm)
        self.assertIn("Next alarm clock information", alarm)
        self.assertNotIn("Other section", alarm)

        font_cmd, font = client.capture_adb_state("emulator-5554", AdbCheckSpec("font_scale_gt", {}))
        self.assertIn("font_scale", font_cmd)
        self.assertEqual(font.strip(), "1.15")

        contact_cmd, contact = client.capture_adb_state("emulator-5554", AdbCheckSpec("contact_exists", {}))
        self.assertIn("content://com.android.contacts/data/phones", contact_cmd)
        self.assertIn("김철수", contact)

        with self.assertRaises(AdbError):
            client.capture_adb_state("emulator-5554", AdbCheckSpec("unknown_kind", {}))
