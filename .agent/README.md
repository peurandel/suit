# .agent Directory Guide

바이브 코딩(Vibe Coding)을 위한 에이전트 전용 작업 및 컨텍스트 관리 공간입니다.

## 폴더 구조
- `architecture.md`: 인증 신뢰 경계, 서버/IO 스레드 경계, DB 트랜잭션 경계
- `invariants.md`: 경제·인벤토리·주문·정산 구현에서 보존해야 하는 불변조건
- `testing.md`: Definition of Done과 필수 정상/실패/동시성 검증
- `specs/`: 새로운 기능 기획서 및 스펙 명세서
- `plans/`: 작업 로드맵 및 단계별 구현 체크리스트
- `memory/`: 현재 프로젝트 구현 상태(`context.md`)와 주요 아키텍처 결정 기록(`decisions.md`)
- `git/`: 브랜치, 동기화, 커밋, 릴리스 및 에이전트 Git 안전 규칙
- `templates/`: 새로운 스펙 또는 작업 계획을 생성할 때 복사해 사용할 템플릿
- `audit/`: 규칙 → 구현 → SQL 경계 → 테스트 정합성 감사와 후속 갭

## 에이전트 행동 수칙

프로젝트 규칙의 유일한 원본은 저장소 루트 `AGENTS.md`입니다. 이 디렉토리는 해당 규칙의 세부 설계·계획·증거를 담으며 별도 규칙 원본이 아닙니다.

1. 새로운 기능을 시작할 때 `memory/context.md`, `plans/roadmap.md`, `architecture.md`를 먼저 읽어 문맥을 파악합니다.
2. 경제 관련 작업은 `invariants.md`와 `testing.md`를 추가로 읽고 요구사항-구현-테스트 추적을 남깁니다.
3. Git 작업 전 `git/workflow.md`를 읽고 현재 브랜치, 작업 트리 및 원격 최신 상태를 확인합니다.
4. 기능 구현 후 변경점과 완료된 태스크를 각각 `memory/context.md`와 `plans/roadmap.md`에 업데이트합니다.

