# .agent Directory Guide

바이브 코딩(Vibe Coding)을 위한 에이전트 전용 작업 및 컨텍스트 관리 공간입니다.
(모듈 지도 및 명령 요약은 저장소 루트 [STRUCTURE.md](../STRUCTURE.md)를, 프로젝트 규칙 원본은 [AGENTS.md](../AGENTS.md)를 참조합니다.)

## 폴더 구조
- `architecture.md`: 인증·Zanzibar 권한, 서버/IO/청크/GUI 스레드 경계, 14도메인 32-마이그레이션 스키마, 14개 독립 Fabric JAR 경계
- `invariants.md`: 경제·인벤토리·슈트·소셜·구역·전투·저장소·연구·퀘스트·권한·운영·디스코드 전 영역 **60개 `INV-*` 불변조건** 및 추적표
- `testing.md`: Definition of Done(`clean test build assembleModules verifyModuleJars runGameTest`, 32-SQL 드라이런, `SUIT_TEST_DB_*` 격리)과 필수 동시성·Mixin·`sgui` 검증 기준
- `specs/`: 기능 기획서 및 아키텍처 스펙 명세서 (`system_design_v2.md`, `infra_fabric_optimization.md`, `gun_physics_v2_spec.md`, `design_language_spec.md`, `command_system_v2_spec.md`, `factory_logic_spec.md`, `zanzibar_ops_events_discord_spec.md`, `modular_jar_architecture_spec.md`, `expansion_systems_spec.md` 등)
- `plans/`: 활성 로드맵(`roadmap.md`) 및 진행 중·착수 예정 구현 계획서만 유지
- `memory/`: 현재 프로젝트 활성 상태(`context.md`)와 ADR 인덱스·활성 결정(`decisions.md`, `ADR-001 ~ ADR-024`)
- `history/`: 완료된 Phase 누적 이력(`phases.md`), 완료/보관 계획서(`plans/`), 구 ADR 전문(`decisions_archive.md`)
- `git/`: 브랜치, 동기화, 커밋, 릴리스 및 에이전트 Git 안전 규칙(`workflow.md`)
- `templates/`: 새로운 스펙 또는 작업 계획을 생성할 때 복사해 사용할 템플릿
- `audit/`: 규칙 → 구현 → SQL/Mixin 경계 → 테스트 정합성 감사 기준선 및 전수 해결 이력
  - `2026-12-07-stack-hardening-redteam-audit.md` (`ADR-024` Red-Team 15/15 + Ponytail 5/5 해결 및 클린 DoD)
  - `2026-12-06-full-codebase-audit.md` (12모듈 스웜 재감사 `#1~#20` 해결)
  - `2026-12-05-full-codebase-audit.md` (12모듈 전수 감사 `AUD-01~69` 해결)
  - `2026-12-03-full-codebase-audit.md` (5모듈 전수 감사 57/57 해결)
  - `2026-09-06-bazaar-rules-vs-code.md` (초기 바자 감사 기준선)

## 에이전트 행동 수칙

프로젝트 규칙의 유일한 원본은 저장소 루트 [AGENTS.md](../AGENTS.md)입니다. 이 디렉토리는 해당 규칙의 세부 설계·계획·증거를 담으며 별도 규칙 원본이 아닙니다.

1. 새로운 기능을 시작할 때 `STRUCTURE.md`, `memory/context.md`, `plans/roadmap.md`, `architecture.md`를 먼저 읽어 문맥을 파악합니다. (과거 이력이 필요할 때만 `history/`를 조회합니다.)
2. 경제·슈트·구역·전투·권한·Mixin 작업은 `invariants.md`와 `testing.md` 및 최신 `audit/` 기록을 추가로 읽고 요구사항-구현-테스트 추적을 남깁니다.
3. Git 작업 전 `git/workflow.md`를 읽고 현재 브랜치, 작업 트리 및 원격 최신 상태를 확인합니다.
4. Phase나 계획서 작업이 완료되면 상세 이력은 `history/phases.md`에 누적하고 완료 계획서는 `history/plans/`로 이관해 `memory/context.md`·`plans/roadmap.md`를 간결하게 유지합니다.
