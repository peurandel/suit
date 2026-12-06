# Suit 12-Module Full-Codebase Swarm Audit & Must-Fix Record (`2026-12-06`)

- **Baseline**: `develop` @ `c856468` (PR #21 Suit Studio 병합 직후) + `fix/suit-studio-review-hardening` 미커밋 diff
- **Remediation Branches**:
  - `fix/suit-studio-review-hardening` @ `074c5d3`: Must-Fix **`#10`** (및 `#8 A4` ZIP wrapper 가드)
  - `fix/audit-2026-12-06-must-fix`: Must-Fix **`#1` ~ `#9`**
- **Methodology**:
  - **Stage 1**: 5개 병렬 읽기 전용 Ponytail 감사 슬라이스 (`core/social/zone`, `exosuit`, `economy/storage/news-quest`, `combat/vessel/mothership/research/guild-ships`, `infra/ops/ci/studio/integration-tests`)
  - **Stage 2**: 독립 반증·교차 검증자(`verifier`)가 전 항목 원문·호출자·SQL·Mixin JSON을 재검증 → **38건 확정** (Top 20: `10 MUST FIX`, `8 SHOULD FIX`, `2 NICE TO HAVE` + 경미 18건, 중복 1건 병합, 오탐/과장 7건 기각·보정) + 검증된 Lean 절감 추정 **`~1,180~1,275 LOC` + 미사용 PG 인덱스 4종**
- **Current Status**: **Must-Fix `#1 ~ #10` & Should-Fix/Nice-to-have `#11 ~ #20` RESOLVED & VERIFIED (306/306 JUnit, 0 skipped, GameTest 14/14)**

---

## 1. Must-Fix 해결 내역 (`#1` ~ `#10` — 10/10 RESOLVED)

| ID | Sev | 대상 모듈 / 파일 | 해결 요약 & 검증 증거 | Status |
|---|---|---|---|---|
| `#1` | CRIT | `ops/scripts/backup-dual-store.sh`, `ops/docker-compose.prod.yml`, `ops/DR_RUNBOOK.md` | `BASH_SOURCE[0]` 기준 `OPS_DIR` 해석, `pg_basebackup -D - -Ft -X fetch \| gzip` 스트리밍+원자 `mv`, `pg_stat_archiver` 폴링 + `T0..T1` WAL(`*.history` 포함) `${TARGET_DIR}/wal/` 번들링, `pg_archivecleanup` 정리, `archive_command` `cp && mv -f`(`test ! -f` 제거) (`bash -n`, YAML 구조 검증, mock-`docker` E2E 드라이런) | RESOLVED |
| `#2` | HIGH | `suit-zone` `ZoneShieldCombatEngine.kt`, `ZoneShieldService.kt`, `ZoneEnforcementTicker.kt` | 단조 `totalDamageDealt` + `inFlightCheckpoints` + 에폭별 피해 워터마크 도입으로 동기화 중 무료 회복·충전 후 이중 차감·비순차 충전 유실 차단 (`ZoneProtectionEngineTest`, `ZonePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `#3` | HIGH | `suit-combat` `VirtualProjectileEngine.kt`, `CombatResolutionPipeline.kt` | `StepTrace.fullSegmentLength` 보존 및 단축 구간 `shieldCutoffT` 재스케일링 + 정확한 `scaleAtShield` 거리 감쇠 (`CombatPipelineIntegrationTest` 3종 히트스캔/감쇠/탄도 테스트) | RESOLVED |
| `#4` | HIGH | `suit-social` `SocialRuntime.kt`, `suit-zone` `ZoneProtectionModule.kt`/`ZoneRuntime.kt`, `suit-guild-ships` `GuildShipsModule.kt` | `@JvmOverloads priority: Int = 0` 기반 `(priority, name)` 결정론적 해산 가드 정렬(`suit-guild-ships` `0` → `zone-protection` `100`)으로 `23503` 및 `ON DELETE CASCADE` 결투 소실 원천 차단 (`SocialModuleTest`, `GuildShipDuelPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `#5` | HIGH | `suit-zone` `ZonePolicyEvaluator.kt`, `ZoneShieldService.kt` | `isTrueSiegeBreached` (`BREACHED && reason != DUEL`)를 블록/컨테이너/경계/호퍼/드롭/비적대 전 경로에 적용하고 `DUEL` 붕괴 재가동 시 `DUEL_COMBAT` 복귀 (`ZoneProtectionEngineTest`, `ZonePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `#6` | HIGH | `suit-zone` `ZoneSnapshotCache.kt` | `VirtualMothershipFallback`의 `ZoneFlag.NON_HOSTILE_ENTITY_PROTECT`를 `FlagValue.ALLOW`로 수정 (`ZoneProtectionModuleTest`) | RESOLVED |
| `#7` | HIGH | `suit-economy` `BazaarSettlementDelivery.kt` | `claimAllSettlements` 배치 DB 확정 예외 시 건별 `(settlementId, deliveryToken, itemId, delivered, itemAmount)` 감사 로그 기록, 즉시 `break`, 영향 ID 경고 출력 (`BazaarSettlementDeliveryUnitTest` 3건) | RESOLVED |
| `#8` | HIGH | `suit-storage` `V3__scope_deposit_idempotency_by_actor.sql`, `V3__rollback.sql`, `StorageModels.kt`, `StorageService.kt` | `storage_deposit_idempotency` PK를 `(actor_uuid, idempotency_key)`로 격리, `StorageDepositOutcome`(`COMMITTED`/`IDEMPOTENT_REPLAY`/`REJECTED`) 도입, `findDepositIdempotency` 조회 추가 및 `FROZEN`/`WITHDRAW_ONLY` 전 멱등 재시도 선판별 (`StoragePostgresConcurrencyIntegrationTest` 3건 + `storage V1~V3` 실 PG UP/DOWN/RE-UP 드라이런) | RESOLVED |
| `#9` | HIGH | `suit-economy` `ColdStartMarketMaker.kt`, `BazaarQueryService.kt`, `BazaarService.kt`, `BazaarSettlementService.kt` | 순일일 BUY 지출(`GREATEST(0, gross_today - cancel_refund_today)`), 취소 시도별 무조건 `currentActiveOrderCount` 감소, `FOR UPDATE SKIP LOCKED` 기반 시스템 `ITEM` 정산 배치 정리 (`ColdStartMarketMakerPostgresIntegrationTest` 3건) | RESOLVED |
| `#10` | HIGH | `tools/suit-studio/server.py`, `test_server.py`, `scripts/setup-cloud-env.sh`, `STRUCTURE.md` | `import_pack_zip` 64 KiB 청크 스트리밍(60 MiB 위조 폭탄 피크 메모리 `137.5 MiB → 0.33 MiB`) + `../`/`/` 래퍼 차단 + 비표준 압축 거부, `_check_mutation_csrf` 프록시 `Origin` 허용, `SUIT_STUDIO_ALLOWED_HOSTS` 전달·문서화 (`074c5d3`, Python `12/12 OK`, `bash -n`) | RESOLVED |

---

## 2. 후속 배치 해결 내역 (`#11` ~ `#20` — 10/10 RESOLVED + Minor/Lean)

### Should-Fix (`#11` ~ `#18` — 8/8 RESOLVED)

| ID | Sev | 대상 모듈 / 파일 | 해결 내역 & 검증 근거 | Status |
|---|---|---|---|---|
| `#11` | HIGH | `suit-zone` `ZonePolicyEvaluator`/`ZoneEnforcementController`, `suit-combat` `CombatResolutionPipeline` | `SAFE_HARBOR`→`SHIELD_ENGAGED` 무위험 실드 소모 차단, `reason == "shield_absorbed"` 확인, `isFriendlyToShieldRoot` 위임 및 폭죽 다중 실드 타격 중복 제거 (`ZoneProtectionEngineTest`, `CombatPipelineIntegrationTest`) | RESOLVED |
| `#12` | HIGH | `suit-exosuit` `SuitWeaponController` | 유틸리티 4종 선검증+시계 통일, `muzzle_mining_laser` `Block.dropResources` 가상 곡괭이 드롭·경도/`BEFORE` 가드·`actorX/Y/Z`, 250ms 머즐 `withBallisticDamage` 래핑 (`suit-exosuit:test` 64/64) | RESOLVED |
| `#13` | HIGH | `suit-exosuit` `ExosuitCarrierItem`, `ArmoryDeliveryModels`, `WorkbenchInventory`, `SuitDeploymentController` | `nanoState` 전파 누락(무료 1000/1000 충전 우회) 수정 및 `SuitDeploymentController.evaluateEquipOrUnequip`/Slot-9 전개 배선 (`Audit20261206ExosuitHardeningTest`) | RESOLVED |
| `#14` | HIGH | `suit-exosuit` `SuitCommand`, `suit-zone` `ZoneProjectileMixin`/`ZoneEnforcementTicker` | `/suit claim` `onDisconnected()`로 `activeSuitClaimPlayers` 영구 잠금 해제, 차단된 `ThrownTrident` 회수, 미추방 무단침입자 무장 해제 적용 | RESOLVED |
| `#15` | HIGH | `suit-guild-ships`, `suit-research`, `suit-mothership` | `GuildShipDuelVerifier` 단일비행 리프레시·함선 `disableGuildShip`/구역 삭제 가드, `ResearchModule` 20틱 `reconcileIfDirty`, `MothershipService.commissionVessel` `SuitPermissionApi` 길드 권한 검증 | RESOLVED |
| `#16` | MED-HIGH | `suit-core` `SuitCoreRuntime`, `suit-zone` `ZoneShieldService`/`ZoneSqlSupport` | 종료 드레인 `activeChildren` 재확인(`SuitCoreApiUnitTest`), `persistShieldHpCheckpointsBatch` `CanonicalUuidPair.compareUnsigned` 정렬, `DELETE FROM zones` `zone_id ASC` 정렬 | RESOLVED |
| `#17` | HIGH (Scale) | `suit-news-quest`, `suit-combat`, `suit-exosuit`, `suit-zone`, `suit-core` | `quest_contracts` `FOR SHARE`, 실드 루트 차원 인덱스+`[tMin, tAabbMax]` 이분탐색+`LagCompensation` `<=16.0m` 가드, `ORE_SCANNER` 청크 섹션 스킵, `ZoneHopperMixin` `MinecartHopper` 제외, `UserRepository.findByUuid` `readOnlyJdbc`+명령 쿨다운 쓰로틀 | RESOLVED |
| `#18` | HIGH (CI/Test) | `.github/workflows/ci.yml`, `suit-integration-tests` | CI `fetch-depth: 0` + `git diff --check "$BASE...HEAD"`, Overworld 용암 GameTest `maxTicks=60`/`runAfterDelay(35L)`+3면 벽+수직 캐스팅, 전 12모듈 **24 마이그레이션 UP→24 롤백 DOWN→24 RE-UP** 및 점진/V8.4 테스트(`ModularJarArchitectureIntegrationTest`), `suit-gametest/fabric.mod.json` 2모듈 추가·`27-Mixin` 갱신 | RESOLVED |

### Nice-to-Have (`#19` ~ `#20` + Minor/Lean — RESOLVED)
- **`#19` (`Exosuit`/`Research`/`Combat` — RESOLVED)**: `ArmoryCommitCoordinator` 모호 상태 `snapshotPayloadJson()` 로그+Terminal `AMBIGUOUS_HELD`, `SuitArmoryService` `findArmoryDeliveryByIdempotencyKey` 선조회, `ResearchService` 만충 기부/타인 영수증 방지+`ResearchSnapshotCache.reset()` 단조 버전, `CombatBallisticIframeMixin` 비탄도 빠른 탈출.
- **`#20` (`setup-cloud-env`/`Studio`/`Storage`/`Quest` — RESOLVED)**: `setup-cloud-env.sh` UID 0(`root`) PG 클러스터 기동+`suit_test` 프로비저닝, `tools/suit-studio/index.html` `openPackReqId` 경합 가드·`runnerSeq` 리셋·`readJsonError` `/stop` 오류 보고, `ItemComponentStorageCodec` `1..256`/바이트 상한 일치, `QuestContractService` 멱등 선검사+`news_quest V2` `(issuer_uuid, idempotency_key)` 격리+`expires_at > NOW()`/`LIMIT` 상한.
- **Minor & Lean 정리 (RESOLVED + 의도적 보류 구분)**:
  - **반영 완료**: `dev-headless-server.sh status` `java` 미설치 가드, `EngineMicroBenchmarkTest` `-Psuit.bench.strict=true` 게이트(ARM64 PRoot 통과), `IsolatedPostgresSchema` 실패 시 스키마 정리+`MutableClock`·수동 스키마 7개 테스트 통합, `code_map.py --main-only` `gametest` 제외, `gradle.properties` 미사용 `archives_base_name` 제거, `ZoneMixinAndWithdrawGuardTest` 20종 확장, `ZoneBoundaryGuard` 스펀지 6블록 샘플링·`scheduleShieldWindow` `shield_epoch`·`ADMIN_OVERRIDE` 가드, `StorageService.confiscateEntry` 만료 `FROZEN` 정규화, Bazaar `deliverReservedSettlement`/매도 전처리·`claimAllAvailableCoinSettlements`/`listSanctionAudits` 상한, dead 코드(`CombatActivityEvent`, `recordRefuelAuditEvent`, `computeItemReturns`, `ResearchContributionRecord`, `BlockObstacle.aabb`, `replaceSnapshot`) 제거.
  - **의도적 보류(후속 최적화)**: 기존 PG 운영 인덱스 4종 드롭 마이그레이션 및 Exosuit 신규 Mixin GameTest 케이스 추가는 현 브랜치 범위 외로 보류.

---

## 3. 최종 검증 게이트 실측 결과 (`fix/audit-2026-12-06-must-fix`, `#1 ~ #20`)

- **JUnit (`./gradlew test build assembleModules verifyModuleJars --no-daemon --warning-mode=summary`, OpenJDK `25.0.5.1` + 격리 PG `SUIT_TEST_DB_*`, `SUIT_DB_*` 미설정 검증)**:
  - **13개 모듈 총 306 / 306 통과 (0 failed, 0 errors, 0 skipped)** (`suit-combat`: 17, `suit-core`: 30, `suit-economy`: 29, `suit-exosuit`: 64, `suit-guild-ships`: 3, `suit-integration-tests`: 74, `suit-mothership`: 6, `suit-news-quest`: 7, `suit-research`: 4, `suit-social`: 20, `suit-storage`: 12, `suit-vessel-core`: 2, `suit-zone`: 38).
- **Headless MC `26.3` Server GameTest (`:suit-integration-tests:runGameTest`)**: **14 / 14 통과** — 12모듈 기동 + 27종 Mixin 전수 감사.
- **독립 JAR & JiJ**: `verifyCoreJarInJar` **12개 nested JAR** 통과 · `verifyModuleJars` **12개 독립 Fabric JAR** 통과 (**942 클래스, 35 고유 패키지, 0 split packages**).
- **SQL 드라이런 (전 12모듈 `24 마이그레이션 + 24 롤백`)**: `ModularJarArchitectureIntegrationTest` 격리 스키마에서 **UP (`24 SQL`) → DOWN (`24 rollback`, 잔여 테이블 0) → RE-UP (`24 SQL`)** 실측 통과.
- **Suit Studio & 스크립트 & 위생**: `python3 -m unittest discover -s tools/suit-studio -v` **3 / 3 OK** (`#10` 전체 스위트 `12/12 OK`는 `074c5d3`) · `bash -n scripts/setup-cloud-env.sh scripts/dev-headless-server.sh ops/scripts/backup-dual-store.sh` **exit 0** · `git diff --check` **clean**.
