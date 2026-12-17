# Suit

우주 SF 컨셉의 **Minecraft 26.3 Fabric 서버 사이드 모듈형 플랫폼**입니다.
PostgreSQL을 단일 진실 원천(SSOT)으로 삼아 **3계층 독립 Fabric JAR 아키텍처(1 Core + 11 Service + 3 Feature = 15개 프로덕션 JAR)** 위에서 **Zanzibar ReBAC 권한 & 3계층 명령어**, **바자(Bazaar) 거래소**, **2계층 DB Cargo & 설치형 NBT Storage**, **EULA 준수 SF 탄도 전투 v2(Combat)**, **다목적 외골격 슈트(Exosuit)·영구 무기고·암호화 키**, **통합 사회 관계 및 IFF**, **계층형 3D 보호구역 및 프로토스 플라즈마 방어막**, **함선·모선 의회/국고·길드 결투·연구·퀘스트**, **라이브 운영 제어면(Ops) & 무의존 Discord 브릿지**를 제공합니다.

---

## 주요 기능

### 1. 코어 플랫폼, Zanzibar ReBAC & 3계층 명령어 (`:suit-core`, `/menu` · `/ops` · `/suitdev`)
- **3계층 독립 JAR 부트스트랩 (`ADR-017`, `INV-MOD-001 ~ 003`)**: Fabric `suit:module` Entrypoint + `ServiceLoader` Kahn 위상 정렬(`SuitModuleRegistry`), 선택적 모듈 연동용 `CapabilityRegistry` & `SuitEventBus`, `SuitContentRegistry`, `SuitEconomyApi`(`users FOR NO KEY UPDATE`), `SuitGuiApi`(`SingleBlockEditorLock`·`SuitInputGui` 표지판 입력), `5`종 Core Mixin(`HelpCommandMixin`·`VanillaCommandRegistryMixin`·`BrigadierCommandNodeMixin`·`MsgCommandMixin`·`TeamMsgCommandMixin`) & `ServerLivingEntityEvents`(`CombatTagTracker`)를 제공하며 `PROD` 환경에서 핵심 **7 상시(`core`·`social`·`zone`·`combat`·`research`·`ops`·`guild-ships`) + 1 조건부(`planets`, `planets.orbital_security_enabled=true` 시 fail-closed) 모듈**이 fail-closed로 기동합니다.
- **Zanzibar ReBAC 권한 엔진 (`core V2`, `ADR-021`, `INV-AUTHZ-001 ~ 002`)**: 관계 튜플(`authz_relation_tuples`)과 `Zookie` 인과 일관성(`readOnlyRepeatableReadJdbc` + `zookie` 역행 가드), `guild`/`zone` 무잠금 읽기 위임(`ExternalRelationResolver`), `fabric-permissions-api` 브릿지를 제공합니다.
- **3계층 Command System v2 (`PR #30`, `ADR-023 ~ ADR-028`)**: 유저(`/menu`·`/settings`·`/help`·`/balance`·`/ah`·`/claim`·`/planet`·`/security`·`/cataclysm` 등), 단일 운영(`/ops`[`/admin`], 15초 2단계 `OpsConfirmRegistry` 확인 토큰 · `/ops vanilla` 메모리 언로드), 개발(`/suitdev`, `PROD` 기본 비활성) 3계층으로 15모듈을 통합했습니다(레거시 `/suitcore`·`/bazaar admin`·`/suit admin` 제거, `HelpCommandMixin`·`VanillaCommandRegistryMixin`으로 Brigadier 리플렉션 `0`건 유지).
- **모듈별 독립 Flyway & 동적 파라미터 (`core V1~V3`)**: 15개 DB 도메인이 전용 `flyway_history_<domain>`과 `db/migration/<domain>/`(+`db/rollback/<domain>/`)을 독립 운영하며(`LegacyFlywayMigrationBridge`로 구 `V8.4` 무손실 전환), `system_parameters`를 `/ops config`로 무중단 변경합니다.

### 2. 경제·바자·비대체 경매 & 2계층 저장소 (`:suit-economy` `/bazaar` · `/ah`, `:suit-storage` `/cargo`)
- **바자 거래소 & 비대체 경매장 (`economy V1~V4`, `ADR-027`, `ADR-028`, `INV-CONS-001 ~ 006`, `INV-AUC-001 ~ 004`, `INV-BAZ-TTL`)**: `SELECT ... FOR UPDATE` 행 잠금, `bazaar_escrow_ledger`, 멱등키(`bazaar_idempotency_keys`), 36칸 사전 수용량 검사 즉시 거래, 3단계 정산함(`AVAILABLE -> DELIVERING -> DELIVERED`), 14일 TTL 자동 만료(`FOR UPDATE SKIP LOCKED`), 체결 시점 동적 거래세(`BigDecimal`/`CEILING`)·지연 보관료, `BazaarReadGuard`, `ColdStartMarketMaker`(`INV-MM-001`), 하이픽셀형 `BazaarMarketGui` v2(`ADR-022`), 비대체 경매(`AuctionHouseGui`·`ExosuitAuctionInspector`·소유권 자동 이관) & 국고 스윕, `/ops bazaar` · `/ops stale` 수동 복구를 제공합니다.
- **DB `Cargo` & 설치형 NBT `Storage` (`storage V1~V3`, `INV-STR-001 ~ 003`)**: 모선 개인 약탈 불가·공권력 제재 감사·길드 `BREACHED` 락·행위자별 멱등키를 지원하는 DB Cargo와, **PR #29**에서 추가된 설치형 27칸 셜커식 `suit:nbt_storage`(`NbtStorageBlock`, 호퍼 차단·깊이 1 & 64 KiB 가드·`ShulkerBoxNestingGuardMixin` **1종**·`SingleBlockEditorLock`)를 제공합니다.

### 3. SF 탄도 전투 v2 & 외골격 슈트·영구 무기고 (`:suit-combat`, `:suit-exosuit` `/suit`)
- **SF 탄도 전투 v2 (`combat V1~V2`, `PR #28`, `INV-CMB-001 ~ 007`)**: `CombatWorldRuntime` 20 TPS 실월드 가상 탄도, 3상태 경사장갑(`RICOCHET`/`BLUNT`/`PENETRATE`), 4방향 ERA, HE/APHE 신관, 서브틱 RPM, 150ms 핑 보정, `SfCombatItems`(`suit:sf_weapon`·`suit:sf_ammo`), 슈트 탄도 포구 통합, **2종 Mixin**(`CombatBallisticIframeMixin`·`CombatWeaponInputMixin`), `/ops combat` · `/suitdev combat`을 제공합니다.
- **외골격 슈트 & 영구 무기고 (`exosuit V1~V6`, 5종 Mixin)**: 단일 Polymer 캐리어(`suit:exosuit_carrier`)와 발급 시점 빈티지 불변 스펙(`INV-SPEC-IMMUTABLE`), `suit:armory_station` 영구 1-place 워크벤치(`ArmoryStationBlockEntity` — ESC 닫기 시 블록 보관·명시적 취소 시 반환) 및 `StarterCoreTerminalBlock` 초기 코어 단말기(`exosuit V6`), v2 3화면 GUI(`SuitArmoryGui`·`ArmorySoftwareGui` 27칸·`ArmoryBlueprintGui` `SLB1:` 18칸), 나노입자(`INV-NANO-001`)·도킹·유틸 4종, `웅크리기+F` 통합 가상 핫바 `1~8`(`INV-COMBAT-HUD-SAFE`), 물리 암호화 키(`INV-CIPHER-KEY`), 확정 사망 1회 영구파괴·드롭(`INV-DEATH-LOOT-ONCE`), `/suit` · `/ops suit` · `/suitdev suit`을 제공합니다.

### 4. 사회 관계·IFF & 계층형 3D 보호구역 (`:suit-social`, `:suit-zone` `/zone`)
- **4계층 소셜 그래프 & O(1) IFF (`social V1~V4`, `INV-SOC-001 ~ 002`)**: 친구·차단, 파티(`PartyManager`), 길드 8비트 RBAC·2단계 초대·탈퇴 이력(`guild_membership_history`), 상호 동의 외교(`ALLY`/`NEUTRAL`/`HOSTILE`/`WAR`), 용병 계약 및 `GuildDisbandGuard` SPI, `AtomicReference` 무잠금 O(1) IFF(`SocialIffResolver`), `/guild`·`/party`·`/friend`를 제공합니다.
- **계층형 3D 보호구역 & 프로토스 플라즈마 방어막 (`zone V1~V2`, `INV-ZONE-001 ~ 005`)**: 4종 3D 형상, O(1) 청크 공간 인덱스, 5상태 방어막 머신(`SAFE_HARBOR`/`RESTRICTED`/`SHIELD_ENGAGED`/`DUEL_COMBAT`/`BREACHED`), 48h 지연 타이머·`shield_epoch` CAS·자원 소모형 충전(30초 락아웃·25% 재가동), `WITHDRAW_ONLY` 24h 임대 반출 유예, **20종 경계 방어 Mixin**을 제공합니다.

### 5. 함선·모선·행성 궤도 보안·연구·퀘스트 & 라이브 운영·Discord
- **함선·모선·길드 결투 (`:suit-vessel-core` `vessel V1`, `:suit-mothership` `mothership V1~V6`, `:suit-guild-ships` `guild_ships V1~V2`)**: 워프 연료·잔류 파동(`/ship`, `INV-VSL-001`), 1인 1표 모선 의회(입법·`AUTO_ENACT`·`AWAITING_OPS_REVIEW` 검토 큐)·3-모드 거버넌스(`INV-GOV-001 ~ 002`)·공공 국고·조선소·슈트 전시장(`INV-SHW-001`)·Day-1 보급 상점(`/hub`, `INV-MSH-001 ~ 002`), 상호 동의 길드 함선 결투 & `ZoneDuelVerifier`(`/ship duel`)를 제공합니다.
- **행성 궤도 보안·속죄·대격변 (`:suit-planets` `planets V1~V2`, `ADR-024`, `INV-SEC-001 ~ 004`)**: 무잠금 O(1) 행성 보안 등급(`PlanetSecuritySnapshotCache`), 개인 보안 등급(`-20.0 ~ +5.0`)·속죄 트랙·조직적 길드 연좌, 비스케줄 운영자 선언형 대격변, 20 TPS 상한 2단계 응징(`/planet`·`/security`·`/cataclysm`, 기본 `planets.orbital_security_enabled=false` CBT 격리)을 제공합니다.
- **글로벌 연구 & 계약·캠페인 퀘스트 (`:suit-research` `research V1`, `:suit-news-quest` `news_quest V1~V5`)**: 이중 Pacing Cap·영구 코스메틱·`ResearchGate`(`/hub research`, `INV-RES-001`), 100% 선에스크로 계약·온보딩 NPC 3종·3대 캠페인(`GLOBAL_COOP`/`COMPETITIVE_RANKED`/`PHASED_CAMPAIGN`)·납품 멱등/반환함(`UnifiedClaimPort`, `/quest` · `/claim`, `INV-QST-001`, `INV-CLM-001`)을 제공합니다.
- **라이브 운영 제어면 & Discord 브릿지 (`:suit-ops` `ops V1~V2`, `:suit-discord` `discord V1`, `ADR-021`, `ADR-026`)**: `SYSTEM`/`CIVIC` 2트랙 제재(Console Rank 3 해제 · nullable `host_uuid`/`actor_uuid`), **7대 서킷 브레이커**(`20t` reconcile), **7개 `StaleDeliveryAuditor` 도메인** `DELIVERING` 수동 복구(`/ops stale`), 3계층 이벤트 스케줄러, 의회 검토·대격변·바닐라 커맨드 운영 제어(`/ops council|security|cataclysm|vanilla`), 루프백 Prometheus 메트릭(DB 슬로우/데드락/타임아웃 포함, `INV-OPS-001`, `INV-EVT-001`), 그리고 무의존 Java 25 `HttpClient` + PG Outbox(`SKIP LOCKED`, 60분 Stale 중복 알림 억제) + 5분 1:1 OTP(`/discord`) + `MC UUID + Zookie` 이중 검증(`INV-DSC-001`)을 제공합니다.

---

## 기술 스택

| 구분 | 구성 요소 |
|---|---|
| **Platform** | Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4` |
| **Language / Runtime** | Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`), Java `25`, Gradle `9.8.2` |
| **Database** | PostgreSQL `16`, 순수 JDBC `SuitTransaction`(`ADR-025`, `READ COMMITTED`, pre-commit `40001` 한정 재시도) + 동일 Primary HikariCP R/W 벌크헤드(`ADR-026`, `readOnlyRepeatableReadJdbc`, `SUIT_DB_READ_POOL_SIZE` · `SUIT_DB_SLOW_QUERY_MS`), Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` **15도메인 · 44 마이그레이션 + 44 롤백 SQL** + 레거시 `V8.4` 브릿지), HikariCP `6.2.1` (`:suit-core` JiJ **10개** 공유 런타임 JAR 번들 — `fabric-permissions-api` `0.7.2` 포함 & `verifyCoreJarInJar` 검증) |
| **Server UI & Items** | `polymer-core` `0.18.7+26.3`, `sgui` `2.2.1+26.3` |
| **Testing & Packaging** | JUnit `6.1.3` (**16개 모듈 99개 스위트 `500/500` 통과 · `0 skipped`**, 정적 `@Test` `500`건 / 101개 `@Test` 파일 · 전체 테스트 파일 `102`개 · **75/75 `INV-*` VERIFIED**; `fastUnitTest` **49스위트 `245/245`** & opt-in `scaleBenchmark` 격리) · Headless Server GameTest (**`25/25` 통과**, `6.464s`, 정적 `@GameTest` `24`건 + 바닐라 기본 `1`건, **33종 Mixin** `18 Java + 15 legacy Kotlin` · `0 @Redirect` · `0` 리플렉션, [MIXIN_MANIFEST.md](MIXIN_MANIFEST.md)) · `assembleModules` & `verifyModuleJars` (**15개 독립 JAR**, `1,835` 클래스, `45` 고유 패키지, `0` split packages) |

---

## 프로젝트 구조 (3계층 독립 Fabric JAR 15모듈 + 통합 테스트 — `ADR-017 ~ ADR-028`)

```text
                       ┌─► :suit-economy
                       ├─► :suit-storage
                       ├─► :suit-news-quest
:suit-core ────────────┼─► :suit-social ──► :suit-zone ──► :suit-combat ──► :suit-exosuit
  (7대 API+Zanzibar    │                               ├──► :suit-vessel-core ──► :suit-mothership ──► :suit-research
   +OrbitalSecurity    │                               │                                          └──► :suit-planets
   JiJ 10 JARs)        │                               └────────────────────────► :suit-guild-ships
                       ├─► :suit-ops
                       └─► :suit-discord
```

```text
suit/
├── suit-core/              # [Core, fail-closed] 7대 API + OrbitalSecuritySpi + Zanzibar(core V2) + 3계층 명령어(/menu·/ops·/suitdev),
│                           #                     순수 JDBC SuitTransaction(ADR-025), 독립 Flyway(core V1~V3), 5 Mixins, JiJ 10 JAR
├── suit-social/            # [Service, fail-closed] 친구·파티·길드 RBAC·외교·용병·탈퇴 이력(social V1~V4), O(1) IFF, /guild·/party·/friend
├── suit-zone/              # [Service, fail-closed] 3D 보호구역(zone V1~V2), 플라즈마 실드, 임대, /zone, 20 Mixin
├── suit-combat/            # [Service, fail-closed] SF 탄도 v2·경사장갑·ERA·실월드 20 TPS(combat V1~V2), 2 Mixin
├── suit-economy/           # [Service] 바자·14일 TTL·비대체 경매·국고 스윕·ColdStartMarketMaker(economy V1~V4), /bazaar·/ah, GUI v2
├── suit-storage/           # [Service] DB Cargo(storage V1~V3) + 설치형 NBT Storage(suit:nbt_storage), /cargo, 1 Mixin
├── suit-vessel-core/       # [Service] 공통 함선 코어·연료·워프 잔류 파동(vessel V1), /ship
├── suit-mothership/        # [Service] 모선 안전구역·의회·3-모드 거버넌스·국고·조선소·전시장·보급(mothership V1~V6), /hub
├── suit-research/          # [Service, fail-closed] 모선 글로벌 연구·Pacing Cap·ResearchGate(research V1), /hub research
├── suit-news-quest/        # [Service] 선에스크로 계약·온보딩 NPC 3종·3대 캠페인·납품 멱등/반환(news_quest V1~V5), /quest·/claim
├── suit-ops/               # [Service, fail-closed] 2트랙 제재·7대 서킷브레이커·7도메인 Stale 복구·이벤트·의회/대격변/바닐라 제어(ops V1~V2), /ops
├── suit-discord/           # [Service] 무의존 Java 25 Outbox·5분 OTP·Zookie 이중 검증(discord V1), /discord
├── suit-exosuit/           # [Feature] 외골격 슈트·영구 무기고·초기 코어 단말기·GUI v2 3화면·암호키·전투 핫바(exosuit V1~V6), /suit, 5 Mixin
├── suit-guild-ships/       # [Feature, fail-closed] 길드 함선 등록·상호 결투·ZoneDuelVerifier(guild_ships V1~V2), /ship duel
├── suit-planets/           # [Feature, fail-closed] 행성 궤도 보안·개인 보안 등급/속죄·대격변(planets V1~V2), /planet·/security·/cataclysm
├── suit-integration-tests/ # [Test-Only] 크로스모듈 통합·동시성·벤치마크·Headless GameTest 33-Mixin 감사 (JAR 미배포)
├── ops/                    # 프로덕션 Docker Compose · 이중 저장소 WAL/PITR 백업 스크립트 · DR 런북
├── scripts/                # code_map.py, mixin_manifest.py, setup-cloud-env.sh, dev-headless-server.sh
├── tools/suit-studio/      # GUI 프리뷰어 · 리소스팩 에디터 · Headless 터미널
├── MIXIN_MANIFEST.md       # 33종 Mixin 자동 생성 매니페스트 & javap SHA-256 베이스라인 요약
├── STRUCTURE.md            # 15모듈 독립 JAR DAG·핵심 파일·명령어 1장 구조 지도
└── AGENTS.md               # AI 에이전트 규칙 단일 진실 원천 (SSOT)
```

---

## 빌드 및 테스트

### 사전 요구 사항
- **Java 25** (`JAVA_HOME` 또는 `~/.gradle/gradle.properties`의 `org.gradle.java.home` 설정)
- **PostgreSQL 16** (개발용 `SUIT_DB_*`, 통합 테스트용 `SUIT_TEST_DB_*` 분리)

### 환경 변수

```bash
# 개발 / 운영 DB
export SUIT_ENV=dev # 또는 prod
export SUIT_DB_URL=jdbc:postgresql://localhost:5432/suit_dev
export SUIT_DB_USER=suit
export SUIT_DB_PASSWORD=<password>

# 격리된 통합 테스트 DB (운영/개발 DB와 반드시 분리)
export SUIT_TEST_DB_URL=jdbc:postgresql://localhost:5432/suit_test
export SUIT_TEST_DB_USER=suit_test
export SUIT_TEST_DB_PASSWORD=<password>
```

### 실행 명령어

```bash
# 빠른 순수 단위 테스트 루프 (DB 미사용, build/test-results/fastUnitTest/ 격리)
./gradlew fastUnitTest --no-daemon

# 전체 단위·통합 테스트, 15개 독립 JAR 조립/검증, Mixin 규약 & Headless GameTest
./gradlew test build assembleModules verifyModuleJars verifyMixinConventions runGameTest --no-daemon

# Mixin javap SHA-256 매니페스트 검증 & opt-in 대규모 벤치마크 (SUIT_TEST_DB_* 전용)
python3 scripts/mixin_manifest.py --check
./gradlew :suit-integration-tests:scaleBenchmark --no-daemon --info

# 코드 탐색 도우미 (15+1모듈 요약)
python3 scripts/code_map.py summary

# diff 공백 및 충돌 마커 점검
git diff --check
```

---

## 로드맵 현황 (`ADR-011 ~ ADR-028` 반영 · Minecraft `26.3` 전역 전 버전 동결)

- [x] **Phase 0 ~ Phase 3M & M1 ~ M3**: MC `26.3`/Kotlin/PostgreSQL 기반, 바자·슈트·소셜/IFF·3D 보호구역/플라즈마 방어막, `2026-12-03` 전수 감사(57/57), 3계층 독립 JAR 전환(`ADR-017`), 대형 서비스 분리(`M1`), Headless GameTest & SRE 훅(`M2`), `:suit-storage`·`:suit-research`·`:suit-combat` CBT 백엔드(`M3`)
- [x] **M4 완료 — 확장 토대 & 온보딩**: `Phase 3A-2`(나노입자·4대 전개·도킹·유틸 4종), `:suit-vessel-core` · `:suit-mothership` · `:suit-guild-ships`(`ZoneDuelVerifier`), `:suit-news-quest` 선에스크로 계약·온보딩 NPC 3종
- [x] **M5-1 · M5-2 & 전수 감사 하드닝**: 프로덕션 Docker/WAL·PITR 이중 저장소 DR 키트(`ops/`), `ColdStartMarketMaker`(`INV-MM-001`), `2026-12-05` 12모듈 감사(69/69, PR #19), `2026-12-06` 5인 스웜 감사(`#1~#20`, PR #22/#23)
- [x] **M5-3 완료 (`ADR-021`, PR #25) — Zanzibar · 운영 제어면 · Discord**: `:suit-core` Zanzibar ReBAC(`core V2`), `:suit-ops`(`ops V1`), `:suit-mothership V3` 공공 국고, `:suit-news-quest V3` 3대 캠페인, `:suit-discord`(`discord V1`)
- [x] **GUI v2 & 무기고 로드아웃 재설계 (`ADR-022`, PR #26)**: `SuitInputGui`, 하이픽셀형 `BazaarMarketGui` v2, `exosuit V5`(통합 핫바 `1~8`·`SLB1:` 18칸·3화면 무기고)
- [x] **`ADR-023` 스펙 & PR #28 ~ #30 완료 (`develop` @ `3400638`)**: 4대 스펙 확정(PR #27) → `combat-v2`(PR #28 `5632888`) → `persistent-armory-and-nbt-storage`(PR #29 `10049c3`) → `command-system-v2`(PR #30 `3400638`)
- [x] **`ADR-024` ~ `ADR-026` 완료 (PR #38~#42 `0b6e0e3`, `fix/ops-safety-hardening`)**: `:suit-planets`(`planets V1`), 순수 JDBC `SuitTransaction`(JiJ `10`), 모듈 경계·Mixin 현대화(`@Redirect` `4→0`, `HelpCommandMixin`, `CoreCombatTagMixin`→Fabric 이벤트, `javap` 베이스라인), 동일 Primary R/W 벌크헤드, 전역 락 DAG 0-마이그레이션 하드닝
- [x] **`ADR-027` · `ADR-028` & `2026-12-15` 전역 감사 하드닝 (`fix/audit-2026-12-15-hardening`, `9e0c973` 기반)**: 비대체 경매/전시장/통합 수령(`/claim`), 3-모드 거버넌스·14일 바자 TTL·초기 코어/보급·27종 바닐라 커맨드 메모리 언로드(`33 Mixins`, `48` 타깃) + 46건 감사 하드닝(Zanzibar 단일 UUID/커밋 순서, `news_quest V5`·`planets V2`, 실드 `expectedEpoch`/안전구역/`TRIGGER_BLOCK`/침수 고체/해석적 교차, 모선 바인딩 락 DAG, 무기고 워크스페이스/서브GUI/시세 SPI 정리) — **15 JAR(`1,824` 클래스/`0 split`) · 15 Flyway(`43+43` SQL) · 10 JiJ · 33 Mixin · 75/75 `INV-*` VERIFIED · JUnit `481/481` · `fastUnitTest` `235/235` · GameTest `24/24`**
- [x] **PR #48 리뷰 후속 3단계 하드닝 완료 (PR #49 `fix/pr48-regressions-hotfix` 머지 `ced6ac9a` · PR #50 `fix/pr48-security-combat-ops-v2` · PR 3 `test/pr48-concurrency-and-ssot-cleanup`)**: `UseBlockCallback` 세션 보호·전시장 지연 디스폰(+GameTest)·High-Sec 2단계 영장·과열 전진·`PlayerSettingsStore` 단일 원자 맵(PR #49), `/ops perm`/브레이크글라스/콘솔 Rank 3 해제·`ops V2`(`V2__nullable_console_event_and_faucet_actors.sql`, `UUID(0,0)` 제거)·`QuestCommand` 종료/`GATE_ARMORY_COMMIT`·SF 실드 붕괴 영속화/`collapsePending` 리셋·`MARK_TRESPASSER` 내부 사격·안전구역 간접 폭발/`EndCrystal`/`PlaceOnWater`/`Polygon2DWithY` `tA`·수리빔 차폐·`fine_sink_mode` 검증기(PR #50), 실드·Zookie 자문 락·퀘스트 8-way 멱등 정산·운영 제재 동시 해제·`PlayerSettingsStore` 퇴출 폭풍 배리어 테스트 5종 & SSOT 동기화(PR 3) — **15 JAR(`1,835` 클래스/`45` 패키지/`0 split`) · 15 Flyway(`44+44` SQL) · 10 JiJ · 33 Mixin · 75/75 `INV-*` VERIFIED · JUnit `500/500` (`99` 스위트) · `fastUnitTest` `245/245` (`49` 스위트) · GameTest `25/25` (`6.464s`) · Suit Studio `13/13`**
- [ ] **M5-4 & 후속 → 전역 후 3단계 점진적 런칭 (`ADR-020`, `ADR-023`, `ADR-024`)**: `SuitTelemetryApi` 중재기·`SuitPostEffectAdapter`, 최신 안정 MC(`27.x`) 1회 일괄 포팅 및 33-Mixin+ Headless GameTest 검증 → **1단계 CBT**(3D 리소스팩·전투 손맛·안티치트) → **2단계 시즌 1**(`:suit-industry`·신규 유저 오리진·길드 전쟁·SRE) → **3단계 Phase 4 확장팩**(`:suit-robotics`·`:suit-planets` 실가동·`:suit-construction`·Hermes LLM·멀티서버 스케일아웃)

---

## 개발 규칙 및 문서

프로젝트의 구조, 아키텍처, 불변조건(`INV-*`), 로드맵, Git Flow 브랜치 전략은 아래 문서를 기준으로 관리됩니다. (규칙 원본은 `AGENTS.md` SSOT 단일 관리이며, `.agent/`는 설계·불변조건·로드맵 문서를, `.agents/`는 클라우드 환경 부트스트랩 및 에이전트 스킬만 보관합니다.)
- [STRUCTURE.md](STRUCTURE.md): 15모듈 독립 JAR DAG·핵심 파일·탐색/빌드 명령어 1장 요약
- [MIXIN_MANIFEST.md](MIXIN_MANIFEST.md): 33종 Mixin 자동 생성 인벤토리·`javap` SHA-256 베이스라인 요약
- [AGENTS.md](AGENTS.md): 프로젝트 규칙 단일 진실 원천 (SSOT)
- [.agent/memory/context.md](.agent/memory/context.md): 현재 구현·검증 활성 상태
- [.agent/plans/roadmap.md](.agent/plans/roadmap.md): 단계별 로드맵 및 남은 태스크
- [.agent/architecture.md](.agent/architecture.md): 스레드·트랜잭션·DB·모듈 경계
- [.agent/invariants.md](.agent/invariants.md): 75개 도메인 불변조건 및 추적표
- [.agent/git/workflow.md](.agent/git/workflow.md): Git Flow 및 커밋/PR 규칙

---

## 라이선스

`All-Rights-Reserved` (자세한 내용은 [LICENSE](LICENSE) 및 [`fabric.mod.json`](suit-core/src/main/resources/fabric.mod.json)을 참고하세요.)
