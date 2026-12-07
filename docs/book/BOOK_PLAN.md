# Suit 교과서 기획서 (`BOOK_PLAN.md`)

> **기준 커밋**: `develop` @ `3400638` (PR #30 `command-system-v2` 머지 완료) · **작성 방식**: 순수 GFM Markdown (별도 빌드 도구 없음)
> **목적**: 본문 집필 착수 전, 7부 23장 + 서문 + 부록 4종(총 28파일)의 단일 마스터 청사진을 확정합니다.

---

## §1. 책의 정체성 · 목표 독자 · 핵심 원칙

### 1.1 가제 및 엘리베이터 피치

- **추천 1안 (기본값)**: 『**처음 만드는 우주 SF 마인크래프트 서버: Suit로 배우는 기획·아키텍처·백엔드 교과서**』
- **후보 2안**: 『**Suit 해부학: 게임 기획에서 PostgreSQL·Fabric 14모듈 설계까지**』
- **후보 3안**: 『**바닐라 서버로 우주 만들기: Suit 프로젝트 완전판 입문 교과서**』
- **엘리베이터 피치**: 프로그래밍 기초만 아는 독자도 *“왜 이런 게임 규칙이 필요했고, 20 TPS 서버와 PostgreSQL 원장으로 어떻게 구현했는가”*를 따라가며, 실제 운영 중인 우주 SF 마인크래프트 서버 **Suit**(14개 독립 Fabric JAR · 63,761 LOC)의 기획·설계·동시성·운영 전 과정을 익히는 입문·레퍼런스 교과서입니다.

### 1.2 확정 기획 결정 9건 (`/grill-me` 잠금)

| # | 항목 | 확정 내용 |
|---|---|---|
| 1 | 이번 산출물 범위 | **교과서 기획서(`docs/book/BOOK_PLAN.md`) 단독 작성** — 본문 28파일은 후속 `/swarm` Wave로 집필 |
| 2 | 대상 독자 | **프로그래밍 기초(변수·함수·클래스)만 알고** 백엔드·DB·마인크래프트 모딩은 처음인 독자 |
| 3 | 핵심 관점 | **기획 → 설계 → 구현 원리 연결형** (“Why → How”, 코드는 40줄 이내 핵심 조각만 쉽게 해설) |
| 4 | 시간축 · 구현 범위 | **구현 완료 14모듈(PR #30 기준) 본편** + 미구현 스펙·Phase 4 비전은 후반 전망 파트(Part 7)에 배지 분리 |
| 5 | 분량 · 챕터 밀도 | **완전판 레퍼런스(18장 이상)** — 모듈당 1장 수준 세밀 분리 → **7부 23장 + 서문 + 부록 4종(총 28파일)** |
| 6 | 용어 · 각주 방식 | **하이브리드 3중 방식** — 문장 내 쉬운 비유 + GFM 각주(`[^chXX-term]`) 기술 정의 + 통합 용어집 연계 |
| 7 | 문체(어조) | **친절하고 명확한 `합니다체`** (`~입니다 / ~합니다`) |
| 8 | 장별 학습 장치 4종 | ① 도입 `학습 목표·선수 지식` + 말미 `핵심 요약` ② Mermaid 다이어그램 ③ `실전 버그·감사 사례` 콜아웃 ④ `<details>` 접기형 미니 퀴즈 *(따라해보기 실습 제외)* |
| 9 | 포맷 · 저장 위치 | **순수 GFM Markdown** — `docs/book/` 디렉토리, 별도 정적 사이트 생성기·빌드 스크립트 미도입 |

### 1.3 목표 독자 페르소나

- **이미 알고 있는 것**: 변수, 조건문, 반복문, 함수, 클래스/인터페이스 같은 프로그래밍 기초 개념, Git 기본 사용법.
- **아직 모르는 것**: PostgreSQL 트랜잭션·행 잠금·데드락, 비동기 코루틴·스레드 경계, Fabric Loader·Sponge Mixin·Polymer/sgui, 게임 경제(Faucet/Sink·에스크로), ReBAC 권한 모델, WAL/PITR 재해복구.
- **완독 후 얻는 것**: Suit 저장소의 14개 모듈 코드를 스스로 찾아 읽고, *“게임 기획 → DB 스키마 → 불변조건(`INV-*`) → 동시성 테스트”* 흐름으로 신규 기능을 안전하게 설계·리뷰할 수 있는 실무 감각.

### 1.4 3가지 읽기 경로

| 트랙 | 추천 독자 | 권장 순서 |
|---|---|---|
| **정독 완주** | Suit 전 영역을 처음부터 끝까지 익히는 입문자·신규 기여자 | 서문 → Part 1 → Part 2 → Part 3 → Part 4 → Part 5 → Part 6 → Part 7 (부록 수시 참조) |
| **기획 중심** | 게임 디자이너·세계관/경제/밸런스 기획자 | 서문 → Ch.01 → Ch.06 → Ch.07 → Ch.08(방어막) → Ch.09 → Ch.12 → Ch.14~15 → Ch.16~18(Why/상태머신) → Ch.22~23 |
| **백엔드 · DB 입문** | 서버 아키텍처·동시성·운영 안정성에 집중하는 개발자 | 서문 → Ch.02~05 → Ch.08(Mixin/CAS) → Ch.09~10 → Ch.13 → Ch.19~21 → 부록 B·D |

### 1.5 상태 배지 규칙

독자가 실제 코드를 열었을 때 문서와 코드 사이 혼란이 없도록 모든 장과 기능 절에 아래 배지를 명시합니다.

| 배지 | 의미 | 사용 기준 |
|---|---|---|
| **`[구현 완료]`** | `develop`(`3400638`) 기준 코드·마이그레이션·테스트 검증 완료 | 본편 14모듈의 실동작 기능 |
| **`[일부 미배선]`** | 순수 엔진·DB·테스트는 완료됐으나 일부 월드·GUI·이벤트·스케줄러 배선이 남은 상태 | §2.4 미배선 원장 항목 (본문에 한계 명시) |
| **`[설계 확정]`** | `.agent/specs/` 및 `ADR-*`로 설계가 확정되었으나 아직 코드 미구현 | Ch.22 `:suit-industry`, 디자인 언어(`/posteffect`) |
| **`[향후 계획]`** | `ADR-020` 전역 전 동결 영역 또는 Phase 4 장기 비전 (구현 0줄) | Ch.23 `:suit-robotics`, `:suit-planets`, `:suit-construction`, Hermes LLM 등 |
| **`[설계 대기]`** | 방향성만 합의되었고 별도 스펙 문서 미작성 *(보조 배지)* | Ch.22 비대칭 오리진(출신 선택) |
| **`[안내]` / `[레퍼런스]`** | 서문 및 찾아보기 부록 표식 *(보조 배지)* | `00-preface.md`, `appendix-a~d.md` |

---

## §2. 검증 기준선 (`develop` @ `3400638`) & 잔여 드리프트·미배선 대조표

> [!IMPORTANT]
> **집필 절대 원칙**: 스펙 문서와 `develop` 실제 코드가 다를 때는 **반드시 실제 코드를 본편의 진실**로 서술합니다. 과거 스펙의 구 명칭·폐기안·미구현 항목은 본문에 섞지 말고 짧은 각주 또는 `[일부 미배선]`·`[향후 계획]` 배지로 분리합니다.

### 2.1 런타임 스택 & 전역 실측 지표

- **스택 (`gradle.properties`)**: Minecraft `26.3` (Unobfuscated) · Fabric Loader `0.20.1` · Fabric API `0.167.0+26.3` · Fabric Loom `1.19.4` · Gradle `9.8.2` · Java `25` · Kotlin `2.4.21` · Exposed `1.6.1` · PG JDBC `42.7.15` · Flyway `11.20.3` · HikariCP `6.2.1` · Jackson `2.19.1` · Polymer `0.18.7+26.3` · sgui `2.2.1+26.3` · `fabric-permissions-api` `0.7.2` · JUnit `6.1.3`.
- **핵심 합계**: 프로덕션 **14 JAR** (`Core 1 + Service 11 + Feature 2`) + 테스트 전용 **1** · 향후 Phase 4 포함 최종 **18 JAR** · 메인 **217파일**(`212 kt / 5 java`, **63,761 LOC**) · 테스트 **81파일**(`22,888 LOC`, 정적 `@Test` **351개**, `*Concurrency*.kt` 14 스위트 78 `@Test`) + GameTest **1파일**(`732 LOC`, `@GameTest` **15개**) · Flyway **14도메인 31 마이그레이션 + 31 롤백 = 62 SQL** · Sponge Mixin **5 JSON / 29종**(전원 `server` 배열, `defaultRequire: 1`) · `PROD` fail-closed **7모듈** · `:suit-core` JiJ **13개** · 불변조건 **`INV-*` 60개(`60/60 VERIFIED`)** · **`ADR-001 ~ ADR-023` 23건**(아카이브 9 + 활성 14).

### 2.2 14+1 모듈 정밀 인벤토리

| 모듈 | 계층 | `failClosed` | Main (`kt`/`java`) | Main LOC | Test (`.kt`, LOC) | 정적 `@Test` | GameTest (`.kt`, LOC) | Flyway 도메인 · 범위 | Rollback | Mixin JSON / 수 |
|---|---|---:|---:|---:|---:|---:|---:|---|---:|---|
| `suit-core` | Core | `true` | 34 (34/0) | 6,788 | 9 (1,463) | 42 | — | `core` (`V1..V2`, 2) | 2 | `suit-core.mixins.json` / **1** |
| `suit-social` | Service | `true` | 12 (12/0) | 3,773 | 4 (1,036) | 20 | — | `social` (`V1..V3`, 3) | 3 | — / 0 |
| `suit-zone` | Service | `true` | 39 (37/2) | 11,474 | 8 (3,467) | 40 | — | `zone` (`V1..V2`, 2) | 2 | `suit-zone.mixins.json` / **20** |
| `suit-combat` | Service | `true` | 12 (10/2) | 5,492 | 4 (1,621) | 23 | — | `combat` (`V1..V2`, 2) | 2 | `suit-combat.mixins.json` / **2** |
| `suit-economy` | Service | default | 18 (18/0) | 6,017 | 8 (1,613) | 31 | — | `economy` (`V1..V2`, 2) | 2 | — / 0 |
| `suit-storage` | Service | default | 7 (6/1) | 2,431 | 3 (963) | 13 | — | `storage` (`V1..V3`, 3) | 3 | `suit-storage.mixins.json` / **1** |
| `suit-vessel-core` | Service | default | 4 (4/0) | 660 | 2 (157) | 2 | — | `vessel` (`V1`, 1) | 1 | — / 0 |
| `suit-mothership` | Service | default | 6 (6/0) | 902 | 2 (342) | 6 | — | `mothership` (`V1..V3`, 3) | 3 | — / 0 |
| `suit-research` | Service | `true` | 5 (5/0) | 957 | 1 (328) | 4 | — | `research` (`V1`, 1) | 1 | — / 0 |
| `suit-news-quest` | Service | default | 6 (6/0) | 1,315 | 1 (452) | 7 | — | `news_quest` (`V1..V3`, 3) | 3 | — / 0 |
| `suit-ops` | Service | `true` | 9 (9/0) | 2,026 | 1 (240) | 3 | — | `ops` (`V1`, 1) | 1 | — / 0 |
| `suit-discord` | Service | `false` | 6 (6/0) | 1,014 | 1 (216) | 2 | — | `discord` (`V1`, 1) | 1 | — / 0 |
| `suit-exosuit` | Feature | default | 54 (54/0) | 20,043 | 15 (4,676) | 76 | — | `exosuit` (`V1..V5`, 5) | 5 | `suit-exosuit.mixins.json` / **5** |
| `suit-guild-ships` | Feature | `true` | 5 (5/0) | 869 | 1 (481) | 3 | — | `guild_ships` (`V1..V2`, 2) | 2 | — / 0 |
| **프로덕션 소계 (14)** | 1+11+2 | **7 true** | **217 (212/5)** | **63,761** | **60 (17,055)** | **272** | **0** | **14도메인 · 31 SQL** | **31** | **5 JSON / 29 Mixin** |
| `suit-integration-tests` | Test-Only | — | 0 | 0 | 21 (5,833)* | 79 | 1 (732, 15 `@GameTest`) | 0 | 0 | — / 0 |
| **전체 합계 (15)** | — | — | **217 (212/5)** | **63,761** | **81 (22,888)** | **351** | **1 (732)** | **31 SQL** | **31 (총 62)** | **5 JSON / 29 Mixin** |

*\*`suit-integration-tests` 21개 파일에는 헬퍼 2종(`IsolatedPostgresSchema.kt`, `MutableClock.kt`) 포함. Java 5파일은 전원 Sponge Mixin(`ZoneHopperMixin`, `ZoneMinecartHopperMixin`, `CombatBallisticIframeMixin`, `CombatWeaponInputMixin`, `ShulkerBoxNestingGuardMixin` — Kotlin `Companion` 정적 필드 주입 크래시 회피). `:suit-core` JiJ 13개: `exposed-core/jdbc/java-time`, `postgresql`, `flyway-core`, `flyway-database-postgresql`, `jackson-databind/core/annotations`, `HikariCP`, `polymer-core`, `sgui`, `fabric-permissions-api`.*

### 2.3 핵심 요약·SSOT 문서 7종 동기화 완료 & 잔여 스펙 드리프트 대조표

> [!NOTE]
> **동기화 완료 (7종)**: 이 브랜치(`docs/textbook-plan`)에서 핵심 요약·SSOT 문서 **7종** — `README.md`, `AGENTS.md`, `STRUCTURE.md`, `.agent/architecture.md`, `.agent/memory/context.md`, `.agent/plans/roadmap.md`, `.agent/invariants.md` — 을 `develop` @ `3400638` (PR #30) 기준선으로 동기화했습니다. 아래 표는 **여전히 남아 있는 개별 스펙·계획서 드리프트**이므로 후속 집필 워커가 구 수치·폐기안을 복사하지 않도록 주의해야 합니다.

| 잔여 드리프트 문서 | 스펙/문서의 구 기록 | 실제 `develop` (`3400638`) 진실 |
|---|---|---|
| `.agent/specs/infra_fabric_optimization.md` | MC `1.21+` 기준, `LuckPerms` 및 `Discord Integration`(양방향 실시간 채팅) 권장 | **`ADR-021`로 완전 대체** — `:suit-core` Zanzibar + 무의존 `:suit-discord`(`public_chat_bridge=false`). 외부 스택은 `Spark`/`Ledger`/`Chunky` 등만 병행 |
| `.agent/specs/zanzibar_ops_events_discord_spec.md` | `social V4`·`zone V3` 물리 백필, 핫 관계 비트패킹·전치 인덱스, Vanish 패킷 은신, TPS 메트릭, Gateway v10 WebSocket, `/event`·`/ops event` | `social V1~V3`·`zone V1~V2` 유지 + **`ExternalRelationResolver` 무잠금 읽기 위임**(`ADR-021`), `HashMap` 스냅샷, Vanish/TPS/Gateway/CLI 일부 미배선(§2.4) |
| `.agent/specs/gun_physics_v2_spec.md` | 반동 패킷 `ClientboundPlayerPositionPacket`, `CombatProjectileTicker`, camelCase NBT(`weaponKey`/`roundsInMagazine`/`lastHeatUpdatedMs`), 로터리 `spinUpMs`/`spinDecayRate`, 5슬롯 부착물 GUI | `ClientboundPlayerRotationPacket(..., true)`(`CombatWorldRuntime.kt:597`), `CombatWorldRuntime`, **`snake_case` NBT**(`weapon_key`/`rounds`/`heat_at_ms`+`overheated`/`instance_id`), `charge_time_ms` 차징만 구현, 부착물 GUI 미구현, 시각 상한 `128.0m`(엔진 `160.0m`) |
| `.agent/specs/command_system_v2_spec.md` | `council`/`judiciary`의 `/ops` 배제, `/ops config set` 15초 확인 `O`, `/ops perm` `staff_owner` 가드, `/ops event`·`/hub event`, 콘솔 `--force`, `miniSidebar` 기본 OFF, 인자 없는 `/discord` | `canAccessOpsRoot`에 `council`/`judiciary` 허용, `config set` 즉시 실행, `perm`은 `hasPermAdmin`만 검사, `/ops event`·`--force`·무인자 `/discord` 미등록, `miniSidebar` 기본 **`true`**, `SocialCommand` 일부 서브커맨드 축소, `/ops combat`은 `list\|info\|reload` |
| `.agent/specs/bazaar_storage_fee_and_p0_concurrency.md` | 보관료 `floor(...)`, 컬럼명 `initial_amount`, `/bazaar admin stale`, `PRICE_IMPROVEMENT_REFUND` 예시, 구 `.agents` 경로 | **`BigDecimal` + `RoundingMode.CEILING`**(`M-08`), 컬럼명 **`initial_item_amount`**, `/ops stale` 통합(`:suit-ops`), `PRICE_IMPROVEMENT_REFUND` 실제 발행 호출 0건 |
| `.agent/specs/expansion_systems_spec.md` | `storage_deliveries.entry_id` FK 유지·휴대 가방/파우치, 연구 후원 기본 `50%`·`system_parameters` 연동, 모선 7종 마운트, 퀘스트 `SERVER_NPC`·`quest_id`·언론/광고/수동승인/아이템보상 | `storage V2` FK 제거·`V3` `(actor_uuid, idempotency_key)`·PR #29 `suit:nbt_storage` 선구현(가방 미등록), 연구 기본 **`0.30`**(노드 컬럼), 모선 **2종(`COUNCIL`/`SHIPYARD`)**만 마운트, **`FIXED_NPC`·`contract_id`**(언론·광고는 `ADR-020` 동결) |
| `.agent/specs/masterplan_v3.md` · `.agent/specs/system_design_v2.md` · `.agent/plans/platform_foundation_plan.md` | 8모듈·`39 INV`·최종 **16 JAR**, 구 5모듈명 Mermaid(`core-design` 등), 부분지급준비 중앙은행·경매장·1길드 1함선·공허 차원·명성 투표 | 현 **14 프로덕션 JAR** + Phase 4 4종 = 최종 **18 JAR**, `60 INV`, 중앙은행·경매장·1길드 1함선·공허 차원·명성 투표 미구현 |
| `.agent/specs/modular_jar_architecture_spec.md` | `V1~V9` 레거시 이관, `ModuleLifecycle` 5단계, `zone` 19 Mixin | `REQUIRED_LEGACY_VERSION="8.4"`, **`ModuleLifecycleState` 8단계**, `zone` **20 Mixin** |
| `.agent/specs/phase2_suit_mvp.md` · `.agent/specs/phase2_5_data_driven_and_cipher_spec.md` · `.agent/specs/pre_phase3_hardening.md` | `ALLOW_DEATH`, `Suit.ioScope`, `/suit admin`, 단일 `V1~V4`, 구 `Suit.kt`·`PlayerJoinListener` | `ServerPlayerDeathMixin`(`die` `HEAD`), `SuitCoreRuntime.ioScope`, `/ops suit`, 독립 14도메인 Flyway, `CorePlayerJoinListener` |
| `.agent/specs/phase3_core_armory_and_parts_spec.md` · `.agent/plans/phase3a_redesign_plan.md` · `.agent/specs/suit_and_weapon_design_v1.1.md` | GUI 닫기 시 즉시 인벤토리 반환, 핫바 `1=포구, 2..N=전술`, `/suit armory`, 단일 `V5`/`V6`, 전술 최대 2칸, 누더기 리그·에어로졸·비상사출·8종 추가 전술 | PR #29 **블록 영구 보관**(취소 버튼만 반환), PR #26 `activeSlots[0..7]` 자유 배치(`0무장` 허용), `/suitdev suit armory`, `exosuit V2~V5`, `v1.1` 추가 전술·리그·에어로졸 미구현 |
| `.agent/specs/factory_logic_spec.md` · `.agent/specs/design_language_spec.md` · `.agent/plans/gui_redesign_plan.md` · `.agent/plans/zanzibar_ops_events_discord_plan.md` | 상단 링크 텍스트 `gun_physics_spec.md`/`command_system_spec.md`, `Storage` 미구현 서술, `25 UP/DOWN/RE-UP`, ±5% 슬리피지 가드 미기재, 완료 체크박스 `[ ]` | 실제 파일명 `*_v2_spec.md`, `suit:nbt_storage` PR #29 선구현, **31 UP/DOWN/RE-UP**, `BazaarMarketGui` ±5% 슬리피지 가드 내장, `M5-3` 구현 완료 |

### 2.4 `[일부 미배선]` 항목 원장 (순수 엔진/DB 완료 · 실월드/UI 배선 대기)

| 모듈 | 대상 심볼 / 위치 | 완료된 범위 | 미배선 / 유예 범위 | 다루는 장 |
|---|---|---|---|---|
| `:suit-core` | `SuitTelemetryApi` (`SuitGuiApi.kt:115`), `PlayerUiSettings` | 6색 토큰·`HudChannelPriority` 선언, `recoilKick` 연동 | 호출부 **0건**(`COLOR_AMBER`·`publishActionBar`·`SuitPostEffectAdapter` 미구현), `shaderStrength`/`miniSidebar` "준비 중" | Ch.06, Ch.22 |
| `:suit-economy` | `ColdStartMarketMaker` (`ColdStartMarketMaker.kt:66`) | 순수 엔진·일일 예산·소각 배치·동시성 테스트 | `EconomyModuleBootstrap` 자동 주기 스케줄러 미연결 | Ch.09 |
| `:suit-storage` | `StorageService` (`StorageCommand.kt`) | DB `Cargo` API·3단계 정산·제재 감사 완결 | 플레이어 입출고 GUI/명령 미노출(`/cargo`는 조회 전용) | Ch.10 |
| `:suit-mothership` | `MothershipService` (`V3` 컬럼), `MothershipCommand` | `V3` 스키마·`appointRoleFromPassedProposal`·국고 SPI | `createProposal`이 `GENERAL` 고정, `/hub council` 안내 출력 수준, 7종 중 2종 마운트 | Ch.12 |
| `:suit-guild-ships` | `GuildShipService` (`GuildShipStatus.IN_DUEL`) | `disableGuildShip` 가드·결투 계약·`ZoneDuelVerifier` | `acceptDuel`이 `guild_ship_registry.status`를 `IN_DUEL`로 미전이, 승선권 별도 API 없음 | Ch.13 |
| `:suit-research` | `ResearchGate` / `SuitResearchApi`, `ResearchService` | 스냅샷 캐시·이중 Pacing Cap·영수증 멱등성 | **타 프로덕션 모듈 호출부 0건**, `TIME` 축적/`min_unlock_at` 자동 스케줄러 미연결 | Ch.14 |
| `:suit-news-quest` | `QuestVerificationEngine` | `COORDINATE_REACH`/`DELIVERY`/`MINING` 순수 검증 | `KILL`/`RESEARCH_CONTRIBUTION` 검증기 및 Fabric 이동/채굴/킬 자동 훅 미연결 | Ch.15 |
| `:suit-combat` | `SfWeaponItem` / `ComposedWeaponStats` | 5부착물 NBT·합성 스탯 엔진 완료 | 전용 5슬롯 부착물 교체 무기고/안전구역 GUI 미구현 | Ch.16 |
| `:suit-exosuit` | `ExosuitArmorProvider` (`ExosuitModule.kt:168-214`) | `baseThickness`·`ricochetAngle` 유도 | `eraCassettesMask`(`0`)·`stfVelocityMitigation`(`0.0`)·`consumeEraCassette`(`false`) 기본값 고정 | Ch.16, Ch.18 |
| `:suit-exosuit` | `SuitNanoparticleEngine` (`SuitCombatModeController.kt:355`) | `retractNanoArmor` 연결(내구비 `1.0` 하드코딩), 순수 엔진 | `deployNanoArmor`·`fieldRepairPiece`·`adjustDial`·`rechargeFromCartridge` 미배선, 카트리지 아이템 미등록 | Ch.18 |
| `:suit-exosuit` | `SuitDockService`, `REMOTE_PARTS_SUMMON` | `suit_docked_stands` `V4`·16-way 동시성 테스트·상태 머신 | 월드 아머스탠드 스폰/우클릭 리스너 미배선, 4마리 Display 비행 연출 `ADR-020` 유예 | Ch.18 |
| `:suit-ops` | `OpsStaffTools`, `PrometheusMetricsExporter`, `OpsCommand` | Vanish 전투/상호작용 차단, 5종 메트릭, 제재/이벤트 서비스 | Vanish 엔티티/탭리스트 패킷 은신 유예, **TPS 메트릭 미노출**, `/ops event`·`/ops ticket`·`sanction revoke/list` 미등록 | Ch.19 |
| `:suit-discord` | `DiscordRestClient`, `DiscordRoleSyncService` | HTTP/2 REST v10·Outbox·OTP·`Zookie` 이중 검증 디스패처 | **Gateway v10 WebSocket/인바운드 Webhook 미구현**, Zanzibar 변경 시 역할 동기화 리스너 미배선 | Ch.20 |

### 2.5 도구 · 빌드 · CI · 코드 주석의 잔여 구 문자열

- `scripts/code_map.py`: `MODULES` 목록에 `suit-ops`·`suit-discord` 2종 누락 → `summary`가 `202` main / `60,721` LOC / `58` SQL 출력(실제 `217` / `63,761` / `62`).
- `settings.gradle.kts:24`: `Service Tier (9 JARs)` 주석(실제 **11**).
- `build.gradle.kts:111,120,215`: `all 12 standalone` / `all 8 standalone` 설명 문자열(실제 **14**).
- `.github/workflows/ci.yml:74`: `verify 12 standalone JARs` 스텝 라벨(실제 **14**).
- `ops/DR_RUNBOOK.md:3,9,16`: `12개 독립 JAR`, `fail-closed 모듈 6종` 표기(실제 **14 JAR / 7종**).
- `suit-integration-tests/src/gametest/resources/fabric.mod.json`: `depends`에 `suit-ops`·`suit-discord` 미기재.
- `SuitMixinRegressionGameTest.kt:128`(`auditAll27MixinsAnd12Modules`) · `ModularJarArchitectureIntegrationTest.kt:157,619`(`12-module 24-migration` 테스트명 — 내부 검증은 `14`모듈).
- 코드 KDoc: `SuitDefenseMitigation.kt:15,82,100`(`LivingEntityHurtMixin` → 실제 `ExosuitDamageMitigationMixin`), `VesselCoreModule.kt:12`(`"future suit-guild-ships"`), `ResearchCommand.kt:23`(실제는 `:suit-mothership` 직접 의존), `ZoneModels.kt`(구 `:combat-ballistics` 명칭).

---

## §3. 전체 목차 및 학습 의존성 맵

### 3.1 학습 의존성 맵 (Mermaid)

```mermaid
flowchart LR
    P0["00. 서문"] --> P1["Part 1. 입문 기초 (Ch.01~03)"]
    P1 --> P2["Part 2. 코어·권한·명령 (Ch.04~06)"]
    P2 --> P3["Part 3. 사회·구역·실드 (Ch.07~08)"]
    P3 --> P4["Part 4. 경제·우주 사회 (Ch.09~15)"]
    P3 --> P5["Part 5. 전투·슈트 (Ch.16~18)"]
    P4 --> P6["Part 6. 운영·검증·DR (Ch.19~21)"]
    P5 --> P6
    P6 --> P7["Part 7. 미래 설계 (Ch.22~23)"]
    P7 --> APP["부록 A~D (용어·INV·ADR·패턴)"]
```

### 3.2 목표 분량 및 읽기 시간 가이드

| 구분 | 대상 파일 수 | 장당 권장 분량 | 장당 읽기 시간 | 소계 (권장) |
|---|---:|---:|---:|---:|
| 서문 (`00-preface.md`) | 1 | 120~180줄 | 5분 | ~150줄 |
| 입문 · 소형 모듈 장 (`Ch.01~03, 05, 11~15, 20, 22~23`) | 12 | 250~360줄 | 12~18분 | ~3,600줄 |
| 핵심 · 대형 모듈 장 (`Ch.04, 06~10, 16~19, 21`) | 11 | 360~500줄 | 20~25분 | ~4,600줄 |
| 부록 A~D (`appendix-a~d.md`) | 4 | 220~420줄 | 수시 참조 | ~1,200줄 |
| **총계** | **28파일** | — | **약 6.5~8시간** | **~9,550줄** |

### 3.3 총괄 목차표 (`docs/book/`, 28파일)

| 부 / 예정 파일명 | 장 제목 | 핵심 대상 모듈 / 주제 | 상태 배지 | 대표 감사 사례 |
|---|---|---|---|---|
| `00-preface.md` | 서문: 이 책의 사용법 | 독자 가이드, 3가지 읽기 경로, 배지·각주 규칙 | `[안내]` | — |
| **Part 1** | **큰 그림과 입문 기초** | | | |
| `01-world-and-philosophy.md` | Ch.01 Suit의 세계관과 거시 설계 철학 | MMORPG 3대 난제, Faucet↔Sink, 권력 분리, 약탈 3계층, 14→18 JAR | `[구현 완료]` / `[향후 계획]` | `12-03` `C-02` 도입 |
| `02-minecraft-server-and-20tps.md` | Ch.02 마인크래프트 서버와 20 TPS의 법칙 | 서버 스레드 vs `ioScope`, Fabric·Mixin·Polymer·sgui 입문 | `[구현 완료]` | `M2` `ZoneHopperMixin` 예고 |
| `03-postgres-ssot-and-concurrency.md` | Ch.03 PostgreSQL SSOT와 동시성 입문 | 트랜잭션, `FOR UPDATE`/`FOR NO KEY UPDATE`, 멱등키, 락 DAG, Flyway | `[구현 완료]` | `12-03` `H-02` `40P01` 데드락 |
| **Part 2** | **플랫폼 코어와 신뢰 경계** | | | |
| `04-suit-core-modular-platform.md` | Ch.04 `:suit-core` — 3계층 독립 JAR과 7대 API | Kahn 위상 정렬, JiJ 13 JAR, 0 Split Packages, 종료 드레인, `CoreCombatTagMixin` | `[구현 완료]` | `12-03` `C-01`/`C-02`/`C-03` |
| `05-zanzibar-rebac-authz.md` | Ch.05 Zanzibar ReBAC 권한 엔진 | 튜플, `Exclusion`, `Zookie`, `ExternalRelationResolver` 위임(`core V2`) | `[구현 완료]` | PR #25 `#1` `dirty` 레이스 |
| `06-command-system-v2.md` | Ch.06 3계층 명령어 체계 v2 (PR #30) | `/menu`·`/ops`·`/suitdev`, Brigadier 섀도잉, 15초 확인 토큰·TOCTOU 재인가 | `[구현 완료]` / `[일부 미배선]` | PR #30 `30-C1`/`30-C2` |
| **Part 3** | **사회, 영토, 방어막** | | | |
| `07-suit-social-and-iff.md` | Ch.07 `:suit-social` — 4계층 소셜 그래프와 O(1) IFF | 친구·파티·길드 8비트 RBAC·외교·용병, `sawWar` 이중 스파이 차단 | `[구현 완료]` | PR #3 UUID · `12-03` `C-10`/`H-04` |
| `08-suit-zone-and-plasma-shield.md` | Ch.08 `:suit-zone` — 3D 보호구역, 플라즈마 방어막 & 20종 Mixin | 청크 인덱스, 5상태 머신, `shield_epoch` CAS, `WITHDRAW_ONLY` 임대, Java Mixin 2종 | `[구현 완료]` | `12-03` `C-07`/`C-08`/`H-12` · `ZoneHopperMixin` |
| **Part 4** | **경제, 물류, 우주 사회** | | | |
| `09-suit-economy-bazaar.md` | Ch.09 `:suit-economy` — 바자 거래소, 3단계 정산 & 마켓메이커 | 에스크로, 36칸 검사, 3단계 정산, 지연 보관료, `ColdStartMarketMaker`, GUI v2 | `[구현 완료]` / `[일부 미배선]` | `12-03` `C-04`/`M-08` · `12-06` `#9` |
| `10-suit-storage-cargo-and-nbt.md` | Ch.10 `:suit-storage` — DB `Cargo` vs 설치형 NBT `Storage` (PR #29) | 약탈 불가·제재, `V2` FK 제거, `suit:nbt_storage`, `ShulkerBoxNestingGuardMixin` | `[구현 완료]` / `[일부 미배선]` | `12-05` `AUD-05` · `12-06` `#8` · PR #29 `29-C2` |
| `11-suit-vessel-core.md` | Ch.11 `:suit-vessel-core` — 공통 함선 코어와 워프 잔류 파동 | 연료 포화 연산, `isFinite()`, 10분 잔류 파동, 가상 안전구역 브릿지 | `[구현 완료]` | `12-05` `AUD-33` |
| `12-suit-mothership.md` | Ch.12 `:suit-mothership` — 모선 허브, 1인 1표 의회, 공공 국고 & 조선소 | 복합 PK 투표, 정족수, `*InConnection` TX 전파, `MothershipSafezone` | `[구현 완료]` / `[일부 미배선]` | `12-05` `AUD-56`/`AUD-34` |
| `13-suit-guild-ships.md` | Ch.13 `:suit-guild-ships` — 길드 함선과 상호 동의 결투 | `ZoneDuelVerifier` SPI, `lockGuildsCanonical`, `mutationEpoch`, 해산 가드 우선순위 | `[구현 완료]` / `[일부 미배선]` | `12-06` `#4` · `12-05` `AUD-07`/`AUD-19` |
| `14-suit-research.md` | Ch.14 `:suit-research` — 시즌 전역 연구와 EULA Pacing Cap | `ResearchGate` SPI, 이중 상한(`30%`+`min_unlock_at`), 영수증 멱등성·코스메틱 | `[구현 완료]` / `[일부 미배선]` | `12-05` `AUD-21`/`AUD-22`/`AUD-58` |
| `15-suit-news-quest.md` | Ch.15 `:suit-news-quest` — 선에스크로 계약 퀘스트와 3대 캠페인 | 100% 에스크로 CHECK, `FOR SHARE`/`FOR UPDATE`, `BigInteger` 배분, 온보딩 NPC 3종 | `[구현 완료]` / `[일부 미배선]` | `12-05` `AUD-06` · PR #25 `#3` |
| **Part 5** | **전투와 외골격 슈트** | | | |
| `16-suit-combat-ballistics-v2.md` | Ch.16 `:suit-combat` — SF 가상 탄도 물리 v2 (PR #28) | 스웹트 레이캐스트, 서브틱 RPM, 3상태 경사장갑·ERA·HE, 150ms 핑 보정, 2 Mixin | `[구현 완료]` / `[일부 미배선]` | `12-05` `AUD-27`/`28` · `12-06` `#3` · PR #28 `28-C4` |
| `17-suit-exosuit-carrier-and-flight.md` | Ch.17 `:suit-exosuit` (상) — 캐리어, 비행 물리, 암호화 키 & 설계도 | `CUSTOM_DATA["suit"]`, 빈티지 `baked_spec`, 지연 냉각, `CipherKeyItem`, `SBP1:` vs `SLB1:` | `[구현 완료]` | `12-03` `H-06` · `12-06` `#13` |
| `18-suit-exosuit-armory-and-combat-hud.md` | Ch.18 `:suit-exosuit` (하) — 영구 무기고 (PR #29), GUI v2, 나노입자 & 영구파괴 | 1-Place 보존, `SingleBlockEditorLock`, 상호 `DEFERRABLE` FK, 가상 핫바, 사망 드롭 | `[구현 완료]` / `[일부 미배선]` | PR #29 `29-C1` · `12-05` `AUD-10` |
| **Part 6** | **라이브 운영, 검증, 재해복구** | | | |
| `19-suit-ops-control-plane.md` | Ch.19 `:suit-ops` — 라이브 운영 제어면과 이벤트 스케줄러 | 2트랙 제재, 6대 서킷 브레이커, 4도메인 Stale 복구, 스태프 툴, Prometheus | `[구현 완료]` / `[일부 미배선]` | PR #25 `#4` 일일 Faucet 락 |
| `20-suit-discord-outbox-bridge.md` | Ch.20 `:suit-discord` — 무의존 Java 25 Outbox & 이중 인증 | Zero-JDA, `SKIP LOCKED`, `429 Retry-After`/`DEAD_LETTER`, OTP, `Zookie` 이중 검증 | `[구현 완료]` / `[일부 미배선]` | PR #25 `#2`/`#7` · `12-06` `#10` |
| `21-testing-gametest-and-dr.md` | Ch.21 불변조건, 동시성 테스트, GameTest & WAL/PITR DR | 60 `INV-*`, Skip=미검증, 14 동시성 스위트, 벤치마크, 29-Mixin GameTest, 6단계 백업 | `[구현 완료]` | `12-05` `AUD-02`/`03` · `12-06` `#1` |
| **Part 7** | **설계된 내일과 확장 전망** | | | |
| `22-future-industry-and-design-language.md` | Ch.22 차기 확정 스펙: 공장(`:suit-industry`) & 디자인 언어 | 전환 효율 곡선 적분, 가상 링크, 7색 시맨틱 토큰, ActionBar 중재기, `/posteffect`, 방사형 모선, 오리진 | `[설계 확정]` / `[설계 대기]` | `ADR-023` 철거-재설치 우회 방어 |
| `23-future-phase4-and-launch-roadmap.md` | Ch.23 Phase 4 동결 비전 & 전역 후 3단계 런칭 | `:suit-robotics`(IK/하우스 파티), `:suit-planets`, `:suit-construction`, Hermes LLM, 3D 리소스팩, 멀티서버 | `[향후 계획]` | `ADR-020` 매몰 비용 동결 판단 |
| **부록** | **찾아보기 레퍼런스** | | | |
| `appendix-a-glossary.md` | 부록 A: 통합 용어집 | 가나다/ABC 색인, 1줄 비유 + 기술 정의 + 최초 도입 장 링크 | `[레퍼런스]` | — |
| `appendix-b-invariants.md` | 부록 B: 60개 불변조건(`INV-*`) 쉬운 해설 | 60개 전수 쉬운 말 번역 + SQL/코드 경계 + 장별 역색인 | `[레퍼런스]` | — |
| `appendix-c-adr-timeline.md` | 부록 C: `ADR-001 ~ ADR-023` 결정 연대기 | Suit 진화사(1→5→8→10→12→14→18 JAR)와 핵심 트레이드오프 | `[레퍼런스]` | — |
| `appendix-d-common-patterns.md` | 부록 D: 모듈을 관통하는 5대 설계 패턴 | 3단계 정산, 행위자 스코핑 멱등키, 무잠금 스냅샷, SPI 결합, 전역 락 DAG | `[레퍼런스]` | — |

---

## §4. 장별 상세 설계 카드 (28파일 전수)

*감사 문서 약칭: `09-06` = `.agent/audit/2026-09-06-bazaar-rules-vs-code.md`, `12-03` = `.agent/audit/2026-12-03-full-codebase-audit.md`, `12-05` = `.agent/audit/2026-12-05-full-codebase-audit.md`, `12-06` = `.agent/audit/2026-12-06-full-codebase-audit.md`.*

#### `00-preface.md` · 서문: 이 책의 사용법 `[안내]`
- **범위 / INV / ADR**: 전체 안내 · `ADR-003`(SSOT) · 기준선 `develop` @ `3400638`
- **학습 목표**: ① 이 책이 다루는 범위(14모듈 실코드 vs 미래 스펙) 파악 ② 자신에게 맞는 읽기 경로 선택 ③ 상태 배지·3중 각주·4종 학습 장치 활용법 숙지
- **Why → How**: 거대한 저장소를 무작정 열면 용어·스펙 장벽에 막히므로, 첫 페이지에서 지도·배지·각주 규칙을 먼저 약속합니다.
- **참조 원본**: `README.md`, `AGENTS.md`, `STRUCTURE.md`, `docs/book/BOOK_PLAN.md` | **드리프트**: 7종 요약 문서는 PR #30 동기화 완료, 개별 `.agent/specs/`만 §2.3 주의
- **추천 스니펫**: 없음(배지·3중 각주 실사용 미니 예시 1건) | **Mermaid**: `flowchart LR` 3가지 읽기 경로 분기도
- **감사 사례**: 없음 (감사 사례 콜아웃 읽는 법 3줄 안내) | **핵심 용어**: `SSOT`, `불변조건(INV)`, `ADR`, `상태 배지`, `드리프트`

#### `01-world-and-philosophy.md` · Ch.01 Suit의 세계관과 거시 설계 철학 `[구현 완료]` / `[향후 계획]`
- **범위 / INV / ADR**: 전체 비전(14→18 JAR) · `INV-CONS-001`, `INV-STR-002` · `ADR-012`, `ADR-017`, `ADR-020`
- **학습 목표**: ① MMORPG 3대 난제(인플레이션·진입장벽·권력 독점)와 Suit의 해법 설명 ② Faucet↔Sink·약탈 3계층·권력 분리 구조 이해 ③ 결정론적 원장 vs AI 격리 원칙 파악
- **Why → How**: 몹 무한 코인 드롭과 길드 독점은 서버 수명을 깎으므로, 마켓메이커/세금/영구파괴 순환, 길드(RBAC)≠의회(1인 1표) 분리, 야생→길드구역→모선 3계층 약탈 경계로 해결합니다.
- **참조 원본**: `.agent/specs/masterplan_v3.md`, `.agent/specs/system_design_v2.md`, `STRUCTURE.md` | **드리프트**: `masterplan_v3.md`의 8모듈·`39 INV`·16 JAR → 실제 14 JAR(최종 **18 JAR**)·`60 INV`
- **추천 스니펫**: `STRUCTURE.md` (3계층 모듈 DAG 요약) · `.agent/specs/masterplan_v3.md` (핵심 철학 요약표) | **Mermaid**: `flowchart LR` 거시 경제 순환(Faucet↔Sink) · `flowchart TD` 약탈 경계 3계층
- **감사 사례**: `12-03` `C-02` 요약 도입 — *운영 DB 장애 시 보호구역이 열린 채 부팅되면 약탈 3계층이 붕괴한다는 교훈(상세는 Ch.04)*
- **핵심 용어**: `Faucet / Sink`, `Permadeath`, `소프트 시즌`, `약탈 3계층`, `권력 분리`, `리스폰 4순위`

#### `02-minecraft-server-and-20tps.md` · Ch.02 마인크래프트 서버와 20 TPS의 법칙 `[구현 완료]`
- **범위 / INV / ADR**: 서버 런타임 기초 · `INV-THR-001 ~ 003` · `ADR-002`, `ADR-006`, `ADR-009`
- **학습 목표**: ① 20 TPS(50ms/틱) 제약과 메인 스레드 블로킹의 위험성 이해 ② `server.execute`와 `ioScope(Dispatchers.IO)` 역할 분리 ③ Fabric·Sponge Mixin·Polymer·sgui가 왜 바닐라 호환을 가능하게 하는지 파악
- **Why → How**: 단일 메인 스레드에서 DB 쿼리가 200ms 걸리면 전 유저가 멈추므로, 블로킹 I/O는 코루틴으로 넘기고 인벤토리/월드 변경만 세션 재검증 후 메인 스레드로 복귀시킵니다.
- **참조 원본**: `.agent/architecture.md`, `gradle.properties`, `suit-core/src/main/kotlin/prd/minecraft/suit/thread/ServerSessionGuard.kt` | **드리프트**: 구 문서 `Suit.ioScope` → `SuitCoreRuntime.ioScope`
- **추천 스니펫**: `suit-core/src/main/kotlin/prd/minecraft/suit/thread/ServerSessionGuard.kt` `runOnValidatedSession`/`isLivePlayerSession` (`L72-L96`, `L126-L135`) | **Mermaid**: `sequenceDiagram` 50ms 틱 예산 vs `ioScope` 오프로드 왕복
- **감사 사례**: `M2` `ZoneHopperMixin.java` 예고 — *Kotlin `companion object` 정적 필드 1줄이 바이트코드 주입 기동 크래시를 일으킨 이유(상세는 Ch.08)*
- **핵심 용어**: `20 TPS / 틱(50ms)`, `서버 스레드`, `코루틴 / Dispatchers.IO`, `Fabric Loader`, `Sponge Mixin`, `서버사이드 투영(Polymer/sgui)`

#### `03-postgres-ssot-and-concurrency.md` · Ch.03 PostgreSQL SSOT와 동시성 입문 `[구현 완료]`
- **범위 / INV / ADR**: DB · 동시성 기초 · `INV-CNC-001 ~ 005`, `INV-MOD-002` · `ADR-001`, `ADR-004`, `ADR-007`
- **학습 목표**: ① PostgreSQL SSOT와 인메모리 캐시(사본)의 차이 구분 ② `FOR UPDATE` vs `FOR NO KEY UPDATE` vs `SKIP LOCKED` 선택 기준 ③ 멱등키·전역 락 DAG·Flyway(+롤백 SQL)가 필요한 이유 이해
- **Why → How**: 동시 클릭·네트워크 타임아웃·서버 크래시가 겹치면 아이템 복사와 `40P01` 데드락이 터지므로, DB 행 잠금·정규화 락 순서·버전 마이그레이션으로 최종 정합성을 강제합니다.
- **참조 원본**: `.agent/architecture.md`, `.agent/invariants.md`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/economy/SuitEconomyApi.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/database/DatabaseManager.kt` | **드리프트**: `SchemaUtils.create` 사용 금지(모듈별 독립 Flyway 14도메인)
- **추천 스니펫**: `suit-core/src/main/kotlin/prd/minecraft/suit/core/economy/SuitEconomyApi.kt` `tryDebitLocked` (`L80-L100`) | **Mermaid**: `flowchart LR` 전역 락 DAG(`users → guilds → zones → ...`) · `sequenceDiagram` `40P01` 데드락 vs 정규화 잠금
- **감사 사례**: `12-03` `H-02` — *`users`에 `FOR UPDATE`를 걸어 FK 검증용 `FOR KEY SHARE`와 `40P01` 데드락 → 비키 컬럼은 `FOR NO KEY UPDATE`로 해결*
- **핵심 용어**: `SSOT`, `ACID 트랜잭션`, `FOR UPDATE`, `FOR NO KEY UPDATE`, `데드락(40P01)`, `멱등키`, `Flyway 마이그레이션`

#### `04-suit-core-modular-platform.md` · Ch.04 `:suit-core` — 3계층 독립 JAR과 7대 API `[구현 완료]`
- **범위 / INV / ADR**: `:suit-core` (`34 kt`, 6,788L) · `core V1` · Mixin 1(`CoreCombatTagMixin`) · `PROD` fail-closed · `INV-MOD-001 ~ 003`, `INV-THR-001 ~ 003`, `INV-IDN-001` · `ADR-009`, `ADR-017`
- **학습 목표**: ① 3계층 독립 JAR DAG과 Kahn 위상 정렬·8단계 `ModuleLifecycleState` 추적 ② JiJ 13 JAR 번들링과 0 Split Packages 검증 원리 ③ `SERVER_STOPPING` 종료 드레인 펌핑 이해
- **Why → How**: 14개 도메인을 단일 JAR로 뭉치면 선택 조합 배포가 불가능하고, 커스텀 ClassLoader는 Mixin을 깨뜨리므로 Fabric 표준 `fabric.mod.json` + 7대 Core API/SPI로 조립합니다.
- **참조 원본**: `.agent/specs/modular_jar_architecture_spec.md`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/SuitCoreRuntime.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/module/SuitModuleApi.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/event/SuitEventBus.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/mixin/CoreCombatTagMixin.kt`, `suit-core/src/main/resources/db/migration/core/V1__create_core_users_and_parameters.sql` | **드리프트**: 스펙 `V1~V9`→실제 `8.4`, 5단계→실제 **8단계** `ModuleLifecycleState`
- **추천 스니펫**: `suit-core/src/main/kotlin/prd/minecraft/suit/core/SuitCoreRuntime.kt` `drainIoAndServerTasksForShutdown` (`L322-L355`) | **Mermaid**: `flowchart TD` 3계층 14모듈 DAG(실선 `depends` vs 점선 SPI) · `sequenceDiagram` 기동/드레인 수명주기
- **감사 사례**: `12-03` `C-01`(종료 시 `pollTask()` 미펌핑 정산 고아화), `C-02`(`SupervisorJob` 예외 삼킴 fail-open 부팅), `C-03`(Loom 전이 JiJ 누락 `NoClassDefFoundError` → `verifyCoreJarInJar`)
- **핵심 용어**: `DAG / 위상 정렬`, `Jar-in-Jar(JiJ)`, `Split Package`, `Fail-Closed`, `SPI / CapabilityRegistry`, `종료 드레인(managedBlock)`

#### `05-zanzibar-rebac-authz.md` · Ch.05 Zanzibar ReBAC 권한 엔진 `[구현 완료]`
- **범위 / INV / ADR**: `:suit-core` `core/authz` · `core V2` (`authz_*` 3종) · Mixin 0 · `INV-AUTHZ-001 ~ 002`, `INV-THR-001` · `ADR-021`
- **학습 목표**: ① 바닐라 OP/RBAC 한계와 Google Zanzibar ReBAC 튜플(`object#relation@subject`) 이해 ② `Exclusion`(차집합)과 `Zookie`로 *New Enemy* 문제를 막는 방법 ③ `ExternalRelationResolver` 위임으로 이중 쓰기를 없앤 결정 파악
- **Why → How**: 운영진·의회·사법관·핵심인물·제재자(`banned`)가 얽힌 권한을 정적 그룹으로 못 풀고, `guild`/`zone`을 복제하면 Split-Brain이 생기므로 하이브리드 위임을 택했습니다.
- **참조 원본**: `.agent/specs/zanzibar_ops_events_discord_spec.md`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/SuitAuthzApi.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/ZanzibarSnapshotCache.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/ZanzibarNamespaceRegistry.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/FabricPermissionsBridge.kt`, `suit-core/src/main/resources/db/migration/core/V2__create_zanzibar_authz_tables.sql` | **드리프트**: 스펙의 `social V4`/`zone V3` 물리 백필 폐기(실제 `ExternalRelationResolver`), 비트패킹 미구현(`HashMap` 스냅샷)
- **추천 스니펫**: `suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/SuitAuthzApi.kt` `registerCoreNamespaces` (`L90-L124`) | **Mermaid**: `flowchart LR` 코어 네임스페이스 관계 그래프 · `sequenceDiagram` `checkFresh(minZookie)` 재로드
- **감사 사례**: PR #25 `e6a25a6` `#1` — *단일 `dirty` 불리언 레이스로 박탈된 권한 스냅샷이 되돌아감 → 단조 버전(`loadedVersion < requestedVersion` + `versionAtStart`) 코얼레싱으로 해결*
- **핵심 용어**: `ReBAC`, `관계 튜플`, `Exclusion(차집합)`, `Zookie / New Enemy`, `UNIQUE NULLS NOT DISTINCT`, `ExternalRelationResolver`

#### `06-command-system-v2.md` · Ch.06 3계층 명령어 체계 v2 (PR #30) `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-core` `core/command` + 전 14모듈 `*Command.kt` · Flyway/Mixin 0 · `INV-IDN-001`, `INV-AUTHZ-001 ~ 002`, `INV-MOD-001`, `INV-OPS-001` · `ADR-023`
- **학습 목표**: ① 5곳에 흩어진 구 관리 명령을 유저/운영(`/ops`)/개발(`/suitdev`) 3계층으로 통합한 `flushRoots` 구조 ② Brigadier 섀도잉 제거와 15초 확인 토큰·TOCTOU 재인가 ③ `isConsoleBootstrap` 3중 콘솔 판별 이해
- **Why → How**: 순환 의존 없이 14모듈 명령을 한 트리에 모으려면 각 모듈이 훅에 브랜치를 등록하고 코어가 일괄 실체화해야 하며, 파괴적 `/ops` 명령은 실수·권한 박탈 레이스를 막아야 합니다.
- **참조 원본**: `.agent/specs/command_system_v2_spec.md`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitCommandSystem.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/command/BalanceCommand.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitConfigCommand.kt`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitCorePermCommand.kt` | **드리프트/미배선**: `council`/`judiciary` `/ops` 허용, `config set` 확인 토큰·`perm` `owner` 가드·`/ops event`·`--force`·무인자 `/discord` 누락, `miniSidebar` 기본 `true` · `shaderStrength`/`miniSidebar` 미연동
- **추천 스니펫**: `suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitCommandSystem.kt` `OpsConfirmRegistry.confirmLive` (`L377-L403`) · `suit-core/src/main/kotlin/prd/minecraft/suit/core/command/BalanceCommand.kt` (`L20-L63`) | **Mermaid**: `flowchart TD` 14모듈 등록→`flushRoots` 3계층 조립 · `sequenceDiagram` 15초 확인 토큰 TOCTOU 재인가
- **감사 사례**: PR #30 `147c2a0` `30-C1`(`/execute as <entity>`의 `player == null` 콘솔 사칭 차단) & `30-C2`(바닐라 `/help <greedyString>` 섀도잉 `removeRootLiteral` 제거)
- **핵심 용어**: `Brigadier`, `명령 섀도잉`, `2단계 확인 토큰`, `TOCTOU 재인가`, `CSPRNG`, `쿨다운 스로틀`

#### `07-suit-social-and-iff.md` · Ch.07 `:suit-social` — 4계층 소셜 그래프와 O(1) IFF `[구현 완료]`
- **범위 / INV / ADR**: `:suit-social` (`12 kt`, 3,773L) · `social V1~V3` (9테이블) · Mixin 0 · `PROD` fail-closed · `INV-SOC-001 ~ 002`, `INV-THR-001`, `INV-MOD-003` · `ADR-014`, `ADR-015`, `ADR-021`
- **학습 목표**: ① 친구·파티·길드(8비트 RBAC)·외교/용병(최대 5건) 4계층 분리 ② `SocialIffResolver`의 O(1) 무할당 판정과 `sawWar` 이중 스파이 차단 ③ `CanonicalUuidPair` unsigned 128-bit 비교의 필요성
- **Why → How**: 매 틱 수백 번 호출되는 피아식별(IFF)을 DB 없이 끝내야 하고, 적 길드원과 친구를 맺거나 전쟁 중인 양쪽 길드 용병으로 들어가 무적이 되는 꼼수를 원천 봉쇄해야 합니다.
- **참조 원본**: `suit-social/src/main/kotlin/prd/minecraft/suit/social/SocialModels.kt`, `suit-social/src/main/kotlin/prd/minecraft/suit/social/SocialIffResolver.kt`, `suit-social/src/main/kotlin/prd/minecraft/suit/social/SocialSnapshotCache.kt`, `suit-social/src/main/kotlin/prd/minecraft/suit/social/PartyManager.kt`, `suit-social/src/main/kotlin/prd/minecraft/suit/social/SocialModule.kt`, `suit-social/src/main/resources/db/migration/social/V1__create_social_tables.sql` | **드리프트**: `social V4` 미존재(`ExternalRelationResolver("guild")`), PR #30 `SocialCommand.kt` 추가됨
- **추천 스니펫**: `suit-social/src/main/kotlin/prd/minecraft/suit/social/SocialModels.kt` `GuildPermission`/`CanonicalUuidPair` (`L9-L34`, `L101-L120`) · `suit-social/src/main/kotlin/prd/minecraft/suit/social/SocialIffResolver.kt` `resolve` (`L24-L60`) | **Mermaid**: `flowchart TD` `SocialIffResolver` 우선순위 트리 · `erDiagram` `guilds`/`roles`/`members`/`diplomacy`/`mercenary`
- **감사 사례**: PR #3 `3174064`(`.agent/history/phases.md` — Java signed vs PG unsigned UUID 비교로 50% 실패) · `12-03` `C-10`(IFF 단위 테스트만 있고 호출자 0건) & `H-04`(이중 스파이 용병 `WAR` 미검사)
- **핵심 용어**: `IFF(피아식별)`, `비트마스크`, `정규화 쌍(Canonical Pair)`, `무할당(Zero-Allocation)`, `단일비행 병합`, `이중 소속 충돌(sawWar)`

#### `08-suit-zone-and-plasma-shield.md` · Ch.08 `:suit-zone` — 3D 보호구역, 플라즈마 방어막 & 20종 Mixin `[구현 완료]`
- **범위 / INV / ADR**: `:suit-zone` (`37 kt + 2 java`, 11,474L) · `zone V1~V2` · Mixin **20**(`suit-zone.mixins.json`) · `PROD` fail-closed · `INV-ZONE-001 ~ 005` · `ADR-014`, `ADR-016`
- **학습 목표**: ① 청크 해시 인덱스(`Long2ObjectMap`)로 O(1) 3D 구역 조회 ② 프로토스 플라즈마 방어막 5상태·`shield_epoch` CAS·Anti-Rugpull `WITHDRAW_ONLY` 임대 ③ 20종 Mixin 5대 공격 벡터와 Java Mixin 2종이 필요한 이유
- **Why → How**: 정적 보호구역은 "평시 안전 vs 전쟁 시 오프라인 약탈" 딜레마를 못 풀므로, 유료 배터리 충전 방어막·48h 지연 취약시간·선체 보존형 약탈·24h 임대 반출 유예로 균형을 잡습니다.
- **참조 원본**: `suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZoneModels.kt`, `suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZoneSnapshotCache.kt`, `suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZoneShieldEvaluator.kt`, `suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZoneShieldCombatEngine.kt`, `suit-zone/src/main/java/prd/minecraft/suit/zone/mixin/ZoneHopperMixin.java`, `suit-zone/src/main/resources/suit-zone.mixins.json`, `suit-zone/src/main/resources/db/migration/zone/V2__zone_shield_epoch_and_param_seed.sql` | **드리프트**: 구 스펙 19 Mixin→실제 **20**, `zone V3` 미존재(`ExternalRelationResolver("zone")`)
- **추천 스니펫**: `suit-zone/src/main/java/prd/minecraft/suit/zone/mixin/ZoneHopperMixin.java` (`L24-L55`) · `suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZoneModels.kt` `phaseAt` (`L205-L210`) | **Mermaid**: `stateDiagram-v2` 방어막 5상태 머신 · `flowchart LR` 20종 Mixin 5대 공격 벡터 분류
- **감사 사례**: `12-03` `C-07`(내부 용암·`/kill` 실드 자폭) & `C-08`(지연 체크포인트가 유료 충전 HP 덮어씀, +`12-05` `AUD-01`, `12-06` `#2`) · `12-03` `H-12`/`M-09`(후렴과 Y축 누락·`1.0E7` 지수 표기·오프핸드 TNT, +`12-05` `AUD-08`/`AUD-11`) · `M2` `ZoneHopperMixin.java`
- **핵심 용어**: `Duck Interface`, `청크 공간 인덱스`, `CAS(Compare-And-Swap)`, `Epoch & Watermark`, `Torn Read`, `Anti-Rugpull`, `Lock-in CQB`, `WITHDRAW_ONLY`

#### `09-suit-economy-bazaar.md` · Ch.09 `:suit-economy` — 바자 거래소, 3단계 정산 & 마켓메이커 `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-economy` (`18 kt`, 6,017L) · `economy V1~V2` · Mixin 0 · `INV-IDN-001~004`, `INV-CONS-001~006`, `INV-CNC-001~005`, `INV-INST-001~005`, `INV-MM-001` · `ADR-004`, `ADR-022`
- **학습 목표**: ① 지정가(Maker)↔즉시 체결(Taker)·36칸 사전 검사·keyset 배치 잠금 원리 ② 3단계 정산(`AVAILABLE→DELIVERING→DELIVERED`)과 지연 보관료 ③ `ColdStartMarketMaker`와 GUI v2(±5% 슬리피지 가드) 이해
- **Why → How**: DB 커밋과 게임 인벤토리 지급은 한 트랜잭션으로 묶이지 않으므로, 3단계 정산 토큰·멱등키 3분기 크래시 프로브·체결 시점 `Δt` 지연 보관료로 복사·증발·락 경합을 동시에 막습니다.
- **참조 원본**: `.agent/specs/feature_bazaar_consistency.md`, `.agent/specs/bazaar_storage_fee_and_p0_concurrency.md`, `.agent/plans/gui_redesign_plan.md`, `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt`, `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarOrderMatchingService.kt`, `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarSettlementService.kt`, `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/LazyStorageFeeCalculator.kt`, `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/ColdStartMarketMaker.kt`, `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/gui/BazaarMarketGui.kt` | **드리프트/미배선**: `floor`→`BigDecimal CEILING`, `initial_item_amount`, `/ops stale`, `ColdStartMarketMaker` 주기 스케줄러 미연결, 중앙은행·경매장 미구현
- **추천 스니펫**: `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/LazyStorageFeeCalculator.kt` `calculate` (`L36-L70`) · `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarSettlementService.kt` `reserveItemSettlement` (`L57-L95`) | **Mermaid**: `stateDiagram-v2` 3단계 정산 + Stale 수동 복구 · `sequenceDiagram` `instantBuy` 스레드/TX 왕복
- **감사 사례**: `12-03` `C-04`(+`09-06` `A-01~04`, 매도 크래시 증발/타임아웃 복사) · `12-03` `H-03`(배치 체결 keyset 커서) · `12-03` `M-08`(1개 쪼개팔기 보관료 0원) · `12-05` `AUD-04`+`12-06` `#9`(마켓메이커 예산 초과/정산 무한 누적) · PR #26 `f6eebec`
- **핵심 용어**: `에스크로`, `Maker / Taker`, `3단계 정산`, `Keyset 커서`, `지연 평가`, `슬리피지 / 스프레드`, `Stale DELIVERING`

#### `10-suit-storage-cargo-and-nbt.md` · Ch.10 `:suit-storage` — DB `Cargo` vs 설치형 NBT `Storage` (PR #29) `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-storage` (`6 kt + 1 java`, 2,431L) · `storage V1~V3` · Mixin **1**(`ShulkerBoxNestingGuardMixin.java`) · `INV-STR-001 ~ 003`, `INV-CNC-003 ~ 005` · `ADR-018`, `ADR-023`
- **학습 목표**: ① 모선 DB `Cargo`(영구 약탈 불가·공권력 제재 3단계) vs 설치형 NBT `Storage`(셜커식 휴대) 트레이드오프 ② `V2` FK 제거로 `40P01` 해결 & `V3` 행위자 멱등키 ③ NBT 폭탄 차단(`64 KiB`, 깊이 1, Mixin)과 `SingleBlockEditorLock`
- **Why → How**: 모든 상자를 DB에 넣으면 지연·비용이 크고, 모든 보관을 월드 NBT로 두면 모선 절대 보호가 깨지므로 2계층으로 분리해 각각의 강점만 취했습니다.
- **참조 원본**: `.agent/specs/expansion_systems_spec.md`, `suit-storage/src/main/kotlin/prd/minecraft/suit/storage/StorageService.kt`, `suit-storage/src/main/kotlin/prd/minecraft/suit/storage/NbtStorageBlock.kt`, `suit-storage/src/main/kotlin/prd/minecraft/suit/storage/ItemComponentStorageCodec.kt`, `suit-storage/src/main/java/prd/minecraft/suit/storage/mixin/ShulkerBoxNestingGuardMixin.java`, `suit-storage/src/main/resources/db/migration/storage/V2__drop_delivery_entry_fk.sql`, `suit-storage/src/main/resources/db/migration/storage/V3__scope_deposit_idempotency_by_actor.sql` | **드리프트/미배선**: 스펙의 `entry_id` FK·휴대 가방과 다름, DB `Cargo` 입출고 GUI 미노출(`/cargo` 조회 전용)
- **추천 스니펫**: `suit-storage/src/main/java/prd/minecraft/suit/storage/mixin/ShulkerBoxNestingGuardMixin.java` (`L1-L24`, 24줄) · `suit-storage/src/main/kotlin/prd/minecraft/suit/storage/NbtStorageBlock.kt` `sealAndClearOnce` (`L418-L427`) | **Mermaid**: `flowchart LR` DB `Cargo` vs NBT `Storage` 2계층 비교 · `sequenceDiagram` 파괴→`sealAndClearOnce` 봉인 드롭/스필
- **감사 사례**: `12-05` `AUD-05`(창고 인출 FK `40P01` 데드락) · `12-06` `#8`(전역 멱등키 타인 충돌) · PR #29 `c13600f` `29-C2`(호퍼로 셜커박스 중첩 우회)
- **핵심 용어**: `NBT / DataComponents`, `NBT 폭탄(청크 밴)`, `BlockEntity`, `토큰 결합 락`, `마커 인터페이스(SuitSguiBlockContainer)`, `오프-레벨 Codec`

#### `11-suit-vessel-core.md` · Ch.11 `:suit-vessel-core` — 공통 함선 코어와 워프 잔류 파동 `[구현 완료]`
- **범위 / INV / ADR**: `:suit-vessel-core` (`4 kt`, 660L) · `vessel V1` · Mixin 0 · `INV-VSL-001`, `INV-MOD-002 ~ 003` · `ADR-018`
- **학습 목표**: ① 모선·길드 함선·개인정의 공통 원장(`vessels`) 분리 이유 ② `isFinite()` + 포화 연산으로 좌표 오버플로 공짜 워프 차단 ③ 10분 잔류 파동(`vessel_warp_waves`)의 전술적 의미
- **Why → How**: 워프 도주가 완전 무적 탈출기가 되면 우주 추격전이 성립하지 않으므로 10분 TTL 잔류 파동을 남기고, 초대형 좌표·`NaN` 입력에 대비해 연료 공식을 `Long.MAX_VALUE`로 포화합니다.
- **참조 원본**: `.agent/specs/expansion_systems_spec.md`, `suit-vessel-core/src/main/kotlin/prd/minecraft/suit/vessel/VesselService.kt`, `suit-vessel-core/src/main/kotlin/prd/minecraft/suit/vessel/VesselCoreModule.kt`, `suit-vessel-core/src/main/kotlin/prd/minecraft/suit/vessel/VesselCommand.kt`, `suit-vessel-core/src/main/resources/db/migration/vessel/V1__create_vessels_and_warp_waves.sql` | **드리프트**: 물리 차원추진체 체력·격납고 포트 미구현, `IN_TRANSIT`은 CHECK에만 존재, `VesselCoreModule.kt:12` 구 KDoc
- **추천 스니펫**: `suit-vessel-core/src/main/kotlin/prd/minecraft/suit/vessel/VesselService.kt` `calculateWarpFuelCost` (`L32-L45`) | **Mermaid**: `sequenceDiagram` `executeWarp` (서킷 브레이커 → `users`→`vessels FOR UPDATE` → 쿨다운/연료 → 파동 INSERT)
- **감사 사례**: `12-05` `AUD-33`(포화 워프 비용/급유 계산 + 소유자 인가 + 비음수 쿨다운/TTL) · PR #25 `e6a25a6` `#5`(`OpsCircuitBreakerGate` 연동)
- **핵심 용어**: `포화 연산(Saturation)`, `NaN / Infinity`, `TTL(Time-To-Live)`, `부분 유니크 인덱스`, `가상 안전구역 브릿지`

#### `12-suit-mothership.md` · Ch.12 `:suit-mothership` — 모선 허브, 1인 1표 의회, 공공 국고 & 조선소 `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-mothership` (`6 kt`, 902L) · `mothership V1~V3` · Mixin 0 · `INV-MSH-001`, `INV-EVT-001`, `INV-AUTHZ-001`, `INV-CONS-001` · `ADR-018`, `ADR-021`
- **학습 목표**: ① 복합 PK `(proposal_id, voter_uuid)`로 길드 독점을 막는 1인 1표 의회와 정족수 ② `*InConnection(conn)` 외부 트랜잭션 전파로 국고↔이벤트 원자 결합 ③ `MothershipSafezone` 제곱거리·참조 캐시 최적화
- **Why → How**: 세금·몰수금을 어드민 주머니가 아닌 감사 가능한 공공 국고(`mothership_treasury_ledger`)에 모아 비인플레이션 시민 이벤트를 열고, 조선소는 비트마스크 SPI로 `:suit-social` 의존 없이 권한을 검증합니다.
- **참조 원본**: `.agent/specs/expansion_systems_spec.md`, `suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipService.kt`, `suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipTreasuryService.kt`, `suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipSafezone.kt`, `suit-mothership/src/main/resources/db/migration/mothership/V2__scope_shipyard_idempotency_to_buyer.sql`, `suit-mothership/src/main/resources/db/migration/mothership/V3__create_mothership_treasury_and_appointments.sql` | **드리프트/미배선**: 7종 중 **2종(`COUNCIL`/`SHIPYARD`)** 마운트, `V3` 안건 타입 컬럼 미사용, `/hub council` 안내 출력 수준
- **추천 스니펫**: `suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipSafezone.kt` `isInside` (`L27-L38`) · `suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipService.kt` `castVote` (`L84-L120`) | **Mermaid**: `stateDiagram-v2` 의회 안건 수명주기 · `flowchart LR` `MothershipTreasuryPort` 단일 TX 자금 흐름
- **감사 사례**: `12-05` `AUD-56`(안전구역 반경·좌표 2필드 비원자 갱신 → 단일 불변 `Pair` `@Volatile`) & `AUD-34`(조선소 전역 멱등키 탈취 → `V2` `(buyer_uuid, idempotency_key)`)
- **핵심 용어**: `복합 기본키`, `정족수(Quorum)`, `원장 감사 로그`, `트랜잭션 전파(*InConnection)`, `제곱거리 최적화`

#### `13-suit-guild-ships.md` · Ch.13 `:suit-guild-ships` — 길드 함선과 상호 동의 결투 `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-guild-ships` (`5 kt`, 869L) · `guild_ships V1~V2` · Mixin 0 · `PROD` fail-closed · `INV-ZONE-004`, `INV-SOC-001`, `INV-MOD-002 ~ 003` · `ADR-018`
- **학습 목표**: ① `ZoneDuelVerifier` SPI(`DENY_ALL` 기본값)로 순환 의존 없는 결투 인가 ② `lockGuildsCanonical` UUID 오름차순 락으로 상호 결투 데드락 회피 ③ `mutationEpoch` 캐시 역전 방지와 `GuildDisbandGuard` 우선순위(`0→100`)
- **Why → How**: 모듈이 빠지면 결투가 자동 차단(fail-closed)되어야 하고, 길드 해산 시 구역 `CASCADE`가 함선 가드보다 먼저 실행되면 `23503`이나 결투 증발이 생기므로 결정론적 훅 우선순위가 필수입니다.
- **참조 원본**: `suit-guild-ships/src/main/kotlin/prd/minecraft/suit/guildships/GuildShipsModule.kt`, `suit-guild-ships/src/main/kotlin/prd/minecraft/suit/guildships/GuildShipService.kt`, `suit-guild-ships/src/main/kotlin/prd/minecraft/suit/guildships/GuildShipDuelVerifier.kt`, `suit-guild-ships/src/main/resources/db/migration/guild_ships/V2__relax_duel_fks_for_disband.sql` | **드리프트/미배선**: "1길드 1함선"·공허 차원·판돈 에스크로 미구현, `acceptDuel`의 `IN_DUEL` 미전이
- **추천 스니펫**: `suit-guild-ships/src/main/kotlin/prd/minecraft/suit/guildships/GuildShipService.kt` `lockGuildsCanonical` (`L390-L408`) · `suit-guild-ships/src/main/kotlin/prd/minecraft/suit/guildships/GuildShipDuelVerifier.kt` `isMutualDuelAuthorized` (`L155-L161`) | **Mermaid**: `sequenceDiagram` A↔B 동시 결투 시 정규화 락 순서 · `stateDiagram-v2` 결투 계약 수명주기
- **감사 사례**: `12-06` `#4`(해산 가드 비결정적 순서 → `(priority, name)` 정렬 `guild-ships=0 → zone=100`) · `12-05` `AUD-07`(`users→guilds→zones` 잠금 DAG + RBAC + 만료 결투 정리) · `12-05` `AUD-19`(과거 결투 FK 해산 차단 → `V2` `ON DELETE CASCADE`)
- **핵심 용어**: `정규화 락 순서`, `Mutation Epoch`, `Hook Priority`, `DENY_ALL 폴백`, `ON DELETE CASCADE`

#### `14-suit-research.md` · Ch.14 `:suit-research` — 시즌 전역 연구와 EULA Pacing Cap `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-research` (`5 kt`, 957L) · `research V1` · Mixin 0 · `PROD` fail-closed · `INV-RES-001`, `INV-THR-001`, `INV-MOD-001 ~ 003` · `ADR-018`
- **학습 목표**: ① Mojang EULA를 지키는 전역 공용 기술 가속 + 영구 외형 코스메틱 구조 ② 이중 Pacing Cap(`30%` 비율 + `min_unlock_at` 시각)과 클램핑 ③ `receipt_id` 멱등성·소유권 바인딩과 단조 스냅샷 재조정
- **Why → How**: 개인 P2W 판매는 EULA 위반이자 게임 붕괴이고, 공용 후원도 상한이 없으면 고래 1인이 1일차에 시즌 기술을 다 열어버리므로 비율·시간 이중 제동 장치를 둡니다.
- **참조 원본**: `.agent/specs/expansion_systems_spec.md`, `suit-research/src/main/kotlin/prd/minecraft/suit/research/ResearchModels.kt`, `suit-research/src/main/kotlin/prd/minecraft/suit/research/ResearchService.kt`, `suit-research/src/main/kotlin/prd/minecraft/suit/research/ResearchSnapshotCache.kt`, `suit-research/src/main/resources/db/migration/research/V1__research_core.sql` | **드리프트/미배선**: 스펙 예시 `50%`→실제 **`0.30`**, **`ResearchGate` 외부 호출부 0건**, `TIME` 축적/`min_unlock_at` 스케줄러 미연결
- **추천 스니펫**: `suit-research/src/main/kotlin/prd/minecraft/suit/research/ResearchModels.kt` `maxDonationPoints`/`isEligibleToUnlock` (`L53-L68`) · `suit-research/src/main/kotlin/prd/minecraft/suit/research/ResearchSnapshotCache.kt` `drainRefresh` (`L120-L129`) | **Mermaid**: `flowchart TD` `applyDonationAcceleration` 이중 상한·영수증 검증 · `sequenceDiagram` `requestedVersion`/`loadedVersion` 역행 방지
- **감사 사례**: `12-05` `AUD-21`(`ResearchSnapshotCache` 단일비행 `Mutex` + 단조 버전 코얼레싱으로 캐시 역전 방지) · `AUD-22`(영수증 중복·타인 노드 탈취 & `NaN`/`Infinity` 차단 → `ON CONFLICT DO NOTHING RETURNING` + `isFinite()`) · `AUD-58`(`BigDecimal` 기부 한도 계산)
- **핵심 용어**: `단조 전이(Monotonic)`, `Pacing Cap`, `클램핑(Clamping)`, `영수증 소유권 바인딩`, `Dirty 재조정(Reconciliation)`

#### `15-suit-news-quest.md` · Ch.15 `:suit-news-quest` — 선에스크로 계약 퀘스트와 3대 캠페인 `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-news-quest` (`6 kt`, 1,315L) · `news_quest V1~V3` · Mixin 0 · `INV-QST-001`, `INV-EVT-001`, `INV-CONS-001`, `INV-CNC-002`, `INV-CNC-005` · `ADR-019`, `ADR-021`
- **학습 목표**: ① 100% 선에스크로 `CHECK`와 `FOR SHARE` vs `FOR UPDATE` 락 업그레이드 회피 ② 3대 캠페인(`GLOBAL_COOP`/`COMPETITIVE_RANKED`/`PHASED_CAMPAIGN`)과 2단계 동결 정산 ③ `BigInteger` 비례 배분과 자투리 100% 환불
- **Why → How**: 유저 발주 퀘스트의 먹튀와 순위 대회 어뷰징(`KILL` 서로 죽여주기)을 DB 제약으로 막고, `Long` 곱셈 오버플로 없이 `paid + refunded == escrowed` 1코인 보존을 증명합니다.
- **참조 원본**: `.agent/specs/expansion_systems_spec.md`, `suit-news-quest/src/main/kotlin/prd/minecraft/suit/newsquest/QuestContractService.kt`, `suit-news-quest/src/main/kotlin/prd/minecraft/suit/newsquest/QuestCampaignService.kt`, `suit-news-quest/src/main/kotlin/prd/minecraft/suit/newsquest/QuestVerificationEngine.kt`, `suit-news-quest/src/main/resources/db/migration/news_quest/V1__create_quest_contracts_and_claims.sql`, `suit-news-quest/src/main/resources/db/migration/news_quest/V3__add_campaign_quest_archetypes.sql` | **드리프트/미배선**: `FIXED_NPC`/`contract_id`(구 `SERVER_NPC`/`quest_id`), 언론/광고/수동승인 동결, `KILL`/`RESEARCH_CONTRIBUTION` 검증·Fabric 훅 미연결
- **추천 스니펫**: `suit-news-quest/src/main/kotlin/prd/minecraft/suit/newsquest/QuestVerificationEngine.kt` `parseCoordinateTarget` (`L24-L43`) · `suit-news-quest/src/main/kotlin/prd/minecraft/suit/newsquest/QuestContractService.kt` (`L215-L227`) | **Mermaid**: `flowchart TD` 3대 캠페인 아키타입 · `sequenceDiagram` `settleCampaign` Phase 0 동결→Phase 1 정규화 잠금
- **감사 사례**: `12-05` `AUD-06`(고정 NPC 튜토리얼 조기 만료 취소 → DB `NOW()` 검증) & PR #25 `e6a25a6` `#3`(`GLOBAL_COOP` 목표 미달 시 코인 증발 → 100% 환불)
- **핵심 용어**: `선에스크로`, `FOR SHARE(락 업그레이드)`, `Advisory Lock`, `BigInteger 비례 배분`, `2단계 동결 정산`, `어뷰징 방지 CHECK`

#### `16-suit-combat-ballistics-v2.md` · Ch.16 `:suit-combat` — SF 가상 탄도 물리 v2 (PR #28) `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-combat` (`10 kt + 2 java`, 5,492L) · `combat V1~V2` (탄약 11·무기 7·부착물 5) · Mixin **2**(`CombatBallisticIframeMixin.java`, `CombatWeaponInputMixin.java`) · `PROD` fail-closed · `INV-CMB-001 ~ 007` · `ADR-014`, `ADR-020`, `ADR-023`
- **학습 목표**: ① 0-엔티티 스웹트 선분 레이캐스트와 서브틱 RPM 누적기(`MAX_SHOTS_PER_TICK=4`) ② 3상태 경사장갑(`RICOCHET`/`BLUNT`/`PENETRATE`)·오버매치(`2.5x`)·4방향 ERA·HE/APHE 신관 ③ 150ms 핑 보정 링 버퍼 + 타깃 스코프 i-frame 해제 원리
- **Why → How**: 바닐라 화살/TNT는 20 TPS를 붕괴시키고 현실 총기는 EULA 리스크가 크므로, 가상 탄도·Polymer SF 아이템·상태 머신(스왑 캔슬 방지 2단계 재장전)으로 순수 서버사이드 총기 물리를 구현합니다.
- **참조 원본**: `.agent/specs/gun_physics_v2_spec.md`, `suit-combat/src/main/kotlin/prd/minecraft/suit/combat/VirtualProjectileEngine.kt`, `suit-combat/src/main/kotlin/prd/minecraft/suit/combat/WeaponStateMachine.kt`, `suit-combat/src/main/kotlin/prd/minecraft/suit/combat/LagCompensationBuffer.kt`, `suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatWorldRuntime.kt`, `suit-combat/src/main/java/prd/minecraft/suit/combat/mixin/CombatBallisticIframeMixin.java`, `suit-combat/src/main/resources/db/migration/combat/V2__combat_ballistics_v2.sql` | **드리프트/미배선**: `ClientboundPlayerRotationPacket`, `snake_case` NBT, `spinUpMs` 미구현, 5부착물 GUI 미구현, `ExosuitArmorProvider` ERA/STF 미연결
- **추천 스니펫**: `suit-combat/src/main/kotlin/prd/minecraft/suit/combat/VirtualProjectileEngine.kt` `evaluateArmorImpact` (`L229-L268`) · `suit-combat/src/main/java/prd/minecraft/suit/combat/mixin/CombatBallisticIframeMixin.java` (`L24-L64`) | **Mermaid**: `flowchart TD` 1틱 가상 탄도 판정 파이프라인 · `stateDiagram-v2` `WeaponStateMachine` 상태 전이
- **감사 사례**: `12-05` `AUD-27`(가시 인챈트 i-frame 누수 격리) · `12-05` `AUD-28`(`CombatResolutionPipeline` `[startPos, endPos]` 스웹트 실드 경계 교차 — `12-06` `#3` `shieldCutoffT` 재스케일링으로 정교화) · PR #28 `99626f7` `28-C4`(서브틱 `alpha` 원점 앞당김 벽 통과)
- **핵심 용어**: `스웹트 레이캐스트`, `무적 시간(i-frame)`, `서브틱 RPM 누적기`, `경사장갑 유효 두께`, `오버매치`, `폭발 반응장갑(ERA)`, `핑 보정 링 버퍼`

#### `17-suit-exosuit-carrier-and-flight.md` · Ch.17 `:suit-exosuit` (상) — 캐리어, 비행 물리, 암호화 키 & 설계도 `[구현 완료]`
- **범위 / INV / ADR**: `:suit-exosuit` 기반층 · `exosuit V1, V5` · Mixin 2(`ArmorSlotCipherMixin`, `EquippableSwapMixin`) · `INV-SPEC-IMMUTABLE`, `INV-CIPHER-KEY`, `INV-CNC-002 ~ 005` · `ADR-008`, `ADR-010`, `ADR-022`
- **학습 목표**: ① `CUSTOM_DATA["suit"]` 자기완결 캐리어와 빈티지 `baked_spec` 영구 박제 ② `rho(y)` 대기 밀도·지연 냉각(`advanceState`)·`0.70` 히스테리시스 ③ `CipherKeyItem` Rekey와 `SBP1:` vs `SLB1:` 이중 설계도 체계 비교
- **Why → How**: 미착용 슈트가 서버 RAM을 먹지 않게 NBT에 자기완결 박제하고, 패치로 기존 슈트가 변하지 않게 해 빈티지 경제를 만들며, 물리 암호키로 노획·복호화·Rekey 서사를 구현합니다.
- **참조 원본**: `.agent/specs/phase2_suit_mvp.md`, `.agent/specs/phase2_5_data_driven_and_cipher_spec.md`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitCarrierCodec.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ImpulseThrusterPhysics.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitCipherOperations.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitBlueprintCodec.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitLoadoutBlueprint.kt` | **드리프트**: 구 스펙 `ALLOW_DEATH`/`Suit.ioScope`/단일 `V3~V4`, 길드 복호화 전용 월드 블록 미구현(명령/코어 완료)
- **추천 스니펫**: `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ImpulseThrusterPhysics.kt` `atmosphericDensity`/`advanceState` (`L83-L124`, `L125-L163`) | **Mermaid**: `flowchart LR` NBT 캐리어 4영역 vs PG 원장 책임 분리 · `sequenceDiagram` 노획→복호화→Rekey 루프
- **감사 사례**: `12-03` `H-06`(암호화 인가 플래그 메모리 전용 → 재접속 초기화/우회) & `12-06` `#13`(캐리어 변환 시 `nanoState` 전파 누락 → 무료 1000/1000 충전)
- **핵심 용어**: `자기완결 캐리어`, `빈티지 스펙 박제(baked_spec)`, `지연 냉각`, `과열 히스테리시스`, `물리 암호키 / Rekey`, `CRC32 체크섬`

#### `18-suit-exosuit-armory-and-combat-hud.md` · Ch.18 `:suit-exosuit` (하) — 영구 무기고 (PR #29), GUI v2, 나노입자 & 영구파괴 `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-exosuit` 핵심(`54 kt` 총 20,043L) · `exosuit V2~V5` (부품 28종) · Mixin 3(`ServerGamePacketListenerCombatMixin`, `ExosuitDamageMitigationMixin`, `ServerPlayerDeathMixin`) · `INV-CORE-ONCE`, `INV-PART-CONSERVATION`, `INV-COMBAT-HUD-SAFE`, `INV-DEATH-LOOT-ONCE`, `INV-NANO-001` · `ADR-011`, `ADR-013`, `ADR-022`, `ADR-023`
- **학습 목표**: ① PR #29 `ArmoryStationBlockEntity` 1-Place 소유권과 `SingleBlockEditorLock` ② `exosuit V3` 상호 `DEFERRABLE` 복합 FK와 GUI v2 3화면(`activeSlots[0..7]`·소프트웨어 27칸·청사진 18칸) ③ 무변이 가상 핫바 & 확정 사망 1회 영구파괴 파이프라인
- **Why → How**: ESC로 닫아도 부품이 작업대에 남는 자연스러운 UX를 주면서 복제 버그를 0으로 만들려면 1-Place 소유권·`clearedVirtual*` 마커·명시적 취소 버튼 분리가 필요하며, 전투 HUD는 야생 아이템을 1틱도 건드리지 않아야 합니다.
- **참조 원본**: `.agent/specs/phase3_core_armory_and_parts_spec.md`, `.agent/plans/phase3a_redesign_plan.md`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitGuiApi.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryStationBlockEntity.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/WorkbenchEscrow.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/gui/SuitArmoryGui.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitCombatModeController.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitDeathListener.kt`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/mixin/ServerPlayerDeathMixin.kt` | **드리프트/미배선**: `SuitNanoparticleEngine` deploy/repair/dial/cartridge 미배선, `SuitDockService` 월드 아머스탠드 미배선, `REMOTE_PARTS_SUMMON` 연출 유예, `SuitDefenseMitigation.kt` 구 KDoc
- **추천 스니펫**: `suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitGuiApi.kt` `SingleBlockEditorLock` (`L66-L108`) · `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryStationBlockEntity.kt` `takeWorkspace`/`storeWorkspaceIfEmpty` (`L333-L369`) · `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/mixin/ServerPlayerDeathMixin.kt` (`L15-L22`) | **Mermaid**: `stateDiagram-v2` 1-Place 소유권 & 3화면 전환 · `sequenceDiagram` 확정 사망 1회 영구파괴
- **감사 사례**: PR #29 `c13600f` `29-C1`(재오픈 시 구 `onRemoved()`가 새 락 해제, +`12-03` `H-09`/`M-10`) · `12-05` `AUD-10`(사망 전리품 재시도 멱등키 `death-salvage:$suitUuid`)
- **핵심 용어**: `에스크로 상태 머신`, `1-Place 보존`, `상호 DEFERRABLE 복합 FK`, `무변이 가상 핫바`, `가상 슬롯 마커(clearedVirtual*)`

#### `19-suit-ops-control-plane.md` · Ch.19 `:suit-ops` — 라이브 운영 제어면과 이벤트 스케줄러 `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-ops` (`9 kt`, 2,026L) · `ops V1` (5테이블) · Mixin 0 · `PROD` fail-closed · `INV-OPS-001`, `INV-EVT-001`, `INV-CNC-005`, `INV-CONS-001` · `ADR-021`
- **학습 목표**: ① `SYSTEM`(운영진) vs `CIVIC`(모선 사법부) 2트랙 제재 격리 ② 6대 서킷 브레이커와 4도메인 Stale 통합 수동 복구 ③ 3계층 이벤트 재원 가드레일과 루프백 Prometheus 관측성
- **Why → How**: 시민 정치인이 현실 영구밴을 때리는 월권과 버그 악용 시 전체 서버 셧다운을 피하려면, DB `CHECK` 2트랙 분리·도메인별 차단기·일일 Faucet 캡(`250k`/`1M`)이 필요합니다.
- **참조 원본**: `.agent/specs/zanzibar_ops_events_discord_spec.md`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/OpsCoreSpi.kt`, `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsCircuitBreakerRegistry.kt`, `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsSanctionService.kt`, `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsStaleRecoveryService.kt`, `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsEventSchedulerService.kt`, `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/PrometheusMetricsExporter.kt` | **드리프트/미배선**: Vanish 패킷 은신 유예, TPS 메트릭 미노출, `/ops event`·`/ops ticket`·`sanction revoke/list` 미등록
- **추천 스니펫**: `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsCircuitBreakerRegistry.kt` (`L16-L35`, `L57-L88`) · `suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/OpsCoreSpi.kt` (`L13-L40`) | **Mermaid**: `stateDiagram-v2` 이벤트 7상태 머신 · `flowchart LR` 3계층 이벤트 재원 흐름
- **감사 사례**: PR #25 `e6a25a6` `#4` — *동시 `SYSTEM_FAUCET` 이벤트가 일일 100만 코인 한도를 동시 통과 → `pg_advisory_xact_lock` 직렬화로 해결*
- **핵심 용어**: `서킷 브레이커`, `제어면 vs 실행면`, `2트랙 사법 격리`, `루프백 바인딩(127.0.0.1)`, `시스템 Faucet 캡`

#### `20-suit-discord-outbox-bridge.md` · Ch.20 `:suit-discord` — 무의존 Java 25 Outbox & 이중 인증 `[구현 완료]` / `[일부 미배선]`
- **범위 / INV / ADR**: `:suit-discord` (`6 kt`, 1,014L) · `discord V1` (4테이블) · Mixin 0 · `failClosed = false` · `INV-DSC-001`, `INV-IDN-001`, `INV-AUTHZ-002`, `INV-THR-001` · `ADR-021`
- **학습 목표**: ① JDA/Netty 대신 Java 25 표준 `HttpClient`를 택한 이유 ② `Transactional Outbox` + `SKIP LOCKED` + `429 Retry-After` / `DEAD_LETTER` ③ Discord 역할을 믿지 않는 `MC UUID + Zookie` 이중 인증과 메타게이밍 차단
- **Why → How**: 거대 봇 라이브러리는 의존성 충돌을 부르고, 실시간 채팅/접속자 미러링은 오프라인 습격 레이더로 악용되며, 외부 API 장애는 Outbox 큐가 있어야 서버 틱과 알림을 모두 지킵니다.
- **참조 원본**: `.agent/specs/zanzibar_ops_events_discord_spec.md`, `.agent/specs/infra_fabric_optimization.md`, `suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordHttpClient.kt`, `suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordOutboxWorker.kt`, `suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordAccountLinkService.kt`, `suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordOpsCommandDispatcher.kt`, `tools/suit-studio/server.py` | **드리프트/미배선**: Gateway v10 WebSocket 미구현(REST v10만 완료), 역할 자동 동기화 리스너 미배선, 무인자 `/discord` 미등록
- **추천 스니펫**: `suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordOutboxWorker.kt` `drainBatch` (`L66-L103`) · `suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordOpsCommandDispatcher.kt` (`L48-L86`) | **Mermaid**: `stateDiagram-v2` `discord_outbox` 상태 머신 · `sequenceDiagram` 8자리 OTP 연동 & `/suitops` 이중 검증
- **감사 사례**: PR #25 `e6a25a6` `#2`/`#7`(구 스냅샷 오인가 → `checkFresh(minZookie)` & 알림당 `HttpClient` 누수) · 참고 `12-06` `#10`(Suit Studio 60 MiB ZIP 폭탄 `137.5→0.33 MiB` 스트리밍)
- **핵심 용어**: `Transactional Outbox`, `SKIP LOCKED`, `Dead Letter Queue`, `429 Retry-After`, `지수 백오프`, `이중 인증 / 메타게이밍`

#### `21-testing-gametest-and-dr.md` · Ch.21 불변조건, 동시성 테스트, GameTest & WAL/PITR DR `[구현 완료]`
- **범위 / INV / ADR**: `:suit-integration-tests` (`21 test + 1 gametest`) · `.github/workflows/ci.yml` · `ops/` · 전 `INV-*` 60개 · `ADR-005`, `ADR-007`
- **학습 목표**: ① *Skip = 미검증* 원칙, `SUIT_TEST_DB_*` 격리, 14개 동시성 스위트 & 벤치마크 게이트 ② Headless GameTest와 `MixinEnvironment.audit()` 29종 바이트코드 감사 ③ 이중 저장소(PG + MC 월드) 6단계 WAL/PITR 백업·복구 순서
- **Why → How**: 단위 테스트만 통과해도 Mixin 충돌·동시성 레이스·백업 시점 역전(`T1 < T0`)으로 실서버가 무너지므로, CI 자동 게이트와 자급자족 WAL 번들로 증명합니다.
- **참조 원본**: `.agent/testing.md`, `.agent/git/workflow.md`, `.github/workflows/ci.yml`, `ops/docker-compose.prod.yml`, `ops/scripts/backup-dual-store.sh`, `ops/DR_RUNBOOK.md`, `suit-integration-tests/src/test/kotlin/prd/minecraft/suit/IsolatedPostgresSchema.kt`, `suit-integration-tests/src/test/kotlin/prd/minecraft/suit/ModularJarArchitectureIntegrationTest.kt`, `suit-integration-tests/src/test/kotlin/prd/minecraft/suit/EngineMicroBenchmarkTest.kt`, `suit-integration-tests/src/gametest/kotlin/prd/minecraft/suit/gametest/SuitMixinRegressionGameTest.kt` | **드리프트**: `ci.yml:74`/`DR_RUNBOOK.md` 구 `12 JAR`·`6 fail-closed` 라벨, 테스트 메서드명 `auditAll27MixinsAnd12Modules`
- **추천 스니펫**: `suit-integration-tests/src/test/kotlin/prd/minecraft/suit/IsolatedPostgresSchema.kt` (`L14-L52`) · `ops/scripts/backup-dual-store.sh` (6단계 요약 발췌) | **Mermaid**: `flowchart LR` CI 파이프라인 게이트 · `sequenceDiagram` 6단계 이중 저장소 `T0 → T1` PITR 백업
- **감사 사례**: `12-05` `AUD-02`/`AUD-03` + `12-06` `#1` — *월드 선백업으로 PITR 역전(`T1 < T0`) & `test ! -f`로 크래시 후 WAL 아카이빙 영구 정지 → `pg_basebackup(T0)→save-off/restore_point(T1)→.tmp && mv -f`*
- **핵심 용어**: `Skip = 미검증`, `스키마 격리`, `GameTest / Mixin audit`, `WAL(Write-Ahead Log)`, `PITR(시점 복구)`, `LSN / Restore Point`

#### `22-future-industry-and-design-language.md` · Ch.22 차기 확정 스펙: 공장(`:suit-industry`) & 디자인 언어 `[설계 확정]` / `[설계 대기]`
- **범위 / INV / ADR**: 예정 `:suit-industry` (`V1` 7테이블, 제안 `INV-IND-001~005`) · UI/UX/모선 표준 · 비대칭 오리진(`[설계 대기]`) · `ADR-023`
- **학습 목표**: ① 20 TPS를 지키는 지연 연산 공장·전환 효율 곡선(사다리꼴 닫힌 식 적분)·가상 링크 ② 7색 시맨틱 토큰·ActionBar 단일 중재기·MC `26.3` `/posteffect` 6종 ③ 방사형 모선 2중 동선과 비대칭 오리진 방향성
- **Why → How**: 대규모 호퍼·레드스톤 팜 대신 1×1 Polymer 설비와 닫힌 식 적분으로 생산 경제를 돌리고, 위키 없이 정착하는 생활형 SF UI로 진입장벽을 낮춥니다.
- **참조 원본**: `.agent/specs/factory_logic_spec.md`, `.agent/specs/design_language_spec.md`, `.agent/specs/suit_and_weapon_design_v1.1.md`, `suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitGuiApi.kt`, `resourcepack/pack.mcmeta` | **드리프트/미배선**: 상단 구 링크명(`*_spec.md`), `Storage`는 PR #29 선구현, `SuitTelemetryApi` 호출부 0건, `v1.1` 누더기 리그·에어로졸 미구현
- **추천 스니펫**: `suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitGuiApi.kt` `SuitTelemetryApi` (`L115-L132`, 스펙 vs 미배선 코드 비교 대조) | **Mermaid**: `xychart-beta` 전환 효율 곡선(`E_start → E_min → 1.0`, 신규 `0.45`) · `flowchart TD` 방사형 모선 2중 동선 & `HudChannelPriority`
- **감사 사례**: `ADR-023` 설계 방어 — *레시피 전환 패널티를 철거 후 재설치로 회피하는 악용을 신규 설치도 `0.45` 워밍업 시작으로 선제 차단*
- **핵심 용어**: `닫힌 식 적분`, `전환 효율 곡선`, `가상 링크`, `시맨틱 색상 토큰`, `후처리 셰이더(/posteffect)`, `점진적 공개`

#### `23-future-phase4-and-launch-roadmap.md` · Ch.23 Phase 4 동결 비전 & 전역 후 3단계 런칭 `[향후 계획]`
- **범위 / INV / ADR**: 예정 `:suit-robotics`, `:suit-planets`, `:suit-construction` + Hermes LLM + 3D 리소스팩 + 멀티서버 · 최종 **18 JAR** · `ADR-019`, `ADR-020`
- **학습 목표**: ① 6대 Phase 4 동결 축(IK 스파이더·하우스 파티·외부 행성·틱 분할 시공·Hermes LLM·Velocity/`CacheInvalidationBus`) 이해 ② 전역 전 동결(`ADR-020`)의 매몰 비용 절감 근거 ③ 전역 후 3단계 Vertical Slice 런칭 계획 파악
- **Why → How**: 실클라이언트·실유저 없이 아트/체감/분산 인프라를 미리 만들면 매몰 비용이 폭증하므로, SPI 계약만 잠그고 결정적 백엔드부터 완결했습니다.
- **참조 원본**: `.agent/plans/roadmap.md`, `.agent/specs/expansion_systems_spec.md`, `.agent/specs/masterplan_v3.md`, `.agent/memory/decisions.md`, `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitModule.kt` | **드리프트**: `masterplan_v3.md` "16 JAR" → 실제 최종 **18 JAR**(현 14 + 예정 4)
- **추천 스니펫**: `suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitModule.kt` (`L81-L100`, `CapabilityRegistry` 선택 모듈 SPI 패턴) | **Mermaid**: `flowchart LR` 0-엔티티 격납고→궤도 투하→3단계 IK LOD · `flowchart TD` 전역 후 3단계 런칭 지도
- **감사 사례**: `ADR-020` 전략 회고 — *MC `26.3` 동결 + Bedrock 미지원(Polymer 제약) 명시로 포팅 반복과 아트 매몰 비용 제거*
- **핵심 용어**: `역기구학(IK)`, `LOD(3단계)`, `0-엔티티 가상 격납고`, `틱 분할(Tick-Sliced)`, `캐시 무효화 버스`

#### `appendix-a-glossary.md` · 부록 A: 통합 용어집 `[레퍼런스]`
- **구성 / 원본**: §7 시드 사전(76개) + Wave 1~4 집필 중 추가된 전 장 각주를 가나다/ABC 순 통합. 항목당 `용어(한/영) · 한 줄 비유 · 정확한 기술 정의 · 최초 도입 장 링크 · 영문 앵커(#slug)`. **Wave 5 단일 소유자(`w5-gloss`)**가 병합해 중복·번역 불일치 0건 보장.

#### `appendix-b-invariants.md` · 부록 B: 60개 불변조건(`INV-*`) 쉬운 해설 `[레퍼런스]`
- **구성 / 원본**: `.agent/invariants.md` 60개 고유 ID(숫자형 54 + Exosuit 명명형 6, `60/60 VERIFIED`) 전수를 초보자 언어로 1줄 번역 + 강제 위치(SQL/코드/테스트) + 본문 장별 역색인표 제공.

#### `appendix-c-adr-timeline.md` · 부록 C: `ADR-001 ~ ADR-023` 결정 연대기 `[레퍼런스]`
- **구성 / 원본**: `.agent/memory/decisions.md` + `.agent/history/decisions_archive.md` + `.agent/history/phases.md`. `ADR-001~023` 23건의 맥락·대안·트레이드오프·개정 이력을 타임라인(`1→5→8→10→12→14→18 JAR` Mermaid `flowchart LR`)과 함께 정리.

#### `appendix-d-common-patterns.md` · 부록 D: 모듈을 관통하는 5대 설계 패턴 `[레퍼런스]`
- **구성 / 원본**: 전 모듈 공통 코드에서 추출한 5대 패턴 — ① 3단계 정산(`bazaar_settlements`·`suits`·`armory_deliveries`·`storage_deliveries`) ② 행위자 스코핑 멱등키(`storage V3`·`mothership V2`·`news_quest V2`·`economy V2`) ③ 무잠금 스냅샷 + 단조 버전 코얼레싱 ④ 무의존 SPI 결합(`ZoneDuelVerifier`·`ResearchGate`·`MothershipTreasuryPort`·`OpsCircuitBreakerGate`·`SuitSguiBlockContainer`) ⑤ 전역 락 DAG & 정규화 잠금.

---

## §5. 문체 · 하이브리드 3중 용어/각주 · 코드/다이어그램/수식 스타일 가이드

1. **문체(`합니다체`) & 서술 순서**
   - 모든 본문·콜아웃·퀴즈 해설은 친절하고 단정한 `합니다체`(`~입니다`, `~합니다`)로 씁니다.
   - 매 절은 **“게임 문제/기획 의도(Why) → 일상 비유 → 설계 선택 & 트레이드오프(How) → 핵심 코드/SQL 확인”** 순서를 지킵니다.
   - 추상적 미사여구(“혁신적인”, “강력한”) 대신 **수치·제약·실패 시나리오**로 씁니다(예: “50ms 안에 끝나야 합니다”).
2. **한/영 용어 병기**
   - 첫 등장 시 `한국어(영문 약어, Full English)` 또는 `한국어(English)`로 병기하고, 이후 같은 장에서는 짧은 형태를 일관되게 씁니다.
   - 예: `단일 진실 원천(SSOT, Single Source of Truth)` → 이후 `SSOT`.
3. **하이브리드 3중 용어 풀이 & 각주 규칙**
   - **1층 (본문 인라인)**: 용어가 처음 나올 때 문장 흐름을 끊지 않는 1구절 비유/괄호 설명 + GFM 각주 번호(`[^chXX-slug]`).
   - **2층 (장 하단 각주)**: 1~2문장의 정확한 기술 정의 + 통합 용어집 앵커 링크 `[→ 용어집](appendix-a-glossary.md#slug)`.
   - **3층 (통합 용어집 & 재등장 리마인드)**: 모든 각주는 `appendix-a-glossary.md`에 동일한 정의로 수록합니다. **3장 이상 공백 후 재등장**하는 핵심 용어는 단독 장 열람 독자를 위해 짧은 1줄 리마인드 각주(예: `[^ch16-ssot]: Ch.03에서 배운 단일 진실 원천(PostgreSQL). [→ 용어집](appendix-a-glossary.md#ssot)`)를 답니다.
   - **충돌 방지 각주 ID 규칙**: 반드시 장 접두사를 붙입니다 — `[^pref-<slug>]`, `[^ch01-<slug>]`..`[^ch23-<slug>]`, `[^app-a-<slug>]`..`[^app-d-<slug>]` (향후 전 장 단일 파일/Pandoc 병합 시 ID 충돌 0건).
4. **코드 인용 규칙**
   - 스니펫 1개는 **40줄 이하**로 자르고, 생략 구간은 `// ...`로 명시합니다.
   - 코드 블록 직전 또는 직후에 `docs/book/*.md` 기준 **상대 경로 링크**를 반드시 적습니다(예: `[LazyStorageFeeCalculator.kt](../../suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/LazyStorageFeeCalculator.kt#L36-L70)`).
   - 초보자가 막히는 핵심 2~4줄에만 짧은 한국어 인라인 주석을 덧붙입니다. 실제 코드를 임의로 각색·의사코드화할 때는 블록 첫 줄에 `// 개념 요약 (원본: ...)`을 명시합니다.
5. **Mermaid 다이어그램 안전 규칙**
   - 지원 타입만 사용: `flowchart`, `sequenceDiagram`, `stateDiagram-v2`, `erDiagram`, `classDiagram`, `xychart-beta`.
   - 괄호 `()`, 대괄호 `[]`, 콜론 `:`, 화살표, 공백 특수문자가 포함된 노드 라벨은 **반드시 큰따옴표**로 감쌉니다(예: `A["유효 두께 (T_eff)"]`). HTML 태그(`<br>`) 금지.
6. **GFM / KaTeX 수식 안전 규칙**
   - 다항 수식·분수·적분만 `$...$` 또는 `$$...$$`로 씁니다(예: `$T_{\text{eff}} = T_{\text{base}} / \max(\cos\theta, 0.25)$`).
   - 단순 비교·단위·변수명은 유니코드와 백틱으로 씁니다(예: `` `y >= 256` ``, `20 TPS`, `≥ 25%`).
   - 일반 산문에서 리터럴 달러 기호가 필요하면 `\$`로 이스케이프하고, 셸 변수(`${SUIT_METRICS_PORT}`)는 반드시 백틱 안에 씁니다.

---

## §6. 표준 챕터 마크다운 템플릿 (Copy-Paste Ready)

아래 4-백틱 블록을 새 챕터 파일(`docs/book/XX-title.md`)에 그대로 복사해 사용합니다. 4종 학습 장치(① 학습 목표·선수 지식 + 핵심 요약, ② Mermaid, ③ `> [!WARNING]` 실전 버그·감사 사례, ④ `<details>` 미니 퀴즈)와 하이브리드 3중 각주가 모두 포함되어 있습니다.

````markdown
# Ch.XX `<모듈명>` — 장 제목 `[구현 완료]`

> **대상 모듈**: `:suit-xxx` · **Flyway**: `xxx V1~V2` · **Mixin**: `없음` · **관련 INV**: `INV-XXX-001` · **ADR**: `ADR-0XX`
> **기준 커밋**: `develop` @ `3400638` · **권장 읽기 시간**: 약 15분

## 학습 목표 및 선수 지식
- **선수 지식**: [Ch.03 PostgreSQL SSOT와 동시성 입문](03-postgres-ssot-and-concurrency.md)
- **이 장을 읽고 나면**: ① 왜 이 게임 규칙이 필요한지(Why) 설명 ② 핵심 흐름·상태 전이(How)를 DB·락 순서로 추적 ③ 실제 감사 장애와 방어 코드 설명

## 1. 왜 이런 설계가 필요한가요? (기획 Why)
중고거래 안전결제 보관함처럼, 거래가 끝나기 전까지 코인과 아이템을 DB가 먼저 잠가 두는 **에스크로(Escrow)**[^ch09-escrow] 구조를 씁니다.

## 2. 어떻게 동작하나요? (아키텍처 & 상태 전이)
```mermaid
flowchart LR
    A["요청 검증 (서버 스레드)"] --> B["DB 트랜잭션 (ioScope)"]
    B --> C["결과 반영 (세션 재검증)"]
```

## 3. 핵심 코드 들여다보기
원본: [LazyStorageFeeCalculator.kt](../../suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/LazyStorageFeeCalculator.kt#L36-L70)

```kotlin
// 핵심 10~40줄 발췌 + 초보자용 한국어 주석
```

> [!WARNING]
> **실전 버그 · 감사 사례 (`12-03` `M-08`) — 1개씩 쪼개 팔면 보관료 0원**
> - **현상**: 소량 거래 시 수수료가 `0.99 → 0`으로 사라졌습니다.
> - **원인**: `Double` 부동소수점과 `floor()` 버림 연산을 사용했습니다.
> - **교훈**: 돈·수수료 계산에는 반드시 `BigDecimal`과 `RoundingMode.CEILING`을 사용합니다.

## 4. `[일부 미배선]` 및 스펙과의 차이
- 구현 완료 엔진과 아직 연결되지 않은 월드/UI 훅을 2~3줄로 투명하게 적습니다.

## 핵심 요약
- **Why**: 핵심 기획 의도 1줄 · **How**: DB/스레드 경계 1줄 · **불변조건**: 대표 `INV-*` 1줄

## 확인 질문 (미니 퀴즈)
<details>
<summary>Q1. 보관료 계산에 <code>floor()</code> 대신 <code>RoundingMode.CEILING</code>을 쓰는 이유는 무엇인가요?</summary>

주문을 1개 단위로 쪼개어 소수점 이하 수수료를 `0`원으로 만드는 반올림 우회 악용(`12-03` `M-08`)을 막기 위해서입니다.
</details>

<details>
<summary>Q2. (두 번째 질문 제목)</summary>

정답과 2~3줄 해설을 적습니다.
</details>

---

[^ch09-escrow]: 거래 체결·취소가 확정될 때까지 매수 코인이나 매도 아이템을 제3자(PostgreSQL 원장)가 선차감·격리 보관하는 메커니즘입니다. [→ 용어집](appendix-a-glossary.md#escrow)
````

**하이브리드 3중 각주 실동작 미리보기**: Suit는 여러 메모지 중 유일한 법정 원본 장부 격인 **단일 진실 원천(SSOT, Single Source of Truth)**[^plan-ssot]을 PostgreSQL에 두고, 거래 전 자산을 안전결제 보관함에 격리하는 **에스크로(Escrow)**[^plan-escrow]로 자산 보존을 보장합니다. *(실제 각주 정의는 이 문서 맨 아래에서 확인하실 수 있습니다.)*

---

## §7. 초기 핵심 용어 시드 사전 (76개, 7개 카테고리)

다수 워커가 같은 용어를 서로 다르게 번역·비유하지 않도록 `appendix-a-glossary.md`의 초기 시드로 고정합니다.

| 분류 | 용어 (한/영) | 한 줄 비유 | 최초 도입 | 각주 ID |
|---|---|---|---|---|
| 세계관·경제 | 단일 진실 원천 (SSOT, Single Source of Truth) | 여러 메모지 중 유일한 법정 원본 장부 | Ch.03 | `[^ch03-ssot]` |
| 세계관·경제 | 불변조건 (Invariant, `INV-*`) | 어떤 상황에서도 깨지면 안 되는 금고 봉인 규칙 | 서문 | `[^pref-invariant]` |
| 세계관·경제 | 아키텍처 결정 기록 (ADR) | “왜 이 길을 택했는가”를 남긴 설계 일지 | 서문 | `[^pref-adr]` |
| 세계관·경제 | Faucet / Sink (수도꼭지 / 배수구) | 욕조 물 높이를 맞추는 화폐 발행과 회수 경로 | Ch.01 | `[^ch01-faucet-sink]` |
| 세계관·경제 | 영구 파괴 (Permadeath) | 사고 시 폐차되는 1회용 경주용 엔진 | Ch.01 | `[^ch01-permadeath]` |
| 세계관·경제 | 소프트 시즌 (Soft Season) | 집 뼈대와 앨범만 남기고 살림을 새로 꾸리는 이사 | Ch.01 | `[^ch01-soft-season]` |
| 세계관·경제 | 약탈 3계층 (Loot Boundary Tiers) | 길바닥 → 담장 기지 → 은행 금고 3단계 보호 | Ch.01 | `[^ch01-loot-tiers]` |
| 세계관·경제 | 권력 분리 (Guild vs Council) | 회사(길드) 직급과 시민 1인 1표(의회)의 분리 | Ch.01 | `[^ch01-power-sep]` |
| 세계관·경제 | 에스크로 (Escrow) | 중고거래 안전결제 보관함 | Ch.09 | `[^ch09-escrow]` |
| 세계관·경제 | Maker / Taker | 매대에 진열한 상인(Maker) vs 바로 집어 사는 손님(Taker) | Ch.09 | `[^ch09-maker-taker]` |
| MC·Fabric | 20 TPS / 틱 (Tick, 50ms) | 1초에 20장 찍는 플립북 애니메이션의 1장 | Ch.02 | `[^ch02-tps]` |
| MC·Fabric | 서버 스레드 (`server.execute`) | 월드·인벤토리 장부를 혼자 만지는 유일한 창구 직원 | Ch.02 | `[^ch02-server-thread]` |
| MC·Fabric | 코루틴 / `Dispatchers.IO` (`ioScope`) | 무거운 택배 조회를 대신 뛰어주는 뒤쪽 심부름꾼 | Ch.02 | `[^ch02-ioscope]` |
| MC·Fabric | Fabric Loader | 마인크래프트에 독립 모듈을 끼워 넣는 경량 플러그인 틀 | Ch.02 | `[^ch02-fabric]` |
| MC·Fabric | Sponge Mixin | 원본 파일 수정 없이 실행 직전 메서드 입구에 세우는 검문소 | Ch.02 | `[^ch02-mixin]` |
| MC·Fabric | 서버사이드 투영 (Polymer / sgui) | 클라이언트 모드 없이 방송국 자막처럼 화면을 합성하는 기술 | Ch.02 | `[^ch02-polymer]` |
| MC·Fabric | DAG / 위상 정렬 (Kahn's Algorithm) | 순환 화살표 없는 레고 조립 설명서 순서 맞추기 | Ch.04 | `[^ch04-dag]` |
| MC·Fabric | Jar-in-Jar (JiJ) | 공구함(`suit-core`) 안에 공용 드라이버 13개를 담아 배포 | Ch.04 | `[^ch04-jij]` |
| MC·Fabric | 패키지 분할 (Split Package) | 두 택배 상자에 같은 우편번호 라벨을 붙여 생기는 충돌 | Ch.04 | `[^ch04-split-pkg]` |
| MC·Fabric | SPI (`CapabilityRegistry`) | 서로를 몰라도 꽂으면 동작하는 표준 콘센트 규격 | Ch.04 | `[^ch04-spi]` |
| MC·Fabric | Fail-Closed (실패 시 닫힘) | 정전 시 금고 문이 자동으로 잠기는 안전 정책 | Ch.04 | `[^ch04-fail-closed]` |
| MC·Fabric | 종료 드레인 (`managedBlock`) | 셔터 내리기 전 줄 선 손님 계산을 끝까지 마치는 절차 | Ch.04 | `[^ch04-drain]` |
| PG·동시성 | ACID 트랜잭션 | 서류 묶음 전체에 한꺼번에 도장을 찍거나 전부 취소 | Ch.03 | `[^ch03-acid]` |
| PG·동시성 | 행 잠금 (`SELECT ... FOR UPDATE`) | 같은 줄을 동시에 고치지 못하게 거는 화장실 문고리 | Ch.03 | `[^ch03-for-update]` |
| PG·동시성 | `FOR NO KEY UPDATE` | 잔고 칸은 잠그되 계좌번호(PK) 참조 확인은 허용 | Ch.03 | `[^ch03-for-no-key]` |
| PG·동시성 | `FOR SHARE` / 락 업그레이드 | 둘이 함께 책을 보다가 동시에 연필로 고치려다 교착 | Ch.15 | `[^ch15-for-share]` |
| PG·동시성 | `FOR UPDATE SKIP LOCKED` | 컨베이어 벨트에서 남이 집은 상자는 건너뛰고 집기 | Ch.20 | `[^ch20-skip-locked]` |
| PG·동시성 | 데드락 (`40P01`) | 두 사람이 서로 상대가 쥔 열쇠만 기다리며 멈춘 상태 | Ch.03 | `[^ch03-deadlock]` |
| PG·동시성 | 정규화 락 순서 / 전역 락 DAG | 항상 나이순(UUID 오름차순)으로 일방통행 잠그기 | Ch.03 | `[^ch03-lock-dag]` |
| PG·동시성 | 멱등키 (Idempotency Key) | 중복 송금을 막는 이체 요청서 고유 일련번호 | Ch.03 | `[^ch03-idempotency]` |
| PG·동시성 | Flyway 마이그레이션 | DB 설계도 변경을 번호(`V1, V2...`)대로 기록·적용 | Ch.03 | `[^ch03-flyway]` |
| PG·동시성 | 3단계 정산 (`AVAILABLE→DELIVERING→DELIVERED`) | 택배함 예약 번호표 → 수령 → 완료 서명 | Ch.09 | `[^ch09-three-phase]` |
| PG·동시성 | Keyset 커서 | 페이지 번호 대신 `(가격, 시각, ID)` 책갈피로 다음 장 열기 | Ch.09 | `[^ch09-keyset]` |
| PG·동시성 | 부분 유니크 인덱스 | “퇴사자는 중복 가능, 현역은 1명만” 조건부 유일 제약 | Ch.11 | `[^ch11-partial-idx]` |
| PG·동시성 | Advisory Lock (`pg_advisory_xact_lock`) | 잠글 행이 없을 때 DB에 거는 임시 번호표 자물쇠 | Ch.15 | `[^ch15-advisory-lock]` |
| PG·동시성 | WAL (Write-Ahead Log) | 본 장부를 고치기 전 반드시 먼저 적는 블랙박스 일지 | Ch.21 | `[^ch21-wal]` |
| PG·동시성 | PITR (시점 복구) | 백업 + WAL 일지를 재생해 사고 1초 전으로 되감기 | Ch.21 | `[^ch21-pitr]` |
| 권한·운영 | 무잠금 스냅샷 (`AtomicReference`) | 칠판을 지우며 쓰지 않고 새 칠판으로 통째 교체 | Ch.04 | `[^ch04-snapshot]` |
| 권한·운영 | ReBAC (관계 기반 접근 제어) | 직급표 대신 “누가 어느 방 열쇠를 쥐었나” 관계망 판정 | Ch.05 | `[^ch05-rebac]` |
| 권한·운영 | 관계 튜플 (`object#relation@subject`) | `문서A#편집자@철수` 한 줄짜리 관계 문장 | Ch.05 | `[^ch05-tuple]` |
| 권한·운영 | `Exclusion` (차집합, but-not) | VIP라도 블랙리스트면 입장을 막는 제외 연산 | Ch.05 | `[^ch05-exclusion]` |
| 권한·운영 | `Zookie` & *New Enemy* 문제 | 쫓겨난 직원이 옛 명부로 통과하는 걸 막는 명부 버전 번호 | Ch.05 | `[^ch05-zookie]` |
| 권한·운영 | `ExternalRelationResolver` | 장부를 복사하지 않고 담당 부서에 실시간 전화 확인 | Ch.05 | `[^ch05-ext-resolver]` |
| 권한·운영 | Brigadier & 명령 섀도잉 | 거대 우산(`greedyString`)이 세부 명령을 가리는 현상 | Ch.06 | `[^ch06-brigadier]` |
| 권한·운영 | 2단계 확인 토큰 & TOCTOU 재인가 | 15초 OTP 발급 후 게이트 통과 직전 권한 재검사 | Ch.06 | `[^ch06-toctou]` |
| 권한·운영 | IFF (피아식별) & `sawWar` | 전투기 레이더 아군 판정 + 전쟁 중 이중 스파이 차단 | Ch.07 | `[^ch07-iff]` |
| 권한·운영 | 비트마스크 (Bitmask) | 8~64개 전등 스위치를 정수 1개에 압축 저장 | Ch.07 | `[^ch07-bitmask]` |
| 권한·운영 | 정규화 쌍 (`CanonicalUuidPair`) | `(A,B)`와 `(B,A)`를 unsigned 오름차순 1줄로 통일 | Ch.07 | `[^ch07-canonical-pair]` |
| 권한·운영 | 서킷 브레이커 (`OpsCircuitBreakerGate`) | 집 전체 정전 대신 누전된 주방 차단기만 내리기 | Ch.19 | `[^ch19-circuit-breaker]` |
| 권한·운영 | Transactional Outbox & `DEAD_LETTER` | 책상 위 보낼 편지함(DB) + 주소 불명 반송 서랍 | Ch.20 | `[^ch20-outbox]` |
| 구역·함선 | Duck Interface | 바닐라 화살에 “발사 좌표 명찰”을 달아주는 인터페이스 | Ch.08 | `[^ch08-duck]` |
| 구역·함선 | 청크 공간 인덱스 (`Long2ObjectMap`) | 전국 지도 대신 “강남구 3번 격자” 서랍만 열기 | Ch.08 | `[^ch08-chunk-idx]` |
| 구역·함선 | CAS / Epoch & Watermark | “내가 본 HP 그대로면 교체” + 충전 세대 번호·누적 계기판 | Ch.08 | `[^ch08-cas-epoch]` |
| 구역·함선 | `Torn Read` (찢긴 읽기) | HP는 새 값인데 MaxHP는 옛 값으로 반쪽만 읽힘 | Ch.08 | `[^ch08-torn-read]` |
| 구역·함선 | Anti-Rugpull & `WITHDRAW_ONLY` | 계약 해지 후 세입자 짐 뺄 24시간 반출 전용 보호 | Ch.08 | `[^ch08-anti-rugpull]` |
| 구역·함선 | NBT / `DataComponents` & NBT 폭탄 | 상자 겉면 스티커 / 마트료시카 안에 백과사전 넣기 | Ch.10 | `[^ch10-nbt]` |
| 구역·함선 | 토큰 결합 락 (`SingleBlockEditorLock`) | 재발급 시 옛 카드를 무효화하는 호텔 키카드 | Ch.10 | `[^ch10-token-lock]` |
| 구역·함선 | 포화 연산 (Saturation) | 주행거리계가 0으로 꺾이지 않고 `MAX_VALUE`에 멈춤 | Ch.11 | `[^ch11-saturation]` |
| 구역·함선 | 트랜잭션 전파 (`*InConnection`) | 두 모듈 서류를 한 봉투(JDBC Connection)에 넣어 도장 | Ch.12 | `[^ch12-tx-prop]` |
| 구역·함선 | 단조 전이 & Pacing Cap | 뒤로 못 도는 래칫 톱니 + 시즌 패스 비율·시간 이중 잠금 | Ch.14 | `[^ch14-pacing-cap]` |
| 전투·슈트 | 스웹트 선분 레이캐스트 | 텔레포트하는 총알 발자국을 실로 이어 충돌 검사 | Ch.16 | `[^ch16-swept]` |
| 전투·슈트 | 무적 시간 (i-frame, `damageCooldownTime`) | 피격 후 0.5초간 깜빡이는 아케이드 무적 | Ch.16 | `[^ch16-iframe]` |
| 전투·슈트 | 서브틱 RPM 누적기 | 50원 자판기에 거스름돈 통장으로 정밀 연사 맞추기 | Ch.16 | `[^ch16-subtick]` |
| 전투·슈트 | 경사장갑 유효 두께 (`T_eff`) | 두부를 비스듬히 자를 때 두꺼워지는 칼 단면 | Ch.16 | `[^ch16-sloped-armor]` |
| 전투·슈트 | 오버매치 (Overmatch) | 굵은 철봉이 얇은 양철판을 각도 무시하고 뚫기 | Ch.16 | `[^ch16-overmatch]` |
| 전투·슈트 | 폭발 반응장갑 (ERA, `YAW_4_FACE`) | 닿으면 먼저 터져 밀어내는 1회용 4방향 에어백 방패 | Ch.16 | `[^ch16-era]` |
| 전투·슈트 | 핑 보정 링 버퍼 | 최근 4장(200ms)만 돌려쓰는 CCTV 블랙박스 | Ch.16 | `[^ch16-lag-comp]` |
| 전투·슈트 | 자기완결 캐리어 & `baked_spec` | 출고 제원이 각인된 클래식카 + USB 메모리 보관 | Ch.17 | `[^ch17-carrier]` |
| 전투·슈트 | 지연 냉각 & 히스테리시스 (`0.70`) | 시계만 보고 한 번에 방열 + 에어컨 떨림 방지 구간 | Ch.17 | `[^ch17-lazy-cool]` |
| 전투·슈트 | 1-Place 보존 & 상호 `DEFERRABLE` FK | 실물 지폐는 딱 한 곳에만 + 계산대(COMMIT) 동시 짝 검사 | Ch.18 | `[^ch18-one-place]` |
| 미래 설계 | 닫힌 식 적분 & 전환 효율 곡선 | 매초 세지 않고 사다리꼴 넓이로 전환 손실 한 번에 계산 | Ch.22 | `[^ch22-trapezoid]` |
| 미래 설계 | 가상 링크 (Virtual Link) | 파이프 50개 대신 렌치로 적는 택배 계약서 1줄 | Ch.22 | `[^ch22-virtual-link]` |
| 미래 설계 | 시맨틱 색상 토큰 | “빨강 #3” 대신 “위험색”으로 부르는 신호등 규칙 | Ch.22 | `[^ch22-color-token]` |
| 미래 설계 | 후처리 셰이더 (`/posteffect`) | 다 찍은 사진 위에 끼우는 카메라 렌즈 필터 | Ch.22 | `[^ch22-posteffect]` |
| 미래 설계 | 역기구학 (IK) & 3단계 LOD | 발 위치에서 관절 각도 역산 + 멀리서는 단순화 | Ch.23 | `[^ch23-ik-lod]` |
| 미래 설계 | 틱 분할 & `CacheInvalidationBus` | 하루 32페이지 나눠 읽기 + 본사 가격표 전국 방송 | Ch.23 | `[^ch23-tick-slice]` |

---

## §8. `/swarm` 기반 후속 본문 집필 계획 (Wave 실행표 & 품질 게이트)

### 8.1 운영 원칙

- **동시 활성 워커 상한(10명) 준수**: coordinator 제외, 대기 워커 포함. 각 Wave를 **최대 8명**으로 편성해 비상 조사관 2슬롯 여유를 확보하고, 검증 통과 즉시 `kill`로 회수합니다.
- **1파일 1소유자 & 검증자 분리**: 같은 파일 동시 편집 0건. 작성자 2~3명당 읽기 전용 검증자 1명을 배치합니다.
- **`appendix-a-glossary.md` 단일 소유**: Wave 1~4 작성자는 자기 장 하단 각주만 작성하고, Wave 5의 단일 소유자(`w5-gloss`)가 전 장 각주를 수거·정규화합니다.

### 8.2 Wave 1~5 실행표 (총 28파일)

| Wave | 대상 파일 (수) | 작성 워커 (담당 파일) | 검증 워커 (담당 범위) | 동시 워커 | 선행 조건 |
|---|---|---|---|:---:|---|
| **Wave 1** | `00`, `01`~`06` (7) | `w1-intro`(`00`+`01`), `w1-mc`(`02`), `w1-pg`(`03`), `w1-core`(`04`), `w1-authz`(`05`), `w1-cmd`(`06`) | `w1-ver-a`(`00`~`03`), `w1-ver-b`(`04`~`06`) | **8** | `BOOK_PLAN.md` 확정 |
| **Wave 2** | `07`~`12` (6) | `w2-social`(`07`), `w2-zone`(`08`), `w2-econ`(`09`), `w2-stor`(`10`), `w2-vsl`(`11`), `w2-msh`(`12`) | `w2-ver-a`(`07`~`09`), `w2-ver-b`(`10`~`12`) | **8** | Wave 1 `kill` 완료 |
| **Wave 3** | `13`~`18` (6) | `w3-gship`(`13`), `w3-res`(`14`), `w3-qst`(`15`), `w3-cmb`(`16`), `w3-exo1`(`17`), `w3-exo2`(`18`) | `w3-ver-a`(`13`~`15`), `w3-ver-b`(`16`~`18`) | **8** | Wave 2 `kill` 완료 |
| **Wave 4** | `19`~`23` (5) | `w4-ops`(`19`), `w4-dsc`(`20`), `w4-test`(`21`), `w4-ind`(`22`), `w4-p4`(`23`) | `w4-ver-a`(`19`~`21`), `w4-ver-b`(`22`~`23`) | **7** | Wave 3 `kill` 완료 |
| **Wave 5** | `appendix-a~d` (4) | `w5-gloss`(`appendix-a`), `w5-inv`(`appendix-b`), `w5-adr`(`appendix-c`), `w5-pat`(`appendix-d`) | `w5-ver-links`(전 28파일 경로·앵커·각주), `w5-ver-facts`(수치·용어 일관성) | **6** | Wave 4 `kill` 완료 |

### 8.3 장별 완료 기준 (DoD) & 자동 품질 게이트

- [ ] §6 템플릿 4종 학습 장치(목표·요약 / Mermaid 1~2종 / `> [!WARNING]` 감사 사례 / 접기형 퀴즈 2~3문항) 완비
- [ ] `합니다체` 일관 적용 · 상태 배지 및 `[일부 미배선]` 투명 분리 · §2.3 잔여 드리프트 미복사
- [ ] 코드 스니펫 40줄 이하 + `../../` 실존 상대 링크 + 라인 번호 대조 · §7 시드 용어 및 `[^chXX-slug]` 1:1 일치

```bash
git diff --check
python3 - <<'PY'
import glob, os, re, sys
errs = []
for path in sorted(glob.glob("docs/book/*.md")):
    lines = open(path, encoding="utf-8").read().splitlines()
    f3 = sum(1 for l in lines if re.match(r"^```(?!`)", l))
    f4 = sum(1 for l in lines if re.match(r"^````", l))
    if f3 % 2 or f4 % 2: errs.append(f"{path}: odd fences (```={f3}, ````={f4})")
    nf, fence = [], None
    for l in lines:
        if fence is None and re.match(r"^````", l): fence = 4; continue
        if fence is None and re.match(r"^```(?!`)", l): fence = 3; continue
        if fence == 4 and re.match(r"^````", l): fence = None; continue
        if fence == 3 and re.match(r"^```(?!`)", l): fence = None; continue
        if fence is None: nf.append(l)
    body = re.sub(r"`[^`\n]+`", "", "\n".join(nf))
    if body.count("<details>") != body.count("</details>"): errs.append(f"{path}: unbalanced <details>")
    defs = set(re.findall(r"^\[\^([a-z0-9-]+)\]:", body, re.M))
    refs = set(re.findall(r"\[\^([a-z0-9-]+)\](?!:)", body))
    if refs ^ defs: errs.append(f"{path}: footnote mismatch {sorted(refs ^ defs)}")
    base = os.path.dirname(path)
    for tgt in re.findall(r"\]\(([^)]+)\)", body):
        if tgt.startswith(("http://", "https://", "#", "mailto:")): continue
        rel = tgt.split("#", 1)[0]
        if rel and not os.path.exists(os.path.normpath(os.path.join(base, rel))):
            errs.append(f"{path}: broken link -> {tgt}")
print("OK" if not errs else "\n".join(errs))
sys.exit(1 if errs else 0)
PY
```

---

[^plan-ssot]: 시스템 전체에서 최종적으로 권위 있는(authoritative) 데이터를 PostgreSQL 한 곳에만 두고, 메모리 캐시는 언제든 재생성 가능한 사본으로 취급하는 설계 원칙입니다. (본편 도입: Ch.03 · `appendix-a-glossary.md#ssot`)
[^plan-escrow]: 거래 체결·취소가 확정될 때까지 매수 코인이나 매도 아이템을 제3자(PostgreSQL 원장)가 선차감·격리 보관하는 메커니즘입니다. (본편 도입: Ch.09 · `appendix-a-glossary.md#escrow`)
