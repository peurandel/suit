# Architecture Decision Records (ADR)

Suit 프로젝트의 주요 아키텍처 및 운영 결정을 기록합니다.
`ADR-001 ~ ADR-009` 전문은 [decisions_archive.md](../history/decisions_archive.md)에 보관되어 있으며, 이 문서에는 **전체 요약 인덱스**와 **최근/활성 ADR(`ADR-010+`)**만 유지합니다.

## ADR 인덱스

| ID | 제목 | 상태 | 상세 위치 |
|---|---|---|---|
| ADR-001 | PostgreSQL SSOT 및 `FOR UPDATE` 최종 동시성 경계 | Accepted | [archive](../history/decisions_archive.md#adr-001-postgresql을-단일-진실-원천ssot-및-최종-동시성-경계로-채택) |
| ADR-002 | 서버 스레드(`server.execute`)와 DB I/O(`SuitCoreRuntime.ioScope`) 분리 | Accepted | [archive](../history/decisions_archive.md#adr-002-서버-스레드와-db-io-스레드-경계-분리) |
| ADR-003 | 저장소 루트 `AGENTS.md` 프로젝트 규칙 SSOT 일원화 | Accepted | [archive](../history/decisions_archive.md#adr-003-저장소-루트-agentsmd를-프로젝트-규칙-ssot로-일원화) |
| ADR-004 | 아이템 정산 3단계(`AVAILABLE→DELIVERING→DELIVERED`) & stale 미자동재지급 | Accepted | [archive](../history/decisions_archive.md#adr-004-아이템-정산-3단계-상태-전이-및-오래된-delivering-자동-재지급-금지) |
| ADR-005 | 통합 테스트 전용 `SUIT_TEST_DB_*` 격리 (비폴백) | Accepted | [archive](../history/decisions_archive.md#adr-005-통합-테스트-전용-db-자격-증명suit_test_db_-격리) |
| ADR-006 | Minecraft `26.3` (Unobfuscated) · Loom `1.19` · Java `25` · Kotlin DSL | Accepted | [archive](../history/decisions_archive.md#adr-006-minecraft-263-비난독화--fabric-loom-119--java-25--kotlin-dsl-채택) |
| ADR-007 | Flyway 버전 마이그레이션(+ 명시적 롤백 SQL) & HikariCP 채택 | Accepted | [archive](../history/decisions_archive.md#adr-007-flyway-버전-관리형-sql-마이그레이션-및-hikaricp-커넥션-풀-채택) |
| ADR-008 | Polymer 슈트 UUID 영속화, 3단계 지급 보존, 사망 Permadeath & 2% 거래세 | Accepted | [archive](../history/decisions_archive.md#adr-008-polymer-기반-슈트-uuid-영속화-3단계-지급-보존-및-착용-사망-permadeath-파이프라인) |
| ADR-009 | 운영 DB 명시 설정 강제(`A-05`) & `ServerSessionGuard` 런타임 검증 | Accepted | [archive](../history/decisions_archive.md#adr-009-운영-환경-db-명시-설정-강제a-05-및-serversessionguard-기반-스레드세션-불변조건-런타임-검증) |
| ADR-010 | 캐리어 `CUSTOM_DATA["suit"]` 자기완결, `SBP1:` 설계도, 동적 변수, 암호화 키 | Accepted | 본 문서 하단 |
| ADR-011 | 물리 무기고 워크벤치, 4부위 갑옷, 4대 전개 모드, 나노입자, 전투 핫바, 사망 드롭 | Accepted | 본 문서 하단 |
| ADR-012 | 마스터 비전 정렬 (대격변 소프트 시즌·3계층 함선·Polymer 산업·정치 분리·언론) | Accepted (결정 1·2 일부 `ADR-015`·`ADR-018`·`ADR-024`로 개정/확장) | 본 문서 하단 |
| ADR-013 | 무기고 단일 TX 커밋·`armory_deliveries`·`V6` 양방향 복합 FK·워크벤치 책임 분리 & 기획 정합화 | Accepted | 본 문서 하단 |
| ADR-014 | Gradle 멀티모듈 기반 통합 사회(`social`)·계층형 3D 보호구역(`zone-protection`)·서버사이드 탄도 전투(`combat-ballistics`) 플랫폼 전환 | Accepted (`ADR-017` 8모듈 확장 · `ADR-020` SF 무장/어댑터 분리 개정) | 본 문서 하단 |
| ADR-015 | 행성 길드 거점 보호구역 허용(`ADR-012` 결정 2 개정)·길드 RBAC/외교 `Phase 3P` 이관·전투 핫바 표기 통일 | Accepted (Phase 4 보안 등급 정합 `ADR-024`) | 본 문서 하단 |
| ADR-016 | Suit 특화 동적 보호구역 엔진(`:zone-protection`): 프로토스 플라즈마 방어막(`SHIELD_ENGAGED`)·실드 배터리·선체 보존형 약탈·검문소·정밀 `WITHDRAW_ONLY` 임대 | Accepted | 본 문서 하단 |
| ADR-017 | 3계층 독립 JAR 모듈 아키텍처(표준 16모듈: Core 1 + Service 10 + Feature 5)·Fabric Capability Registry·모듈별 독립 Flyway 히스토리 (`Phase 3M`) | Accepted & Implemented (기존 코드 8모듈 전환 완료) | 본 문서 하단 |
| ADR-018 | 2계층 Storage(DB Cargo·Item 내부 저장소)·모선 Cargo 범죄 제재(`ADR-012` 개정)·`vessel-core`←`mothership`/`guild-ships`·모선 연구 EULA 준수 후원 가속 | Accepted (Design Baseline) | 본 문서 하단 |
| ADR-019 | 계약형 퀘스트 선에스크로 & 뉴스 광고(`suit-news-quest`)·청사진/이설 Cargo Unbind(`suit-construction`)·통합 터렛/스파이더 로봇/하우스 파티 프로토콜(`suit-robotics`) | Accepted (Design Baseline) | 본 문서 하단 |
| ADR-020 | 전역 전 결정적 백엔드·CI 완결 전략(`M1~M5`) · MC `26.3` 버전 동결 · EULA SF 무장 일원화 · 전역 후 3단계 런칭 | Accepted (3단계 확장팩 테마 `ADR-024` 반영) | 본 문서 하단 |
| ADR-021 | `:suit-core` 운영/거버넌스 Zanzibar SSOT + `ExternalRelationResolver` 위임(LuckPerms 대체) · `:suit-ops` 2트랙 운영/3계층 이벤트 스케줄러 · 캠페인 퀘스트/모선 국고 · 무의존 `:suit-discord` Outbox (`M5-3`) | Accepted & Implemented (`14 JARs`, `318/318`, `58/58 INV`) | 본 문서 하단 |
| ADR-022 | GUI v2 & 무기고 로드아웃 재설계 — `:suit-core` `SuitInputGui`(표지판), 하이픽셀형 `BazaarMarketGui` v2, 통합 핫바 1~8(무장 0개 허용·동일 `MUZZLE` 중복 장착/쿨다운 공유), 27칸 소프트웨어 베이, `exosuit V5` 개인 청사진 18칸·종이·ID(`UUID`)·`SLB1:` | Accepted & Implemented (`14 JARs`, `335/335`, `30 migrations`) | 본 문서 하단 |
| ADR-023 | 차기 4대 통합 스펙 — SF 총기 물리 v2(3상태 각도 관통·도탄·HE 신관·링크탄), 바닐라+ 생활형 SF 디자인 언어 & MC `26.3` `/posteffect` & 프로토스 대형 모선, 3계층 명령어(`/ops`/`/suitdev`), 모선 우선 공장 로직 & `Cargo`(DB) vs `Storage`(NBT 셜커 회수) · `Armory` 영구 워크스페이스 | Accepted & Partially Implemented (PR #28/#29/#30 머지 완료 — 디자인/공장/오리진은 후속) | 본 문서 하단 |
| ADR-024 | 모선 궤도 보안 등급(`1.0~0.0`/무법지대 3~4권역 압축) · 개인 보안 등급(`-20.0~+5.0`) · 자생적 밀수 경제 · 속죄 4트랙 · 시즌 말 대격변 사전 공작 (`Phase 4` 절충형 2단계 정합 기준선) | Accepted & Implemented (기본 틀 — `planets.orbital_security_enabled=false` 기본 격리) | 본 문서 하단 |
| ADR-025 | Exposed ORM 제거 → `:suit-core` 순수 JDBC `SuitTransaction` (`READ COMMITTED`, pre-commit `40001` 한정 재시도 · 중첩 가드) | Accepted & Implemented | 본 문서 하단 |
| ADR-026 | Mixin 현대화(`@Redirect` 0 · `HelpCommandMixin` · Option-B `14 Java + 15 legacy Kotlin`) · `javap` 베이스라인 · 동일 Primary R/W 벌크헤드 · 단일 JVM 캐시 정합성 · 6대 서킷 브레이커 배선 & 관측성 | Accepted & Implemented (`15 JARs`, `393/393`, `20/20 GameTest`, `65/65 INV`) | 본 문서 하단 |
| ADR-027 | 비대체 경매장(`BIN`+`AUCTION`, `COUNCIL` 가변 수수료·상한) · 모선 국고(`mothership_treasury`) 수수료 통합(바자 무손실 스윕) · 슈트 럭셔리/트렌드 전시장 & Phase 2 BPO/BPC 건축 홀로그램 탐방장(`0`-Mixin) · 운영/수령함 3종 | Accepted & Implemented (Phase 1 — Phase 2 `:suit-construction` Deferred) | 본 문서 하단 |
| ADR-028 | 모선 8대 서비스 3-모드 거버넌스(`OPERATOR`/`SUPERVISED`/`COUNCIL`) + 전역 `OPERATOR` 마스터 스위치 · Day-1 온보딩/`suit:starter_core_terminal`/`/hub supply`/바자 14d TTL(`core V3`·`economy V4`·`mothership V6`·`news_quest V4`·`exosuit V6`) · `SuitTelemetryApi`/TAB/한국어 로컬라이징 · 비반사 in-place 바닐라 커맨드 언로드/핫로드(`/ops vanilla`) | Accepted & Implemented (`15 JARs`, `466/466`, `24/24 GameTest`, `33 Mixins`, `41+41 SQL`, `75/75 INV`) | 본 문서 하단 |
| ADR-029 | 전역 아키텍처·핫패스·DB·인프라 최적화: `ColdStartMarketMaker` 22.5GB/일 WAL 수정 · `ZanzibarSnapshot` `O(1)` 인덱스 · 전투 트레이서/NBT/암호키/LagComp/AABB · `ZoneHopperMixin` `priority=500`+`entityInside`+`lithium.properties` · `economy V5` 인덱스 4종+`lock_timeout`+유휴 쓰기 풀 사전 체크 · `Planets` 캐시 · `NewsQuest` 디바운스 · `core V4` 토글형 0-Mixin 바닐라 정책(안전 GameRules 8+1, 주민/네더/엔드 가드) | Accepted & Implemented (`perf/adr-029-arch-optimization`) | 본 문서 하단 |

---

## ADR-010: 캐리어 `CUSTOM_DATA["suit"]` 자기완결 모델, 설계도 저장소(`SBP1:`), 무잠금 동적 변수 엔진 및 물리 암호화 키 기반 (Phase 2.5)

- **상태**: 채택 (Accepted)
- **배경**: Phase 2 MVP에서는 슈트 스펙·세율·대기 상수·안전구역이 코드에 고정되어 있었고 미착용 슈트도 전역 힙에 상주했다.
- **결정**:
  - 단일 Polymer 캐리어(`suit:exosuit_carrier`)가 발급 시점 불변 스펙(`baked_spec`), 가동 상태(`runtime_state`), 암호화 슬롯(`cipher`), 파괴 플래그(`destroyed`)를 직접 휴대(`INV-SPEC-IMMUTABLE`). 착용자에 한해 `CustomData` 참조 동일성(`===`) 무복사 캐시 및 `ActiveSuitOwnershipTracker` 중복 가동 차단 적용. 사망 파괴는 `ServerPlayer.die` `HEAD`(`ServerPlayerDeathMixin`)에서 처리.
  - `V4`에서 `suit_blueprints`(`SBP1:` + CRC32)와 `system_parameters`(`parameter_audit_log`, `AtomicReference` 무잠금 스냅샷) 도입.
  - 물리 비소모 `CipherKeyItem`(`suit:cipher_key`, `Items.TRIAL_KEY` 투영) 기반 기동·Rekey 인증(`INV-CIPHER-KEY`).

---

## ADR-011: 물리 코어·부품·4부위 갑옷 무기고 워크벤치, 4대 전개 모드, 나노입자, 전투 모드 핫바 및 사망 부품 드롭 체계 (Phase 3A 재설계)

- **상태**: 채택 (Accepted — `2026-11-29`, `Phase 3A-1` 구현 완료)
- **결정**:
  - **물리 코어·부품·4부위 갑옷 투입 & 탈부착/봉인 유연성**: 거래 가능한 실물 코어(`SuitCoreItem`)·부품(`SuitPartItem`) NBT 박제, 무료 버튼 생성·무료 프리셋 폐지(프리셋은 보유 부품 자동 배치). 기본 `MUTABLE_AT_ARMORY`/`RECOVERABLE`, 데이터 플래그로 `SEALED_ON_SHIP` 및 `DESTROY_ON_REMOVE` 지원.
  - **완전 데이터 주도 레지스트리**: PostgreSQL `suit_part_definitions` + `behavior_key` 실행기 분리, 출하/튜닝 시 DB 스냅샷(`baked_spec_json`, `loadout_json`, `armor_snapshot_json`) 완전 저장.
  - **Polymer 무기고 설비 블록 & `웅크리기+F` 전투 모드 가상 핫바**: 일반 유저는 `ArmoryStationBlock`으로 개인별 트랜잭션 `sgui` 이용(`/suit armory` OP 전용). 전투 모드는 실제 인벤토리를 건드리지 않는 가상 패킷 오버레이(`INV-COMBAT-HUD-SAFE`).
  - **4대 전개 모드 & 나노입자 (`Phase 3A-2`)**: `ARMORY_GANTRY`, `ARMOR_STAND_DOCK`(암호키 접근 제어·파괴 시 잠긴 캐리어 드롭), `REMOTE_PARTS_SUMMON`, `NANO_DEPLOY`(나노입자 제3 자원·내구도 다이얼·환수·카트리지).
  - **확정 사망 처리**: 코어(`suits`+`suit_cores`)만 영구 파괴하고 4부위 갑옷 + `RECOVERABLE` 부품 1회 드롭(`INV-DEATH-LOOT-ONCE`).

---

## ADR-012: 마스터 비전 정렬 — 대격변 소프트 시즌, 3계층 함선, 노-레드스톤 Polymer 산업, 정치 분리 및 이원화 언론 체계

- **상태**: 채택 (Accepted — `2026-12-01`)
- **결정**:
  1. **정체성 & 대격변 소프트 시즌**: 살아있는 SF 가상 사회, 1인 개발(+AI)·점진적 협업 모듈형, 시즌 말 대격변 방어전 성공 시설 + 청사진·명성·역사 계승(일반 경제·장비 초기화). **→ `ADR-024`로 Phase 4 확장: 시즌 말 대격변 준비 페이즈 한정으로 공격측 3단계 사전 공작(공격 루트 → 모선 보급 거점 무력화 → 대모선 특수 장비)과 방어측 사수/복구전을 결합한다.**
  2. **계층형 약탈 & 다목적 슈트**: 야생·외부 행성 100% 무보호 약탈(절대 보호는 모선 중앙은행·정산함·소형 개인 락커만). 수평 중심 기술 발전 및 채굴·건축·공병·탐사 다목적 슈트 모듈 확장(슈트 단독 우주 항해 금지 유지). **→ `ADR-015`로 일부 개정: 행성 위 길드 소유 거점은 길드 함선과 동일한 보호 상태 머신을 적용한다. → `ADR-018`로 추가 개정: 모선 소형 개인 락커를 모선 개인 Cargo(`suit-storage`)로 확장하며, 타 유저 약탈 영구 불가는 유지하되 모선 공권력 범죄 제재(용량 축소 `WITHDRAW_ONLY`·일시 압류·감사 몰수)를 허용한다. → `ADR-024`로 Phase 4 추가 개정: CBT~시즌 1은 단일 행성 기본 규칙을 유지하고, Phase 4 다중 행성(`:suit-planets`) 합류 시 모선 영향권 행성에 보안 등급(`1.0~0.5` 고보안 저티어 / `0.4~0.0` 저보안 중티어 / `<0.0` 무법지대 최고티어)을 도입한다.**
  3. **3계층 함선 & 등급별 행성**: 모선 + 길드 함선(마인팜·승선권/객실 임대·선체 영속/모듈 파손 결투) + 소형 개인정(워프·소형 작업실만). 저/중/고위험 외부 행성.
  4. **노-레드스톤 Polymer 산업 & 공장 AI 경쟁/분업형**: Polymer 산업 설비 블록(시간차 지연 연산)으로 함선 자동화, 공장 AI(기본 보급·유동성)와 길드 설비(특화 중간재·부품) 분업.
  5. **건축 이설·오픈 설계도·5대 비전투 전문직**: 틱 분할 자동 시공, 비전투·고비용·창고 제외 제한적 구조물 이설, 자유 복제 오픈 설계도(커미션 수익), 5대 비전투 직군(상인·엔지니어/해커·함선 오퍼레이터·언론/큐레이터·정치/외교).
  6. **탄력 통화 & 길드/의회 분리**: Faucet(공장 AI 매수·모선 공공 조달) / Sink(중앙은행 금리·동적 세율). 길드(산업·군사·경제)와 개인 기반 모선 의회(1인 1표/명성) 분리.
  7. **이원화 언론 & 사회적 명성 계승**: 크로니클러 AI(공개 DB 원장만 수집, 비공개 채팅·비밀 좌표 금지) + 독립 플레이어 언론. 시즌 계승 명성은 사회적 가치로만 유지.

---

## ADR-013: 무기고 단일 TX 커밋·`armory_deliveries`·`V6` 양방향 복합 FK·워크벤치 책임 분리 및 `ADR-011/012` 런타임 정합화 (`Phase 3A-1.5`)

- **상태**: 채택 및 구현 완료 (`2026-12-01`, `18개 스위트 81/81 통과`)
- **배경**: `Phase 3A-1` 감사 결과 ① 조립·예약 2TX 분리, `COMMITTING` 중 `onRemoved()` 조기 반환, 재튜닝·코어구매 후 접속 종료 시 유실/복제 위험, ② `ArmoryWorkbenchSession`/`SuitArmoryGui`/`SuitPartCatalog` 비대화 및 GUI↔전투 HUD 슬롯 상한 불일치, ③ `V5` `suit_cores` `DESTROYED` 제약과 양방향 1:1 무결성 미비, ④ 장갑 방호력·반동 미적용 및 전투 모드 이중 발동·중복 `suit_uuid` 무장 우회 결함이 확인되었다.
- **결정**:
  - **단일 TX 원자성 & `armory_deliveries` (`V6`)**: `assembleSuitFromCoreAndReserve`, `tuneExistingSuitWithDelivery`, `purchaseCoreAndReserve`를 각각 단일 PostgreSQL TX로 통합하고, `armory_deliveries`(`AVAILABLE→DELIVERING→DELIVERED`, 부분 분할 `parent_delivery_id`, `idempotency_key`)로 로그아웃·인벤토리 만석 시 `/suit claim` 통합 수령과 `StaleDeliveryMonitor` 감시를 보장한다.
  - **`V6` 관계형 무결성**: `suit_cores.destroyed_at` 및 엄격한 `DESTROYED` CHECK를 강제하고, `suit_cores(core_uuid, assembled_suit_uuid)`↔`suits(core_uuid, suit_uuid)` 상호 `MATCH SIMPLE DEFERRABLE INITIALLY DEFERRED` 복합 FK로 트리거 없는 양방향 1:1 일관성을 보장한다.
  - **책임 분리 & 데이터 주도 경계**: `ArmoryWorkbenchSession`을 `WorkbenchEscrow`(명시적 `EDITING`/`COMMITTING`/`COMMITTED`/`ABORTED` 상태 머신)·`WorkbenchInventory`·`WorkbenchAssembler`·`WorkbenchDetachAccounting`(순수 함수)로, `SuitArmoryGui` 커밋 오케스트레이션을 `ArmoryCommitCoordinator`로 분리한다. `SuitAssemblyContract`(`SuitSlotLimits` 전술 6/SW 4·`SuitAssemblyPolicy`·`SuitBehaviorRegistry`)로 전 계층 경계를 통일하고 `SuitPartRegistry.loadFromDatabaseOrFallback`으로 DB 장애·손상 행을 격리한다.
  - **`ADR-011/012` 런타임 정합화**: `SuitDefenseMitigation`(실탄/폭발 경감·음파 관통·반동 저감) 적용, `ServerGamePacketListenerCombatMixin` `MAIN_HAND` 단일화, `ActiveSuitOwnershipTracker` 무장/전투모드 확장, `weapon_offensive` 기반 안전구역 분기, `/suit buy` 동적 파라미터(`suit.legacy_direct_buy_enabled`, 기본 `false`) 및 `mothership.safezone.protect_blocks`(기본 `false`) 게이팅을 적용한다.

---

## ADR-014: Gradle 멀티모듈 기반 통합 사회(`social`) · 계층형 3D 보호구역(`zone-protection`) · TaCZ 서버사이드 전투(`combat-ballistics`) 플랫폼 아키텍처 (`2026-12-01`)

- **상태**: 채택 (Accepted — 상세 계획: [platform_foundation_plan.md](../plans/platform_foundation_plan.md))
- **배경**: 모선·길드 함선·임대 객실 보호(`C-2`, `H-10` 안전구역), 외골격 무장·보병 총기·포탑·함선 무장의 통합 탄도 전투, 그리고 보호구역 권한과 전투 IFF가 공통 참조할 유저 사회적 관계 시스템을 단일 모듈에 혼재시키지 않고 재사용 가능한 플랫폼 계층으로 정립할 필요가 있다.
- **결정**:
  1. **단일 저장소 Gradle 멀티모듈 DAG**: `core-design` ← `social` ← `zone-protection` ← `combat-ballistics` ← `suit-game` 단방향 의존성으로 경계를 강제 분리한다. (`core-design` 디자인 언어 상세는 후속 단계 보류)
  2. **`social` (4계층 + IFF 우선순위)**: 친구(1:1 소셜 편의 전용, IFF/구역 자동 우회 없음) · 파티/소대(임시 4~8인, 1순위 IFF) · 길드(커스텀 RBAC, 2순위 IFF) · 길드 외교(`ALLY`/`NEUTRAL`/`HOSTILE`/`WAR`/`MERCENARY`, 3순위 IFF)를 통합 제공한다.
  3. **`zone-protection` (계층형 3D 구역 + 함선 상태 + 만료형 임대)**: 차원/3D AABB/다각형 부모-자식 상속·우선순위·청크 해시 O(1) 공간 인덱스를 구축하고, 함선 동적 상태(`SAFE_HARBOR`/`RESTRICTED`/`SHIELD_ENGAGED`/`DUEL_COMBAT`/`BREACHED`), 경계 교차 방어(쌍방향 PvP·전투 태그 진입 차단·피스톤/디스펜서/폭발/유체/용암/화재/NPC 보호), 만료형 임대/승선권(`zone_leases`)을 1급 모델로 내장해 `C-2`/`H-10`을 완전 종결한다.
  4. **`combat-ballistics` (바닐라+Polymer TaCZ 서버사이드 엔진)**: 엔티티 미스폰 가상 탄도체(탄속·낙차·항력·거리 감쇠·헤드/몸통/사지 히트박스·`armor_ignore`·엄폐물 관통·히트스캔 공존), 실물 탄약·약실(+1)·전술/완전 재장전(`F`)·ADS(좌클릭)·패킷 반동·5부착물 슬롯, 탄환 전용 i-frame 우회 및 최대 150ms 핑 보정(현재 월드 벽 차폐 강제)으로 슈트 포구·보병 총기·포탑·함선 무장을 단일 파이프라인에 통합한다. **→ `ADR-020`로 개정: EULA 준수를 위해 모든 무장·탄약 컨셉을 비현실적 SF 에너지·레일·플라즈마·음향·나노 무장으로 일원화하고, ADS·패킷 반동·150ms 손맛 튜닝은 전역 후 어댑터 층으로 분리한다.**
  5. **구현 순서**: ① 멀티모듈 전환 + `social` → ② `zone-protection` → ③ `combat-ballistics` → 이후 `Phase 3A-2` 및 `core-design` 순으로 진행한다.

---

## ADR-015: 행성 길드 거점 보호구역 허용(`ADR-012` 결정 2 개정) · 길드 RBAC/외교 `Phase 3P` 이관 · 전투 핫바 표기 통일 (`2026-12-02`)

- **상태**: 채택 (Accepted — `Phase 3P` 착수 전 기획 최신화)
- **배경**: `ADR-012`는 "야생·외부 행성 100% 무보호 약탈"을 정했으나, `ADR-014` 계획서는 보호구역 엔진 대상에 "행성 거점"을 포함해 충돌했다. 또한 길드 RBAC·외교·용병 계약이 `Phase 3B`와 `Phase 3P Stage 1`에 중복 배치되어 있었고, 전투 핫바 1번 슬롯 표기가 `1=포구`(`ADR-011`/3A-1)와 `1=주장비`(`ADR-012`)로 갈라져 있었다.
- **결정**:
  1. **행성 길드 거점 보호 (`ADR-012` 결정 2 개정)**:
     - 행성 위 **길드 소유 거점**은 `zone-protection`의 길드 소유 구역(`GUILD_OUTPOST`)으로 등록할 수 있으며, **길드 함선과 동일한 동적 상태 머신**을 적용한다: 평시 `SAFE_HARBOR`(물리 보호), 판돈 결투 또는 외교 `WAR` 선포 후 유예 종료 + Shield Timer 창에서 **`SHIELD_ENGAGED` 프로토스 방어막 교전을 거쳐 실드 붕괴 시 `BREACHED`로 전환되어 약탈 허용**.
     - 길드 거점으로 등록되지 않은 야생/외부 행성의 기지·창고·시설은 기존대로 **무보호 약탈 대상**(`DIMENSION` 기본 규칙)으로 유지한다.
     - **→ `ADR-024` Phase 4 보안 등급 정합**: Phase 4 다중 행성 도입 시 `1.0 ~ 0.5` 고보안 행성 지상에서는 `WAR` 포함 모든 선제 교전을 금지해 뉴비·비전투 온실을 보호하고, **`0.4 ~ 0.0` 저보안 행성과 `< 0.0` 무법지대 행성에서 공식 `WAR`·`DUEL` 및 `GUILD_OUTPOST` 프로토스 실드 공성전을 합법 예외로 유지**한다(행성 궤도 함선전은 전 구간 허용).
     - **보존 문화재**는 기존 `ADR-012`대로 물리 보호 없이 모선 차단·현상금 사후 응징만 적용한다.
     - 거점 보호 유지비·무소속 개인 거점 보호는 현 시점 미채택(길드당 루트 구역 8개 / 부모당 하위 구역 64개 DoS 상한 유지; 행성 등급별 치안 차등은 `ADR-024` Phase 4에서 도입).
  2. **길드 범위 재배치**: 길드 RBAC·외교(`ALLY`/`NEUTRAL`/`HOSTILE`/`WAR`/`MERCENARY`)·용병 계약은 `Phase 3P Stage 1 (social)`에서 구현한다. `Phase 3B`에는 길드 공동 금고·3계층 함선 인스턴스·선체 영속 결투 등 경제·함선 측 기능만 남긴다. 의회 정치 분리(`ADR-012` 결정 6)는 그대로 유지한다.
  3. **전투 핫바 표기 통일**: 가상 핫바는 `1=주장비(포구 무장 또는 유틸 주모듈), 2..N=전술/유틸, 9=해제/도킹/나노 수납`으로 통일한다. `Phase 3A-1` 현재 구현에서 1번 주장비는 포구 무장이며, 유틸 주모듈 배치는 `Phase 3A-2` (`REQ-3A2-006`)에서 개통한다.

---

## ADR-016: Suit 특화 동적 보호구역 엔진(`:zone-protection`) — 프로토스 플라즈마 방어막(`SHIELD_ENGAGED`)·실드 배터리·선체 보존형 약탈·검문소·슈트 안전 전환·정밀 `WITHDRAW_ONLY` 임대 (`2026-12-02`)

- **상태**: 채택 및 구현 완료 (`/grill-me` 1차 3라운드 + 2차 프로토스 실드 5라운드 합의, 상세 계획: [phase3p_stage2_zone_protection_plan.md](../history/plans/phase3p_stage2_zone_protection_plan.md))
- **배경**: 기존 WorldGuard류의 정적 테러 방지 플러그인만으로는 Suit의 모선·길드 함선·행성 길드 거점(`ADR-015`)·임대 객실·슈트 무장/비행 정책·SF 공성/결투 루프를 포괄할 수 없다. 단순 "시간 되면 즉시 무방비" 대신 스타크래프트 프로토스 플라즈마 방어막처럼 **실제 HP·화력 배율·자원 소모형 실드 배터리·비대칭 벙커 방어·재가동 CQB 봉쇄**가 살아있는 SF 전술 방어막 체계로 승격하고, 글리치 감사 `C-2`/`H-10` 및 2차 바이트코드·악용 감사 12건을 완전 종결한다.
- **결정**:
  1. **2계층 DB/좌표 구역 모델 + 하위 호환 브릿지**: 모든 구역(`DIMENSION`, `MOTHERSHIP`, `ADMIN_PUBLIC`, `GUILD_SHIP`, `GUILD_OUTPOST`, `GUILD_SUBZONE`)은 PostgreSQL `V8` 3D 좌표(`AABB_3D`, `CYLINDER_Y`, `POLYGON_2D_WITH_Y`, `DIMENSION`)와 청크 해시 O(1) 무잠금 스냅샷(`INV-ZONE-003`)으로 관리한다. DB에 `MOTHERSHIP` 구역이 없을 때는 기존 `mothership.safezone.*` 동적 파라미터를 가상 `CYLINDER_Y` 구역으로 투영해 100% 하위 호환을 유지한다.
  2. **프로토스 플라즈마 방어막 5상태 머신 & 자원 소모형 실드 배터리 (`INV-ZONE-004`, `INV-CNC-002`)**:
     - 상태: `SAFE_HARBOR` / `RESTRICTED` / **`SHIELD_ENGAGED`** / `DUEL_COMBAT` / `BREACHED`.
     - 평시에는 과충전 무적 유지. `WAR` 유예 종료 + 방어측 Shield Timer 취약 시간대(`zone_shield_schedules`, 변경 48시간 지연·`WAR` 중 잠금·만료 예약 자동 승격) 진입 시 `SHIELD_ENGAGED`로 전환되며 실드 HP가 0이 되기 전까지 `BREACHED` 직행이 차단된다.
     - `ZoneShieldCombatEngine`(서버 스레드 무잠금 20 TPS `AtomicLong`)이 적대 공격을 흡수하며 **SF 무기군별 차등 배율**(`SIEGE_EXPLOSION=2.5x`, `SUIT_WEAPON/BALLISTIC_HEAVY=2.0x`, `BALLISTIC_LIGHT=1.0x`, `VANILLA_PROJECTILE=0.35x`, `MELEE_OR_BLOCK=0.2x`)·플라즈마 파동 파티클/사운드·실시간 `ServerBossEvent` BossBar/ActionBar를 제공한다.
     - **무료 자동 재생 금지**: HP가 `0`에 도달하면 1회성 `BREACHED` 붕괴 + **30초 과부하 락아웃**(`shield_reboot_locked_until`)에 진입한다. 방어측은 `/zone shield recharge <key> <hp>`로 자원(`users.balance` `FOR UPDATE` 원자적 차감, `zone.shield.coin_per_hp` 기본 `10`, Phase 3B 길드 금고·Polymer 셀 확장용 `ShieldBatteryCostProvider` SPI)을 투입해 충전하며, `BREACHED` 재가동에는 30초 락아웃 경과 + `shield_max_hp`의 `25%` 이상 일괄 충전이 필요하다.
     - **비대칭 벙커 방어 & Lock-in CQB**: `SHIELD_ENGAGED` 내부의 인가된 방어자는 외부로 사격할 수 있고, 실드 재가동 시 내부에 이미 잔류하던 적은 강제 추방되지 않고 돔 내부 CQB를 이어가는 반면 외부 증원은 방어막 경계에서 차단된다.
     - **모선 대격변 대비 (`ADR-012`)**: `MOTHERSHIP`은 기본 `shield_invulnerable = TRUE` (`50,000 HP`)로 초기화되며 운영자 `/zone shield config`로 시즌 말 대격변 방어전 시 파괴 가능 실드로 전환할 수 있다.
     - **선체 구조 보존형 약탈**: `BREACHED` 시에도 선체 외벽(`BLOCK_BREAK=DENY`)은 보존하고 브리칭 태그(유리·문·목재 등)·`MODULE_BAY`·컨테이너 개방만 허용한다.
  3. **출입 통제 & 검문소 (경계 전용 PvP 태그)**: `isPvpCombatTagged`(실제 PvP 피격만 태그, PvE/낙하 제외)는 경계 외부→내부 도주만 차단하며 내부 잔류 방어자를 추방하지 않는다. 추방자·미인가 진입은 경계 차단, 내부 잔류자는 유예 카운트다운 후 `EVICT_TO_POINT` 또는 구역 ID 정밀 일치 `MARK_TRESPASSER`로 분기한다.
  4. **슈트·설비 안전 전환 (Graceful Disarm)**: `SUIT_COMBAT_MODE=DENY` 구역 진입 시 전투 모드를 자동 해제하고, `SUIT_FLIGHT=DENY` 구역에서는 활성 슈트 착용자의 추진/활공(`isFallFlying || velY > 0.45`)만 감속·낙하피해 면제해 일반 점프를 방해하지 않는다. `ARMORY_STATION` 플래그로 `suit.armory.require_zone`을 통합한다.
  5. **유저 자치 Sub-zone & Anti-Rugpull 정밀 `WITHDRAW_ONLY` 임대 (`INV-ZONE-002`, `INV-ZONE-005`)**: 길드 `ZONE_MANAGE` 권한자가 부모 경계 100% 내부·형제 비겹침·역할 일치(`CABIN_LEASE`→`CABIN`/`GENERAL`, `DOCK_LEASE`→`DOCK`, `MODULE_BAY`/`VAULT` 금지) 조건 하에 분할·임대한다. 임대인의 조기 `revokeLease`는 즉시 파기가 아닌 24h+ `EVICTION_GRACE`로 전환되며, 유예 중 재해지·임대인 수거·임대인 `banPlayer`·부모 `deleteZone`·하위 구역 직접 `BREACHED`·양쪽 더블체스트/호퍼/엔티티 컨테이너 침해가 모두 차단된다. 세입자는 `RESTRICTED` 부모 함선 통로 통과 및 `WITHDRAW_ONLY` 회수가 보장되며 최종 만료 시 1회성 `ZoneEvictionHandler` SPI를 발행한다.
  6. **경계 방어 Mixin & 풀 UX 패키지**: Stage 2 구현에서 `Projectile.hitTargetOrDeflectSelf` 단일 훅(`ZoneProjectileMixin`), `LavaFluid.spreadTo`/`isFlammable`(`ZoneLavaMixin`), `DispenserBlock.dispenseFrom`(`ZoneDispenserMixin`), `pistonDirection` 기반 후퇴 스티키 피스톤 허용(`ZonePistonMixin`) 등 11종 구역 Mixin + 실시간 실드 BossBar·ActionBar·`/zone view` 3D 파티클·`/zone shield status|recharge|config`·`/zone acl ... REMOVE`를 구축했다.
- **후속 하드닝 개정 (`2026-12-03`, PR #10 `6ac7db7`)**: 전수 감사 하드닝으로 ① 실드 배터리 충전 잠금을 전역 락 DAG 기준 `users FOR NO KEY UPDATE`로 통일하고 `V8_3` `zone_shield_schedules.shield_epoch` CAS 체크포인트를 도입했으며, ② `ZoneDuelVerifier`/`GuildDisbandGuard` SPI와 `ACTIVE`/`EVICTION_GRACE` 배타 임대 최우선 보호를 강화했고, ③ 구역 방어 Mixin을 8종 추가해 **19종**(총 24종 Mixin)으로 확장했다.

---

## ADR-017: 3계층 독립 JAR 모듈 아키텍처 (표준 16모듈: Core 1 + Service 10 + Feature 5) · Fabric Capability Registry · 모듈별 독립 Flyway 히스토리 (`Phase 3M`)

- **상태**: 채택 및 기존 코드 8모듈 구현 완료 (`Accepted & Implemented` — `Phase 3M` `2026-12-04`, 상세 스펙: [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md), 완료 계획서: [phase3m_existing_code_modular_refactor_plan.md](../history/plans/phase3m_existing_code_modular_refactor_plan.md))
- **배경**: `ADR-014`의 5모듈 단일 `suit.jar`(JiJ) 구조만으로는 `Storage`, `Mothership`, `Research`, `News/Quest`, `Construction`, `Robotics` 등 대형 도메인을 독립 배포·선택 조합(예: `suit-storage` 미설치 상태에서도 `suit-robotics` 정상 로드, 동시 설치 시에만 보급 스파이더 활성화)하기 어렵고, 단일 전역 `flyway_schema_history`(`V1..Vn`)는 선택적 모듈 조합 시 버전 갭 충돌을 일으킨다.
- **결정**:
  1. **전환 시점 (`Phase 3M` 선행 완료)**: 사용자 요청에 따라 신규 기능(`Phase 3P Stage 3 :suit-combat` 등) 착수 전 기존 5모듈(`34,964 LOC`)을 먼저 3계층 독립 Fabric JAR **8모듈**(`suit-core` + 6 Service + `suit-exosuit`)과 테스트 전용 `:suit-integration-tests`로 무회귀 리팩토링했으며(`47개 스위트 198/198`, `39/39 INV-* VERIFIED`, `verifyModuleJars` 0 split packages), 이후 신규 기능(`Stage 3 :suit-combat`, `Phase 3B/4` 잔여 8모듈)은 처음부터 이 독립 JAR 규격으로 순차 구축한다.
  2. **Fabric 네이티브 독립 JAR & `suit-core` 7대 API**: 커스텀 ClassLoader 대신 표준 Fabric Mod JAR(`fabric.mod.json` `depends`/`suggests`/`mixins` + `suit:module` Entrypoint + `ServiceLoader`)와 `suit-core` `CapabilityRegistry`를 사용해 Mixin 호환성과 `NoClassDefFoundError` 없는 선택적 모듈 연동을 보장한다(`INV-MOD-001`). `suit-core`는 ① Module Loader/Dependency Manager, ② Event Bus(`ServerSyncEvent`/`DomainAsyncEvent`), ③ Content Registry, ④ Persistent Data & Stale Monitor API, ⑤ Permission/Ownership SPI, ⑥ Economy API(`users FOR NO KEY UPDATE`), ⑦ GUI/Telemetry API(`sgui` + 구 `Stage 4 core-design` 디자인 언어 통합) 7대 API와 공유 런타임 JiJ 12종을 제공한다.
  3. **표준 16모듈 입도**: **Core 1**(`suit-core` 완료) + **Service 10**(`suit-social`·`suit-zone`·`suit-combat`·`suit-economy`·`suit-vessel-core`·`suit-mothership` 완료/골격 + 예정 `suit-storage`·`suit-research`·`suit-news-quest`·`suit-construction`) + **Feature 5**(`suit-exosuit` 완료 + 예정 `suit-guild-ships`·`suit-robotics`·`suit-industry`·`suit-planets`).
  4. **모듈별 독립 Flyway 히스토리 & 확장 락 DAG**: 각 DB 소유 모듈은 `classpath:db/migration/<domain>`과 전용 `flyway_history_<domain>` 테이블을 소유하며(`INV-MOD-002`), 기존 운영 DB(`V1~V8_4`)는 `LegacyFlywayMigrationBridge`가 무손실 baseline 전환(미완료 레거시 fail-closed 차단)한다. 선택 의존성(`suggests`) 대상에는 물리 DB FK를 두지 않고 논리 참조 키를 사용하며, 전역 락 DAG(`users FOR NO KEY UPDATE` 최상위)를 전 모듈에 강제한다(`INV-MOD-003`).

---

## ADR-018: 2계층 Storage(`suit-storage`) · 모선 Cargo 범죄 제재(`ADR-012` 개정) · 공통 함선(`suit-vessel-core`)←모선/길드함선 분리 · 모선 연구(`suit-research`) EULA 준수 후원 가속

- **상태**: 채택 (Accepted — Design Baseline, `/grill-me` 3라운드 합의 `2026-12-03`, 상세 스펙: [expansion_systems_spec.md](../specs/expansion_systems_spec.md) §1~2)
- **배경**: 외부 행성에 절대 안전한 개인 공간이 없는 세계관에서 모선 중심 물류 저장소(Cargo)와 아이템 내장 저장소(가방/슈트)를 통합 추상화하고, 모선을 공통 함선 기반 위의 독립 공공 허브로 격상시키며, 시즌 기술 개방을 유저가 체감·참여할 수 있는 모선 연구 시스템으로 정립할 필요가 있다.
- **결정**:
  1. **2계층 Storage (`suit-storage`) & 바자 원장 분리 유지**:
     - **DB 가상 Cargo/선반**: 바닐라 아이템·Polymer 슈트/부품·Typed 가상 리소스를 PostgreSQL SSOT로 관리하며 바자 정산과 동일한 3단계 `AVAILABLE -> DELIVERING -> DELIVERED` 인출 예약 및 멱등 입고를 적용한다(`INV-STR-001`). 바자 체결 에스크로·정산함은 서사상 모선 Cargo 물류로 표현하되 기존 검증된 `bazaar_escrow_ledger`/`bazaar_settlements` 테이블은 물리 분리 유지한다.
     - **모선 개인 Cargo 보호·제재 경계 (`ADR-012` 결정 2 소형 개인 락커 개정)**: 모든 유저에게 첫 접속 시 기초 슬롯을 할당하고 공헌도·작위에 따라 확장한다. **타 유저·길드 약탈은 영구 불가(절대 보호 유지)**이되, 모선 공권력의 범죄 판정 시 **용량 축소(초과분 `WITHDRAW_ONLY` 반출 전용 동결) · 일시 접근 정지(압류) · 몰수(감사 로그 후 모선 국고/공공 경매 귀속)** 제재를 허용한다(`INV-STR-002`).
     - **길드 함선 Cargo & Item 내부 저장소**: 길드 함선 DB Cargo는 `BREACHED` 시 3단계 `DELIVERING` 잠금을 경유해 약탈 가능하며, Item-Component 저장소(가방·착용 슈트 내부 창고)는 `CUSTOM_DATA`에 저장하되 **중첩 깊이 1 제한**(가방 안 가방 금지)과 DB 입고 시 페이로드 크기 상한을 강제한다(`INV-STR-003`).
  2. **공통 함선 기반(`suit-vessel-core`) ← `suit-guild-ships` / `suit-mothership`**: 함선 코어·함교·차원추진기·방어막·가상 격납고 포트를 `suit-vessel-core`에 두고, `suit-mothership`이 이를 확장해 은행·바자·의회·**조선소(신규 길드 함선/개인정 건조)**·Cargo 허브·연구소·뉴스/퀘스트 게시판을 선택 마운트한다.
  3. **모선 전역 연구(`suit-research`) & EULA 준수 현금 후원 가속**: 시간 경과 + 유저 인게임 자원/퀘스트 기여로 시즌 전역 기술(서비스·부품·터렛·함선·행성 좌표)을 순차 해금(`ResearchGate` SPI). 현금 후원은 **전 서버 공용 연구 진행도**만 가속하고 후원자에게는 **계정 영구 계승되는 칭호·해당 기능 전속 순수 외형 스킨(능력치 0)**만 지급해 Minecraft EULA를 준수하며, 노드별 **단축 상한(예: 최대 50% 또는 최소 잠금일 — 구현 기본값 `0.30`)**과 멱등 영수증 키로 시즌 페이싱과 무결성을 보장한다(`INV-RES-001`).

---

## ADR-019: 계약형 퀘스트 선에스크로 & 뉴스 광고(`suit-news-quest`) · 청사진/이설 Cargo Unbind(`suit-construction`) · 통합 터렛/Cymaera 프로시저럴 스파이더/하우스 파티 프로토콜(`suit-robotics`)

- **상태**: 채택 (Accepted — Design Baseline, `/grill-me` 3라운드 합의 `2026-12-03`, 상세 스펙: [expansion_systems_spec.md](../specs/expansion_systems_spec.md) §3~5)
- **배경**: 플레이어·길드·공장 주도의 계약 경제와 언론 광고 루프를 연결하고, 건축 이설과 신규 DB Cargo 단말기 간 경계를 정리하며, 고정 포탑부터 프로시저럴 보행 스파이더 로봇·자율 전투 슈트까지 단일 로보틱스 모듈로 포괄할 아키텍처 기준이 필요하다.
- **결정**:
  1. **계약형 퀘스트 & 뉴스 광고 (`suit-news-quest`)**: 서버/고정 NPC·공장 AI·길드·유저 개인이 퀘스트를 발행한다. 모든 유저·길드 계약은 발행 시 보상 전액 PostgreSQL **선(先)에스크로**를 강제하며(`INV-QST-001`), 자동 검증(납품·처치/현상금·채굴·탐사)을 1차 지원하고 수동 승인 계약(건축 커미션 등)은 만료 타임아웃·분쟁 환불 규칙을 적용한다. 뉴스는 크로니클러 AI(공개 원장 클로닝)·모선 전속 작가/기자·플레이어 언론사 3축으로 운영하며, 스폰서 퀘스트 광고비는 모선 공식지 게재 시 소각(Sink), 플레이어 언론사 게재 시 해당 언론사 수익(수수료 일부 소각)으로 정산한다.
  2. **건축 청사진 자동 시공 & 이설 경계 (`suit-construction`)**: 오픈 청사진 틱 분할 시공 및 고비용 비전투 구조물 이설 시 바닐라 컨테이너 내용물은 제외하고, **DB Cargo 단말기 블록은 `Unbind`(연결 해제) 후 프레임만 이설**해 새 좌표 권한 검증 후 재연동한다. `SHIELD_ENGAGED`/`BREACHED`/`DUEL_COMBAT` 및 미인가 구역에서는 전면 차단한다(`INV-CST-001`).
  3. **통합 터렛 · Cymaera 프로시저럴 스파이더 로봇 · 하우스 파티 프로토콜 (`suit-robotics`)**:
     - 바닐라 Display Entity + 서버사이드 IK(레퍼런스: Cymaera 프로시저럴 스파이더 로봇)로 고정 터렛·스파이더 로봇(AA·자폭·험지 로켓 추진·`[opt: suit-storage]` 보급 포드)을 구현한다.
     - 함선 내 수백 대 스파이더는 **가상 DB 격납고(0 엔티티)**로 보관하며, 궤도 투하 시 동시 활성 상한·격파 시 예비대 자동 순차 증원·거리별 **3단계 IK LOD**로 20 TPS를 보호한다(`INV-ROB-002`).
     - **`[opt: suit-exosuit]` 하우스 파티 프로토콜**: 두 모듈이 함께 로드될 때만 활성화되며, 실물 슈트 캐리어 투입(`INV-CORE-ONCE`, `INV-CIPHER-KEY`)·플레이어당 동시 출격 상한(기본 2~4기)·격파 시 착용 사망과 동일한 **코어 영구 파괴 + 갑옷/`RECOVERABLE` 부품 1회 드롭(`INV-DEATH-LOOT-ONCE`)**을 적용한다(`INV-ROB-003`).
     - 모든 로봇·터렛·자율 슈트의 공격과 자폭은 `suit-combat` `CombatResolutionPipeline`, `suit-social` `SocialIffResolver`, `suit-zone` `ZonePolicyEvaluator`/`ZoneShieldCombatEngine`을 예외 없이 경유한다(`INV-ROB-001`).

---

## ADR-020: 전역 전 결정적 백엔드·CI 완결 개발 전략(`M1 ~ M5`) · Minecraft `26.3` 버전 동결 · EULA SF 무장 일원화 · 전역 후 3단계 점진적 런칭

- **상태**: 채택 (Accepted — `/grill-me` 6라운드 합의 `2026-12-05`, 상세 실행 순서: [roadmap.md](../plans/roadmap.md), 전투 개정: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) §5)
- **배경**: 군 복무 기간 동안 실서버 라이브 오픈·실클라이언트 플레이테스트가 불가하며, Minecraft 분기별 Game Drop(`26.4` → `27.x`)에 맞춰 25종 이상 Mixin과 팩 포맷을 매 분기 추격하는 비용이 크다. 또한 프로젝트 종합 평가 결과 ① 상업적 후원(`suit-research`) 환경에서 현실 총기·구경 표현에 따른 Mojang EULA 제재 리스크, ② 바닐라 클라이언트 프로토콜의 좌클릭 ADS·반동 한계, ③ 단일 노드 무결성 대비 SRE 관측성·이중 저장소 백업·GameTest 공백, ④ 16모듈 일괄 빅뱅 출시 시 리스크가 확인되었다.
- **결정**:
  1. **핵심 대원칙 & Minecraft `26.3` 버전 동결(Freeze)**:
     - 전역 전에는 실유저·클라이언트 없이 JUnit·PostgreSQL·GameTest CI로 100% 완결 검증되는 **결정적(Deterministic) 도메인 엔진·DB 스키마·동시성·SPI 계약**만 구축하고, 체감·아트·밸런스·버전 종속 영역은 얇은 어댑터·데이터 계약 뒤로 유예한다.
     - 개발 기준 버전을 전역 직전(`M5`)까지 Minecraft `26.3`에 동결하고, `M2`에서 구축한 Headless Server GameTest(`fabric-loader-junit`, 기존 25종+ Mixin 회귀 스위트)를 안전망으로 삼아 `M5`에서 당시 최신 안정 버전(`27.x`)으로 단 1회 일괄 포팅한다.
  2. **전역 전 5단계 마일스톤 (`M1 ~ M5`) & 우선순위 재배치**:
     - **`M1` (안정화·부채 청산)**: PR #15(`BUG-01~10`, `OPT-01~06`, `verifyModuleJars` 3계층 DAG, `readOnlyJdbc`, `reWriteBatchedInserts`, `SUIT_DB_MAX_POOL_SIZE`) 완료 반영 + 잔여 대형 서비스 4종(`ZoneService`, `BazaarService`, `SocialService`, `ZoneEnforcementController`) 도메인별 분리 및 반복 JDBC 헬퍼 경량 정리.
     - **`M2` (테스트 안전망 & 최소 SRE 훅 2종)**: Headless Server GameTest CI(25종 Mixin 회귀 + 순수 엔진 마이크로 벤치마크) + `:suit-core` **최소 SRE 훅 2종**(메트릭 수집 SPI, `StaleDeliveryMonitor` 외부 알림 웹훅 SPI). 실제 소비자가 없는 멀티서버 `CacheInvalidationBus`와 Factory AI 마켓메이커 포트는 불필요한 선제 추상화를 피하기 위해 소비 시점(`M5`/전역 후)으로 유예한다.
     - **`M3` (CBT 필수 백엔드 — `Phase 3B` 앞당김)**: `:suit-storage`(`flyway_history_storage`, `INV-STR-001~003`) · `:suit-research`(`:suit-core` `ResearchGate` SPI 조기 확정, `flyway_history_research`, `INV-RES-001`) · `:suit-combat` 순수 탄도·상태 머신·`CombatResolutionPipeline`·`combat V1`·SF 무장 데이터(`INV-CMB-001~005`) 완결.
     - **`M4` (확장 토대 & 온보딩)**: `Phase 3A-2` 로직(Display 연출 제외) · `:suit-vessel-core`/`:suit-mothership`/`:suit-guild-ships` 도메인/DB 및 `ZoneDuelVerifier` 실구현(3D 건축 제외) · `:suit-news-quest` 선에스크로/자동 검증 퀘스트 원장 한정 선구축(언론·AI 제외).
     - **`M5` (전역 직전 런칭 브릿지)**: 프로덕션 Docker Compose·PostgreSQL WAL/PITR·월드+DB 이중 저장소 백업 런북 작성, CBT 콜드스타트용 단순 룰 기반 Factory AI 마켓메이커 준비, 최신 안정 MC(`27.x`) 1회 일괄 포팅.
  3. **EULA 무장 컴플라이언스 & `:suit-combat` 체감층 분리 (`ADR-014` §4 개정)**:
     - 상업적 후원이 결합된 서버에서 Mojang EULA/Usage Guidelines의 현실 총기·화기 제재 위험을 원천 차단하기 위해, **모든 원거리 무장·탄약·역할군·명칭·모델은 비현실적 SF 에너지·레일·플라즈마·음향·나노 컨셉으로 고정**한다(기존 `9mm`/`5.56mm`/`7.62mm`/`.50 BMG`·`FMJ`/`AP`/`HP`·현실 총기군 표현 폐기; 탄도 수학·장전 상태 머신 구조는 유지).
     - 바닐라 클라이언트 프로토콜 제약상 좌클릭 ADS·패킷 반동·150ms 핑 보정 미세 손맛 튜닝은 `M3` 순수 엔진과 얇은 어댑터로 분리하여 전역 후 실클라이언트 CBT에서 확정한다.
  4. **전역 전 동결 영역 & 전역 후 3단계 점진적 런칭 (Vertical Slice)**:
     - **동결 4종**: ① MC `26.4+` 분기 포팅 추격, ② Stage 4 3D 리소스팩·폰트 HUD·3D 맵 건축(전역 전 데이터 계약만 유지; Polymer 구조상 Java 전용·Bedrock 크로스플레이 비호환 명시), ③ 바닐라 전투 손맛 미세 튜닝, ④ `Phase 4` 고위험·실측 의존 모듈(`suit-robotics` IK, `suit-planets` 대격변, `suit-construction`, Hermes LLM).
     - **전역 후 3단계 런칭**: **1단계 CBT**(30~50명, 최소 3D 리소스팩·간이 모선/행성 1종·기존 단순 규칙[모선 안전구역+야생 약탈+길드 실드]·전투 손맛·안티치트 오탐·`SHIELD_ENGAGED` 전투 중 방어막 충전 쿨다운/체증 단가 밸런싱·10~15분 온보딩 검증) → **2단계 시즌 1**(길드 전쟁·`:suit-industry`·EULA 후원·SRE 표준화) → **3단계 Phase 4 확장팩 & 멀티서버 스케일아웃**(`:suit-planets`·`:suit-robotics` 합류와 함께 **`ADR-024` 모선 궤도 보안 등급·개인 보안 등급·밀수 경제·속죄 4트랙·대격변 사전 공작** 정식 투입 + Velocity/FabricProxy-Lite + `CacheInvalidationBus`·인벤토리 동기화).

---

## ADR-021: `:suit-core` 단일 원장 Zanzibar 권한 통합(LuckPerms 대체) · `:suit-ops` 2트랙 운영/3계층 이벤트 스케줄러 · 캠페인 퀘스트/모선 국고 · 무의존 `:suit-discord` Outbox (`M5-3`)

- **상태**: 채택 (Accepted — Design Baseline, `/grill-me` 11문항 전 분기 합의 `2026-12-06`, 상세 스펙: [zanzibar_ops_events_discord_spec.md](../specs/zanzibar_ops_events_discord_spec.md), 구현 계획: [zanzibar_ops_events_discord_plan.md](../plans/zanzibar_ops_events_discord_plan.md))
- **배경**: 실서버 CBT 및 라이브 시즌 운영을 위해서는 ① 서버 운영진·의회·핵심인물·길드·보호구역·외부 모드 커맨드를 아우르는 일관된 관계 기반 권한(ReBAC) 체계, ② 사법 제재·4대 `DELIVERING` 수동 복구·긴급 서킷브레이커·관측성을 포괄하는 운영 도구, ③ 어드민·모선 의회·핵심인물이 인플레이션 없이 개최하는 퀘스트 연계 라이브 이벤트 스케줄러, ④ 메타게이밍을 차단하면서 계정·직책·일정·운영 경보를 통합하는 디스코드 연동 모드가 필수적이다. 이 네 축은 모두 결정적(Deterministic) 도메인·DB·프로토콜 로직이므로 `ADR-020` 원칙에 따라 Minecraft `26.3` 동결 상태에서 선완결한 뒤 `27.x` 일괄 포팅으로 진입하는 것이 최적이다.
- **결정**:
  1. **모듈 경계 (`12 -> 14` 구현 JAR / 표준 `18` 모듈 카탈로그)**:
     - Zanzibar 권한 엔진은 모든 모듈의 공통 기반이므로 별도 선택 JAR로 빼지 않고 **`:suit-core`(`core V2`)에 직접 내장**한다.
     - 운영관리 툴과 이벤트 스케줄러를 통합한 **`:suit-ops`(`ops V1`)** 및 자체 디스코드 연동 모드 **`:suit-discord`(`discord V1`)** 2종의 신규 독립 Service JAR만 추가한다.
  2. **`:suit-core` 단일 원장 Zanzibar ReBAC 통합 & LuckPerms 완전 대체 (`INV-AUTHZ-001 ~ 002`)**:
     - 기존 `:suit-social` 길드 직책 비트마스크(`social V4`)와 `:suit-zone` 구역 ACL·차단·임대 권한(`zone V3`)까지 `:suit-core` `authz_relation_tuples` 단일 원장으로 무손실 마이그레이션한다(`guilds`·`zones` 공간/실드·`zone_leases` 퇴거 수명주기 메타데이터는 유지).
     - `union`·`intersection`·`exclusion(but-not)`·`tupleToUserset(->)`·즉시 만료(`expires_at`)·단조 일관성 토큰(`Zookie`)을 무잠금 인메모리 스냅샷으로 20 TPS 핫패스에서 평가하며, `:suit-core`가 `fabric-permissions-api-v0`와 Brigadier 커맨드 노드를 직접 공급해 LuckPerms를 대체한다.
     - 모선 의원·사법관·핵심인물 자격은 어드민/의회 가결에 의한 명시적 임명(`expires_at` 포함)과 도메인 직책(`press#chief`, `guild#leader` 등) Zanzibar 위임 규칙을 혼합 지원한다.
  3. **`:suit-ops` 역할 분담형 운영 스택 & 2트랙 사법 분리 (`INV-OPS-001`)**:
     - `:suit-ops`는 ① 2트랙 제재·티켓 원장(스태프 전용 `SYSTEM_*` 밴/뮤트/거래동결 vs 의회·사법관 허용 세계관 `CIVIC_*` 모선 추방/Cargo 제재, 단일 TX로 Zanzibar `exclusion` 튜플 원자 연동), ② 바자·슈트·무기고·Cargo 4종 `DELIVERING` 통합 수동 복구 및 읽기 전용 감찰기, ③ 6대 도메인 서킷 브레이커, ④ 무복사 스태프 현장 툴(Vanish·읽기 전용 인스펙터), ⑤ 루프백 Prometheus 익스포터(`SuitMetricsSink`)를 직접 담당하고, 저수준 프로파일링·일반 블록 롤백·청크 생성은 외부 모드(`Spark`, `Ledger`, `Chunky`)와 분담한다.
     - 외부 원격 제어면은 모듈화된 SPI(`OpsControlPlanePort`)로 추상화해 향후 웹/대시보드 어댑터 확장성을 유지하되, 당장은 별도 외부 HTTP 포트를 열지 않고 인게임(`/ops` + `sgui`)과 `:suit-discord` 어댑터에만 한정한다.
  4. **3계층 이벤트 스케줄러 & 모선 국고(`mothership V3`) · 3대 캠페인 퀘스트(`news_quest V3`) (`INV-EVT-001`)**:
     - 주체별 재원·효과 한계를 엄격히 분리한다: **핵심인물**=100% 개인/길드 자비 선에스크로(화폐 발행 0, 캠페인 퀘스트·공지·관할 구역 집결 한정), **모선 의회**=거래세·몰수금·공식지 광고 Sink가 적립되는 비인플레이션 **`mothership_treasury` 한도 내 선에스크로**(공공 조달·연구 가속 포함), **어드민**=상한·감사 시스템 Faucet 및 대격변/전역 월드 전환.
     - `:suit-news-quest`에 ① 전 서버 협동 공동목표(`GLOBAL_COOP`, 기여 비례 정산 + 절사분 환불), ② 어뷰징 불가 목표(`DELIVERY`/`RESEARCH_CONTRIBUTION`) 한정 경쟁 랭킹형(`COMPETITIVE_RANKED`), ③ 단계별 연쇄 캠페인(`PHASED_CAMPAIGN`) 3종을 확장하여 `sum(paid) + refunded == escrowed` 보존을 강제한다.
  5. **무의존 `:suit-discord` + PostgreSQL Outbox & 메타게이밍 차단 (`INV-DSC-001`)**:
     - 외부 JDA 없이 **Java 25 표준 `java.net.http.HttpClient`(WebSocket/REST) + Jackson + PostgreSQL `discord_outbox`(`FOR UPDATE SKIP LOCKED`·레이트리밋 버킷)**으로 구현해 서버 틱 간섭 0과 무손실 전달을 보장한다.
     - OTP 1:1 계정 연동, Zanzibar 역할 자동 동기화, Discord Scheduled Events·뉴스/퀘스트/의회/연구 피드, `MC UUID + 최신 Zookie Zanzibar` 이중 검증 스태프 Slash 커맨드를 탑재하며, 인게임 일반 채팅·접속 레이더 미러링은 기본 비활성화(`discord.public_chat_bridge.enabled = false`)한다.
- **구현 반영 (2026-12-07 `develop` @ `3400638`)**: PR #25(`db02d88`)로 구현 완료 — 결정 2의 `social V4`/`zone V3` 물리 백필은 이중 쓰기 방지를 위해 무잠금 `ExternalRelationResolver` 위임(`social V1~V3`, `zone V1~V2` 유지)으로 대체되었다.

---

## ADR-022: GUI v2 & 무기고 로드아웃 재설계 (`SuitInputGui`, 하이픽셀형 바자 v2, 통합 핫바 1~8, 27칸 소프트웨어 베이, `exosuit V5` 개인 청사진)

- **상태**: 채택 및 구현 완료 (`Accepted & Implemented` — `/grill-me` 5분기 합의 `2026-12-06`, 계획: [gui_redesign_plan.md](../plans/gui_redesign_plan.md))
- **배경**: 기존 무기고는 단일 9×6 창에 전술 6칸·소프트웨어 4칸·필수 `MUZZLE` 1칸이 고정되어 비무장 유틸 슈트·다중 무장·확장 소프트웨어 칩·개인 청사진 공유를 수용하지 못했고, 바자 GUI는 카테고리 탭·검색·대량(128/256/직접입력)·지정가 주문 입력이 없었다.
- **결정**:
  1. **`:suit-core` 공용 입력 (`SuitInputGui`)**: `eu.pb4.sgui.api.gui.SignGui` 래퍼로 텍스트/양의 정수/양의 Long 입력과 `ServerSessionGuard` 세션 재검증을 일원화한다(`INV-THR-002`, `INV-THR-003`). 표지판 1행 한계를 넘는 `SLB1:` 코드는 물리 종이 또는 채팅 클릭 복사로 처리한다.
  2. **`:suit-economy` 하이픽셀형 `BazaarMarketGui` v2**: DB 스키마 변경 0건으로 좌측 5개 카테고리 탭(`ALL`·`EXOSUIT_PARTS`·`AMMO_FUEL`·`MATERIALS`·`GENERAL` + 커스텀 카테고리 자동 수용), 7×4 카탈로그(28/페이지), `SuitInputGui` 검색, 즉시 구매/판매 `x1/x16/x64/x128/x256/직접입력`, 2단계 지정가 매수/매도 주문을 구현한다.
  3. **`:suit-exosuit` 통합 핫바 1~8 & 역할별 용량 (`exosuit V5`)**: 필수 부품을 4종(`CORE`/`ARMOR`/`PROPULSION`/`FRAME`)으로 축소해 0무장 비무장 슈트를 허용한다. 코어 `active_slot_count`(`1..8`, 구형 폴백 `tactical_slot_count + 1`) + `software_slot_count`(`0..27`), 프레임 `weapon_hardpoint_count`, 장갑 `weapon_hardpoint_modifier`로 `maxWeapons`를 산출하며, `MUZZLE`에 한해 동일 `partId` 중복 장착을 허용하되 쿨다운은 `partId`별 공유한다(`TACTICAL`/`SOFTWARE` 중복 금지 유지, 슬롯별 빈티지 스냅샷 `activeSlotBakedParts` 보존).
  4. **세션 공유 3화면 무기고 & 개인 청사진(`suit_loadout_blueprints`)**: `SuitArmoryGui` ↔ `ArmorySoftwareGui`(27칸) ↔ `ArmoryBlueprintGui`(공식 3 + 개인 DB 18칸) ↔ `SuitInputGui` 전환 시 동일 `ArmoryWorkbenchSession`과 `subGuiSwitching` 플래그로 조기 환불을 억제하고, 사망·로그아웃·종료 시에는 `forceSettle = true`로 100% 정산한다(`INV-PART-CONSERVATION`). 물리 청사진은 바닐라 `Items.PAPER`(순수 일반 종이만 소모) + `CUSTOM_DATA["suit_loadout_blueprint"]`로 발급(좌클릭 자동배치 / 우클릭 내 DB 저장)하며, **종이 없이도** 공유된 청사진 ID(`UUID`, 디스코드 등 공유)와 `SLB1:` 코드를 `/suit blueprint info <UUID>`(미리보기)·`/suit blueprint import <UUID|SLB1:>`(일반 플레이어 개인 복사본 저장, `SBP1:`은 OP 전용 유지)로 직접 이용할 수 있다.

---

## ADR-023: 차기 4대 통합 설계 기준선 — SF 총기 물리 v2 · 바닐라+ 생활형 SF 디자인 언어 · 3계층 명령어 · 모선 우선 공장 로직 & `Cargo`(DB) / `Storage`(NBT) 분리

- **상태**: 채택 및 부분 구현 완료 (`Accepted & Partially Implemented` — PR #27 스펙 확정, **PR #28 전투 v2 · PR #29 설치형 NBT Storage/영구 Armory · PR #30 명령어 v2 머지 완료** @ `3400638`; `/grill-me` 37문항 전 분기 합의 `2026-12-06`; 디자인 언어 백엔드·`:suit-industry`·신규 유저 비대칭 오리진/출신 선택은 후속, 리소스팩 에셋은 `ADR-020` 동결 유지)
- **배경**: `M5-3`(`ADR-021`)과 GUI v2(`ADR-022`, PR #26) 완료 이후 실플레이 확장을 위해 ① TaCZ 수학 기반 SF 총기 물리·장갑 관통·도탄·슈트 링크탄 구체화, ② 보편적 유저가 설명 없이 정착할 "익숙함·단순함" 디자인 언어·MC `26.3` `/posteffect`·프로토스 도시급 모선 공간 설계, ③ 개발자 중심으로 파편화된 명령어의 유저/운영자/개발자 3계층 정리, ④ 모선 단독 소유부터 시작하는 노-레드스톤 공장 로직과 `Cargo`/`Storage`/`Armory` 저장 경계를 일관되게 확정할 필요가 있었다.
- **결정**:
  1. **SF 총기 물리 v2 ([gun_physics_v2_spec.md](../specs/gun_physics_v2_spec.md))**: 순수 바닐라 + Polymer · EULA SF 무장 유지. 보병 총기 + 슈트 탄도 포구(`RAYCAST_RAIL`/`RAYCAST_ROTARY`)를 `:suit-combat` 단일 파이프라인으로 통합(`ADR-022` `activeSlots[0..7]` · `lastMuzzleFireByPartId` 공유 쿨다운 승계, 특수 빔·음파·전술기는 `SuitWeaponController` 유지). 외부 탄도에 산탄 펠릿·서브틱 RPM·폭발 AoE·수중 급감속·`rho(y)` 진공 무항력·소이/DoT·도탄(`maxRicochets` 상한)·속도 상속을 추가하고, 블록(`AABB_FACE`)·슈트/터렛/Polymer 개체(`YAW_4_FACE` + 4방향 ERA) **3상태 각도 장갑 관통(`RICOCHET`/`BLUNT`/`PENETRATE`)**, 고폭탄 비관통 표면 기폭(`detonateOnBlunt`/`detonateOnRicochet`), 탄속 비율(`v/v_init`) 관통 연동, 스케일 보정 `eyeHeight ± 0.25*scale` 헤드샷, 아군 탄환 통과(IFF Passthrough), `FeedType`(`MAGAZINE`/`ROUND_BY_ROUND`/`BELT_FED_DIRECT` 슈트 무재장전 링크탄), 2단계 `feed/cooldown` 재장전(스왑 캔슬 방지), 차징·지연 냉각 과열·볼트액션·호환 탄종 교체, Q계열 키바인딩, `250ms` 홀드 타임아웃, 하이브리드 반동(유저 토글 시에도 서버 스프레이 동일)을 확정한다.
  2. **디자인 언어 & 모선 건축 ([design_language_spec.md](../specs/design_language_spec.md))**: **바닐라+ 생활형 SF (`16×16`)**, 리소스팩 필수(`require-resource-pack=true`) + PUA 글리프 절제 + 7개 시맨틱 RGB 토큰(`COLOR_AMBER` 추가). 상황형 미니멀 HUD(평시 비움 · 사이드바 기본 OFF · `TAB` 요약 · ActionBar 단일 중재기), **MC `26.3` `/posteffect` 상황형 6종**(평시 `end_of_frame` 미사용 · 서버 `Blindness` 병행 필수 · 유저 강도 토글), 무테두리 `sgui` 필러(`suit:ui/panel_blank` `#C6C6C6`), 일상 한국어 + 5~6줄 툴팁 카드, 하이브리드 사운드, **프로토스 도시급 대형 모선**(중앙 바이오돔 광장 + 3방향 방사형 + 비행 허용 + 파일런 내부 워프 패드 2중 동선)을 확정한다.
  3. **3계층 명령어 체제 ([command_system_v2_spec.md](../specs/command_system_v2_spec.md))**: 영문 표준 + 단축 별칭(`/bz`, `/bal`, `/g`, `/p`, `/f`, `/q`, `/hub`), **유저 루트 / 단일 운영 `/ops`(별칭 `/admin`) / 개발 `/suitdev`(PROD 기본 잠금)** 3계층 분리. GUI 우선 + 전체 CLI 병행, 기존 Zanzibar 3단계(`staff_moderator`/`staff_admin`/`staff_owner` + `command:<node>#execute`)로 OP 하드코딩 제거, 고위험 `/ops` 사유 필수 + 15초 본인 확인 토큰(`/ops confirm`) + `/ops` 운영 GUI + 레거시 중복(`/suitcore`, `/bazaar admin stale`, `/suit admin stale`, `/suit fire|tactical|impulse`) 즉시 제거. `Shift+Click` 복사 청사진 ID(`UUID`/`SLB1:`)만 예외로 허용하고 일반 유저 명령의 원시 UUID/비트마스크 수동 입력을 금지한다.
  4. **모선 우선 공장 로직 & `Cargo`(DB) vs `Storage`(NBT) 분리 ([factory_logic_spec.md](../specs/factory_logic_spec.md))**: 소유자 중립(`MOTHERSHIP`/`GUILD`/`PLAYER`) 모듈형 `:suit-industry` 엔진으로 설계하되 초기는 `MOTHERSHIP` 단독 소유(`maxMachinesByZoneType` 모선 외 `0` 잠금), 바자·조달 연동 + 공용 위탁 가공(개인 격리 슬롯·수수료→국고) + 의회 정책 투표(Min/Max 가드)로 운영한다. 통합 전력망(모선 최상위 함선 코어 `:suit-research` 업그레이드 + 발전기 + 배터리), 핵심 6종 단일 `1×1` Polymer 설비, 가상 링크(`source→target`), 소형 생활 레드스톤 허용(청크 상한), **설비/레시피 전환 효율(하강→점진 복구, 철거-재설치 우회 차단)**을 확정한다. 저장소는 **`Cargo`(모선 전용 PostgreSQL SSOT)**와 **`Storage`(월드 설치형 Polymer NBT, `INV-STR-003` 깊이 1·64 KiB, 파괴 시 셜커식 회수)**로 엄격 분리하고, `ArmoryStationBlock`은 개체별 고유 영구 워크스페이스(동시 편집 1인 락 · 파괴 시 부품 드롭)로 운용한다.
  5. **보류 훅 (별도 논의 예정)**: *"과정은 평등하게, 시작은 불평등하게"* 비대칭 신규 유저 오리진(출신 선택) 및 첫 5분 온보딩은 후속 세션에서 별도 설계한다.

---

## ADR-024: 모선 궤도 보안 등급(`1.0~0.0`/무법지대 3~4권역 압축) · 개인 보안 등급(`-20.0~+5.0`) · 자생적 밀수 경제 · 속죄 4트랙 · 시즌 말 대격변 사전 공작 (`Phase 4` 절충형 2단계 정합 기준선)

- **상태**: 채택 (`Accepted — Design Baseline`, `/grill-me` 10분기 + 기존 철학 충돌 해소 3대 조정 합의 `2026-12-11`, 상세 스펙: [orbital_security_and_cataclysm_spec.md](../specs/orbital_security_and_cataclysm_spec.md))
- **배경**: 기존 `ADR-012`·자치법 제9조의 "모든 야생 100% 무보호" 원칙만으로는 다중 행성 장기 시즌에서 신규 유저와 5대 비전투 전문직 허리층이 조기 이탈할 위험이 있다. 반대로 고보안 치안·AI 슈트·궤도 무기·행성 지상 교전 금지 규칙을 무수정 도입하면 ① 동접 밀도 분산, ② 이미 구현된 `:suit-zone` 행성 `GUILD_OUTPOST` 프로토스 플라즈마 실드 공성전(`ADR-015`/`016`) 봉쇄, ③ CBT~시즌 1 런칭 지연(`ADR-020`)과 충돌한다. 이에 두 철학의 장점을 살린 **절충형 2단계 확장 기준선**을 확정한다.
- **결정**:
  1. **단일 모선 내 이원화 (`시스템` vs `모선 의회`) & 모선 상시 `1.0`**: 물리적 모선은 기존 `:suit-mothership` 단일 체제를 유지하되 자동 방위·보안 사무소(**시스템**)와 유저 정치 기구(**모선 의회**)를 분리한다. 모선 내부는 모선이 어느 궤도에 머무르든 **상시 `1.0` 보안 등급 고정**이다.
  2. **행성 단위 동적 보안 등급 & 3~4권역 압축 + 자원 티어 비대칭**: 개념은 `1.0 ~ 0.0` 및 `< 0.0` 체계를 유지하되 동접 밀도 보호를 위해 `suit-planets` 3등급 행성과 1:1 정렬해 **① 모선 내부(`상시 1.0`) · ② 고보안 개척 권역(`1.0 ~ 0.5`, 모선 정박 행성 1곳 중심, 저티어 자원 한정) · ③ 저보안 관심 권역(`0.4 ~ 0.0`, 변경 행성 1~2곳, 중티어 자원) · ④ 완전 무법지대(`< 0.0`, 심우주 행성, 최고티어 촉매)**로 압축 운용한다. 모선 워프 시 정박 행성이 `1.0`으로 동적 재계산된다.
  3. **행성 지상 vs 궤도 경계 & `:suit-zone` `WAR` 공존**:
     - `1.0 ~ 0.5` 고보안 행성 **지상**에서는 길드 `WAR` 포함 모든 선제 교전을 금지한다(정당방위·범죄/수배자 토벌만 예외; 기본 안전핀 `Safety Pin` 적용; 수리·버프 직접 지원자만 공범, 일반 범죄 시 미참여 길드/소대원 제외). 범법 시 등급별 지연(`1.0` 즉시 ~ `0.5` 약 `15~20초`) 후 **1단계 AI 슈트 강하 → 생존 시 2단계 모선 궤도 무기 직격**으로 응징한다.
     - **`0.4 ~ 0.0` 저보안 행성**에서는 모선 화력 개입 없이 개인 보안 등급 하락 + 전역 무패널티 공격 허용을 적용하되, 기존 `:suit-zone` 자산과 공존하도록 **공식 길드 전쟁(`WAR`)·결투(`DUEL`) 및 `GUILD_OUTPOST` 프로토스 실드 공성전을 합법 예외로 허용**한다.
     - **행성 궤도 우주 공간의 함선 간 전투(`:suit-guild-ships`)**는 `1.0 ~ 0.0` 전 구간에서 행성 내부가 아니므로 허용한다.
  4. **개인 보안 등급(`-20.0 ~ +5.0`), 자생적 밀수 경제 & 속죄 4트랙**:
     - 양수 구간(`0.0 ~ +5.0`)은 **경제·전투 혜택 없음**(순수 준법 기록·완충 버퍼). `0.0`에서 `-0.5` 하락마다 `1.0`부터 `0.1`씩 금지 구역이 확대되며(`-0.5`=`1.0`/모선 금지 → **자생적 무법지대 밀수 경제 형성**, `-3.0`=`0.5+` 고보안 봉쇄[입대 마지노선], `-5.5`=`0.0+` 전체 봉쇄), 물리 워프 차단 대신 진입 시 경고 후 AI 슈트 선제 요격으로 집행한다.
     - 일반 유저 학살 최저 하한은 `-10.0`이며(`-5.5 ~ -10.0`은 전역 상시 수배·모선 바자/Cargo 단계적 제재 심화), 외곽 보안 지부/원격 터미널에서 **① 금전 납부**(지수 체증 + 쿨다운/일일 상한 → 소각/`mothership_treasury`), **② 수배자 처치**(동길드·파티·반복·무장비 킬 차단), **③ `-3.0`까지 '모선의 전사' 입대**(임시 통행권 + 강제 복무, 탈영·재범 시 `-5.0` 이하 가중 추락 + 재입대 불가)로 복구한다.
     - 모선 시설·보급 거점·본체 직접 공격 시 `-10.1 ~ -20.0` 모선 직접 적대로 추락하며, **조직적 공격 기준 길드 연좌**(간부 참여·다수 `N명+` 합동·핵심 거점 완파; 1인 스파이 테러 차단, 공격 시점+최근 탈퇴 이력 추적)가 발동하고 시스템 금전 복구가 차단된다. 복권은 **④ 하이브리드 모선 의회 외교 거래**(`-10.1 ~ -15.0` 표준 배상 계약 자동 체결 / `-15.1 ~ -20.0` 의회 본회의 투표 가결 + 장기 보복 방지용 초고비용 법정 속죄 루트 병행)로만 수행한다.
  5. **시즌 말 대격변 사전 공작 & 2단계 도입 타임라인 (`ADR-020` 준수)**:
     - 모선 보급 거점 무력화 작전은 **시즌 말 대격변 준비 페이즈 한정 개방**(평시 보급 거점 무적·치안 불변)하며, `공격 루트 설정 → 모선 보급 거점 무력화(AI 슈트·궤도 무기 억제, 공격/연좌자 -10.0 미만 추락) → 대모선 특수 장비 확보 → 대격변 본전` 3단계와 방어측(`모선 시민·모선의 전사·의회`) 사수/복구전 및 유산 계승(`ADR-012`)을 결합한다.
     - **도입 시점**: 전역 전 `MC 26.3` 동결 및 완료 14모듈 백엔드 코드 무변경. **CBT ~ 시즌 1(행성 1종)**은 기존 단순 규칙(모선 안전구역 + 야생 약탈 + 길드 거점 프로토스 실드)으로 코어 검증하고, **시즌 2 / Phase 4(`:suit-planets`·`:suit-robotics` 합류)**에서 신규 JAR 증설 없이 기존 18모듈 카탈로그 내에서 정식 구현한다.

---

## ADR-025: Exposed ORM 제거 → `:suit-core` 순수 JDBC `SuitTransaction`

- **상태**: 채택 및 구현 (Accepted & Implemented, `2026-12-11` PR #36 `fix/structure-audit-followups` · `2026-12-12` `fix/pr36-review-hardening` 보강)
- **배경**: 구조 전수 감사 결과 Exposed DSL 테이블 정의는 `UsersTable` 1개뿐이었고, 모든 도메인 SQL은 이미 `jdbcConnection()` 위 `PreparedStatement`로 작성되어 있었다. Exposed는 `transaction {}` 경계 제공만을 위해 `:suit-core` JiJ 3개 JAR와 버전 결합 비용을 부담하고 있었다. 또한 PR #36 코드 리뷰에서 모든 `SQLException` 무조건 3회 재시도(결정적 `23*` 오류·`40P01` 데드락·`57014` 타임아웃 증폭 및 `commit()` 이후 모호한 실패 재시도)와 `ThreadLocal` 중첩 TX 풀 고갈 위험이 확인되었다.
- **결정**:
  - `DatabaseHandle.dbQuery { }`는 `SuitTransaction`(풀 커넥션 래퍼, `rollback()`·`rolledBack` 플래그 제공) 수신자로 `DatabaseHandle.executeWithRetry`를 통해 블록을 실행하고, 성공 시 커밋·예외 시 롤백한다. Hikari 기본 격리 수준은 `TRANSACTION_READ_COMMITTED`로 명시한다.
  - **재시도 정책**: `commit()` 진입 전 발생한 `SQLState == "40001"`(직렬화 실패, cause 체인 순회)에 한해 최대 `MAX_TX_ATTEMPTS = 3`회 재시도하며 경고 로그를 남긴다. 결정적 오류(`23*`, `42*`), 데드락(`40P01`), 타임아웃(`57014`), 연결 단절(`08*`), 그리고 `commit()` 시작 이후 예외는 절대 재시도하지 않는다(부작용 중복 및 데드락 은폐 차단).
  - **중첩 TX 및 중간 롤백 계약**: 동일 스레드의 `dbQuery`/`readOnlyJdbc` 중첩 호출은 `ThreadLocal<Int>` 깊이 가드로 즉시 `IllegalStateException` fail-fast 처리해 단일 커넥션 풀 고갈 데드락을 방지한다. 블록 중간 `rollback()` 호출 시 `rolledBack` 플래그가 기록되어 종료 시 불필요한 빈 `commit()`을 건너뛰며, `rollback()` 중 2차 예외는 원래 예외에 `addSuppressed`로 보존한다.
  - `SuitTransaction.jdbcConnection()` 확장으로 기존 호출부 시그니처를 유지하고, `exposed_version`·Exposed JiJ를 제거한다(JiJ `13 → 10`). `coreJarInJarLibs` 단일 목록이 `api`/`include`/`verifyCoreJarInJar`(누락 및 예기치 않은 JAR 양방향 실패)를 함께 구동한다.
  - **연관 경계 (`fix/pr36-review-hardening`)**: `dbQuery` 블록 외부 `var` 캡처·변이를 0건으로 제거해 재시도 시에도 상태 오염을 차단하고, `:suit-mothership` 의회 집행은 `CouncilDecreeExecutionPort.extractLockUserUuids` SPI로 도메인 독립 선잠금(`users` 무부호 정렬)과 `Savepoint` 기반 지연(`deferred`) 집행 격리를 강제하며, `/ops cataclysm route` 2단계 확인 및 비활성 시 비관리자 궤도 보안 의회 안건 제안 게이트를 추가했다.
- **결과**: 런타임 의존성 3개 축소 + 트랜잭션 재시도/중첩/롤백 계약의 단위·PG16 통합 검증 확보(`SuitTransactionContractUnitTest`, `DatabasePostgresIntegrationTest`). 신규 SQL은 계속 `PreparedStatement` + 명시적 `FOR UPDATE`/`FOR NO KEY UPDATE`로 작성한다(`INV-CNC-*`, `INV-MOD-002`).

---

## ADR-026: Mixin 현대화 · `javap` 베이스라인 · 동일 Primary R/W 벌크헤드 · 단일 JVM 캐시 정합성 & 운영 관측성 (`feature/adr026-mixin-cache-hardening`)

- **상태**: 채택 및 구현 완료 (`Accepted & Implemented` — `2026-12-12`, `feature/adr026-mixin-cache-hardening`, 기반 `origin/develop` @ `c3a758f` / PR #41; 신규 Flyway 마이그레이션 `0`건, JUnit `393/393`, `fastUnitTest` `192/192`, GameTest `20/20`, `15` 독립 JAR / `1,456` 클래스 / `40` 패키지 / `0` split)
- **배경**: `M5-4`(MC `27.x` 일괄 포팅) 대비 29종 Mixin의 유지보수 표면적·`@Redirect` 모드 충돌·Brigadier private-field 리플렉션을 제거하고, `ADR-025` 순수 JDBC(`SuitTransaction`) 기반 위에서 단일 JVM 스냅샷 캐시 일관성·읽기 풀 격리·DB 장애 관측성·빠른 순수 단위 테스트(`fastUnitTest`) 및 대규모 스케일 벤치마크(`scaleBenchmark`)를 스키마 변경 없이 확보한다.
- **결정 — 채택 (Adopted)**:
  - **Mixin 현대화 (`M-01` ~ `M-05`, `M-07`, `M-09`)**:
    - `M-01` Thin-Shell: 6종 Mixin의 도메인 로직을 외부 핸들러(`ZoneBoundaryGuard`, `SuitMixinHooks`)로 추출.
    - `M-02` MixinExtras (`@Redirect` `4 → 0`): `@ModifyExpressionValue`×1(`ZoneExplosionMixin`), `@WrapOperation`×2(`ZoneFallingBlockMixin`·`ZoneWitherGriefMixin`), `@WrapWithCondition`×1(`ZoneLavaMixin`). `@Overwrite` `0`건 유지.
    - `M-03` + `M-07` `javap` SHA-256 베이스라인 & 매니페스트: `scripts/mixin_manifest.py --check`로 [MIXIN_MANIFEST.md](../../MIXIN_MANIFEST.md)(`25` 타깃 클래스 · `45` 타깃 메서드 · `51` 인젝터) 및 `.agent/generated/vanilla_targets_baseline.json`(`15,207 B`, Mojang 소스·원시 바이트코드 **`0`바이트**)을 검증.
    - `M-04` `HelpCommandMixin.java`: `HelpCommand.register` `HEAD` 취소로 바닐라 `/help`를 억제해 `SuitCommandSystem.kt`의 Brigadier `removeRootLiteral` 리플렉션(`setAccessible`/`isAccessible` `0`건)을 제거.
    - `M-05` Option-B 축소 전용 allowlist & `verifyMixinConventions`: 신규/개정 Mixin은 Java를 강제하고 기존 Thin-Shell Kotlin Mixin **15개**만 축소 전용 allowlist로 동결(`14 Java + 15 legacy Kotlin = 29 Mixins`).
    - `M-09` `CoreCombatTagMixin` 은퇴 → Fabric API 이벤트: `CoreModuleBootstrap.onInitialize`에서 `ServerLivingEntityEvents.AFTER_DAMAGE` + `AFTER_DEATH`를 `CombatTagTracker.onLiving{Damaged,Killed}`에 등록(사망 타격 시 죽은 피격자 재태그 방지).
  - **테스트 루프 & 스케일 벤치마크 (`M-10`, `A-09`)**:
    - `M-10` `fastUnitTest` & 순수 단위/행위 GameTest 분리: DB 미사용 순수 단위 루프(`42` 스위트 / `192/192` 테스트 / `0` skipped, `build/test-results/fastUnitTest/` 격리) 및 실월드 행위 GameTest 4종 추가(`19` 정적 `@GameTest` + `1` 바닐라 기본 = `20/20`, `7.394s`).
    - `A-09` opt-in `scaleBenchmark`: `suit-integration-tests/src/scaleTest/kotlin`(`SnapshotScaleBenchmarkTest`, 기본 `./gradlew test` 및 RS-001 제외). 소규모 스모크(`zones=50, orders=100, guilds=10, items=50`) 기준 `seed=57.8ms | social cold=54.1ms warm=12.8ms heapDelta=0.05MB | zone cold=69.8ms warm=22.2ms heapDelta=0.13MB | bazaarSummary cold=10.9ms warm=2.8ms totalVol=5670` 검증 완료.
  - **DB 벌크헤드 · 관측성 · 게이트 · 캐시 정합성 (`A-04`, `A-08`, `A-10` 준비)**:
    - `A-04` 동일 Primary HikariCP R/W 벌크헤드: `ADR-025` 순수 JDBC `SuitTransaction`(`DatabaseHandle` 4-인자) 위에서 쓰기 풀(`suit-pg-pool`)과 동일 Primary 읽기 전용 풀(`suit-pg-read-pool`, `readOnlyRepeatableReadJdbc` — `REPEATABLE READ READ ONLY` + 중첩 TX 가드)을 분리. **명시적 `primaryRead` 분리 전 비동기 Read Replica 라우팅 금지**(인과/최신 읽기 훼손 방지).
    - `A-08` 앱 계층 DB 관측성: `observeQuery`로 슬로우 쿼리·SQLSTATE `40P01`(데드락)·`57014`(타임아웃/취소) 메트릭 계측 및 종류별 60s 단조 쿨다운 `DbHealthAlertSink` SPI(알림 경로 SQL `0`건).
    - `A-10` 준비: 6대 서킷 브레이커(`BAZAAR_TRADING`·`STORAGE_WITHDRAW`·`QUEST_PUBLISH`·`EVENT_SCHEDULER`·`ARMORY_COMMIT`·`VESSEL_WARP`) 배선 갭 보강(코인 수령·취소·`finish*`·`resolveStale*`·환불·진행 중 정산은 비차단 유지) + `DiscordModule` `StaleDeliveryAlertDeduplicator`(60m 재알림).
    - **단일 JVM 캐시 정합성 6건**: ① `Zone` dirty reconcile `100t → 20t`, ② `ZoneSnapshotCache` `bansByZone` 참조 재사용(`copy(version = ...)`), ③ `OpsCircuitBreakerRegistry` `20t` reconcile(`reset()` 보존), ④ `ZanzibarSnapshotCache`(4회 드레인 + `zookie.seq` 역행 가드, `SuitAuthzEngine.writeTuples` 외부 `var` 비변이 + `clear()` 보존)·`CombatDefinitionRegistry`·`PlanetSecuritySnapshotCache` `REPEATABLE READ`(`readOnlyRepeatableReadJdbc`), ⑤ `BazaarReadGuard` 유계 네거티브 캐시(`30s` TTL / `4,096` 상한).
- **유예 / 보류 (Deferred / Held)**:
  - `M-08` Canary 봇 (명시적 보류).
  - `A-01` PostgreSQL `LISTEN/NOTIFY` (`ADR-020` 3단계 멀티서버 스케일아웃 시점 도입).
  - `A-02` 테이블 분할 선택적 리프레시 (구역 규모 확대 시 재검토).
  - `A-05` `ColdStartMarketMaker` 변동성 브레이커 (스케줄러 배선 및 CBT 실거래량 확보 후 도입).
  - `A-06` 바자 14일 TTL (별도 `economy V3` PR에 `BK-013`/`BK-041`과 합본).
  - `A-10` 자동 세이프모드 트립 (`INV-CNC-005` 자가 DoS 루프 방지).
- **기각 (Rejected)**:
  - `M-06`: `M-04`(`HelpCommandMixin`)로 대체됨.
  - `A-03` 단순 동기 Redis `EphemeralStatePort`: 서버 스레드 블로킹 I/O로 `INV-THR-001` 위반. 의미별 분리 유지(`PlayerSettingsStore`는 PG 영속, `inFlightPlayers`·`SingleBlockEditorLock`은 청크/노드 로컬).
  - `A-07` PG 16 월별 파티셔닝: `bazaar_settlements.trade_id` FK 및 `authz_changelog` `MAX(zookie_seq)`(`INV-AUTHZ-002`)와 충돌하며 `pg_partman` 미설치.

---

## ADR-027: 비대체 경매장 · 슈트/건축 전시장 · 모선 국고 수수료 통합 · 운영/수령함 3종

- **상태**: 1단계 채택 및 구현 완료 (`Accepted & Implemented (Phase 1)` — `2026-12-13`, `feature/auction-showroom-and-ops` @ Phase 1 `W1`–`W6`; `Phase 2` `:suit-construction` 16번째 JAR / BPO·BPC·외부 탐방장은 명시적 유예, [auction_showroom_and_ops_spec.md](../specs/auction_showroom_and_ops_spec.md), [auction_showroom_and_ops_plan.md](../plans/auction_showroom_and_ops_plan.md))
  - Phase 1 검증 요약: `economy V3` + `mothership V5` (`36` 마이그레이션 + `36` 롤백 `UP→DOWN→RE-UP`), `15 JAR / 1,635 classes / 44 packages / 0 split`, `424/424` JUnit (`91` 스위트, `0 skipped`), `207/207` `fastUnitTest` (`46` 스위트), `22/22` GameTest (`8.835s`), `29 Mixins` 불변(`0` 신규 Mixin)
- **배경**: 바자(`:suit-economy`)는 대체 가능한 원자재에 한정되며, 슈트·코어·파츠·SF 무장·청사진 등 비대체 자산을 거래할 경매장과 GUI 외 물리 전시 공간이 필요하다. 또한 하이픽셀형 실전 운영 보안(경제 이상치 Discord 경보, 원장 감사, 통합 수령함)을 기존 PG16/Outbox 인프라 위에 과잉 차폐 없이 통합하고, 바자·경매장 수수료를 모선 공공 국고(`mothership_treasury`)로 일원화한다. *(중복 `suit_uuid` 런타임 차단: [`ActiveSuitOwnershipTracker`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWornStateRegistry.kt) 기구현)*
- **결정**:
  1. **2단계 도입**:
     - **1단계 (`W1`–`W6` 구현·검증 완료)**: 운영/UX 3종(5분 `readOnlyJdbc` + 60분 중복 억제 **경보 전용** Discord 이상치 감시, `/ops audit <player>`, `UnifiedClaimPort` `/claim` + `/menu` 연동), 7대 서킷 브레이커 `GATE_AUCTION_TRADING`(`0` 마이그레이션), 바자(`bazaar_trades.treasury_swept` + `bazaar_treasury_sweeps` `FOR UPDATE SKIP LOCKED` 무손실 커서 스윕) + 경매장(`MothershipTreasuryPort` 직접 입금) **모선 국고 귀속 일원화**, `BIN`+`AUCTION`(스나이핑 방지 연장·잡템/저주/암호화/16 KiB NBT 차단·`COUNCIL` 조정 가능 수수료/상한/기간) `economy V3`, 모선 슈트 럭셔리 경매 부스 + 자동 트렌드/추천 메타 부스(`SLB1:` 가져오기 & 파츠 시세 조회, `mothership V5`).
     - **2단계 (`:suit-construction` 16번째 독립 JAR — Deferred)**: 원작자 마스터 BPO 보유 + 재복사 불가 BPC 에디션(`construction V1`), 모선 외부 `SAFE_HARBOR`/`ADMIN_PUBLIC` 공용 패드 위 **정화 실블록 틱 배치** 기반 "홀로그램" 탐방장(대량 엔티티 랙 방지, `:suit-zone` 20 Mixin으로 기반암 수준 무파괴 강제).
  2. **0-Mixin · 전역 락 DAG 유지**: 전 영역 신규 Mixin `0`건(`ADR-026` 29종 유지)으로 설계하고, 입찰 상회 시에도 `lockUsersCanonical(UUID 오름차순)` → `mothership_treasury` → `auction_listings` 단조 DAG로 `40P01` 데드락을 배제한다.

---

## ADR-028: 모선 8대 서비스 3-모드 거버넌스 · Day-1 코어 루프 · 시스템 UX 정합화 · 바닐라 커맨드 메모리 언로드 (`/ops vanilla`)

- **상태**: Accepted & Implemented (`feature/adr028-governance-and-day1-ux`, merged with `origin/develop` @ `5100f51` PR #46, **3-Mixin** 추가 [`VanillaCommandRegistryMixin`, `BrigadierCommandNodeMixin`, `TeamMsgCommandMixin`; PR #46 `MsgCommandMixin` 포함 총 **33종 / 48타깃**] · `core V3` + `economy V4` + `mothership V6` + `news_quest V4` + `exosuit V6`, [mothership_governance_and_day1_ux_spec.md](../specs/mothership_governance_and_day1_ux_spec.md))
- **결정 요약**:
  1. **모선 8대 공공 서비스 3단계 거버넌스 전환 & 마스터 스위치 (`INV-GOV-001`, `INV-GOV-002`)**:
     - 초저인구 오픈 초기(의회 부재)와 대규모 성장 이후에도 전문성·긴급 대응이 필요한 구간을 구분하기 위해 `MothershipGovernanceService` 8대 도메인(`bazaar`, `auction`, `showroom`, `treasury_events`, `safezone_armory`, `civic_sanctions`, `navigation_security`, `council_appointments`) 각각을 `OPERATOR`(기본값 · 운영자 직할) / `SUPERVISED`(의회 발의·가결 후 `AWAITING_OPS_REVIEW` 운영자 승인) / `COUNCIL`(의회 자치 `AUTO_ENACT`; 단 궤도 보안 법률 `planets.law.*`는 `INV-MSH-002` 불변조건상 항상 `OPS_MANUAL_REVIEW` 유지)로 독립 전환한다.
     - `mothership.governance.master_mode` (`PER_SERVICE` / `OPERATOR`) 비상 마스터 스위치로 개별 서비스 설정값을 보존한 채 전 도메인을 즉시 `OPERATOR`로 오버라이드할 수 있으며, `MothershipGovernanceRegistry`가 `AtomicReference<SystemParameterSnapshot>` 위에서 무잠금 $O(1)$으로 판정한다.
     - `MothershipService.finalizeProposal`/`enactPassedProposal`은 가결·집행 시점에 실시간 거버넌스 모드를 재검증하며(`C-03`), `SUPERVISED`는 `OpsSanctionService` 비운영자 직접 `CIVIC` 제재 및 `OpsEventSchedulerService` `EventHostTier.COUNCIL` 국고 이벤트를 차단해 `COUNCIL`에서만 직접 허용한다(`Q2`/`H-01`). `SuitConfigCommand.sensitiveRedirectCommand`는 `mothership.governance.*`/`core.vanilla_commands.disabled`/`planets.orbital_security_enabled`의 `/ops config set` 직접 변경을 차단한다(`H-02`).
     - 운영자는 `/ops governance status|master|set` (`OpsConfirmRegistry` 2단계 확인 + 감사 로그), `/ops council veto|approve|reject`, `/ops hub move|security|config`로 모든 모선 정책을 직접 제어할 수 있다.
  2. **Day-1 코어 플레이 루프 · 스타터 코어 터미널 · 바자 14일 TTL (`INV-BAZ-TTL`, `INV-CORE-ONCE`, `core V3` · `economy V4` · `mothership V6` · `news_quest V4` · `exosuit V6`)**:
     - `core V3`: `mothership.governance.*` / `mothership.starter_supply.enabled` / `bazaar.order_ttl_days`(`14`) / `core.vanilla_commands.disabled` 시드 및 `player_ui_settings` 테이블(`/settings` 반동 킥 DB 영속화 · `PlayerSettingsStore` 단조 `joinEpoch` 가드 `M-03`) 추가; `CorePlayerJoinListener`가 `isFirstJoin` 기반으로 신규·복귀 환영 메시지와 클릭형 `[메인 메뉴]`/`[초보자 퀘스트]`/`[모선 허브]` 칩 제공.
     - `StarterSupplyProviderPort` SPI(`:suit-core` ↔ `:suit-exosuit`·`:suit-combat`·`:suit-storage` ↔ `/hub supply` `MothershipStarterSupplyGui`, `suit_core_mk1` 제외): `mothership_starter_deliveries`(`mothership V6`, `DELIVERING → DELIVERED / REFUNDED`) 2단계 원장으로 `users` → `mothership_treasury('MAIN')` 이체 및 만석/종료 시 `STARTER_REFUND` 즉시 전액 자동 환불을 무중복 보장한다(`C-04`).
     - `exosuit V6` (`Q3`/`Q3b`): `suit_cores` DB 사전 등록(`INV-CORE-ONCE`)을 유지한 채 `suit:starter_core_terminal` Polymer 블록(`StarterCoreTerminalBlock`) + `suit_starter_core_grants`/`audit`(`STARTER_CORE_GRANT`) + `/ops suit starter-*` CLI + 의회 거버넌스/`ResearchGate`/`part_id` 검증기가 적용된 `suit.starter_core.*` 파라미터를 제공한다.
     - `news_quest V4`: `quest_delivery_refunds` 3단계 원장(`QuestDeliveryRefundService`) 및 `QuestCommand.isExactPlainVanillaStack`으로 의뢰 정산·바닐라 판정을 강화한다(`H-09`/`H-10`). `economy V4`: `bazaar_orders.expires_at` + `idx_bazaar_orders_active_expires` + `EXPIRED` + `EXPIRE_BUY_REFUND`/`EXPIRE_SELL_RETURN` + 기초 원자재 10종 시드(`A-06`), `BazaarService.expireDueOrders`(`FOR UPDATE SKIP LOCKED`) 0-보관료 만료 처리.
  3. **시스템 UX·소셜 차단·행성 지상 공범 규칙 & 무기고 보호**:
     - `SuitTelemetryApi.publishActionBar` (`CRITICAL_ALERT > SHIELD_COMBAT > EXOSUIT_TELEMETRY > STATUS_PASSIVE`)로 ActionBar 중재 일원화(직접 `sendOverlayMessage` 호출 `0`건), `SuitTabListUpdater` (`40`틱 무잠금 집계), `SuitGuiLayout`/`SuitUiSounds` 전 GUI 통일, `/friend block|unblock|blocklist`(`SocialWhisperFilterPort` + `MsgCommandMixin` `@WrapMethod`, `Q6`/`M-06`), `SocialChatRouter` `§` 제거(`M-05`), `ArmoryStationBlockEntity` `ownerUuid` 보호, `PlanetsModule` 행성 지상(`!isMothershipInterior && !isOrbitalSpace && tier in {HIGH_SEC, LOW_SEC}`) 수리빔 공범 처벌 한정(`Q1`/`C-02`).
  4. **미사용 바닐라 커맨드 메모리 언로드 & `/ops vanilla` 온디맨드 핫로드 공간 (`INV-VCM-001`)**:
     - `VanillaCommandRegistryMixin`(`@Inject Commands.<init> RETURN`) + `BrigadierCommandNodeMixin`(`@Mixin(CommandNode.class)` `SuitMutableCommandNodeDuck` 비반사 제자리 `RootCommandNode` 변이 — `CommandDispatcher` 동일성·리다이렉트 보존) + `TeamMsgCommandMixin` (`/teammsg`/`/tm` `CHAT_MUTE` 제재·`mc_teammsg` 감사) + `SuitMutableCommandsDuck`으로 리플렉션(`.setAccessible`) 없이 기본 27종(`/me`, `/execute`, `/return`, `/function`, `/data`, `/scoreboard` 등)을 부팅 시 제거하고 `core.vanilla_commands.disabled`(`core V3`)에 영속화한다.
     - 관리 대상 45종(`27` 기본 언로드 + `18` 기본 유지) 외 코어·보안 48종(`stop`, `help`, `msg`, `tell`, `w`, `say`, `op`, `gamemode` 등)은 `PROTECTED_CORE_COMMANDS`로 영구 보호하며, `execute`·`return` 루트 포인터 참조 누수를 차단한다.
     - `/ops vanilla [gui|list|enable|disable|reset]` CLI, 잠긴 9×6 `VanillaCommandManagerGui`, `/ops` 대시보드 22번 슬롯으로 런타임 무중단 핫로드·언로드 및 접속 플레이어 `ClientboundCommandsPacket` 즉시 동기화를 제공한다.
  5. **향후 2차 Deferred**: 물리 실물 UX·`SuitPostEffectAdapter`, 인벤토리 직접 입출고 GUI(`/cargo`), 의회 전용 GUI.

---

## ADR-029: 전역 아키텍처·핫패스·DB·인프라 최적화 및 토글형 0-Mixin 바닐라 런타임 정책

- **상태**: Accepted & Implemented (`perf/adr-029-arch-optimization`, `core V4` + `economy V5`, `0` 신규 Mixin)
- **배경**: 코드·MC `26.3` 바이트코드 전수 감사 결과, 바닐라 기능 축소보다 앞서 해결해야 할 유휴 `22.5 GB/day` WAL 디스크 고갈(`ColdStartMarketMaker`), `ZanzibarSnapshot` `O(B)` 선형 밴 스캔, 전투 트레이서 파티클/NBT 복사/암호키 스캔 폭주, `Lithium` 동순위 호퍼 보호 우회 위험, 경제 주기 풀스캔 인덱스 부재, 그리고 `ServerLevel.getGameRules()` 전역 공유·`PAUSE_WHEN_EMPTY_SECONDS > 0` 스플릿 브레인 함정이 적발되었다.
- **결정 요약**:
  1. **인프라·WAL·백업 (`ops/`)**: `UserRepository.ensureSystemUserExists` + `ColdStartMarketMaker` `systemUserEnsured` 캐시 및 COIN/ITEM 사전 읽기 체크로 유휴 WAL 폭주 제거(`D-2`). `docker-compose.prod.yml`에 PG16 `archive_timeout=300`·`wal_compression=lz4`·NVMe/autovacuum 튜닝(원본 24-hex 파일명 유지) 및 Java 25 `-XX:+UseZGC -XX:+UseCompactObjectHeaders` 기본(+ JEP 521 Generational Shenandoah 비교 스크립트 `ops/scripts/bench-jvm25-gc.sh`), MC `26.3` `lz4`/`SYNC_CHUNK_WRITES=FALSE`/`PAUSE_WHEN_EMPTY_SECONDS=0` 고정. `ops/config/mc-sync/config/lithium.properties`(`mixin.block.hopper=false`, `itzg /config` 쓰기 가능 동기화) 및 `ops/config/servercore.toml`(`wake_up_inactive = true`) 추가. `backup-dual-store.sh` 온라인 경고 및 `tar` exit `1` 무결성 검증(`gzip -t` + `world/level.dat`) 처리(`D-1`).
  2. **핫패스·Mixin 충돌·DB 안정화**: `ZanzibarSnapshot` `O(1)` direct/wildcard/userset 인덱스(`H-1`), `CombatWorldRuntime` `CustomData` 참조 단락·트레이서 버젯(`48`/틱, `6`스텝, `64m`)·`levelByDimCache`·전투 활성 시 LagComp 기록·32m AABB 분할(`H-2`/`H-3`/`H-6`), `SuitFlightController.hasCachedMatchingKey` 공유 및 HUD 차분·스태거(`H-3b`/`H-10`), `SuitWeaponController` 8스텝/`64m`, `ZoneHopperMixin`/`ZoneMinecartHopperMixin` `priority=500` + `entityInside` 가드(`M-1`), `ZoneBoundaryGuard` 빈 리스트 가드(`M-3`), `ServerGamePacketListenerCombatMixin` `ackBlockChangesUpTo`(`M-2`), `ZoneItemPickupMixin` `hasPickUpDelay()`(`H-12`), `ZoneSnapshotCache.hasPotentialHopperZoneAt`(`H-8`), `ZoneEnforcementTicker` 비착용자 스킵 및 경계 파티클 예산(`H-5`/`H-9`), `PlanetarySecurityEvaluator` 스냅샷 참조 캐시(`H-4`), `NewsQuestModule` 2초 채굴 디바운스(`H-7`), `economy V5` 누락 인덱스 4종(`D-3`), `DatabaseManager` `lock_timeout=5000`/`idle_in_transaction_session_timeout=15000` + `DiscordOutboxWorker`/`OpsEventSchedulerService` 읽기 사전 체크(`D-4`).
  3. **토글형 0-Mixin 바닐라 런타임 정책 (`core V4` · `VanillaRuntimePolicyGuard`)**: `core.vanilla.*` 4개 파라미터와 `suit:vanilla_policy` 후순위 Fabric 이벤트 페이즈로 안전 GameRules 8+1종(`SPAWN_MOBS`/`RANDOM_TICK_SPEED`/`ADVANCE_WEATHER` 미변경), 주민 거래 차단(`CONSUME` + `MAIN_HAND` 안내 + 관리자/이름표/스폰알 예외), 네더/엔드 포털·차원 진입 차단(토글 가능)을 구현.
  4. **후속 목표 (`suit-hq` & `roadmap.md`)**: 네더/엔드 컨셉 SF 행성·우주 구역 + 대체 자원 공급표(`TBD`) 등재, 모선 허브 Zero-Sim 전용 차원(`DimensionType` + `minecraft:the_void`, 0-Mixin) 별도 태스크로 분리.
