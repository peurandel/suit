# [ARCHIVED] Phase 3P Stage 2 Implementation Plan — `:zone-protection` (`ADR-014` / `ADR-015` / `ADR-016`)

> **[완료·보관 — COMPLETED (`2026-12-02`, PR #4 `28b399a`)]** 전 항목 구현 및 격리 PostgreSQL 16 검증 완료(`34개 스위트 152/152 통과, skipped 0건`, `36/36 INV VERIFIED`; 이후 PR #10 `6ac7db7`에서 `V8_3` `shield_epoch` CAS·구역 방어 Mixin 19종 확장). 상세 요약은 [phases.md](../phases.md)를 참조하세요.
> 작성일: `2026-12-02` | 브랜치: `feature/phase3p-stage2-zone-protection` | 선행: `Phase 3P Stage 1 (:social, PR #3)`

## 1. 목표 및 범위
기존 WorldGuard형 정적 테러 방지를 Suit 세계관에 맞게 고도화한 **동적 관할권·방어막·임대·슈트 운용 정책 엔진(`:zone-protection`)**을 구축하고, 글리치 감사의 보류 항목 **`C-2`(모선 안전구역 전면 보호)** 및 **`H-10`(안전구역 경계 캠핑·NPC 보호)**을 완전 종결한다.

## 2. 데이터베이스 스키마 (`V8` + 롤백 SQL)
- `zone-protection/src/main/resources/db/migration/V8__create_zone_protection_tables.sql`
- `zone-protection/src/main/resources/db/rollback/V8__rollback_zone_protection_tables.sql`
- 테이블: `zones`, `zone_flags`, `zone_acls`, `zone_leases`, `zone_bans`, `zone_shield_schedules`, `zone_audit_events`.
- 전역 락 DAG (`:social` 확장, 데드락 0건):
  `users (FOR NO KEY UPDATE)` → `guilds (canonical FOR UPDATE)` → `zones (parent→child / canonical FOR UPDATE)` → 자식 테이블(`zone_flags`, `zone_acls`, `zone_leases`, `zone_bans`, `zone_shield_schedules`, `zone_audit_events`).

## 3. 불변조건 추적표 (`INV-ZONE-001 ~ 005`)

| Invariant | 핵심 요구사항 | 구현 함수 · SQL / Mixin 경계 | 검증 테스트 |
|---|---|---|---|
| `INV-ZONE-001` | 경계 교차 방어 일관성 (블록/폭발/피스톤/유체/화재/호퍼/쌍방향 PvP/투사체/엔더진주/후렴과/비적대 NPC — `C-2`/`H-10` 종결) | `ZonePolicyEvaluator`, `ZoneRuntimeController`, `ZoneBoundaryMixins` (`PistonBaseBlock`, `ServerExplosion`, `FlowingFluid`, `FireBlock`, `HopperBlockEntity`, `ThrownEnderpearl`, `TeleportRandomlyConsumeEffect`, `Projectile`), `MothershipSafezone` 브릿지 | `ZoneProtectionEngineTest`, `ZoneMixinAndRuntimeTest` |
| `INV-ZONE-002` | 만료된 `zone_leases`는 워커 전이라도 조회 시점(`now >= expiresAt`)에 즉시 `EVICTION_GRACE`/`EXPIRED`로 전이 | `ZoneLeaseRecord.phaseAt(now)`, `ZoneSnapshot.activeLeasesFor`, `ZonePolicyEvaluator`, `ZoneService.dispatchExpiredLeaseEvictions` (`FOR UPDATE SKIP LOCKED` 1회성 SPI) | `ZoneProtectionEngineTest`, `ZonePostgresConcurrencyIntegrationTest` |
| `INV-ZONE-003` | 서버 스레드 DB I/O 0건 O(1) 청크 공간 인덱스 조회 | `ZoneSnapshotCache` (`REPEATABLE READ READ ONLY` + `Mutex` + `AtomicReference`), `ZoneSpatialIndex` (`(dim, chunkX, chunkZ) -> List<Zone>`), `ServerSessionGuard` 검증 | `ZoneProtectionEngineTest`, `ZonePostgresConcurrencyIntegrationTest` |
| `INV-ZONE-004` | 길드 함선·행성 거점의 `BREACHED` 전이는 판돈 결투(`DUEL_COMBAT`) 또는 `WAR` 유예 종료 + 방어측 Shield Timer 취약 시간대로만 허용(48h 변경 지연·`WAR` 중 잠금), 선체 보존 + 브리칭/`MODULE_BAY`/컨테이너 개방 | `ZoneShieldEvaluator`, `ZoneService.scheduleShieldWindow`, `ZoneService.transitionOperationalState`, `ZonePolicyEvaluator.evaluateBlockBreak/ContainerAccess` | `ZoneProtectionEngineTest`, `ZonePostgresConcurrencyIntegrationTest` |
| `INV-ZONE-005` | Sub-zone 부모 100% 내부 포함·형제 비겹침·단독 임대 1인 제한 및 `EVICTION_GRACE` 중 정밀 `WITHDRAW_ONLY` + 임대인 무단 수거 차단 | `ZoneBounds.fullyContains`/`overlaps`, `ZoneService.createSubzone`/`grantLease` (부모 구역 `FOR UPDATE`), `ZoneWithdrawOnlyContainerMixin` (`AbstractContainerMenu.doClick`), `HopperBlockEntity` | `ZoneProtectionEngineTest`, `ZonePostgresConcurrencyIntegrationTest` |

## 4. 마일스톤 실행 순서
1. **마일스톤 1 (`:zone-protection` 코어 + DB `V8`)**: `V8` + 롤백 SQL, `ZoneModels`, `ZoneGeometry`, `ZoneShieldEvaluator`, `ZoneSnapshotCache`, `ZonePolicyEvaluator`, `ZoneService`, `ZoneEvictionHandler`, `ZoneRuntime`, 단위 테스트 + PostgreSQL 동시성 통합 테스트.
2. **마일스톤 2 (`:suit-game` Mixin · 경계 교차 방어 · 슈트 안전 전환 · 검문소)**: `ZoneProtectionMixins` (피스톤/폭발/유체/화재/호퍼/엔더진주/후렴과/투사체/`WITHDRAW_ONLY` 컨테이너 클릭), `ZoneEnforcementController` (전투 태그 진입 차단·추방/무단침입 유예 카운트다운·`EVICT_TO_POINT`/`MARK_TRESPASSER`·Graceful Disarm 비행/전투모드 전환), `MothershipSafezone` / `ArmoryStationBlock` / `SuitWeaponController` / `SuitArmoryGui` 브릿지 통합.
3. **마일스톤 3 (풀 UX 패키지 & 최종 검증)**: ActionBar 상태/경고 배지, `/zone view` 3D 파티클 경계 시각화, `/zone` 운영자·길드·유저 명령어, `Suit.kt` 프리로드(`PROD` fail-closed)·종료 정리, 전체 `./gradlew test build --no-daemon --rerun-tasks` (JDK 25 + PostgreSQL 16 `SUIT_TEST_DB_*`) 및 문서 동기화.
