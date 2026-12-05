# Suit 12-Module Full-Codebase Audit & 69/69 Remediation Record (`2026-12-05`)

- **Baseline**: `develop` @ `1e096d4` (PR #18 `feature/m5-launch-bridge` 병합 직후)
- **Remediation Branch**: `fix/audit-2026-12-05-hardening` (5개 Ponytail 배치 커밋)
- **Methodology**:
  - **Stage 0**: 격리 유저스페이스 PG16 (`SUIT_TEST_DB_*` 전용) 전체 테스트·GameTest·벤치마크·JAR 검증·12도메인 SQL 롤백 드라이런·FK 인덱스 실측
  - **Stage 1**: 5개 병렬 읽기 전용 감사 슬라이스 (75 초안)
  - **Stage 2**: 2개 독립 반증·포렌식·MC `26.3` `javap` 바이트코드 검증자 (0 오탐 · 7 중복 병합 · +1 신규 `AUD-08` 적발 = **69건 확정**: `7 CRITICAL`, `27 HIGH`, `23 MEDIUM`, `7 LOW`, `5 OPT`)
- **Final Resolution**: **69 / 69 RESOLVED & VERIFIED**

## 배치별 커밋 매핑

| Batch | Commit | 대상 ID | 핵심 내용 |
|---|---|---|---|
| **Batch 1** | `608e765` | `AUD-01`, `AUD-02`, `AUD-03`, `AUD-08`~`AUD-18`, `AUD-49`, `AUD-51`, `AUD-56`, `AUD-57`, `AUD-64` | 실서버 보호구역 우회·실드 유료 HP 롤백·채굴 레이저 16 DPS·V4 유틸 배선·사망 전리품 멱등키·`/zone view` 시계·Docker/WAL/PITR 복구·`ZoneMinecartHopperMixin` 추가 |
| **Batch 2** | `be7becd` | `AUD-04`~`AUD-07`, `AUD-19`~`AUD-26`, `AUD-31`~`AUD-35`, `AUD-39`, `AUD-41`, `AUD-42`, `AUD-55`, `AUD-58`, `AUD-60`, `AUD-61` | `ColdStartMarketMaker` 보존/Mutex/통합, `storage V2`(0 `40P01`)·제재/코덱, `guild_ships V2`·`GuildDisbandGuard`·결투 소유권, `mothership V2` 구매자 멱등키, `news-quest` 만료/NPC 보호, `social` `WAR` 리셋 차단, `research` 캐시/영수증, 나노/도크/함선 하드닝 |
| **Batch 3** | `ecc69fd` | `AUD-27`~`AUD-30`, `AUD-36`, `AUD-37`, `AUD-40`, `AUD-50`, `AUD-52`~`AUD-54`, `AUD-67` | `CombatBallisticIframeMixin` 타깃 스코프/예외 복원, 실드 돔 스웹트 터널링 차단, 다중 엄폐 누적 관통·차원/수명/텔레포트 가드, `WeaponStateMachine` 발사모드/전개지연/슬롯검증, `AabbBox` 무할당 슬랩, `BazaarSettlementService` `users -> bazaar_settlements` 락 정렬, `SuitCoreRuntime` 종료 핸들 가드, `SocialModule` 자체 dirty 복구, `ZoneGeometry` 단순 다각형/중점 포함 검증 |
| **Batch 4** | `5d493d0` | `AUD-43`, `AUD-62`, `AUD-63`, `AUD-65`, `AUD-66`, `AUD-68`, `AUD-69` | `BazaarQueryService`/`BazaarOrderMatchingService`/`SuitService`/`SuitArmoryService` `readOnlyJdbc` 전환 + `staleCutoffTimestamp` 공용화, `ZoneSnapshot.bansByZone` 무할당 + `evaluateHopperMinecartSuck` 호이스팅, `SuitFlightController` 비착용자 가드 + `SuitWornStateRegistry` 분리, `SuitPartItem`/`SuitCoreItem` `WeakReference<CustomData>` 캐시, 전 12모듈 `SuitEconomyApi`/`jdbcConnection()` 일원화 |
| **Batch 5** | *(head)* | `AUD-38`, `AUD-44`~`AUD-48`, `AUD-59` | 12모듈 `CrossModuleUserLockDeadlock`·`ModularJar`·`GameTest`(27 Mixin + live 동작 테스트 + 경고 0건), 7개 테스트 싱글톤 리셋 + `IsolatedPostgresSchema`, `Mothership`/`VesselCore` 동시성 보강, `scripts/code_map.py` 12모듈+Java 집계, `DR_RUNBOOK`/`STRUCTURE`/`architecture`/`invariants`(53/53)/`context`/`roadmap`/CI 12모듈 동기화 |

## 전 항목 69/69 추적표 (`AUD-01` ~ `AUD-69`)

| ID | Sev | Batch | 대상 모듈 / 파일 | 해결 요약 & 검증 증거 | Status |
|---|---|---|---|---|---|
| `AUD-01` | CRIT | B1 | `suit-zone` `ZoneShieldService`, `ZoneShieldCombatEngine` | 라이브 `epoch == schedule.shieldEpoch` 일치 시만 라이브 HP 채택 + `committedDbHp` 보정 + `dirty` 보존 (`ZonePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-02` | CRIT | B1 | `ops/docker-compose.prod.yml` | `/data` 영속화·`SUIT_MODS_DIR`·`stop_grace_period: 60s`·`postgres-init` UID `70:70`·원자적 `cp && mv` WAL 아카이브 (`docker compose config`) | RESOLVED |
| `AUD-03` | CRIT | B1 | `ops/scripts/backup-dual-store.sh` | `pg_basebackup`(T0) 선실행 → `SAVE_DISABLED=1` → `save-off`/`save-all flush` → `pg_create_restore_point`(T1≥T0) → 원자적 `world.tar.gz` → `pg_switch_wal()` (`bash -n`) | RESOLVED |
| `AUD-04` | CRIT | B2 | `suit-economy` `ColdStartMarketMaker`, `BazaarQueryService` | `Mutex` 단일비행 + DB 기반 품목별/전역 일일 예산 + SELL 수익 선회수 + 잔여 주문 통합 (`ColdStartMarketMakerPostgresIntegrationTest`) | RESOLVED |
| `AUD-05` | CRIT | B2 | `suit-storage` `storage V2`(+rollback), `StorageService` | `storage_deliveries.entry_id` FK 제거 + `FOR NO KEY UPDATE`로 `40P01` 제거 및 O(N) 스캔 제거 (`StoragePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-06` | CRIT | B2 | `suit-news-quest` `QuestContractService` | `asExpiration=true` 시 `issuerType != FIXED_NPC` 및 DB 시각 기준 `expiresAt <= now` 강제 (`QuestContractPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-07` | CRIT | B2 | `suit-guild-ships` `GuildShipService` | `users -> guilds -> zones(FOR UPDATE)` 잠금 + 소유권/구역타입/길드 간부 RBAC + 만료 결투 정리 (`GuildShipDuelPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-08` | HIGH | B1 | `suit-zone` `ZoneEnforcementController` | 컨테이너 조기 `PASS` 직전 `(OFF_HAND || !MenuProvider) && isWorldModifyingItem` 시 `evaluateBlockPlace` 강제 (`SuitMixinRegressionGameTest`) | RESOLVED |
| `AUD-09` | HIGH | B1 | `suit-exosuit` `SuitWeaponController`, `SuitUtilityController`, `SuitAssemblyContract` | `UTILITY_*` 등록 + V4 유틸 4종 실시간 배선 + 채굴 레이저 6 DPS/실드 1.5x + 안전구역/IFF/10초 잠금 (`Phase3A2UnitTest`) | RESOLVED |
| `AUD-10` | HIGH | B1 | `suit-exosuit` `SuitDeathListener` | 결정론적 `UUID.nameUUIDFromBytes("death-salvage:$suitUuid")` 멱등키 전달로 재시도 복제 원천 차단 (`SuitArmoryPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-11` | HIGH | B1 | `suit-zone` `ZoneMinecartHopperMixin.java`, `ZoneBoundaryGuard` | `MinecartHopper.suckInItems` HEAD Mixin 추가 + 야생 단축 경로 (`SuitMixinRegressionGameTest`) | RESOLVED |
| `AUD-12` | HIGH | B1 | `suit-zone` `ZonePolicyEvaluator`, `ZoneBoundaryGuard` | 배타 임대(`ACTIVE`/`EVICTION_GRACE`) 4종(비적대 엔티티/상호작용/아이템/동일구역 디스펜서·유체·더블체스트) 보호 (`ZoneProtectionEngineTest`) | RESOLVED |
| `AUD-13` | HIGH | B1 | `suit-zone` `ZoneEnforcementController`, `ZoneBoundaryGuard` | `UseEntityCallback` 비적대/탈것 `else` 분기 + 일반 `AbstractHorse` 인벤토리 보호 (`ZoneProtectionEngineTest`) | RESOLVED |
| `AUD-14` | HIGH | B1 | `suit-zone` `ZoneEnforcementController`, `ZoneEnforcementTicker` | 구역 내 열린 컨테이너 세션 좌표 추적 + 틱/클릭 실시간 `evaluateContainerAccess` 재평가 (`ZoneMixinAndWithdrawGuardTest`) | RESOLVED |
| `AUD-15` | HIGH | B1 | `suit-zone` `ZonePolicyEvaluator` | `evaluateEnvironmentBlockModify` `BREACHED` 허용을 길드 `MODULE_BAY`로 한정 (`AuditBatch4ZoneGeometryAndPolicyTest`) | RESOLVED |
| `AUD-16` | HIGH | B1 | `suit-zone` `ZoneBoundaryGuard`, `ZoneProjectileMixin` | 발사 원점 좌표+차원 저장 및 실시간 `owner` 대신 원점 우선 사용 (`ZoneMixinAndWithdrawGuardTest`) | RESOLVED |
| `AUD-17` | HIGH | B1 | `suit-zone` `ZoneBoundaryGuard` | 눈덩이/달걀/무주인 일반 디스펜서/아군 투사체 실드 차감 제외 + `LargeFireball`/`WitherSkull`만 `SIEGE_EXPLOSION` (`ZoneProtectionEngineTest`) | RESOLVED |
| `AUD-18` | HIGH | B1 | `suit-zone` `ZoneCrudService` | 배타 임대 구획에서 `NON_HOSTILE_ENTITY_PROTECT` 비활성 및 부모 `ALLOW` 상속 `INHERIT` 차단 (`ZonePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-19` | HIGH | B2 | `suit-guild-ships` `guild_ships V2`(+rollback), `GuildShipsModule` | 결투/함선 FK 완화 + `SocialRuntime.registerGuildDisbandHooks` 등록 (`GuildShipDuelPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-20` | HIGH | B2 | `suit-social` `SocialDiplomacyService`, `SocialSqlSupport` | `currentStatus == status` 거부 + 동일 상태 `updated_at` 보존 (`SocialPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-21` | HIGH | B2 | `suit-research` `ResearchSnapshotCache`, `suit-guild-ships` `GuildShipDuelVerifier` | 단일비행 `Mutex` + 단조 버전 코얼레싱 + `refreshBestEffort` (`ResearchPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-22` | HIGH | B2 | `suit-research` `ResearchService` | `ON CONFLICT (receipt_id) DO NOTHING RETURNING` + 입력 길이/`isFinite()`/`Math.addExact` 검증 (`ResearchPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-23` | HIGH | B2 | `suit-economy` `BazaarSettlementService` | `distinctBy { it.first }` 중복 거부 + `executeBatch()` 건수 검증 (`Audit2026HardeningAndOptTest`) | RESOLVED |
| `AUD-24` | HIGH | B2 | `suit-storage` `StorageModels`, `StorageService` | `FROZEN` 만료/해제(`unfreezeContainer`) 및 `applyQuotaChange` 시 실제 초과 슬롯 기반 `WITHDRAW_ONLY` 판정 (`StoragePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-25` | HIGH | B2 | `suit-storage` `StorageService` | `depositEntry` `isAuthorized` 기본값 제거 + 소유자/컨테이너 멱등키 일치 + `Int` 상한 선검사 (`StoragePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-26` | HIGH | B2 | `suit-storage` `ItemComponentStorageCodec` | 유일 슬롯 + `Long` 총 바이트 + 기존 크기 합산 + `BLOCK_ENTITY_DATA`/`CONTAINER_LOOT` 차단 + `nestingDepth in 0..1` (`ItemComponentStorageCodecTest`) | RESOLVED |
| `AUD-27` | HIGH | B3 | `suit-combat` `CombatBallisticIframeMixin.java`, `CombatModels` | 타깃 스코프·재진입/예외 안전 복원 프레임 + 진입 즉시 소비(Thorns 격리) (`CombatBallisticsUnitTest`, `SuitMixinRegressionGameTest`) | RESOLVED |
| `AUD-28` | HIGH | B3 | `suit-combat` `CombatResolutionPipeline` | `[startPos, endPos]` 스웹트 실드 경계 교차 계산·전단 피격 보존·후단 차단·정확 거리 감쇠 (`CombatPipelineIntegrationTest`) | RESOLVED |
| `AUD-29` | HIGH | B3 | `suit-combat` `LagCompensationBuffer`, `CombatResolutionPipeline` | `t`-정렬 누적 관통 차감·`dimensionId`·250ms 수명·16m 텔레포트 가드·주기적 정리·`trace.startPos` 사용 (`CombatBallisticsUnitTest`) | RESOLVED |
| `AUD-30` | HIGH | B3 | `suit-combat` `VirtualProjectileEngine`, `CombatDefinitionRegistry` | `canPierce &&` 조건·`sonic_resonator` 속도 `999.0`·`armorPts` 안전 클램핑 (`CombatBallisticsUnitTest`) | RESOLVED |
| `AUD-31` | HIGH | B2 | `suit-exosuit` `SuitNanoparticleEngine`, `ExosuitCarrierItem`, `ArmoryDeliveryModels` | `deployedDial` 스냅샷 고정 + `Long` 클램핑 + 코덱/`TunedSuitCarrier` 라운드트립 (`Phase3A2UnitTest`) | RESOLVED |
| `AUD-32` | HIGH | B2 | `suit-exosuit` `SuitDockService`, `SuitDeploymentController` | `suits FOR UPDATE` 소유자/생존 검증 + `CipherKeyAuthorization` 위임 + 안전구역 타인 노획 차단 + `SUMMONING` 단일 중단 (`SuitDockPostgresConcurrencyIntegrationTest`, `Phase3A2UnitTest`) | RESOLVED |
| `AUD-33` | HIGH | B2 | `suit-vessel-core` `VesselService` | 포화 워프 비용/급유 계산 + 소유자 인가 검증 + 비음수 쿨다운/TTL (`VesselCorePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-34` | HIGH | B2 | `suit-mothership` `mothership V2`(+rollback), `MothershipService` | `(buyer_uuid, idempotency_key)` 구매자별 멱등키 + `maxFuel > 0` + 소유자/함급 일치 (`MothershipPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-35` | MED | B2 | `suit-social` `SocialGuildService` | `disbandGuild` 가드 거부 시 명시적 `rollback()` (`SocialPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-36` | MED | B3 | `suit-social` `SocialModule`, `suit-zone` `ZoneEnforcementTicker` | `SocialSnapshotCache.reconcileIfDirty` 소유권을 `SocialModuleBootstrap` 20틱 루프로 이관 (`SocialPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-37` | MED | B3 | `suit-core` `SuitCoreRuntime` | `openHandle()` 직후 및 `publishHandle()` 직전 `ensureActive()` + `isShuttingDown` 가드 (`ModularJarArchitectureIntegrationTest`) | RESOLVED |
| `AUD-38` | MED | B5 | `ops/DR_RUNBOOK.md`, `STRUCTURE.md`, `.agent/*`, `ci.yml`, `build.gradle.kts`, `settings.gradle.kts` | 12모듈/27 Mixin/22 SQL/6 fail-closed 모듈 일괄 동기화 + 4종 `INV-*` 등록(53/53) | RESOLVED |
| `AUD-39` | MED | B2 | `suit-economy` `ColdStartMarketMaker` | `BigDecimal` 스프레드 계산으로 오버플로/정밀도 손실 제거 (`ColdStartMarketMakerPostgresIntegrationTest`) | RESOLVED |
| `AUD-40` | MED | B3 | `suit-economy` `BazaarSettlementService` | `claimCoinSettlement`/`claimAllAvailableCoinSettlements` `users -> bazaar_settlements` 락 정렬 + JDBC Array `.free()` (`CrossModuleUserLockDeadlockPostgresIntegrationTest`) | RESOLVED |
| `AUD-41` | MED | B2 | `suit-news-quest` `QuestContractService` | 포화 진척도 덧셈(`minOf(delta, target - current)`) (`QuestContractPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-42` | MED | B2 | `suit-news-quest` `QuestContractService` | `issuer_uuid` 멱등키 대조 + 미래 `expiresAt` 검증 + `fetchDbNow()` (`QuestContractPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-43` | MED | B4 | `suit-core` `StaleDeliveryMonitor`, `suit-exosuit` `SuitService`/`SuitArmoryService` | 공용 `staleCutoffTimestamp` 추출 + 읽기 전용 조회/stale 감사 `db.readOnlyJdbc` 전환 (`SuitPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-44` | MED | B5 | `suit-integration-tests` `CrossModuleUserLockDeadlockPostgresIntegrationTest` | 전 12모듈 마이그레이션 + `Mothership`/`Quest`/`Vessel`/`GuildShips`/`SuitDock`/`claimAllAvailableCoinSettlements` 동시 워커 추가 | RESOLVED |
| `AUD-45` | MED | B5 | `suit-integration-tests` `ModularJarArchitectureIntegrationTest`, `SuitMixinRegressionGameTest` | 12모듈 전체 부트스트랩/마이그레이션/GameTest `expectedMods` 동기화 | RESOLVED |
| `AUD-46` | MED | B5 | `suit-integration-tests` `SuitMixinRegressionGameTest` | `MinecartHopper`·`Dropper`·`Lava`·`UseBlock OFF_HAND`·`CoreCombatTagMixin` 실월드 GameTest 추가 + deprecated 경고 제거 | RESOLVED |
| `AUD-47` | MED | B5 | 6개 PG 동시성 스위트 (`Storage`, `Quest`, `Mothership`, `GuildShips`, `SuitDock`, `VesselCore`) | 배치 2~5 걸쳐 전 6개 스위트에 동시성 경합·인가·오버플로·DB 최종 상태 검증 보강 완료 | RESOLVED |
| `AUD-48` | MED | B5 | 7개 테스트 파일 + `IsolatedPostgresSchema.kt` | 7개 싱글톤 오염 테스트 `@AfterAll`/`@AfterEach`/`finally` 리셋 + `DatabaseConfig.fromTestEnv()` 통일 + `IsolatedPostgresSchema` 공용화 | RESOLVED |
| `AUD-49` | MED | B1 | `suit-zone` `ZoneEnforcementTicker` | `/zone view` 만료 비교를 `CombatTagTracker.monotonicMillis()`로 통일 (`ZoneMixinAndWithdrawGuardTest`) | RESOLVED |
| `AUD-50` | MED | B3 | `suit-zone` `ZoneGeometry` | `Polygon2DWithY` 유한/면적/단순 다각형(비자기교차) 검증 + 부모 변 중점 내부 포함 거부 (`AuditBatch4ZoneGeometryAndPolicyTest`) | RESOLVED |
| `AUD-51` | MED | B1 | `suit-zone` `ZoneExplosionMixin`, `ZoneBoundaryGuard` | 폭발 거리·`ignoreExplosion`·아군 유발자 필터 추가 (`ZoneProtectionEngineTest`) | RESOLVED |
| `AUD-52` | MED | B3 | `suit-zone` `ZoneProtectionModule` | `SuitOwnershipApi.isInsideProtectedZone`에서 `ZoneType.DIMENSION` 제외 (`ZoneProtectionEngineTest`) | RESOLVED |
| `AUD-53` | MED | B3 | `suit-combat` `WeaponStateMachine`, `CombatModels` | `SEMI`/`BURST`/`AUTO` 트리거 상태·`startReload` `readyAtMs` 가드·첨부물 슬롯/유한배수 검증 (`CombatBallisticsUnitTest`) | RESOLVED |
| `AUD-54` | MED | B3 | `suit-combat` `CombatDefinitionRegistry` | 기본 스냅샷 6종 동기화 + `fire_modes` 안전 파싱 (`CombatBallisticsUnitTest`) | RESOLVED |
| `AUD-55` | MED | B2 | `suit-guild-ships` `GuildShipDuelVerifier`, `GuildShipsModule` | `removeIfDuel(zoneId, duelId)` + `failClosedInProdOnPreloadFailure = true` (`GuildShipDuelPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-56` | MED | B1 | `suit-mothership` `MothershipSafezone` | 단일 불변 `Pair` `@Volatile` 참조로 JMM 발행 역전 차단 (`MothershipSafezoneTest`) | RESOLVED |
| `AUD-57` | MED | B1 | `suit-exosuit` `SuitCommand` | `deliverReservedSuit` 2회 재시도 + 반환값/예외 검증 및 관리자 감사 안내 분기 | RESOLVED |
| `AUD-58` | LOW | B2 | `suit-research` `ResearchModels` | `BigDecimal` 기반 기부 한도 계산 (`ResearchPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-59` | LOW | B5 | `scripts/code_map.py` | 12+1 모듈 및 `.kt`/`.java`/`gametest` 집계 반영 (`python3 scripts/code_map.py summary`) | RESOLVED |
| `AUD-60` | LOW | B2 | `suit-storage` `StorageService` | `details_json` JSON 문자열 이스케이프 (`StoragePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-61` | LOW | B2 | `suit-news-quest` `QuestVerificationEngine` | `radius` 상한 + `expectedId.isNotEmpty()` 검증 (`QuestContractPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-62` | LOW | B4 | `SuitService`, `SuitArmoryService`, `DynamicParameterRegistry`, `MothershipService`, `SocialSnapshotCache`, `ZoneSnapshotCache`, `SuitPartRegistry`, `SuitBlueprintRegistry` | 프로덕션 원시 `connection.connection as Connection` 및 중복 `users` SQL 헬퍼 전량 `SuitEconomyApi`/`jdbcConnection()` 일원화 | RESOLVED |
| `AUD-63` | LOW | B4 | `suit-exosuit` `SuitFlightController`, `SuitWornStateRegistry` | 착용 캐시·중복 소유권·스케일·비동기 DB 파괴 조정을 `SuitWornStateRegistry`로 분리 (공개 API 무중단 위임) | RESOLVED |
| `AUD-64` | LOW | B1 | `suit-zone` `ZoneLeaseService` | `revokeLease` `GREATEST(NOW(), created_at + INTERVAL '1 microsecond')` (`ZonePostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-65` | OPT | B4 | `suit-economy` `BazaarQueryService`, `BazaarOrderMatchingService` | 잔여 읽기 전용 6메서드 `db.readOnlyJdbc` 전환 (`BazaarPostgresConcurrencyIntegrationTest`) | RESOLVED |
| `AUD-66` | OPT | B1+B4 | `suit-zone` `ZoneBoundaryGuard`, `ZonePolicyEvaluator`, `ZoneSnapshotCache` | `MinecartHopper` 야생 단축 + `toPrimary` 호이스팅 + `primaryZoneAt` + `bansByZone` 무할당 인덱스 (`EngineMicroBenchmarkTest`) | RESOLVED |
| `AUD-67` | OPT | B3 | `suit-combat` `CombatModels`, `VirtualProjectileEngine` | 3축 슬랩 인라인 원시 `Double` + 지연 컬렉션 할당 (`CombatBallisticsUnitTest`, `EngineMicroBenchmarkTest`) | RESOLVED |
| `AUD-68` | OPT | B4 | `suit-exosuit` `SuitWornStateRegistry`, `SuitFlightController` | 비착용자 20 TPS 빠른 탈출 가드 (`isTracked || isInCombatMode`) | RESOLVED |
| `AUD-69` | OPT | B4 | `suit-exosuit` `SuitPartItem`, `SuitCoreItem` | 128슬롯 `WeakReference<CustomData>` 직사상 파싱 캐시 (`SuitArmoryAndWeaponTest`) | RESOLVED |

## 최종 검증 게이트 실측 결과

- **JUnit (격리 PG16 `SUIT_TEST_DB_*`)**: `64개 스위트, 269/269 통과 (skipped 0, failures 0, errors 0, Kotlin 경고 0건)`
- **Headless MC `26.3` Server GameTest**: `14/14 통과 (6.420s)` — `MixinEnvironment.audit()` 27종 Mixin 전수 감사 + 12모듈 기동 검증 + 실월드 회귀(`ZoneMinecartHopperMixin`, `ZoneDropperMixin`, `ZoneLavaMixin`, `UseBlockCallback OFF_HAND`, `CoreCombatTagMixin` 포함)
- **독립 JAR & JiJ 검증**: `verifyCoreJarInJar` 12개 JiJ JAR 통과 · `verifyModuleJars` 12개 독립 Fabric JAR 통과 (`915` 클래스, `35` 고유 패키지, `0` split packages, 3계층 DAG 검증)
- **SQL 마이그레이션 & 롤백 드라이런 (PG16)**: 12개 Flyway 도메인 **22 UP PASS → 22 DOWN PASS (잔여 객체 0) → 22 RE-UP PASS**
- **운영 & 위생**: `bash -n ops/scripts/backup-dual-store.sh` PASS · `docker compose -f ops/docker-compose.prod.yml config --quiet` PASS · `python3 scripts/code_map.py summary` PASS (`172` main / `66` test+gametest / `44` SQL) · `git diff --check` PASS
- **불변조건**: [invariants.md](../invariants.md) **53/53 `VERIFIED`** (`INV-VSL-001`, `INV-MSH-001`, `INV-MM-001`, `INV-NANO-001` 신규 등록)
