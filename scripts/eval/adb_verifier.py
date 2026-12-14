"""Deterministic ADB post-state verifiers for device-state scenarios."""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any, Optional

from .config import AdbCheckSpec


@dataclass(frozen=True)
class AdbVerifyResult:
    passed: bool
    detail: str
    skipped: bool = False


_VOLUME_RE = re.compile(r"volume is (\d+) in range \[(\d+)\.\.(\d+)\]")
_DUMPSYS_MAX_RE = re.compile(r"Max:\s*(\d+)")
_DUMPSYS_CUR_RE = re.compile(r"streamVolume:\s*(\d+)")
_CONTACT_NAME_RE = re.compile(r"display_name=([^,\r\n]*)")
_CONTACT_PHONE_RE = re.compile(r"data1=([^,\r\n]*)")
_ALARM_ISO_RE = re.compile(r"(\d{4}-\d{2}-\d{2})\s+(\d{2}):(\d{2})")
_ALARM_EPOCH_MS_RE = re.compile(r"(?:triggerTime|origWhen)\s*[=:]?\s*(\d{12,14})")


def verify_adb_state(
    check: AdbCheckSpec,
    adb_state: Optional[dict[str, Any]],
) -> AdbVerifyResult:
    if not adb_state:
        return AdbVerifyResult(
            passed=False,
            detail="adb_state가 JSON에 없습니다 (run_eval.ps1 최신 버전으로 재수집 필요).",
            skipped=True,
        )
    if adb_state.get("error"):
        return AdbVerifyResult(
            passed=False,
            detail=f"ADB 후상태 수집 중 오류: {adb_state['error']}",
        )

    if check.kind == "voice_volume_max":
        return _verify_voice_volume_max(adb_state)
    if check.kind == "font_scale_gt":
        return _verify_font_scale_gt(adb_state, check.baseline)
    if check.kind == "contact_exists":
        return _verify_contact_exists(
            adb_state,
            expected_name=check.expected_name or "",
            expected_digits=check.expected_phone_digits or "",
        )
    if check.kind == "next_alarm_tomorrow":
        return _verify_next_alarm_tomorrow(
            adb_state,
            target_hour=check.target_hour,
            target_minute=check.target_minute,
        )
    return AdbVerifyResult(passed=False, detail=f"알 수 없는 ADB 검증 유형: {check.kind}")


def _verify_voice_volume_max(adb_state: dict[str, Any]) -> AdbVerifyResult:
    raw = str(adb_state.get("voice_volume_raw") or "")
    m = _VOLUME_RE.search(raw)
    if m:
        cur, _min_v, max_v = int(m.group(1)), int(m.group(2)), int(m.group(3))
        passed = cur == max_v
        return AdbVerifyResult(
            passed=passed,
            detail=f"통화 볼륨 {cur}/{max_v} ({'최대 도달' if passed else '최대 미달'})",
        )

    audio_raw = str(adb_state.get("dumpsys_audio_voice_call") or "")
    m_max = _DUMPSYS_MAX_RE.search(audio_raw)
    m_cur = _DUMPSYS_CUR_RE.search(audio_raw)
    if m_max and m_cur:
        cur, max_v = int(m_cur.group(1)), int(m_max.group(1))
        passed = cur == max_v
        return AdbVerifyResult(
            passed=passed,
            detail=f"통화 볼륨(dumpsys) {cur}/{max_v} ({'최대 도달' if passed else '최대 미달'})",
        )

    return AdbVerifyResult(passed=False, detail=f"통화 볼륨 파싱 실패: {raw!r}")


def _verify_font_scale_gt(adb_state: dict[str, Any], baseline: float) -> AdbVerifyResult:
    raw = str(adb_state.get("font_scale_raw") or "").strip()
    try:
        val = float(raw)
    except ValueError:
        return AdbVerifyResult(passed=False, detail=f"font_scale 파싱 실패: {raw!r}")
    passed = val > baseline
    return AdbVerifyResult(
        passed=passed,
        detail=f"font_scale={val} (기준 {baseline} {'초과' if passed else '이하'})",
    )


def _normalize_digits(phone: str) -> str:
    return re.sub(r"\D", "", phone)


def _phone_matches(actual_raw: str, expected_digits: str) -> bool:
    actual = _normalize_digits(actual_raw)
    expected = _normalize_digits(expected_digits)
    if not actual or not expected:
        return False
    if actual == expected:
        return True
    # Accept Korean E.164 format (+82 10-1234-5678 -> 821012345678)
    if expected.startswith("0") and actual == f"82{expected[1:]}":
        return True
    return False


def _verify_contact_exists(
    adb_state: dict[str, Any],
    expected_name: str,
    expected_digits: str,
) -> AdbVerifyResult:
    raw = str(adb_state.get("contacts_phones_raw") or "").strip()
    if not raw or "No result found" in raw:
        return AdbVerifyResult(passed=False, detail="연락처 DB에 저장된 번호가 없습니다.")

    matched_rows: list[str] = []
    for line in raw.splitlines():
        stripped = line.strip()
        if not stripped.startswith("Row:"):
            continue
        m_name = _CONTACT_NAME_RE.search(stripped)
        m_phone = _CONTACT_PHONE_RE.search(stripped)
        if not m_name or not m_phone:
            continue
        name = m_name.group(1).strip()
        phone = m_phone.group(1).strip()
        if name == expected_name and _phone_matches(phone, expected_digits):
            matched_rows.append(f"{name} ({phone})")

    if matched_rows:
        return AdbVerifyResult(
            passed=True,
            detail=f"연락처 일치 확인: {', '.join(matched_rows)}",
        )
    return AdbVerifyResult(
        passed=False,
        detail=f"일치 연락처 없음 (기대: {expected_name} / {expected_digits})",
    )


def _parse_device_time(raw: str) -> Optional[datetime]:
    raw = raw.strip()
    if not raw:
        return None
    for fmt in (
        "%Y-%m-%dT%H:%M:%S%z",
        "%Y-%m-%d %H:%M:%S %z",
        "%Y-%m-%dT%H:%M:%S",
        "%Y-%m-%d %H:%M:%S",
    ):
        try:
            dt = datetime.strptime(raw, fmt)
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone(timedelta(hours=9)))
            return dt
        except ValueError:
            continue
    return None


def _verify_next_alarm_tomorrow(
    adb_state: dict[str, Any],
    target_hour: int,
    target_minute: int,
) -> AdbVerifyResult:
    dev_dt = _parse_device_time(str(adb_state.get("device_time") or ""))
    if dev_dt is None:
        return AdbVerifyResult(
            passed=False,
            detail=f"device_time 파싱 실패: {adb_state.get('device_time')!r}",
        )

    tomorrow = (dev_dt + timedelta(days=1)).date()
    target_date_str = tomorrow.strftime("%Y-%m-%d")
    combined = "\n".join(
        [
            str(adb_state.get("next_alarm_raw") or ""),
            str(adb_state.get("deskclock_alarms_raw") or ""),
        ]
    )

    # 1) Formatted timestamp (e.g. "time:2026-12-16 07:30:00.000")
    for m in _ALARM_ISO_RE.finditer(combined):
        date_s, hh, mm = m.group(1), int(m.group(2)), int(m.group(3))
        if date_s == target_date_str and hh == target_hour and mm == target_minute:
            return AdbVerifyResult(
                passed=True,
                detail=f"알람 일치 확인: {date_s} {hh:02d}:{mm:02d}",
            )

    # 2) Epoch milliseconds (e.g. "triggerTime=1797373800000" or "origWhen 1797373800000")
    for m in _ALARM_EPOCH_MS_RE.finditer(combined):
        epoch_ms = int(m.group(1))
        try:
            alarm_dt = datetime.fromtimestamp(epoch_ms / 1000.0, tz=dev_dt.tzinfo)
        except (OverflowError, OSError, ValueError):
            continue
        if (
            alarm_dt.date() == tomorrow
            and alarm_dt.hour == target_hour
            and alarm_dt.minute == target_minute
        ):
            return AdbVerifyResult(
                passed=True,
                detail=f"알람(epoch) 일치 확인: {alarm_dt.strftime('%Y-%m-%d %H:%M')}",
            )

    return AdbVerifyResult(
        passed=False,
        detail=(
            f"내일({target_date_str}) {target_hour:02d}:{target_minute:02d} 알람 미발견 "
            f"(next_alarm_raw 확인 필요)"
        ),
    )
