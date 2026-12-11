# 구현 계획서: 모선 의회 입법·집행 엔진 및 행성 궤도 보안·속죄·대격변 체계 (`ADR-024` / `:suit-planets`)

> **상태**: Approved & In Implementation (`feature/adr-024-council-planets-security`, `2026-12-11`)  
> **기반 스펙**: [orbital_security_and_cataclysm_spec.md](../specs/orbital_security_and_cataclysm_spec.md) (`ADR-024`), [architecture.md](../architecture.md), [invariants.md](../invariants.md), [STRUCTURE.md](../../STRUCTURE.md)

---

## 1. 목표 및 핵심 설계 원칙

본 계획은 `ADR-024`(모선 궤도 보안 등급 · 개인 보안 등급 · 4대 속죄 트랙 · 조직적 길드 연좌 · 대격변 사전 공작)를 **하드코딩 0건 · 무조건적 고정 스케줄 0건**의 데이터 주도형 거버넌스 아키텍처로 구현하기 위한 기술 청사진입니다.

1. **15번째 독립 Feature JAR `:suit-planets` 신설 (기존 18모듈 카탈로그 준수)**:
   - `:suit-mothership`은 **모선 의회 입법·집행 엔진**과 모선 항행(`MOVE_MOTHERSHIP`)을 소유합니다.
   - 신규 `:suit-planets`는 **행성 레지스트리·동적 보안 등급, 개인 보안 등급 & 4대 속죄 트랙, 안전핀·범죄·공범·조직적 길드 연좌 판정, 대격변 조건·공작 상태 머신**을 소유합니다.
   - `:suit-core`에 얇은 SPI 포트(`PlanetarySecurityPolicyPort`, `SecurityCrimeReportPort`, `CouncilDecreeExecutionPort`, `CouncilOpsReviewPort`, `OrbitalEnforcementPort`, `GuildMembershipHistoryPort`, `CataclysmOpsPort`)를 배치해 순환 의존성 없이 15모듈 DAG를 유지하고, `:suit-planets` 미설치(CBT~시즌 1) 시 기존 단순 규칙으로 무결점 폴백합니다(`INV-MOD-001`, `ADR-020`).
2. **행성 보안 등급 & 모선 이동의 비하드코딩 (Council + Auto-`1.0`)**:
   - 모든 행성(차원, 자원 티어, 기본 보안 등급, 의회 조정 허용 상·하한, 궤도 분리 고도/차원, 워프 좌표)은 PostgreSQL `planet_registry` 테이블로 관리합니다.
   - 모선은 고정 스케줄이 아닌 **의회 `MOVE_MOTHERSHIP` 안건 가결**에 의해서만 이동(`VesselService.executeWarp`)하며, 모선이 현재 정박 중인 행성은 자동으로 보안 등급 `1.0` (`1000 milli`)로 승격되고 직전 행성은 의회가 지정한 `base_security_milli`로 환원됩니다. 모선 내부는 위치와 무관하게 **상시 `1.0`**으로 고정됩니다.
3. **의회 안건 집행 경계 이원화 (`AUTO_ENACT` vs `OPS_MANUAL_REVIEW`)**:
   - **자동 집행 (`OPEN -> PASSED -> ENACTED`)**: `MOVE_MOTHERSHIP`, `SET_PLANET_SECURITY`, `AMNESTY_DEAL`, `APPOINT_ROLE`, `TREASURY_EVENT` *(운영자는 Layer-1 긴급 거부권 `/ops council veto` 유지)*.
   - **운영자 알림 + 수동 검토/반영 (`OPEN -> PASSED -> AWAITING_OPS_REVIEW -> ENACTED | VETOED`)**: **`AMEND_SECURITY_LAW`**(고보안 기준선, 지연 곡선, 저보안 `WAR` 예외, 출입금지 단위, 벌금 체증 곡선, 입대 한계/할당량, 표준 배상표 등 구조적 보안 법률·파라미터 개정)는 절대 자동 반영되지 않으며, 가결 시 `AWAITING_OPS_REVIEW` 상태로 대기하며 인게임 운영자(`/ops council pending`) 및 Discord 운영 알림 채널(`:suit-discord` Outbox)로 통지되고, `staff_admin`이 2단계 확인(`/ops confirm`)을 거쳐 원안/수정안 반영 또는 거부합니다.
   - **우회 봉쇄**: `planets.law.*` 보안 법률 파라미터는 `system_parameters`에 `access_tier = 'DEV_DEBUG'`(`category = 'SECURITY_LAW'`)로 시딩하여 `council_member` 1인이 `/ops config set`으로 투표 없이 우회 수정하는 경로를 차단합니다.
4. **고정 캘린더 없는 조건 충족 + 운영자 선언형 대격변**:
   - 대격변은 날짜/주기 스케줄을 일절 갖지 않습니다. 유저·반군이 DB에 정의된 조건(`ResearchGate` 연구 노드, 반군 작전 준비·에스크로)을 자율 달성하면 `PEACETIME -> ELIGIBLE`로 전이하고 운영진에게 통지합니다.
   - 실제 개시(`ELIGIBLE -> CATACLYSM_PREP -> CATACLYSM_ACTIVE`)는 **반드시 서버 운영자(`staff_admin`)의 명시적 개입**(`/ops cataclysm declare` + `/ops confirm`)으로만 발동됩니다.
5. **정수 밀리 단위(`milli`) 정밀도 & 20 TPS 무잠금 스냅샷**:
   - 보안 등급(`[-1000, +1000]`)과 개인 보안 등급(`[-20000, +5000]`)은 PostgreSQL `INTEGER` 밀리 단위로 영속화하고, 서버 스레드 판정은 `AtomicReference` 무잠금 스냅샷(`0 DB I/O`, `INV-THR-001`)으로 수행합니다.

---

## 2. 전역 락 DAG (`INV-MOD-003`, `INV-CNC-002`)

```text
1. users (FOR NO KEY UPDATE, canonical UUID 오름차순)
2. mothership_treasury (FOR UPDATE, 'MAIN')
3. guilds (FOR UPDATE, canonical UUID 오름차순)
4. vessels (FOR UPDATE) / zones (FOR UPDATE)
5. mothership_council_proposals (FOR UPDATE)
6. mothership_state (FOR UPDATE, 'MAIN')
7. planet_registry (FOR UPDATE, canonical planet_key 오름차순)
8. system_parameters (FOR UPDATE, canonical param_key 오름차순)
9. player_security_standings (FOR UPDATE, canonical user_uuid 오름차순)
10. security_enlistments / security_amnesty_deals / security_guild_attack_incidents (FOR UPDATE)
11. cataclysm_campaigns (FOR UPDATE) -> cataclysm_sabotage_nodes (FOR UPDATE)
12. authz_relation_tuples (FOR UPDATE) -> Append-only Ledgers / discord_outbox (INSERT)
```

---

## 3. 모듈별 구현 범위

- **Layer 1 (`:suit-core`)**: `OrbitalSecuritySpi.kt` (7대 SPI + 모델), `SuitEventBus.kt` (비동기 이벤트 3종), `DynamicParameterRegistry.updateParametersBatchInConnection(...)`.
- **Layer 2 (`:suit-social`)**: `V4__guild_membership_history.sql` (+ 롤백), `SocialGuildService` 탈퇴/추방/해산 이력 기록, `GuildMembershipHistoryPort` 등록.
- **Layer 3 (`:suit-mothership`)**: `V4__council_legislation_execution_and_ops_review.sql` (+ 롤백), `mothership_state`, `MothershipService` 타입별 발의·`AUTO_ENACT`/`OPS_MANUAL_REVIEW` 분기·`MOVE_MOTHERSHIP` 워프·`CouncilOpsReviewPort`, `/hub council` 확장.
- **Layer 4 (`:suit-planets` — 신규 15번째 독립 JAR)**: `V1` (10종 테이블 + `planets.*` 파라미터 시드, 기본 `planets.orbital_security_enabled = false`) + 롤백, `PlanetSecuritySnapshotCache`, `PlanetarySecurityEvaluator`, `PlanetRegistryService`, `SecurityStandingService` (4대 속죄 트랙 + 조직적 길드 연좌), `CataclysmService`, `OrbitalEnforcementRuntime`, `PlanetsCommand`, `PlanetsModuleBootstrap`.
- **Layer 5 (`:suit-combat`, `:suit-zone`, `:suit-economy`, `:suit-storage`, `:suit-ops`, `:suit-discord`)**: 무잠금 SPI 연동, `/ops council|security|cataclysm` 명령어 및 Discord Staff Alert Outbox 연결.
- **Layer 6 (검증 & 문서)**: 15-JAR `verifyModuleJars`, 15모듈 34마이그레이션 UP→DOWN→RE-UP, 단위·PostgreSQL 동시성·교착·GameTest 검증, `.agent/` SSOT 동기화.

---

## 4. 불변조건 추적표 (`INV-MSH-002`, `INV-SEC-001 ~ 004`)

| ID | 불변조건 | 구현 경계 | 검증 테스트 |
|---|---|---|---|
| `INV-MSH-002` | 의회 집행 경계 & 운영자 검토 게이트 (`AMEND_SECURITY_LAW` 미자동반영 + 우회 봉쇄) | `mothership V4`, `MothershipService`, `MothershipCouncilOpsReviewAdapter`, `DEV_DEBUG` 보안 법률 파라미터 | `CouncilLegislationExecutionPostgresTest` |
| `INV-SEC-001` | 행성 보안 등급 무잠금 O(1) 조회, 모선 정박 행성 자동 `1.0`, 모선 내부 상시 `1.0`, 지상/궤도 분리, 저보안 `WAR`/`DUEL`/`GUILD_OUTPOST` 예외 | `planet_registry`, `mothership_state`, `PlanetSecuritySnapshotCache`, `PlanetarySecurityEvaluator` | `PlanetarySecurityPolicyUnitTest`, `CouncilLegislationExecutionPostgresTest` |
| `INV-SEC-002` | 개인 보안 등급(`[-20000, +5000]`) PG SSOT, 대인 범죄 `-10.0` 하한, `-10.0` 미만 시스템 금전 복구 DB 차단 | `player_security_standings`, `security_standing_ledger`, `SecurityStandingService` | `SecurityRecoveryConcurrencyPostgresTest` |
| `INV-SEC-003` | 속죄 경제 보존(`users FOR NO KEY UPDATE`), 수배자 킬 어뷰징 차단, 입대 탈영 가중 처벌, 조직적 길드 연좌 + 탈퇴 이력 추적 | `social V4`, `SecurityStandingService` | `SecurityRecoveryConcurrencyPostgresTest` |
| `INV-SEC-004` | 비스케줄 조건 달성 + 운영자 선언형 대격변, 평시 보급 거점 무적, 20 TPS 응징 동시 상한 | `cataclysm_campaigns`, `cataclysm_sabotage_nodes`, `CataclysmService`, `OrbitalEnforcementRuntime` | `CataclysmLifecyclePostgresTest` |
