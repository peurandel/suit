# Implementation Plan: 단일 원장 Zanzibar 권한(`:suit-core`) · 운영/이벤트 스케줄러(`:suit-ops`) · 캠페인 퀘스트/국고 · 디스코드 모드(`:suit-discord`)

- **관련 스펙**: [zanzibar_ops_events_discord_spec.md](../specs/zanzibar_ops_events_discord_spec.md) (`ADR-021`)
- **상태**: 구현 완료 — `Phase G1 ~ G5` PR #25 (`db02d88`) 머지 완료 (`develop` @ `3400638` 기준 동기화)
- **브랜치**: `feature/zanzibar-ops-events-discord-spec` (스펙·계획 확정) → PR #25 `db02d88` 머지 완료
- **작성일**: `2026-12-06`

> **설계 조정 및 후속 유예 요약**: `social V4`/`zone V3` 물리 백필은 `ExternalRelationResolver` 무잠금 읽기 위임(`social V1~V3`, `zone V1~V2` 유지)으로 대체. 후속 유예: `OpsStaffTools` 엔티티/탭리스트 패킷 은신, `PrometheusMetricsExporter` TPS/틱 시간, `:suit-discord` Gateway v10 WebSocket/인바운드 웹훅·역할 자동 리스너, `/ops event`·`/ops ticket`·`/ops sanction revoke|list` CLI (`/suitcore perm`은 PR #30에서 `/ops perm`으로 이관됨).

---

## 1. 목표 (Goal)

Minecraft `26.3` 버전 동결(`ADR-020`) 상태에서 ① `:suit-core` 단일 원장 Zanzibar ReBAC 엔진 통합(`:suit-social`·`:suit-zone` 권한 무손실 마이그레이션 및 `fabric-permissions-api-v0` 내장), ② `:suit-ops` 2트랙 운영관리 툴 + 3계층 거버넌스 이벤트 스케줄러, ③ `:suit-mothership` 공공 국고 + `:suit-news-quest` 3대 캠페인 퀘스트 정산 모델, ④ Java 25 `HttpClient` + PostgreSQL Outbox 기반 `:suit-discord` 독립 JAR를 구현하고, JUnit·격리 PostgreSQL 동시성·Headless GameTest·UP/DOWN/RE-UP 롤백 드라이런 100% 통과(`0 skipped`)를 달성한다.

---

## 2. 영향받는 불변조건 및 동시성 트리거 확인

- **기존 영향 `INV-*` ID**: `INV-IDN-001`, `INV-CONS-001`, `INV-CONS-004`, `INV-CNC-002`, `INV-CNC-005`, `INV-THR-001 ~ 003`, `INV-SOC-001 ~ 002`, `INV-ZONE-001 ~ 005`, `INV-MOD-001 ~ 003`, `INV-STR-002`, `INV-MSH-001`, `INV-QST-001`
- **신규 등록 예정 `INV-*` ID** (`M5-3` 각 단계 구현 시 `.agent/invariants.md` 추적표 등록):
  - `INV-AUTHZ-001` (단일 원장 동치·`exclusion` 차집합 최우선·`expires_at` 즉시 만료)
  - `INV-AUTHZ-002` (서버 스레드 무잠금 핫패스 & `Zookie` 단조 일관성)
  - `INV-OPS-001` (2트랙 제재 격리·무복사 감찰·서킷브레이커 원자성)
  - `INV-EVT-001` (3계층 이벤트 재원 보존 & 3종 캠페인 정산 `sum(paid) + refunded == escrowed`)
  - `INV-DSC-001` (PG Outbox 비차단·1:1 OTP 바인딩·`MC UUID + Zookie` 이중 검증 운영 커맨드)
- **Mandatory Concurrency Trigger 해당 여부**: **[x] 예**
  - 핵심인물 이벤트 선에스크로(`users.balance FOR NO KEY UPDATE`), 의회 국고 에스크로(`mothership_treasury FOR UPDATE`), 캠페인 퀘스트 동시 기여·정산·취소 환불(`quest_contracts FOR UPDATE`), 권한 박탈 직후 경쟁 요청(`Zookie` 일관성), `discord_outbox` 멀티워커 `FOR UPDATE SKIP LOCKED` 경합이 포함되므로 전 구간 멀티스레드 PostgreSQL 경쟁 통합 테스트가 필수다.

---

## 3. 단계별 구현 체크리스트 (`Phase G1 ~ G5`)

### Phase G1 — `:suit-core` Zanzibar 운영/거버넌스/커맨드 SSOT 구축 및 `:suit-social`·`:suit-zone` `ExternalRelationResolver` 위임 통합 (✅ 완료)
- [x] `core V2` 마이그레이션(`authz_changelog`, `authz_relation_tuples`, `authz_audit_log`) + `V2__rollback.sql` 작성.
- [x] `ZanzibarNamespaceRegistry`(결정론적 Kotlin DSL · 부팅 시 순환 검증 fail-closed · `ExternalRelationResolver` SPI), `ZanzibarSnapshotCache`(무잠금 `AtomicReference` + `Zookie` 워터마크), `SuitAuthzApi`/`SuitAuthzEngine`(`check`, `checkAtLeast`, `explain`, `writeTuplesInTx`) 구현.
- [x] `fabric-permissions-api-v0`(`0.7.2`) JiJ/브릿지 바인딩(`FabricPermissionsBridge`) 및 `SuitConfigCommand`/`SuitCorePermCommand` (`/suitcore perm` — *PR #30에서 `/ops perm`으로 이관*) 일원화.
- [x] `:suit-social`·`:suit-zone`은 기존 정규화 테이블 SSOT(FK/`ON DELETE CASCADE`/상태 머신)를 유지하고 `ExternalRelationResolver`로 무잠금 실시간 위임 조회만 연결해 이중 쓰기·고아 튜플·Split-Brain을 원천 차단(`EngineMicroBenchmarkTest` 100k 체크 포함 검증).

### Phase G2 — `:suit-ops` 독립 JAR 신설 (2트랙 사법 제재 · 4대 Stale 복구 · 서킷브레이커 · Prometheus) (✅ 완료)
- [x] Gradle `:suit-ops` 서브모듈(`prd.minecraft.suit.ops`, `fabric.mod.json`, `ServiceLoader`, `flyway_history_ops` `ops V1` + 롤백) 생성 및 루트 `productionModuleNames`·`verifyModuleJars` 등록(**총 13개 프로덕션 독립 JAR**).
- [x] `OpsSanctionService`(`SYSTEM_*` 스태프 전용 vs `CIVIC_*` 의회/사법관 격리, 단일 TX로 `ops_sanctions` + Zanzibar `exclusion` 튜플 원자 반영 및 중복 활성 제재 재계산) 및 `ops_tickets` 구현.
- [x] `OpsStaleRecoveryService`(등록된 `StaleDeliveryAuditor`/`StaleDeliveryAdminPort` 통합 조회 및 `DELIVERED`/`AVAILABLE` 사유 필수 수동 확정, 자동 재지급 금지 `INV-CNC-005`) 구현.
- [x] `OpsCircuitBreakerRegistry`(6대 도메인 게이트 무잠금 스냅샷 + `OpsCircuitBreakerGate` SPI), `OpsStaffTools`(Vanish 전투/상호작용 차단 가드 + 읽기 전용 인스펙터), 모듈형 외부 제어면 SPI(`OpsControlPlanePort`), 루프백 전용 `PrometheusMetricsExporter`(`127.0.0.1:${SUIT_METRICS_PORT}`), `/ops` 명령어 및 `ops/docker-compose.prod.yml` 외부 모드(`Spark`, `Ledger`, `Chunky`) 구성 정렬.

### Phase G3 — `:suit-mothership` 국고(`V3`) · `:suit-news-quest` 3대 캠페인(`V3`) · `:suit-ops` 이벤트 스케줄러 (✅ 완료)
- [x] `mothership V3`(+롤백): `mothership_treasury`(`balance >= 0` CHECK) 및 `mothership_treasury_ledger` 신설, `MothershipTreasuryService`(`MothershipTreasuryPort`) 및 의회 가결 안건 기반 Zanzibar 직책 부여(`appointRoleFromPassedProposal`) 구현.
- [x] `news_quest V3`(+롤백): `QuestCampaignService`(`EventQuestCampaignPort`)에 `GLOBAL_COOP`(기여 비례 정산 + 절사 잔액 환불), `COMPETITIVE_RANKED`(납품·연구기여 한정 순위 상금표 정산 + 미충원 환불), `PHASED_CAMPAIGN`(`1..K` 연쇄 개방) 구현.
- [x] `:suit-ops` `OpsEventSchedulerService`: 3계층 주체별 재원·효과 가드레일(`KEY_FIGURE`=100% 개인 선에스크로, `COUNCIL`=`mothership_treasury` 선에스크로, `SYSTEM_ADMIN`=일일/건별 캡 `ops_system_faucet_ledger`) 및 `DRAFT -> SCHEDULED -> ANNOUNCED -> ACTIVE -> SETTLING -> CONCLUDED / CANCELLED` 멱등 복구 구현.

### Phase G4 — `:suit-discord` 독립 JAR 신설 (Java 25 `HttpClient` + PG Outbox + 이중 검증 운영 봇) (✅ 완료)
- [x] Gradle `:suit-discord` 서브모듈(`prd.minecraft.suit.discord`, 외부 JDA 0건, `flyway_history_discord` `discord V1` + 롤백) 생성 및 루트 `verifyModuleJars` 등록(**총 14개 프로덕션 독립 JAR**).
- [x] `DiscordOutboxWorker`(`FOR UPDATE SKIP LOCKED`, 라우트별 차단 버킷, `429 Retry-After`, 지수 백오프, `DEAD_LETTER`) 및 Java 25 `HttpClient` 기반 `DiscordRestClient` 구현.
- [x] `DiscordAccountLinkService`(5분 CSPRNG OTP, 1:1 양방향 UNIQUE, 재연동 쿨다운) 및 `DiscordRoleSyncService`(Zanzibar 튜플 → Outbox 역할 동기화 · Scheduled Events · 채널 피드) 구현.
- [x] `StaleDeliveryAlertSink` 연동, `:suit-ops` `OpsControlPlanePort` 1차 외부 어댑터로서 `MC UUID + 최신 Zookie Zanzibar` 이중 검증 `DiscordOpsCommandDispatcher` 구현(`discord.public_chat_bridge.enabled = false` 기본 고정).

### Phase G5 — 크로스모듈 락 DAG · 마이그레이션 UP/DOWN/RE-UP · GameTest 통합 검증 (✅ 완료)
- [x] `:suit-integration-tests` 확장:
  - 14모듈 `ModularJarArchitectureIntegrationTest` & `MultiModuleBoundaryTest` (0 split packages, **전 14도메인 29-마이그레이션 UP → 29-롤백 DOWN → 29 RE-UP** 검증).
  - `EventSchedulerAndCampaignPostgresConcurrencyTest` (`INV-EVT-001` 8-way 동시 기여 · 3계층 재원 보존 · 3종 캠페인 정산) & `DiscordIntegrationTest` (`INV-DSC-001` 로컬 Mock HTTP 4-worker `SKIP LOCKED` + `429 Retry-After` + `MC UUID + Zookie` 이중 검증).
  - `EngineMicroBenchmarkTest` (`SuitAuthzEngine` 100k 체크 82.43ms 게이트 추가).
  - `SuitMixinRegressionGameTest` (14모듈 부팅 + 27종 Mixin 전수 감사 14/14 통과).

---

## 4. 검증 계획 (Definition of Done — PR #25 `db02d88` 완료 기록 기준)

- [x] 전 모듈 단위 테스트 통과 (`./gradlew test --no-daemon` — PR #25 머지 기준 `JUnit 318/318`)
- [x] 전체 빌드·14개 독립 JAR 패키징·JiJ 검증 통과 (`./gradlew build assembleModules verifyCoreJarInJar verifyModuleJars --no-daemon` — 14 JAR · 13 JiJ)
- [x] 격리 DB(`SUIT_TEST_DB_*`) 기반 동시성·마이그레이션 롤백 통합 테스트 전수 실행 (`skipped == 0` 강제, PR #25 기준 14도메인 29-마이그레이션 UP/DOWN/RE-UP)
- [x] Headless Server GameTest 통과 (`./gradlew :suit-integration-tests:runGameTest --no-daemon` — PR #25 기준 `14/14`)
- [x] `git diff --check` 통과 (공백·충돌 마커 0건)

---

## 5. 작업 후 문서 동기화

- [x] `STRUCTURE.md` (14개 프로덕션 JAR 및 패키지 맵 반영)
- [x] `.agent/memory/context.md` (현재 구현·검증 수치 갱신)
- [x] `.agent/plans/roadmap.md` (`M5-3` 체크리스트 완료 반영)
- [x] `.agent/invariants.md` (`INV-AUTHZ-001~002`, `INV-OPS-001`, `INV-EVT-001`, `INV-DSC-001` `VERIFIED` 등록)
- [x] `.agent/memory/decisions.md` (`ADR-021` 상태 `Accepted & Implemented` 및 `ExternalRelationResolver` 위임 반영)
