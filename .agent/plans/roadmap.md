# Suit Mod Roadmap & Tasks

> 기준: Minecraft `26.3` (Unobfuscated, **전역 전 버전 동결**) + Java `25` + Kotlin `2.4.21` + PostgreSQL 16 + Flyway (`ADR-006 ~ ADR-026`)
> 완료된 Phase의 상세 체크리스트와 검증 기록은 [phases.md](../history/phases.md)에 보관합니다.

## 완료된 단계 요약 (Archived in `.agent/history/phases.md`)

| 단계 | 핵심 결과 | 스키마 / 검증 | 상세 이력 |
|---|---|---|---|
| **Phase 0** | MC `26.3`·Java `25`·Kotlin·PostgreSQL/Flyway·Polymer/sgui 기반 구축 | `V1` | [phases.md](../history/phases.md#phase-0-개발-기반-완성) |
| **Phase 1** | 바자 체결·에스크로·3단계 정산함·지연 보관료·stale 감시·`sgui` | `V2` / 감사 `A-01~04` 해결 | [phases.md](../history/phases.md#phase-1-경제-원장--바자-코어) |
| **Phase 2 & 하드닝** | 표준 슈트 Mk.1 MVP·Impulse 비행·안전구역·`PROD` DB 가드(`A-05`)·`ServerSessionGuard` | `V3` / `41/41` (`23/23 INV`) | [phases.md](../history/phases.md#phase-2-최소-플레이-루프-mvp--pre-phase-3-하드닝) |
| **Phase 2.5** | 캐리어 `CUSTOM_DATA["suit"]` 자기완결, `SBP1:` 설계도, 동적 변수 엔진, 물리 암호화 키 & 명령어 | `V4` / `48/48` | [phases.md](../history/phases.md#phase-25-데이터-주도-기반-개편--암호화-키-adr-010) |
| **Phase 3A-1** | 데이터 주도 부품 레지스트리, 물리 코어·부품·4부위 갑옷 무기고 설비, `웅크리기+F` 전투 핫바, 사망 드롭 | `V5` / `64/64` (`29/29 INV`) | [phases.md](../history/phases.md#phase-3a-1-물리-무기고데이터-주도-부품전투-모드사망-드롭-adr-011) |
| **비전 정렬** | `ADR-012` 마스터 비전 정렬 & `.agent/history/` 아카이브 체계 도입 | `4091919`, `db06aab` | [phases.md](../history/phases.md#adr-012-마스터-비전로드맵-문서-동기화-2026-12-01) |
| **Phase 3A-1.5** | 무기고 DB↔GUI 원자성(`armory_deliveries`), `V6` 양방향 FK·`DESTROYED` CHECK, 워크벤치 4분할, `ADR-011/012` 정합화 및 Mixin/암호키/CAS 하드닝 | `V6` / `81/81` (`29/29 INV`) | [phases.md](../history/phases.md#phase-3a-15-무기고-원자성-하드닝--책임-분리--v6-db-무결성--adr-011012-기획-정합화-adr-013-2026-12-01) |
| **글리치 감사 하드닝** | `CRITICAL` (`C-1`, `C-3~9`) · `HIGH` (`H-1~10`) · `MEDIUM` (`M-1~9`) · `LOW` (`L-3`/`L-4`) 수정 | PR #1 `736284c` / `116/116` (`29/29 INV`) | [phases.md](../history/phases.md#글리치-감사-보안-하드닝-critical--high--medium--low-일부-2026-12-01--02-pr-1) |
| **기획 최신화** | `Phase 3P` 착수 전 `ADR-015`(행성 길드 거점 보호·길드 RBAC/외교 이관·핫바 표기 통일) 및 기준선 `116/116` 반영 | `825ad31` / 문서 전용 | [phases.md](../history/phases.md#adr-015-phase-3p-착수-전-기획-최신화-2026-12-02) |
| **Phase 3P Stage 0~2** | Gradle 멀티모듈 DAG(`Stage 0`) · `:suit-social` 4계층 소셜/길드 RBAC/외교/용병/O(1) IFF(`Stage 1`) · `:suit-zone` 계층형 3D 구역/프로토스 실드/임대/19 Mixin(`Stage 2`, `ADR-016`) | `social V1~V3` · `zone V1~V2` / `36/36 INV` | [phases.md](../history/phases.md#stage-3-착수-전-기획-최신화-2026-12-02) |
| **2026-12-03 전수 감사 하드닝 (57/57)** | 5모듈 전수 감사 57/57 전 항목 하드닝·최적화(Batch 1~5), `V8_1 ~ V8_4`(+롤백), JiJ, 구역 방어 Mixin 19종(총 24종) | PR #10 `6ac7db7` / `185/185` (`36/36 INV`) | [phases.md](../history/phases.md#2026-12-03-5모듈-전수-감사-하드닝최적화-완결-5757--batch-15-pr-10) |
| **Phase 3M (독립 JAR 8모듈 전환)** | 기존 5모듈 → 3계층 독립 Fabric JAR 8모듈(`suit-core` 7대 API·JiJ 12 JAR + Service 6 + `suit-exosuit`) + `:suit-integration-tests`, 독립 Flyway `flyway_history_<domain>` + 레거시 `V8.4` 무손실 브릿지, 0 split packages | 독립 `core`/`social`/`zone`/`economy`/`exosuit` / `198/198` (`39/39 INV`) | [phases.md](../history/phases.md#phase-3m-기존-코드-3계층-독립-fabric-jar-8모듈-전환-adr-017-2026-12-04) |
| **2026-12-04 심층 감사 하드닝 & 최적화** | `BUG-01 ~ BUG-10` 결함 하드닝 · `OPT-01 ~ OPT-06` 핫패스 최적화(`readOnlyJdbc`, `reWriteBatchedInserts`, `SUIT_DB_MAX_POOL_SIZE`, Fastutil 청크 인덱스, 무복사 NBT 등) · `verifyModuleJars` 3계층 DAG 일반화 | PR #15 `f93c201` / `49개 스위트 218/218` (`39/39 INV`) | 본 문서 M1 완료 내역 참조 |
| **2026-12-05 12모듈 전수 감사 하드닝 (69/69)** | `AUD-01 ~ AUD-69` 전 항목 5배치 완료(실서버 보호구역·`ZoneMinecartHopperMixin`·실드·V4 유틸 4종·Docker/PITR, `storage`/`guild_ships`/`mothership` `V2`+롤백, 전투 탄도·스웹트 실드·락 DAG, 20 TPS 핫패스·`SuitWornStateRegistry`·JDBC 일원화, 12모듈 동시성/GameTest/SSOT 동기화) | `fix/audit-2026-12-05-hardening` / `64개 스위트 269/269` · GameTest `14/14` (`53/53 INV`) | [2026-12-05-full-codebase-audit.md](../audit/2026-12-05-full-codebase-audit.md) |

---

## 전역 전 마일스톤 (`M1 ~ M5` — `ADR-020` 결정적 백엔드·CI 완결 전략)

> **핵심 원칙 (`ADR-020`)**: 실서버 플레이테스트가 불가한 전역 전 기간에는 **JUnit·PostgreSQL·GameTest CI로 100% 검증되는 결정적(Deterministic) 도메인 엔진·DB 스키마·동시성·SPI 계약만 완결**하고, 체감·아트·밸런스·버전 종속 영역은 얇은 어댑터/데이터 계약 뒤로 유예한다. **Minecraft 버전은 전역 직전(M5)까지 `26.3`에 동결(Freeze)**한다.
> 상세 아키텍처·모듈 명세: [platform_foundation_plan.md](platform_foundation_plan.md) · [phase3a_redesign_plan.md](phase3a_redesign_plan.md) · [expansion_systems_spec.md](../specs/expansion_systems_spec.md) · [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md)

### M1 — 안정화 & 기술 부채 청산 (✅ 완료)
- [x] **심층 감사 하드닝 (`BUG-01 ~ BUG-10`) & 핫패스 최적화 (`OPT-01 ~ OPT-06`)** (PR #15 `f93c201`, **49개 스위트 218/218, 0 skipped, Kotlin 경고 0건**): 무기고 슬롯 overflow 보존(`BUG-01`), `ShieldLiveTuple` 단일 CAS(`BUG-02`), `CoreModuleBootstrap` PROD fail-closed·유계 종료 펌프(`BUG-03`), 확정 사망 DB 재시도(`BUG-04`), 바자 구조적 suspend·배치 수령(`BUG-05`), 단조 시계·`BazaarReadGuard`(`BUG-06`), 세금 `Long` 포화(`BUG-07`), 순환 부모·실드 내부/동맹 오폭 차단(`BUG-08`), 종료 훅 정렬(`BUG-09`), `delivery_token=NULL`·정밀 다각형 겹침(`BUG-10`), `OPT-01 ~ OPT-06`(`readOnlyJdbc`, `reWriteBatchedInserts`, `SUIT_DB_MAX_POOL_SIZE`, Fastutil 청크 인덱스, 무복사 NBT, 비트마스크 인벤토리)
- [x] **`verifyModuleJars` 3계층(Core→Service→Feature) DAG 금지 의존성 검증 일반화** (PR #15 `f93c201`, `build.gradle.kts`)
- [x] **대형 서비스/컨트롤러 4종 도메인별 분리 & 공통 JDBC 헬퍼 정리** (`refactor/m1-service-decomposition`, **49개 스위트 218/218, 0 skipped, Kotlin 경고 0건, 8 JAR / 687클래스 / 0 split packages**): `ZoneService`(2,703→267줄 + `ZoneCrudService`/`ZoneLeaseService`/`ZoneShieldService`/`ZoneSqlSupport`), `BazaarService`(2,072→204줄 + `BazaarOrderMatchingService`/`BazaarSettlementService`/`BazaarQueryService`/`BazaarSqlSupport`), `SocialService`(1,844→167줄 + `SocialRelationService`/`SocialGuildService`/`SocialDiplomacyService`/`SocialSqlSupport`), `ZoneEnforcementController`(1,824→720줄 + `ZoneBoundaryGuard`/`ZoneEnforcementTicker`), `:suit-core` `SuitJdbcSupport`·`SuitEconomyApi` 락 DAG 공용화, `:suit-combat` EULA SF 메타데이터 정렬

### M2 — 테스트 안전망 & 최소 SRE 훅 구축 (✅ 완료)
- [x] **Headless Server GameTest CI 도입 (`src/gametest`)**: `suit-integration-tests`에 Fabric Loom `fabricApi.configureTests`(`runGameTest`) 및 `.github/workflows/ci.yml` 연동 완료 (클라이언트 없이 실제 MC `26.3` 20 TPS 서버 부팅 및 자동 검증)
- [x] **기존 25종 Mixin 회귀 테스트 스위트**: `SuitMixinRegressionGameTest`에서 `MixinEnvironment.audit()` 전수 감사(25종 Mixin 전원 적용 검증 — 도입 즉시 `ZoneHopperMixin.kt` Kotlin `Companion` 정적 필드 기동 크래시 적발·`ZoneHopperMixin.java` 전환 수정) + 실월드 피스톤·폭발·유체·호퍼·발사기·낙하 블록·전투 태그·슈트 캐리어 9/9 통과(`5.88s`)
- [x] **순수 엔진 마이크로 벤치마크 테스트**: `EngineMicroBenchmarkTest` 추가 (`SocialIffResolver` 10만 회 `1.53 µs/op`·`16.5 B/op`, `ZonePolicyEvaluator` 64구역 15만 회 `2.13 µs/op` — 20 TPS 여유분 정량 회귀 게이트)
- [x] **`:suit-core` 최소 SRE 훅 2종 (Ponytail YAGNI)**:
  1. 메트릭 수집 SPI (`SuitMetricsRegistry` · `SuitMetricsSink` · `DatabaseHandle.poolMetrics()` · `SuitCoreRuntime.activeIoJobCount()` · `SocialSnapshotCache`/`ZoneSnapshotCache` 리프레시 카운터)
  2. `StaleDeliveryMonitor` 외부 알림 웹훅 SPI (`StaleDeliveryAlertSink`, 예외 격리 + `CancellationException` 전파 — `SuitMetricsAndAlertSpiTest` 검증)
  *(멀티서버용 `CacheInvalidationBus`와 콜드스타트용 Factory AI 마켓메이커 포트는 실제 소비자가 생기는 M5/전역 후로 유예)*

### M3 — CBT 필수 백엔드 완성 (✅ 완료 — `ADR-018`, `ADR-020`, `feature/m3-cbt-core-backends`)
- [x] **`:suit-storage` 완전 구현 (`flyway_history_storage`, `INV-STR-001 ~ 003`)**: 2계층 저장소(DB 가상 Cargo/선반 `AVAILABLE -> DELIVERING -> DELIVERED` 3단계 인출·모선 개인 Cargo 약탈 영구 불가 및 작위/범죄 제재[`WITHDRAW_ONLY` 축소·동결·몰수 감사 로그]·길드 `BREACHED` 16-way 동시 약탈 락 + `ItemComponentStorageCodec` 중첩 깊이 1 & 64 KiB 가드) — `StoragePostgresConcurrencyIntegrationTest` · `ItemComponentStorageCodecTest` · GameTest `storageItemComponentNestingGuard` 통과
- [x] **`:suit-research` 완전 구현 (`flyway_history_research`, `INV-RES-001`)**: `:suit-core` **`ResearchGate` SPI**(미로드 시 `UNLOCKED` 폴백, `INV-MOD-001`) + `research_nodes`·`research_contributions`·`account_cosmetic_entitlements` + Pacing Cap(`max_donation_ratio` + `min_unlock_at`)·멱등 영수증(`receipt_id`)·단조 해금·영구 코스메틱 — `ResearchPostgresConcurrencyIntegrationTest` 통과
- [x] **`:suit-combat` 순수 엔진·DB·SF 무장 데이터 완결 (`flyway_history_combat` `combat V1`, `INV-CMB-001 ~ 005`)**:
  - `VirtualProjectileEngine`(스웹트 선분 레이캐스트·히트스캔·`DistanceDamageFalloff`·비례 `HitZone`·`armor_ignore`+STF 탄속 방호·관통), `WeaponStateMachine`(원자적 장전·약실 `+1`·`drawTimeMs`·5부착물 보정치), `LagCompensationBuffer`(4틱 링 버퍼·`0..150ms` 클램핑·현재 월드 차폐), `CombatBallisticIframeMixin`(MC `26.3` `LivingEntity.damageCooldownTime` 탄도체 전용 i-frame 우회), `CombatResolutionPipeline` ↔ `SocialIffResolver` ↔ `ZonePolicyEvaluator`/`ZoneShieldCombatEngine` 1회 흡수 + 비대칭 벙커 + Lock-in CQB 완결 ([platform_foundation_plan.md §5](platform_foundation_plan.md))
  - **EULA 컴플라이언스 (`ADR-020`)**: 모든 원거리 무장·탄약·역할군·시드 데이터를 비현실적 **SF 에너지·레일·플라즈마·음향·나노** 컨셉으로 고정(현실 총기·구경 0건)
  - **체감층 분리 & 검증**: 좌클릭 ADS·패킷 반동·150ms 손맛 튜닝은 얇은 `CombatFeelAdapter` 뒤로 분리; `CombatBallisticsUnitTest` · `CombatPipelineIntegrationTest` · `EngineMicroBenchmarkTest`(500발 멀티틱 시뮬레이션) · GameTest `combatBallisticIframeBypassPreservesVanillaIframes`(26종 Mixin 전수 감사) 통과

### M4 — 확장 토대 및 온보딩 기반 (✅ 완료)
- [x] **`M4-1` `Phase 3A-2` (`:suit-exosuit` 도메인·DB 완결 — Display 연출 제외, `exosuit V4`)**: `SuitNanoparticleEngine`(나노입자 제3 자원·`armorcost` 다이얼·카트리지·전개/환수 보존·현장 수복 + `SuitCarrierCodec` NBT 직렬화), `SuitDeploymentController` & `SuitDockService`(4대 전개 모드 상태 머신 + `suit_docked_stands` 부분 유니크·16-way 단일 회수/노획·암호키/안전구역 보호), `SuitUtilityController`(채굴 레이저·광맥 스캐너·정밀 호버·수리 빔 `behavior_key` 실행기 + `V4` 시드) — `Phase3A2UnitTest` · `SuitDockPostgresConcurrencyIntegrationTest` 통과 ([phase3a_redesign_plan.md](phase3a_redesign_plan.md))
- [x] **`M4-2` `:suit-vessel-core` · `:suit-mothership` · `:suit-guild-ships` 도메인·DB·SPI 완결 (3D 맵 건축 제외)**: `vessel V1`(`VesselService` 연료·워프·잔류 파동), `mothership V1`(`MothershipService` 1인 1표 의회·전역 락 DAG 조선소 원자적 건조·`MothershipHubService` `CapabilityRegistry` 마운트), 신규 독립 Feature JAR `:suit-guild-ships`(`guild_ships V1`, `GuildShipService`, `GuildShipDuelVerifier` → `ZoneRuntime.duelVerifier` 실구현체 연결) — `VesselCorePostgresConcurrencyIntegrationTest` · `MothershipPostgresConcurrencyIntegrationTest` · `GuildShipDuelPostgresConcurrencyIntegrationTest` 통과
- [x] **`M4-3` `:suit-news-quest` 계약 퀘스트 원장 한정 선구축 (언론·AI 제외, `flyway_history_news_quest`, `INV-QST-001`)**: 신규 독립 Service JAR `:suit-news-quest` (`news_quest V1` + 롤백), 신규 유저 10~15분 온보딩 고정 NPC 튜토리얼 3종 시드(`per_account_limit = 1`), `QuestVerificationEngine`(납품·채굴·좌표 자동 검증), `QuestContractService`(100% 선에스크로·16-way 단일 정산·정산 vs 취소 환불 코인 보존) — `QuestContractPostgresConcurrencyIntegrationTest` 통과

### M5 — 전역 직전 런칭 브릿지 (진행 중 — `M5-1` · `M5-2` · `M5-3` · `2026-12-06 전수 감사` · `ADR-022` · `ADR-023` 핵심 3종 완료, 후속 구현 및 `M5-4` MC `27.x` 포팅 예정)
- [x] **`M5-1` 프로덕션 운영·재해복구(DR) 키트**: [ops/docker-compose.prod.yml](../../ops/docker-compose.prod.yml)(MC `26.3` + PG16 WAL 아카이빙), [ops/scripts/backup-dual-store.sh](../../ops/scripts/backup-dual-store.sh)(RCON `save-off`/`save-all flush` + `pg_basebackup` + 월드 아카이브 시점 동기화), [ops/DR_RUNBOOK.md](../../ops/DR_RUNBOOK.md)(PITR·이중 저장소 복구 및 `DELIVERING` 수동 감사 절차)
- [x] **`M5-2` CBT 콜드스타트 대비 단순 룰 기반 Factory AI 마켓메이커**: `:suit-economy` `ColdStartMarketMaker`(기존 `BazaarService` + 고정 시스템 UUID + DB 기반 일일 코인 예산 하드캡·`Mutex`·주문 통합) — `ColdStartMarketMakerPostgresIntegrationTest` 통과
- [x] **2026-12-05 12모듈 전수 감사 하드닝 (`AUD-01 ~ AUD-69`, 69/69)**: [2026-12-05-full-codebase-audit.md](../audit/2026-12-05-full-codebase-audit.md) — `64개 스위트 269/269 (0 skipped, Kotlin 경고 0건)`, Headless GameTest `14/14` (`27 Mixin`), 12도메인 22 SQL UP/DOWN/RE-UP 드라이런, `53/53 INV` 검증 완료
- [x] **2026-12-06 5인 스웜 전수 재감사 Must-Fix (`#1 ~ #10`)**: [2026-12-06-full-codebase-audit.md](../audit/2026-12-06-full-codebase-audit.md) — Ops DR 자급 WAL 번들·원자 `archive_command`·`pg_archivecleanup`(`#1`), 실드 HP/워터마크(`#2`), 스웹트 `shieldCutoffT`(`#3`), 길드 해산 가드 우선순위(`#4`), `DUEL` `BREACHED` 임대 보호(`#5`), 가상 모선 비적대 보호(`#6`), 바자 일괄 수령 실패 감사 로그(`#7`), `storage V3` 행위자별 멱등키·`StorageDepositOutcome`(`#8`), `ColdStartMarketMaker` 순예산·주문수·시스템 `ITEM` 정리(`#9`), Suit Studio ZIP 스트리밍·프록시 CSRF(`#10`, `074c5d3`) 해결 완료
- [x] **2026-12-06 감사 후속 하드닝 & Lean 정리 (`#11 ~ #20` + Minor/Lean)**: Should-Fix `#11 ~ #18`, Nice-to-have `#19 ~ #20`, 경미 항목 및 Lean 중복 정리 완료 — `13개 모듈 JUnit 306/306 (0 skipped)`, `GameTest 14/14`, `verifyModuleJars 12 JARs/942 classes/35 packages/0 split packages`, `24 마이그레이션 + 24 롤백` 전모듈 UP/DOWN/RE-UP 검증 통과 ([2026-12-06-full-codebase-audit.md](../audit/2026-12-06-full-codebase-audit.md))
- [x] **`M5-3` CBT 필수 거버넌스·라이브 운영·이벤트 스케줄러·디스코드 백엔드 완결 (`ADR-021`, MC `26.3` 동결 상태 선구축)**:
  - `Phase G1`: `:suit-core` 운영/거버넌스/커맨드 Zanzibar ReBAC SSOT(`core V2`, `exclusion`·`expires_at`·`Zookie`, `fabric-permissions-api-v0:0.7.2` 내장) 및 `:suit-social`·`:suit-zone` `ExternalRelationResolver` 무잠금 위임 통합(이중 쓰기 0, `INV-AUTHZ-001 ~ 002`)
  - `Phase G2`: 신규 `:suit-ops` 독립 JAR(`ops V1`) — 2트랙 제재 원장(`SYSTEM_*` vs `CIVIC_*`), 4대 도메인 `DELIVERING` 통합 복구기, 6대 도메인 서킷 브레이커, 스태프 Vanish/읽기전용 인스펙터, 루프백 Prometheus 익스포터 및 외부 운영 모드(`Spark`·`Ledger`·`Chunky`) 정렬 (`INV-OPS-001`)
  - `Phase G3`: `:suit-mothership` 공공 국고(`mothership V3` `mothership_treasury`) + `:suit-news-quest` 3대 캠페인 퀘스트(`news_quest V3`: `GLOBAL_COOP`·`COMPETITIVE_RANKED`·`PHASED_CAMPAIGN`) + `:suit-ops` 3계층 이벤트 스케줄러 연동 (`INV-EVT-001`)
  - `Phase G4`: 신규 `:suit-discord` 독립 JAR(`discord V1`) — 무의존 Java 25 `HttpClient` REST + PostgreSQL `discord_outbox` + OTP 1:1 계정 연동 + Zanzibar 역할 동기화 + 예약 이벤트/피드 + `MC UUID + Zookie` 이중 검증 운영 Slash 커맨드 (`INV-DSC-001`)
  - `Phase G5`: 14개 프로덕션 JAR 아키텍처·전 14도메인 29-마이그레이션 UP/DOWN/RE-UP 롤백·동시성·GameTest(`14/14`) 검증 완료 (`JUnit 318/318`, [zanzibar_ops_events_discord_spec.md](../specs/zanzibar_ops_events_discord_spec.md) · [zanzibar_ops_events_discord_plan.md](zanzibar_ops_events_discord_plan.md))
- [x] **GUI v2 & 무기고 로드아웃 재설계 (PR #26, `ADR-022`)**: `:suit-core` `SuitInputGui`(표지판) + `:suit-economy` 하이픽셀형 `BazaarMarketGui` v2 + `:suit-exosuit` `exosuit V5`(슬롯/하드포인트 확장 + 개인 청사진 18칸)·통합 핫바 1~8(0무장 허용·동일 `MUZZLE` 중복/쿨다운 공유)·세션 공유 3화면(`SuitArmoryGui`·`ArmorySoftwareGui`·`ArmoryBlueprintGui`)·물리 종이/ID(`UUID`)/`SLB1:` 완료 (`75개 스위트 335/335`, `GameTest 14/14`, `30 마이그레이션 UP/DOWN/RE-UP`, [gui_redesign_plan.md](gui_redesign_plan.md))
- [ ] **차기 4대 통합 스펙 확정 및 선별 구현 (`ADR-023`)**:
  - [x] **4대 스펙 문서 기준선 확정 (PR #27 `26ad23b`)**: [gun_physics_v2_spec.md](../specs/gun_physics_v2_spec.md) · [design_language_spec.md](../specs/design_language_spec.md) · [command_system_v2_spec.md](../specs/command_system_v2_spec.md) · [factory_logic_spec.md](../specs/factory_logic_spec.md) (리소스팩 `ADR-020` 동결 유지, 신규 유저 비대칭 오리진/출신 선택은 별도 설계 대기)
  - [x] **전투 v2 (PR #28 `5632888`, `feature/combat-v2-ballistics-armor`)**: `:suit-combat` `V2`+롤백, 3상태 각도 관통/도탄·HE 신관·ERA·링크탄·IFF 통과·펠릿/서브틱/수중/`rho(y)`·차징/과열/볼트/탄종교체·실월드 배선·슈트 탄도 포구 통합
  - [x] **명령어 v2 (PR #30 `3400638`, `feature/command-system-v2`)**: 3계층(유저·`/ops`·`/suitdev`), Zanzibar 권한 일원화, 15초 2단계 확인, `/ops` GUI, `/menu`·`/settings`·`/help` 클릭카드, 미등록 모듈 기본 명령어, 레거시 중복 제거
  - [x] **설치형 `Storage`(NBT 셜커 회수) & `Armory` 영구 워크스페이스 (PR #29 `10049c3`, `feature/persistent-armory-and-nbt-storage`)**: `Cargo`(모선 DB) 무손실 유지 + `Storage`(월드 NBT, 깊이 1·64 KiB, 파괴 시 내장 회수) + `ArmoryStationBlock` 영구 워크스페이스(1인 락·파괴 시 부품 드롭)
  - [ ] *(후속)* 디자인 언어 백엔드(`SuitTelemetryApi` 중재기·`SuitPostEffectAdapter`), `:suit-industry`(모선 단독 소유 우선), 신규 유저 오리진(비대칭 출발선) 상세 설계
- [x] **기술서(`Minecraft_SF_Project_v1.0_Print.pdf`) 감사 & 브랜치 동기화 (`2026-12-07`, `fix/book-audit-sync`, 기반 `origin/develop @ c206d3d` / PR #32)**: 누락 `@Test` 3건 복구 + CI 회귀 가드(`RS-001`), `:suit-ops` 이벤트 에스크로 fail-closed(`BK-001`·`NEW-004`·`NEW-009`), `:suit-news-quest` 캠페인 격리·V3 enum·락/오버플로(`NEW-001~003`·`BK-010`·`NEW-008`), 코어/구역/경제/슈트/디스코드/함선 퀵픽스(`BK-002/003/006/007/008/011/012/018/023/024/031/036/037/044/048`, `NEW-006/007/010`; `BK-066`은 Kotlin `2.4.21` K2 `while (true)` 타이핑 요구로 원복 유지), `code_map.py` 14+1 동기화 및 활성 문서·KDoc 정비 — **JUnit `359/359` (`79` 스위트, `0 skipped`), GameTest `16/16` (`29 Mixin`), `14 JAR / 1,280 classes / 0 split`, `31+31 SQL UP→DOWN→RE-UP`, Suit Studio `13/13` 통과**
  - [ ] *(이관 후속)* 차기 Flyway 마이그레이션(`BK-009`·`013`·`014`·`026`), 권한 계층·차단 제외(`NEW-005`·`BK-004`), `HOSTILE` IFF 정책(`BK-005`), DR `sleep 2` 정지 창(`BK-140`), 14모듈 크로스모듈 데드락 테스트 확장(`BK-139`/`RS-004`)
- [x] **`ADR-024` 모선 의회 입법·집행 엔진 & `:suit-planets` 15번째 독립 JAR 기본 구현 틀 완결 (`2026-12-11`, `feature/adr-024-council-planets-security`, [adr024_council_planets_security_plan.md](adr024_council_planets_security_plan.md))**: `:suit-core` 7대 SPI·비동기 이벤트 3종·배치 파라미터 갱신, `:suit-social V4` (`guild_membership_history`), `:suit-mothership V4` (`mothership_state`, `AUTO_ENACT` vs `AMEND_SECURITY_LAW` `AWAITING_OPS_REVIEW` 운영자 수동 검토 큐, `MOVE_MOTHERSHIP` 워프), 신규 `:suit-planets` (`planets V1` 10테이블 + `DEV_DEBUG` 보안 법률 시드, 기본 `planets.orbital_security_enabled=false` CBT/시즌1 격리, 4대 속죄 + 조직적 길드 연좌 + 비스케줄 운영자 선언형 대격변 + 20 TPS 상한 2단계 응징), `:suit-zone`/`ops`/`discord` SPI 연결 — **JUnit `366/366` (`0 skipped`), GameTest `16/16`, `15 JAR / 1,438 classes / 0 split`, `34+34 SQL UP→DOWN→RE-UP`, `65/65 INV-* VERIFIED`**
- [x] **구조 감사 후속 정비 (PR #36 `fd8c36a`, `fix/structure-audit-followups`, `ADR-025`)**: GameTest `suit-planets` 로드 검증, Planets 비활성 시 상태 변경 명령 거부·`/cataclysm route` 관리자 전용, 의회 집행 실패 롤백·`AMNESTY_DEAL` 대상 선잠금(`INV-MSH-002`), Exposed ORM 제거(JiJ `13 → 10`), 불변조건 정의문·문서 수치 동기화 — **JUnit `367/367` (`0 skipped`), GameTest `16/16`, `15 JAR / 1,438 classes / 0 split`, `65/65 INV-* VERIFIED`**
- [x] **PR #36 코드 리뷰 하드닝 (`2026-12-12`, `fix/pr36-review-hardening`, `ADR-025`)**: `SuitTransaction`/`executeWithRetry` pre-commit `40001` 한정 재시도·`commit()` 이후 재시도 차단·`rolledBack` 커밋 생략·`ThreadLocal` 중첩 TX fail-fast·suppressed 보존, `dbQuery` 외부 `var` 변이 0건 정리, `CouncilDecreeExecutionPort.extractLockUserUuids` SPI + `Savepoint` 지연 집행 격리, `/ops cataclysm route` 2단계 확인·콘솔/RCON 지원·비활성 시 비관리자 궤도 보안 안건 제안 차단, `verifyCoreJarInJar` 불필요 JAR 차단, 단위·PG16·동시성 테스트 및 문서 정합화 — **JUnit `374/374` (`82`스위트, `0 skipped`), GameTest `16/16`, `15 JAR / 1,442 classes / 0 split`, `65/65 INV-* VERIFIED`**
  - [ ] *(후속 — 운영 결정)* `:suit-planets` CBT 배포 방식: `orbital_security_enabled=false`여도 PROD 프리로드 fail-closed(`failClosedInProdOnPreloadFailure=true`)로 기동을 막을 수 있으므로, CBT 배포본에서 JAR 제외 또는 fail-open 전환 여부 결정
  - [ ] *(후속 — P2)* Planets/Mothership/Discord 상태 변경 명령 스로틀, `payFineRecovery`/`payAmnestyIndemnity`의 `mothership_treasury` ↔ standings 잠금 순서 재검토, `checkFresh` 핸들 인자 정리, 원시 UUID 인자 명령(`ADR-023`) 정비
- [x] **`ADR-026` Mixin · `javap` 베이스라인 · R/W 벌크헤드 · 캐시·운영 가드 하드닝 (`2026-12-12`, `feature/adr026-mixin-cache-hardening`, 기반 `origin/develop` @ `c3a758f` / PR #41)**: Thin-Shell 6종(`M-01`) · MixinExtras `@Redirect` `4→0`(`M-02`) · `javap` SHA-256 베이스라인 & [MIXIN_MANIFEST.md](../../MIXIN_MANIFEST.md)(`M-03`/`M-07`) · `HelpCommandMixin` Brigadier 리플렉션 제거(`M-04`) · Option-B 15-Kotlin allowlist & `verifyMixinConventions`(`M-05`) · `CoreCombatTagMixin`→`ServerLivingEntityEvents`(`M-09`) · `fastUnitTest` 192건(`M-10`) · 동일 Primary R/W 벌크헤드(`A-04`) · DB 관측성(`A-08`) · opt-in `scaleBenchmark`(`A-09`) · 6대 게이트 배선 & Stale 알림 60m 중복 억제(`A-10` 준비) · 단일 JVM 캐시 정합성 6건 — **JUnit `393/393` (`84` 스위트, `0 skipped`), `fastUnitTest` `192/192` (`42` 스위트), GameTest `20/20` (`7.394s`), `15 JAR / 1,456 classes / 0 split`, 신규 마이그레이션 `0`건 (`65/65 INV-* VERIFIED`)**
  - [ ] *(유예/보류 — `ADR-026`)* `A-06` 바자 14d TTL(`economy V3` PR에 `BK-013`/`BK-041`과 합본) · `A-01` `LISTEN/NOTIFY`(3단계 멀티서버) · `A-02` 분할 선택 리프레시(구역 규모 확대 시) · `A-05` `ColdStartMarketMaker` 변동성 브레이커(스케줄러·CBT 실거래량 후) · `A-10` 자동 세이프모드 트립(자가 DoS 방지) · `M-08` Canary 봇(보류)
- [ ] **`M5-4` Minecraft 최신 안정 버전(`27.x`) 1회 일괄 포팅**: `26.3` 동결 해제 후 `:suit-zone` 20종 Mixin 중 Fabric API 이벤트로 대체 가능한 지점을 선별 치환해 포팅 표면적을 줄이고 단일 일괄 업그레이드 수행, M2의 Headless GameTest 29종+ Mixin 회귀 스위트로 주입 지점 전수 검증

---

## 전역 전 동결(Freeze) 영역 (`ADR-020`)

> 전역 전 실클라이언트/실유저 없이 투자 시 매몰 비용이 큰 아래 4개 영역은 의도적으로 동결하며, 데이터 계약·얇은 어댑터 경계만 유지한다.

1. **Minecraft `26.4` / `27.1+` 분기별 Game Drop 포팅 추격**: 전역 직전 M5에서 1회 일괄 포팅.
2. **Stage 4 3D 리소스팩 아트 · 폰트 HUD · 모선/함선/행성 3D 맵 건축**: 전역 전에는 `projectionItemId`/모델 키 데이터 계약만 확정(Polymer 무클라이언트 구조상 Java 전용이며 Bedrock 크로스플레이는 비호환).
3. **바닐라 원거리 무장 ADS·패킷 반동·150ms 핑 보정 미세 손맛 튜닝**: M3 순수 엔진과 얇은 어댑터 분리 후 전역 후 실클라이언트 CBT에서 튜닝.
4. **Phase 4 고위험·실측 의존 모듈**: `:suit-robotics`(Cymaera IK 스파이더·하우스 파티 프로토콜), `:suit-planets`(등급별 외부 행성·대격변 시즌 **실가동** — 백엔드 기본 틀은 `ADR-024`로 선구현되었으나 `planets.orbital_security_enabled=false`로 동결 유지), `:suit-construction`(청사진 자동 시공·이설), Hermes LLM Factory AI.

---

## 전역 후 3단계 점진적 라이브 런칭 (Vertical Slice — `ADR-020`, `ADR-024`)

1. **1단계 — 코어 플레이 검증용 CBT (30~50명 규모)**:
   - 완료된 핵심 백엔드(`core`/`social`/`zone`/`economy`/`exosuit`/`storage`/`research`/`combat` + 온보딩 퀘스트) + Stage 4 최소 3D 리소스팩 + 간이 모선 허브 & 개척 행성 1종 + **기존 단순 치안 규칙(모선 안전구역 + 야생 약탈 + 길드 거점 프로토스 실드)** + 단순 룰 기반 콜드스타트 마켓메이커 결합 오픈
   - **실측·밸런싱 백로그**: 바닐라 전투 손맛(ADS/반동/핑 보정) 튜닝, 안티치트(GrimAC 등) 오탐 및 자체 이동/전투 검증 조율, **`SHIELD_ENGAGED` 전투 중 방어막 배터리 충전 쿨다운·체증 단가 밸런싱**(코인 물량전 방지), 10~15분 신규 온보딩 흐름 및 20 TPS 실측 검증
2. **2단계 — 길드 전쟁·산업 시즌 1 정식 오픈**:
   - `:suit-guild-ships` 실맵·결투, `:suit-mothership` 공공 허브, `:suit-research` EULA 준수 후원 가속, `:suit-industry`(노-레드스톤 Polymer 산업 설비), 비정형 경매장 투입(기존 단순 야생·길드 실드 규칙 유지)
   - Prometheus/OpenTelemetry 메트릭, `StaleDeliveryMonitor` 외부 웹훅 경보, 이중 저장소 백업 런북 프로덕션 표준화
3. **3단계 — Phase 4 시즌 확장팩(`ADR-024`) & 클러스터 스케일아웃**:
   - `:suit-news-quest`(3축 언론·스폰서 광고), `:suit-construction`, `:suit-robotics`, `:suit-planets` 합류와 함께 **`ADR-024` 모선 궤도 보안 등급(`1.0~0.0`/무법지대 3~4권역 압축 · 자원 티어 비대칭 · `0.4~0.0` `WAR`/`GUILD_OUTPOST` 공존) · 개인 보안 등급(`-20.0~+5.0`) · 자생적 밀수 경제 · 속죄 4트랙 · 시즌 말 대격변 사전 공작** 정식 전개 ([orbital_security_and_cataclysm_spec.md](../specs/orbital_security_and_cataclysm_spec.md)) + Hermes LLM Factory AI
   - 동접이 단일 JVM 틱 한계에 근접할 때 Velocity/FabricProxy-Lite + `CacheInvalidationBus`(Redis 또는 PostgreSQL `LISTEN/NOTIFY`)·프록시 인벤토리 동기화 계층 도입
