# .agent Directory Guide

바이브 코딩(Vibe Coding)을 위한 에이전트 전용 작업 및 컨텍스트 관리 공간입니다.

## 폴더 구조
- `architecture.md`: 인증 신뢰 경계, 서버/IO 스레드 경계, DB 트랜잭션 경계
- `invariants.md`: 경제·인벤토리·주문·정산·슈트 구현에서 보존해야 하는 불변조건
- `testing.md`: Definition of Done과 필수 정상/실패/동시성 검증
- `specs/`: 기능 기획서 및 스펙 명세서
- `plans/`: 활성 로드맵(`roadmap.md`) 및 진행 중·착수 예정 구현 계획서만 유지
- `memory/`: 현재 프로젝트 활성 상태(`context.md`)와 ADR 인덱스·최근 결정(`decisions.md`)
- `history/`: 완료된 Phase 누적 이력(`phases.md`), 완료/보관 계획서(`plans/`), 구 ADR 전문(`decisions_archive.md`)
- `git/`: 브랜치, 동기화, 커밋, 릴리스 및 에이전트 Git 안전 규칙
- `templates/`: 새로운 스펙 또는 작업 계획을 생성할 때 복사해 사용할 템플릿
- `audit/`: 규칙 → 구현 → SQL 경계 → 테스트 정합성 감사 기준선 및 해결 이력

## 에이전트 행동 수칙

프로젝트 규칙의 유일한 원본은 저장소 루트 `AGENTS.md`입니다. 이 디렉토리는 해당 규칙의 세부 설계·계획·증거를 담으며 별도 규칙 원본이 아닙니다.

1. 새로운 기능을 시작할 때 `memory/context.md`, `plans/roadmap.md`, `architecture.md`를 먼저 읽어 문맥을 파악합니다. (과거 이력이 필요할 때만 `history/`를 조회합니다.)
2. 경제·슈트 상태 전이 작업은 `invariants.md`와 `testing.md`를 추가로 읽고 요구사항-구현-테스트 추적을 남깁니다.
3. Git 작업 전 `git/workflow.md`를 읽고 현재 브랜치, 작업 트리 및 원격 최신 상태를 확인합니다.
4. Phase나 계획서 작업이 완료되면 상세 이력은 `history/phases.md`에 누적하고 완료 계획서는 `history/plans/`로 이관해 `memory/context.md`·`plans/roadmap.md`를 간결하게 유지합니다.

