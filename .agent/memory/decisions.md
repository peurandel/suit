# Architecture Decision Records (ADR)

Suit 프로젝트의 주요 아키텍처 및 운영 결정을 기록합니다.
`ADR-001 ~ ADR-009` 전문은 [decisions_archive.md](../history/decisions_archive.md)에 보관되어 있으며, 이 문서에는 **전체 요약 인덱스**와 **최근/활성 ADR(`ADR-010+`)**만 유지합니다.

## ADR 인덱스

| ID | 제목 | 상태 | 상세 위치 |
|---|---|---|---|
| ADR-001 | PostgreSQL SSOT 및 `FOR UPDATE` 최종 동시성 경계 | Accepted | [archive](../history/decisions_archive.md#adr-001-postgresql을-단일-진실-원천ssot-및-최종-동시성-경계로-채택) |
| ADR-002 | 서버 스레드(`server.execute`)와 DB I/O(`Suit.ioScope`) 분리 | Accepted | [archive](../history/decisions_archive.md#adr-002-서버-스레드와-db-io-스레드-경계-분리) |
| ADR-003 | 저장소 루트 `AGENTS.md` 프로젝트 규칙 SSOT 일원화 | Accepted | [archive](../history/decisions_archive.md#adr-003-저장소-루트-agentsmd를-프로젝트-규칙-ssot로-일원화) |
| ADR-004 | 아이템 정산 3단계(`AVAILABLE→DELIVERING→DELIVERED`) & stale 미자동재지급 | Accepted | [archive](../history/decisions_archive.md#adr-004-아이템-정산-3단계-상태-전이-및-오래된-delivering-자동-재지급-금지) |
| ADR-005 | 통합 테스트 전용 `SUIT_TEST_DB_*` 격리 (비폴백) | Accepted | [archive](../history/decisions_archive.md#adr-005-통합-테스트-전용-db-자격-증명suit_test_db_-격리) |
| ADR-006 | Minecraft `26.3` (Unobfuscated) · Loom `1.19` · Java `25` · Kotlin DSL | Accepted | [archive](../history/decisions_archive.md#adr-006-minecraft-263-비난독화--fabric-loom-119--java-25--kotlin-dsl-채택) |
| ADR-007 | Flyway 버전 마이그레이션(+ 명시적 롤백 SQL) & HikariCP 채택 | Accepted | [archive](../history/decisions_archive.md#adr-007-flyway-버전-관리형-sql-마이그레이션-및-hikaricp-커넥션-풀-채택) |
| ADR-008 | Polymer 슈트 UUID 영속화, 3단계 지급 보존, 사망 Permadeath & 2% 거래세 | Accepted | [archive](../history/decisions_archive.md#adr-008-polymer-기반-슈트-uuid-영속화-3단계-지급-보존-및-착용-사망-permadeath-파이프라인) |
| ADR-009 | 운영 DB 명시 설정 강제(`A-05`) & `ServerSessionGuard` 런타임 검증 | Accepted | [archive](../history/decisions_archive.md#adr-009-운영-환경-db-명시-설정-강제a-05-및-serversessionguard-기반-스레드세션-불변조건-런타임-검증) |
| ADR-010 | 캐리어 `CUSTOM_DATA["suit"]` 자기완결, `SBP1:` 설계도, 동적 변수, 암호화 키 | Accepted | 본 문서 하단 |
| ADR-011 | 물리 무기고 워크벤치, 4부위 갑옷, 4대 전개 모드, 나노입자, 전투 핫바, 사망 드롭 | Accepted | 본 문서 하단 |
| ADR-012 | 마스터 비전 정렬 (대격변 소프트 시즌·3계층 함선·Polymer 산업·정치 분리·언론) | Accepted (결정 2 일부 `ADR-015`로 개정) | 본 문서 하단 |
| ADR-013 | 무기고 단일 TX 커밋·`armory_deliveries`·`V6` 양방향 복합 FK·워크벤치 책임 분리 & 기획 정합화 | Accepted | 본 문서 하단 |
| ADR-014 | Gradle 멀티모듈 기반 통합 사회(`social`)·계층형 3D 보호구역(`zone-protection`)·TaCZ 서버사이드 전투(`combat-ballistics`) 플랫폼 전환 | Accepted | 본 문서 하단 |
| ADR-015 | 행성 길드 거점 보호구역 허용(`ADR-012` 결정 2 개정)·길드 RBAC/외교 `Phase 3P` 이관·전투 핫바 표기 통일 | Accepted | 본 문서 하단 |
| ADR-016 | Suit 특화 동적 보호구역 엔진(`:zone-protection`): Shield Timer 공성·선체 보존형 약탈·검문소·슈트 안전 전환·정밀 `WITHDRAW_ONLY` 임대 | Accepted | 본 문서 하단 |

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
  1. **정체성 & 대격변 소프트 시즌**: 살아있는 SF 가상 사회, 1인 개발(+AI)·점진적 협업 모듈형, 시즌 말 대격변 방어전 성공 시설 + 청사진·명성·역사 계승(일반 경제·장비 초기화).
  2. **계층형 약탈 & 다목적 슈트**: 야생·외부 행성 100% 무보호 약탈(절대 보호는 모선 중앙은행·정산함·소형 개인 락커만). 수평 중심 기술 발전 및 채굴·건축·공병·탐사 다목적 슈트 모듈 확장(슈트 단독 우주 항해 금지 유지). **→ `ADR-015`로 일부 개정: 행성 위 길드 소유 거점은 길드 함선과 동일한 보호 상태 머신을 적용한다.**
  3. **3계층 함선 & 등급별 행성**: 모선 + 길드 함선(마인팜·승선권/객실 임대·선체 영속/모듈 파손 결투) + 소형 개인정(워프·소형 작업실만). 저/중/고위험 외부 행성.
  4. **노-레드스톤 Polymer 산업 & 공장 AI 경쟁/분업형**: Polymer 산업 설비 블록(시간차 지연 연산)으로 함선 자동화, 공장 AI(기본 보급·유동성)와 길드 설비(특화 중간재·부품) 분업.
  5. **건축 이설·오픈 설계도·5대 비전투 전문직**: 틱 분할 자동 시공, 비전투·고비용·창고 제외 제한적 구조물 이설, 자유 복제 오픈 설계도(커미션 수익), 5대 비전투 직군(상인·엔지니어/해커·함선 오퍼레이터·언론/큐레이터·정치/외교).
  6. **탄력 통화 & 길드/의회 분리**: Faucet(공장 AI 매수·모선 공공 조달) / Sink(중앙은행 금리·동적 세율). 길드(산업·군사·경제)와 개인 기반 모선 의회(1인 1표/명성) 분리.
  7. **이원화 언론 & 사회적 명성 계승**: 크로니클러 AI(공개 DB 원장만 수집, 비공개 채팅·비밀 좌표 금지) + 독립 플레이어 언론. 시즌 계승 명성은 사회적 가치로만 유지.

---

## ADR-013: 무기고 단일 TX 커밋·`armory_deliveries`·`V6` 양방향 복합 FK·워크벤치 책임 분리 및 `ADR-011/012` 런타임 정합화 (`Phase 3A-1.5`)

- **상태**: 채택 및 구현 완료 (`2026-12-01`, `18개 스위트 77/77 통과`)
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
  3. **`zone-protection` (계층형 3D 구역 + 함선 상태 + 만료형 임대)**: 차원/3D AABB/다각형 부모-자식 상속·우선순위·청크 해시 O(1) 공간 인덱스를 구축하고, 함선 동적 상태(`SAFE_HARBOR`/`RESTRICTED`/`DUEL_COMBAT`/`BREACHED`), 경계 교차 방어(쌍방향 PvP·전투 태그 진입 차단·피스톤/폭발/유체/화재/NPC 보호), 만료형 임대/승선권(`zone_leases`)을 1급 모델로 내장해 `C-2`/`H-10`을 완전 종결한다.
  4. **`combat-ballistics` (바닐라+Polymer TaCZ 서버사이드 엔진)**: 엔티티 미스폰 가상 탄도체(탄속·낙차·항력·거리 감쇠·헤드/몸통/사지 히트박스·`armor_ignore`·엄폐물 관통·히트스캔 공존), 실물 탄약·약실(+1)·전술/완전 재장전(`F`)·ADS(좌클릭)·패킷 반동·5부착물 슬롯, 탄환 전용 i-frame 우회 및 최대 150ms 핑 보정(현재 월드 벽 차폐 강제)으로 슈트 포구·보병 총기·포탑·함선 무장을 단일 파이프라인에 통합한다.
  5. **구현 순서**: ① 멀티모듈 전환 + `social` → ② `zone-protection` → ③ `combat-ballistics` → 이후 `Phase 3A-2` 및 `core-design` 순으로 진행한다.

---

## ADR-015: 행성 길드 거점 보호구역 허용(`ADR-012` 결정 2 개정) · 길드 RBAC/외교 `Phase 3P` 이관 · 전투 핫바 표기 통일 (`2026-12-02`)

- **상태**: 채택 (Accepted — `Phase 3P` 착수 전 기획 최신화)
- **배경**: `ADR-012`는 "야생·외부 행성 100% 무보호 약탈"을 정했으나, `ADR-014` 계획서는 보호구역 엔진 대상에 "행성 거점"을 포함해 충돌했다. 또한 길드 RBAC·외교·용병 계약이 `Phase 3B`와 `Phase 3P Stage 1`에 중복 배치되어 있었고, 전투 핫바 1번 슬롯 표기가 `1=포구`(`ADR-011`/3A-1)와 `1=주장비`(`ADR-012`)로 갈라져 있었다.
- **결정**:
  1. **행성 길드 거점 보호 (`ADR-012` 결정 2 개정)**:
     - 행성 위 **길드 소유 거점**은 `zone-protection`의 길드 소유 구역(`GUILD_OUTPOST`)으로 등록할 수 있으며, **길드 함선과 동일한 동적 상태 머신**을 적용한다: 평시 `SAFE_HARBOR`(물리 보호), 판돈 결투 또는 외교 `WAR` 선포 후 **유예 시간 종료 시 `BREACHED`로 전환되어 약탈 허용**.
     - 길드 거점으로 등록되지 않은 야생/외부 행성의 기지·창고·시설은 기존대로 **무보호 약탈 대상**(`DIMENSION` 기본 규칙)으로 유지한다.
     - **보존 문화재**는 기존 `ADR-012`대로 물리 보호 없이 모선 차단·현상금 사후 응징만 적용한다.
     - 거점 보호 유지비·행성 등급별 차등·거점 수/면적 상한·무소속 개인 거점 보호는 **현 시점 미채택**(필요 시 밸런스 단계에서 `system_parameters`로 재검토).
  2. **길드 범위 재배치**: 길드 RBAC·외교(`ALLY`/`NEUTRAL`/`HOSTILE`/`WAR`/`MERCENARY`)·용병 계약은 `Phase 3P Stage 1 (social)`에서 구현한다. `Phase 3B`에는 길드 공동 금고·3계층 함선 인스턴스·선체 영속 결투 등 경제·함선 측 기능만 남긴다. 의회 정치 분리(`ADR-012` 결정 6)는 그대로 유지한다.
  3. **전투 핫바 표기 통일**: 가상 핫바는 `1=주장비(포구 무장 또는 유틸 주모듈), 2..N=전술/유틸, 9=해제/도킹/나노 수납`으로 통일한다. `Phase 3A-1` 현재 구현에서 1번 주장비는 포구 무장이며, 유틸 주모듈 배치는 `Phase 3A-2` (`REQ-3A2-006`)에서 개통한다.

---

## ADR-016: Suit 특화 동적 보호구역 엔진(`:zone-protection`) — Shield Timer 공성·선체 보존형 약탈·검문소·슈트 안전 전환·정밀 `WITHDRAW_ONLY` 임대 (`2026-12-02`)

- **상태**: 채택 (Accepted — `/grill-me` 3라운드 합의, 상세 계획: [phase3p_stage2_zone_protection_plan.md](../plans/phase3p_stage2_zone_protection_plan.md))
- **배경**: 기존 WorldGuard류의 정적 테러 방지 플러그인만으로는 Suit의 모선·길드 함선·행성 길드 거점(`ADR-015`)·임대 객실·슈트 무장/비행 정책·공성/결투 루프를 포괄할 수 없다. 또한 글리치 감사의 `C-2`(모선 안전구역 전면 보호)와 `H-10`(경계 캠핑·NPC 보호)을 단일 통합 엔진으로 완전 종결해야 한다.
- **결정**:
  1. **2계층 DB/좌표 구역 모델 + 하위 호환 브릿지**: 모든 구역(`DIMENSION`, `MOTHERSHIP`, `ADMIN_PUBLIC`, `GUILD_SHIP`, `GUILD_OUTPOST`, `GUILD_SUBZONE`)은 PostgreSQL `V8` 3D 좌표(`AABB_3D`, `CYLINDER_Y`, `POLYGON_2D_WITH_Y`, `DIMENSION`)와 청크 해시 O(1) 무잠금 스냅샷(`INV-ZONE-003`)으로 관리한다. DB에 `MOTHERSHIP` 구역이 없을 때는 기존 `mothership.safezone.*` 동적 파라미터를 가상 `CYLINDER_Y` 구역으로 투영해 100% 하위 호환을 유지하면서 전면 경계 방어를 즉시 활성화한다.
  2. **Shield Timer 공성 & 선체 구조 보존형 약탈 (`INV-ZONE-004`)**: `GUILD_SHIP`/`GUILD_OUTPOST`의 `BREACHED` 전이는 판돈 결투(`DUEL_COMBAT`) 또는 `WAR` 유예 종료 + 방어측 지정 취약 시간대(`zone_shield_schedules`, 변경 시 48시간 지연·`WAR` 중 잠금)에서만 발생한다. 강습 시 선체/외벽(`BLOCK_BREAK=DENY`)은 보존하고 컨테이너·문·설비 상호작용 및 브리칭 태그(유리·목재·문 등)·`MODULE_BAY` 구획 파괴만 허용한다.
  3. **출입 통제 & 검문소**: 미인가 진입(추방자·승선권 미소지·전투 태그)은 경계에서 즉시 차단(넉백/엔더진주·후렴과 차단)하고, 내부 잔류자는 유예 카운트다운 후 `EVICT_TO_POINT`(퇴거 좌표 이동) 또는 `MARK_TRESPASSER`(보호 해제·방어측 교전 허용)로 분기한다.
  4. **슈트·설비 안전 전환 (Graceful Disarm)**: `SUIT_COMBAT_MODE=DENY` 구역 진입 시 전투 모드를 자동 해제하고, `SUIT_FLIGHT=DENY` 구역 진입 시 신규 추진 점화를 차단하며 비행 중 진입자는 짧은 감속·낙하피해 면제 후 안전 착륙시킨다. `ARMORY_STATION` 플래그로 기존 `suit.armory.require_zone`을 통합한다.
  5. **유저 자치 Sub-zone & 정밀 `WITHDRAW_ONLY` 반출 유예 (`INV-ZONE-002`, `INV-ZONE-005`)**: 길드 `ZONE_MANAGE` 권한자가 부모 경계 100% 내부·형제 비겹침 조건 하에 하위 구역을 분할·임대한다. 만료 시 `EVICTION_GRACE` 유예 동안 세입자는 컨테이너→인벤토리 **꺼내기만 허용**(컨테이너 투입·스왑·드래그·블록 설치·호퍼 차단)하고 임대인의 무단 수거도 차단한다. 최종 만료 시 1회성 `ZoneEvictionHandler` SPI와 감사 이벤트를 발행해 Phase 3B 정산/에스크로 이관과 결합한다.
  6. **풀 UX 패키지**: 구역 출입·상태·무단침입 카운트다운 ActionBar 배지, `/zone view` 3D 파티클 경계 시각화, 운영자·길드(`ZONE_MANAGE`)·유저용 `/zone` 명령어 세트를 Stage 2에 포함한다.
