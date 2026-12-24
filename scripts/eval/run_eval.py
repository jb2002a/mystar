"""단독 스크립트 실행(`python scripts/eval/run_eval.py`)용 평가 CLI 래퍼."""

from __future__ import annotations

from pathlib import Path
import sys

# 스크립트 직접 실행 시에도 `scripts.eval.*` 절대 임포트가 동작하도록 저장소 루트를 추가한다.
_REPO_ROOT = str(Path(__file__).resolve().parents[2])
if _REPO_ROOT not in sys.path:
    sys.path.insert(0, _REPO_ROOT)

from scripts.eval.cli import main

if __name__ == "__main__":
    raise SystemExit(main())
