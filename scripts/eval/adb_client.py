"""Windows 호환 ADB 클라이언트 및 기기 원시 근거 추출기."""

from __future__ import annotations

import base64
from collections.abc import Callable, Mapping
from dataclasses import dataclass
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess

from scripts.eval.models import AdbCheckSpec, load_local_properties

APP_PACKAGE = "com.mystar.agent"
RECEIVER_COMPONENT = f"{APP_PACKAGE}/.eval.EvalCommandReceiver"
ACTION_EVAL_STATUS = f"{APP_PACKAGE}.EVAL_STATUS"
ACTION_EVAL_START = f"{APP_PACKAGE}.EVAL_START"
ACTION_EVAL_STOP = f"{APP_PACKAGE}.EVAL_STOP"

_BROADCAST_DATA_RE = re.compile(r'data="([^"]*)"')
_SAFE_FILENAME_RE = re.compile(r"^[A-Za-z0-9._-]+$")
_DEFAULT_CMD_TIMEOUT_SEC = 30.0


class AdbError(RuntimeError):
    """ADB 명령 실행, 기기 선택 또는 응답 파싱 실패 예외."""


@dataclass(frozen=True)
class EvalStatus:
    """앱 내 `EvalCommandReceiver`의 현재 상태 응답."""

    connected: bool
    running: bool
    last_file: str
    last_status: str


@dataclass(frozen=True)
class EvalStartResponse:
    """`EVAL_START` 브로드캐스트 응답."""

    started: bool
    reason: str = ""


def _resolve_sdk_binary(sdk_dir: str | Path, subdir: str, names: tuple[str, ...]) -> str | None:
    """SDK 하위 디렉터리에서 실행 파일 경로를 찾는다."""
    target_dir = Path(sdk_dir) / subdir
    for candidate_name in names:
        candidate = target_dir / candidate_name
        if candidate.is_file():
            return str(candidate)
    return None


def _resolve_sdk_adb(sdk_dir: str | Path) -> str | None:
    """SDK 루트 경로에서 `platform-tools/adb(.exe)` 실행 파일 경로를 찾는다."""
    return _resolve_sdk_binary(sdk_dir, "platform-tools", ("adb.exe", "adb"))


def _resolve_sdk_emulator(sdk_dir: str | Path) -> str | None:
    """SDK 루트 경로에서 `emulator/emulator(.exe)` 실행 파일 경로를 찾는다."""
    return _resolve_sdk_binary(sdk_dir, "emulator", ("emulator.exe", "emulator"))


def _candidate_sdk_dirs(
    repo_root: Path | None,
    env: Mapping[str, str] | None,
) -> list[Path]:
    """`local.properties` 및 환경변수에서 Android SDK 루트 후보 목록을 수집한다."""
    resolved_env = os.environ if env is None else env
    resolved_root = Path(__file__).resolve().parents[2] if repo_root is None else repo_root

    sdk_candidates: list[Path] = []
    local_props = load_local_properties(resolved_root / "local.properties")
    sdk_dir = local_props.get("sdk.dir", "").strip()
    if sdk_dir:
        sdk_candidates.append(Path(sdk_dir))

    local_appdata = resolved_env.get("LOCALAPPDATA", "").strip()
    if local_appdata:
        sdk_candidates.append(Path(local_appdata) / "Android" / "Sdk")

    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        env_sdk = resolved_env.get(env_key, "").strip()
        if env_sdk:
            sdk_candidates.append(Path(env_sdk))

    return sdk_candidates


def find_adb_path(
    repo_root: Path | None = None,
    env: Mapping[str, str] | None = None,
    which_fn: Callable[[str], str | None] = shutil.which,
) -> str:
    """PATH, `local.properties`, Windows SDK 환경변수 순으로 `adb` 경로를 탐색한다."""
    which_adb = which_fn("adb")
    if which_adb:
        return which_adb

    for sdk_path in _candidate_sdk_dirs(repo_root, env):
        found = _resolve_sdk_adb(sdk_path)
        if found:
            return found

    raise AdbError(
        "adb 실행 파일을 찾을 수 없습니다. PATH, local.properties(sdk.dir), "
        "%LOCALAPPDATA%\\Android\\Sdk 또는 ANDROID_HOME을 확인하세요."
    )


def find_emulator_path(
    repo_root: Path | None = None,
    env: Mapping[str, str] | None = None,
    which_fn: Callable[[str], str | None] = shutil.which,
) -> str:
    """PATH, `local.properties`, Windows SDK 환경변수 순으로 `emulator` 경로를 탐색한다."""
    which_emu = which_fn("emulator")
    if which_emu:
        return which_emu

    for sdk_path in _candidate_sdk_dirs(repo_root, env):
        found = _resolve_sdk_emulator(sdk_path)
        if found:
            return found

    raise AdbError(
        "emulator 실행 파일을 찾을 수 없습니다. PATH, local.properties(sdk.dir), "
        "%LOCALAPPDATA%\\Android\\Sdk 또는 ANDROID_HOME을 확인하세요."
    )


def _require_emulator_serial(serial: str) -> str:
    """실기기 오조작을 막기 위해 `emulator-*` 시리얼만 허용한다."""
    cleaned = serial.strip()
    if not cleaned or not cleaned.startswith("emulator-"):
        raise AdbError(f"에뮬레이터 시리얼(emulator-*)만 허용됩니다: {serial!r}")
    return cleaned


def _parse_emulator_port(serial: str) -> int:
    """`emulator-<port>` 시리얼에서 콘솔 TCP 포트 번호를 추출한다."""
    valid_serial = _require_emulator_serial(serial)
    port_str = valid_serial.split("-", 1)[1]
    if not port_str.isdigit():
        raise AdbError(f"에뮬레이터 포트를 파싱할 수 없습니다: {serial!r}")
    return int(port_str)


def _parse_broadcast_data(output: str) -> dict[str, str]:
    """`am broadcast` 출력의 `data="..."`에서 세미콜론 구분 key=value 쌍을 파싱한다."""
    match = _BROADCAST_DATA_RE.search(output)
    if match is None:
        raise AdbError(f"브로드캐스트 응답에서 data 필드를 찾을 수 없습니다: {output.strip()!r}")

    data_str = match.group(1)
    pairs: dict[str, str] = {}
    for raw_item in data_str.split(";"):
        item = raw_item.strip()
        if not item:
            continue
        if "=" not in item:
            raise AdbError(f"잘못된 브로드캐스트 key=value 항목입니다: {item!r}")
        key, value = item.split("=", 1)
        pairs[key.strip()] = value.strip()
    return pairs


def _extract_stream_voice_call(dumpsys_audio: str) -> str:
    """`dumpsys audio` 출력에서 `STREAM_VOICE_CALL` 섹션만 추출한다."""
    lines = dumpsys_audio.splitlines()
    captured: list[str] = []
    in_section = False

    for line in lines:
        stripped = line.strip()
        if not in_section:
            if "STREAM_VOICE_CALL:" in stripped:
                in_section = True
                captured.append(line)
            continue

        # 다음 스트림 헤더(`- STREAM_...`)나 빈 줄 이후 새 섹션이 시작되면 종료한다.
        if stripped.startswith("- STREAM_") or stripped.startswith("STREAM_"):
            break
        if not stripped:
            break
        captured.append(line)

    return "\n".join(captured).strip() if captured else dumpsys_audio.strip()


def _extract_next_alarm_section(dumpsys_alarm: str) -> str:
    """`dumpsys alarm` 출력에서 예정 알람 시계 정보 블록을 추출한다."""
    lines = dumpsys_alarm.splitlines()
    captured: list[str] = []
    header_indent: int | None = None

    for line in lines:
        stripped = line.strip()
        if header_indent is None:
            if "Next alarm clock information:" in stripped:
                header_indent = len(line) - len(line.lstrip())
                captured.append(line)
            continue

        if not stripped:
            break
        indent = len(line) - len(line.lstrip())
        if indent <= header_indent:
            break
        captured.append(line)

    if captured:
        return "\n".join(captured).strip()

    # 헤더가 생략된 경우에도 알람 시계 관련 줄은 그대로 전달한다.
    fallback = [
        line for line in lines if "AlarmClock" in line or "next alarm" in line.lower()
    ]
    return "\n".join(fallback).strip() if fallback else dumpsys_alarm.strip()


def _format_cmd(cmd: list[str]) -> str:
    """로그 및 리포트 기록용 명령 문자열을 생성한다."""
    return " ".join(shlex.quote(part) for part in cmd)


class AdbClient:
    """에뮬레이터 전용 ADB 제어 및 원시 근거 추출 클라이언트."""

    def __init__(
        self,
        adb_path: str,
        runner: Callable[..., subprocess.CompletedProcess] = subprocess.run,
        *,
        emulator_path: str | None = None,
        popen_fn: Callable[..., subprocess.Popen] = subprocess.Popen,
        avd_home: Path | None = None,
    ) -> None:
        self.adb_path = adb_path
        self._runner = runner
        self.emulator_path = emulator_path
        self._popen_fn = popen_fn
        self._avd_home = avd_home

    def _run_text(
        self,
        args: list[str],
        *,
        timeout: float = _DEFAULT_CMD_TIMEOUT_SEC,
        serial: str | None = None,
    ) -> tuple[list[str], subprocess.CompletedProcess]:
        """텍스트 모드로 ADB 명령을 실행한다. 기기 대상 명령은 반드시 `-s <serial>`을 포함한다."""
        if serial is not None:
            valid_serial = _require_emulator_serial(serial)
            cmd = [self.adb_path, "-s", valid_serial, *args]
        else:
            cmd = [self.adb_path, *args]

        try:
            proc = self._runner(
                cmd,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=timeout,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise AdbError(f"ADB 명령 실행 중 오류가 발생했습니다 ({_format_cmd(cmd)}): {exc}") from exc
        return cmd, proc

    def _run_binary(
        self,
        args: list[str],
        *,
        serial: str,
        timeout: float = _DEFAULT_CMD_TIMEOUT_SEC,
    ) -> tuple[list[str], subprocess.CompletedProcess]:
        """바이너리 모드로 ADB 명령을 실행한다(`exec-out` 전용)."""
        valid_serial = _require_emulator_serial(serial)
        cmd = [self.adb_path, "-s", valid_serial, *args]
        try:
            proc = self._runner(
                cmd,
                capture_output=True,
                text=False,
                timeout=timeout,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise AdbError(f"ADB 바이너리 명령 실행 중 오류가 발생했습니다 ({_format_cmd(cmd)}): {exc}") from exc
        return cmd, proc

    def _send_broadcast(self, serial: str, action: str, extra_args: list[str] | None = None) -> dict[str, str]:
        """`EvalCommandReceiver`로 명시적 브로드캐스트를 보내고 응답 키/값을 반환한다."""
        args = ["shell", "am", "broadcast", "-n", RECEIVER_COMPONENT, "-a", action]
        if extra_args:
            args.extend(extra_args)

        cmd, proc = self._run_text(args, serial=serial)
        stdout = proc.stdout or ""
        stderr = proc.stderr or ""
        if proc.returncode != 0:
            raise AdbError(
                f"브로드캐스트 실패 (code={proc.returncode}, cmd={_format_cmd(cmd)}): "
                f"{stderr.strip() or stdout.strip()}"
            )

        pairs = _parse_broadcast_data(f"{stdout}\n{stderr}")
        if "error" in pairs:
            raise AdbError(f"수신기 오류 응답 ({action}): {pairs['error']}")
        return pairs

    def list_online_devices(self) -> list[str]:
        """`adb devices` 출력에서 `device` 상태인 온라인 시리얼 목록을 반환한다."""
        cmd, proc = self._run_text(["devices"])
        if proc.returncode != 0:
            raise AdbError(
                f"adb devices 실패 (code={proc.returncode}, cmd={_format_cmd(cmd)}): "
                f"{(proc.stderr or '').strip()}"
            )

        devices: list[str] = []
        for raw_line in (proc.stdout or "").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("List of devices") or line.startswith("*"):
                continue
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                devices.append(parts[0])
        return devices

    def is_device_online(self, serial: str) -> bool:
        """지정한 에뮬레이터 시리얼이 `device` 온라인 상태인지 확인한다."""
        try:
            return _require_emulator_serial(serial) in self.list_online_devices()
        except AdbError:
            return False

    def get_avd_name(self, serial: str) -> str | None:
        """실행 중인 에뮬레이터의 AVD 이름을 조회한다. 실패 시 `None`을 반환한다."""
        try:
            _, proc = self._run_text(["emu", "avd", "name"], serial=serial, timeout=10.0)
        except AdbError:
            return None
        if proc.returncode != 0:
            return None
        for raw_line in (proc.stdout or "").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("KO:"):
                return None
            if line == "OK":
                break
            return line
        return None

    def reconnect_offline(self) -> None:
        """오프라인 상태의 ADB transport에 대해 best-effort 재연결을 시도한다."""
        try:
            self._run_text(["reconnect", "offline"], timeout=15.0)
        except AdbError:
            pass

    def restart_adb_server(self) -> None:
        """ADB 서버를 재시작(`kill-server` 후 `start-server`)한다."""
        try:
            self._run_text(["kill-server"], timeout=15.0)
        except AdbError:
            pass
        cmd, proc = self._run_text(["start-server"], timeout=30.0)
        if proc.returncode != 0:
            detail = (proc.stderr or proc.stdout or "").strip()
            raise AdbError(
                f"adb start-server 실패 (code={proc.returncode}, cmd={_format_cmd(cmd)}): {detail}"
            )

    def kill_emulator(self, serial: str) -> None:
        """에뮬레이터 프로세스에 best-effort 종료 요청(`emu kill`)을 보낸다."""
        try:
            self._run_text(["emu", "kill"], serial=serial, timeout=10.0)
        except AdbError:
            pass

    def list_avds(self) -> list[str]:
        """`emulator -list-avds`로 사용 가능한 AVD 이름 목록을 반환한다."""
        if not self.emulator_path:
            raise AdbError("emulator 실행 경로가 설정되지 않았습니다.")
        cmd = [self.emulator_path, "-list-avds"]
        try:
            proc = self._runner(
                cmd,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=15.0,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise AdbError(
                f"AVD 목록 조회 중 오류가 발생했습니다 ({_format_cmd(cmd)}): {exc}"
            ) from exc
        if proc.returncode != 0:
            detail = (proc.stderr or proc.stdout or "").strip()
            raise AdbError(
                f"emulator -list-avds 실패 (code={proc.returncode}, cmd={_format_cmd(cmd)}): {detail}"
            )
        avds: list[str] = []
        for raw_line in (proc.stdout or "").splitlines():
            line = raw_line.strip()
            if not line or line.startswith(("INFO", "WARNING")):
                continue
            avds.append(line)
        return avds

    def _resolve_avd_home(self) -> Path:
        """AVD 설정 디렉터리(`ANDROID_AVD_HOME` → `ANDROID_USER_HOME/avd` → `~/.android/avd`)를 반환한다."""
        if self._avd_home is not None:
            return self._avd_home
        env_avd_home = os.environ.get("ANDROID_AVD_HOME", "").strip()
        if env_avd_home:
            return Path(env_avd_home)
        env_user_home = os.environ.get("ANDROID_USER_HOME", "").strip()
        if env_user_home:
            return Path(env_user_home) / "avd"
        return Path.home() / ".android" / "avd"

    def _resolve_avd_dir(self, avd_name: str) -> Path | None:
        """AVD 이름에 대응하는 `.avd` 디렉터리 경로를 찾는다."""
        avd_home = self._resolve_avd_home()
        ini_path = avd_home / f"{avd_name}.ini"
        if ini_path.is_file():
            try:
                for raw_line in ini_path.read_text(encoding="utf-8", errors="replace").splitlines():
                    line = raw_line.strip()
                    if line.startswith("path="):
                        candidate = Path(line.split("=", 1)[1].strip())
                        if candidate.is_dir():
                            return candidate
            except OSError:
                pass
        direct = avd_home / f"{avd_name}.avd"
        return direct if direct.is_dir() else None

    def disable_quickboot_save_on_exit(self, avd_name: str) -> Path | None:
        """AVD의 `quickbootChoice.ini`에 `saveOnExit = false`를 기록해 종료 시 자동 스냅샷 저장을 끈다."""
        avd_dir = self._resolve_avd_dir(avd_name)
        if avd_dir is None:
            return None
        choice_path = avd_dir / "quickbootChoice.ini"
        target_content = "saveOnExit = false\n"
        try:
            if choice_path.is_file():
                existing = choice_path.read_text(encoding="utf-8", errors="replace")
                lines = existing.splitlines()
                replaced = False
                new_lines: list[str] = []
                for line in lines:
                    if line.strip().lower().startswith("saveonexit"):
                        new_lines.append("saveOnExit = false")
                        replaced = True
                    else:
                        new_lines.append(line)
                if not replaced:
                    new_lines.append("saveOnExit = false")
                updated = "\n".join(new_lines) + "\n"
                if updated != existing:
                    choice_path.write_text(updated, encoding="utf-8")
            else:
                choice_path.write_text(target_content, encoding="utf-8")
        except OSError:
            return None
        return choice_path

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
        """백그라운드에서 지정 AVD와 포트로 경량화 옵션을 적용해 에뮬레이터를 기동한다."""
        if not self.emulator_path:
            raise AdbError("emulator 실행 경로가 설정되지 않았습니다.")
        cleaned_avd = avd_name.strip()
        if not cleaned_avd:
            raise AdbError("avd_name이 비어 있습니다.")
        port = _parse_emulator_port(serial)

        # CLI `-no-snapshot-save` 대신 AVD 설정(quickbootChoice.ini)으로 종료 시 자동 저장을 영구 비활성화한다.
        self.disable_quickboot_save_on_exit(cleaned_avd)

        cmd = [
            self.emulator_path,
            "-avd",
            cleaned_avd,
            "-port",
            str(port),
        ]
        if headless:
            cmd.append("-no-window")
        if no_audio:
            cmd.append("-no-audio")
        if no_boot_anim:
            cmd.append("-no-boot-anim")
        cleaned_gpu = (gpu_mode or "").strip()
        if cleaned_gpu:
            cmd.extend(["-gpu", cleaned_gpu])
        cleaned_snapshot = (snapshot_name or "").strip()
        if cleaned_snapshot and cleaned_snapshot.lower() != "none":
            cmd.extend(["-snapshot", cleaned_snapshot])

        try:
            self._popen_fn(
                cmd,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        except OSError as exc:
            raise AdbError(f"에뮬레이터 실행 실패 ({_format_cmd(cmd)}): {exc}") from exc

    def disable_animations(self, serial: str) -> None:
        """기기 내 시스템 애니메이션 배율을 모두 0으로 설정해 리소스 부하를 줄인다."""
        cmd, proc = self._run_text(
            [
                "shell",
                "settings put global window_animation_scale 0 && "
                "settings put global transition_animation_scale 0 && "
                "settings put global animator_duration_scale 0",
            ],
            serial=serial,
        )
        self._ensure_shell_ok(cmd, proc)

    def is_boot_completed(self, serial: str) -> bool:
        """에뮬레이터의 `sys.boot_completed` 프로퍼티가 `"1"`인지 확인한다."""
        try:
            _, proc = self._run_text(
                ["shell", "getprop", "sys.boot_completed"],
                serial=serial,
                timeout=10.0,
            )
        except AdbError:
            return False
        return proc.returncode == 0 and (proc.stdout or "").strip() == "1"

    def resolve_emulator_serial(self, requested_serial: str | None) -> str:
        """온라인 상태의 단일 `emulator-*` 시리얼을 검증 및 선택한다."""
        if requested_serial is not None:
            valid_serial = _require_emulator_serial(requested_serial)
            online = self.list_online_devices()
            if valid_serial not in online:
                raise AdbError(f"요청한 에뮬레이터가 온라인 상태가 아닙니다: {valid_serial}")
            return valid_serial

        emulators = [s for s in self.list_online_devices() if s.startswith("emulator-")]
        if not emulators:
            raise AdbError("온라인 상태의 Android 에뮬레이터(emulator-*)를 찾을 수 없습니다.")
        if len(emulators) > 1:
            raise AdbError(
                f"온라인 에뮬레이터가 여러 개입니다({', '.join(emulators)}). --serial로 지정하세요."
            )
        return emulators[0]

    def load_snapshot(self, serial: str, snapshot_name: str, timeout_sec: float = 60.0) -> None:
        """에뮬레이터 스냅샷을 복원하며 exit code 0이라도 `KO:` 출력이 있으면 예외를 발생시킨다."""
        snapshot = snapshot_name.strip()
        if not snapshot:
            raise AdbError("snapshot_name이 비어 있습니다.")

        cmd, proc = self._run_text(
            ["emu", "avd", "snapshot", "load", snapshot],
            timeout=timeout_sec,
            serial=serial,
        )
        combined_lines = (proc.stdout or "").splitlines() + (proc.stderr or "").splitlines()
        ko_lines = [line.strip() for line in combined_lines if line.lstrip().startswith("KO:")]
        if proc.returncode != 0 or ko_lines:
            detail = "; ".join(ko_lines) if ko_lines else (proc.stderr or proc.stdout or "").strip()
            raise AdbError(
                f"스냅샷 로드 실패 ({snapshot}, code={proc.returncode}, cmd={_format_cmd(cmd)}): {detail}"
            )

    def get_status(self, serial: str) -> EvalStatus:
        """앱 내 `EvalCommandReceiver`의 현재 평가 실행 상태를 조회한다."""
        pairs = self._send_broadcast(serial, ACTION_EVAL_STATUS)
        missing = [key for key in ("connected", "running") if key not in pairs]
        if missing:
            raise AdbError(
                f"EVAL_STATUS 응답에 필수 필드가 없습니다({', '.join(missing)}): {pairs}"
            )
        return EvalStatus(
            connected=pairs["connected"].lower() == "true",
            running=pairs["running"].lower() == "true",
            last_file=pairs.get("last_file", ""),
            last_status=pairs.get("last_status", ""),
        )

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
        """한글 goal을 Base64 인코딩해 `EVAL_START` 브로드캐스트로 평가 실행을 시작한다."""
        goal_b64 = base64.b64encode(goal.encode("utf-8")).decode("ascii")
        extra_args = [
            "--es", "goal_b64", goal_b64,
            "--ei", "task_index", str(task_index),
            "--ei", "attempt", str(attempt),
            "--es", "tree_mode", tree_mode.strip().upper(),
            "--es", "history_mode", history_mode.strip().upper(),
            "--ei", "max_rounds", str(max_rounds),
        ]
        pairs = self._send_broadcast(serial, ACTION_EVAL_START, extra_args=extra_args)
        if "started" not in pairs:
            raise AdbError(f"EVAL_START 응답에 started 필드가 없습니다: {pairs}")
        return EvalStartResponse(
            started=pairs["started"].lower() == "true",
            reason=pairs.get("reason", ""),
        )

    def stop_eval(self, serial: str) -> bool:
        """실행 중인 평가 작업을 중단하도록 `EVAL_STOP` 브로드캐스트를 전송한다."""
        pairs = self._send_broadcast(serial, ACTION_EVAL_STOP)
        if "stopped" not in pairs:
            raise AdbError(f"EVAL_STOP 응답에 stopped 필드가 없습니다: {pairs}")
        return pairs["stopped"].lower() == "true"

    def pull_eval_json(self, serial: str, filename: str) -> bytes:
        """`run-as` + 바이너리 `exec-out`으로 앱 내부 평가 로그 JSON 바이트를 읽어온다."""
        if (
            not _SAFE_FILENAME_RE.fullmatch(filename)
            or filename in (".", "..")
            or ".." in filename
        ):
            raise AdbError(f"유효하지 않은 eval JSON 파일명입니다: {filename!r}")

        cmd, proc = self._run_binary(
            ["exec-out", "run-as", APP_PACKAGE, "cat", f"files/eval/{filename}"],
            serial=serial,
        )
        stdout_bytes = proc.stdout if isinstance(proc.stdout, (bytes, bytearray)) else b""
        stderr_raw = proc.stderr if isinstance(proc.stderr, (bytes, bytearray)) else b""
        if proc.returncode != 0 or not stdout_bytes:
            stderr_msg = stderr_raw.decode("utf-8", errors="replace").strip()
            raise AdbError(
                f"eval JSON 추출 실패 ({filename}, code={proc.returncode}, cmd={_format_cmd(cmd)}): "
                f"{stderr_msg or '빈 출력'}"
            )
        return bytes(stdout_bytes)

    def capture_adb_state(self, serial: str, adb_check: AdbCheckSpec) -> tuple[str, str]:
        """결정론적 판정 없이 심판 LLM에 넘길 기기 원시 상태 텍스트만 추출한다."""
        kind = adb_check.kind
        if kind == "voice_volume_max":
            cmd, proc = self._run_text(["shell", "dumpsys", "audio"], serial=serial)
            self._ensure_shell_ok(cmd, proc)
            return _format_cmd(cmd), _extract_stream_voice_call(proc.stdout or "")

        if kind == "next_alarm_tomorrow":
            date_cmd, date_proc = self._run_text(["shell", "date"], serial=serial)
            self._ensure_shell_ok(date_cmd, date_proc)
            alarm_cmd, alarm_proc = self._run_text(["shell", "dumpsys", "alarm"], serial=serial)
            self._ensure_shell_ok(alarm_cmd, alarm_proc)
            combined_cmd = f"{_format_cmd(date_cmd)} && {_format_cmd(alarm_cmd)}"
            raw_text = (
                f"[date]\n{(date_proc.stdout or '').strip()}\n\n"
                f"[dumpsys alarm]\n{_extract_next_alarm_section(alarm_proc.stdout or '')}"
            )
            return combined_cmd, raw_text

        if kind == "font_scale_gt":
            cmd, proc = self._run_text(
                ["shell", "settings", "get", "system", "font_scale"],
                serial=serial,
            )
            self._ensure_shell_ok(cmd, proc)
            return _format_cmd(cmd), (proc.stdout or "").strip()

        if kind == "contact_exists":
            cmd, proc = self._run_text(
                [
                    "shell",
                    "content",
                    "query",
                    "--uri",
                    "content://com.android.contacts/data/phones",
                    "--projection",
                    "display_name:data1",
                ],
                serial=serial,
            )
            self._ensure_shell_ok(cmd, proc)
            return _format_cmd(cmd), (proc.stdout or "").strip()

        raise AdbError(f"지원하지 않는 adb_check kind입니다: {kind!r}")

    @staticmethod
    def _ensure_shell_ok(cmd: list[str], proc: subprocess.CompletedProcess) -> None:
        """ADB shell 명령의 종료 코드가 0인지 확인한다."""
        if proc.returncode != 0:
            detail = (proc.stderr or proc.stdout or "").strip()
            raise AdbError(
                f"ADB shell 명령 실패 (code={proc.returncode}, cmd={_format_cmd(cmd)}): {detail}"
            )
