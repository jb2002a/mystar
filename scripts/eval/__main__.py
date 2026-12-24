"""`python -m scripts.eval` 패키지 실행 진입점."""

from __future__ import annotations

from scripts.eval.cli import main

if __name__ == "__main__":
    raise SystemExit(main())
