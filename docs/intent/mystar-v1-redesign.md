# Statement of Intent: MyStar Agent V1 Redesign

- **Date**: 2026-12-17
- **Status**: Confirmed

## Confirmed Intent

- **Outcome**: 기존 MyStar Agent Android 앱(`:app`)의 바이브코딩 블랙박스 코드를 걷어내고, 기존 핵심 기능 전체(텍스트 UI 트리·ReAct 루프·음성 STT/TTS·HITL 오버레이·디버그 오버레이·LangSmith·분리된 Eval/어블레이션)를 본인이 100% 이해하고 설명할 수 있는 깔끔한 모듈 구조로 재설계·재작성(V1)한다.
- **User**: AI 에이전트 엔지니어링 포지션 포트폴리오를 리뷰·면접할 평가자, 그리고 이후 시나리오 평가 점수를 실서비스 수준까지 반복 개선할 본인(개발자).
- **Why now**: 현재 코드는 1,070줄짜리 God Class(`AgentAccessibilityService`)·전역 싱글톤·프로덕션/평가 강결합으로 블랙박스화되어 있어, 에이전트 성능(`pass@1`) 개선 실험과 면접 설명이 모두 어려운 상태이기 때문.
- **Success**:
  1. 불필요한 프레임워크 없이 모든 컴포넌트의 존재 이유를 설명할 수 있는 명확한 책임 분리.
  2. 기존 `scripts/eval/` AVD 자동 평가 파이프라인을 수정 없이 그대로 돌려 V1 베이스라인 재현 및 정상 동작 확인.
- **Constraint**:
  - AI 에이전트 엔지니어링 관점의 명확성이 최우선이며, 안드로이드 스택은 과한 프레임워크(Hilt/Room 등) 없이 기존 경량 스택 + 명시적 생성자 주입으로 유지.
  - 기존 `local.properties` 설정, ADB `EVAL_START/STOP/STATUS` 계약, JSON 로그 포맷은 하위 호환 유지.
  - 구현체가 1개뿐인 컴포넌트는 인터페이스로 추상화하지 않고 구체 클래스를 직접 사용한다 (구현체가 2개 이상 생기거나 단위 테스트용 대역이 필요해지는 시점에 분리).
- **Out of Scope (V1 제외 / V2+ 이월)**:
  - 핵심 에이전트 로직(ReAct 루프·UI 트리 직렬화·도구·HITL 파서)의 JVM 단위 테스트 구축
  - `WebSearchClient`(Brave Search) 복구
  - 비전/스크린샷(VLM) 입력 추가
  - 새 도구 추가
  - 런타임 설정 UI 구축
  - 본격적인 `pass@1` 점수 끌어올리기 프롬프트/전략 튜닝 (V1 완료 후 V2+에서 진행)
  - `scripts/eval/` 및 `docs/evaluation/` 재작성
