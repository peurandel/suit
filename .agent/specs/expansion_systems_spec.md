# Feature Spec: 확장 핵심 시스템 통합 명세 (Storage · Mothership/Research · News/Quest · Construction · Robotics)

- **상태**: `develop` @ `3400638` (PR #30) 동기화 (`ADR-018 ~ ADR-023` — `M3`·`M4`·`M5-3`·PR #29~#30 도메인 구현 완료, Phase 4 동결 항목 `[향후 계획]`)
- **작성일**: `2026-12-03` (개정 `2026-12-07` — 구현 델타 반영)
- **관련 로드맵 마일스톤 (`ADR-020 ~ ADR-023`)**:
  - **`M3` `[구현 완료]`**: `:suit-storage` (`storage V1~V3` + PR #29 `suit:nbt_storage`) · `:suit-research` (`research V1`, `ResearchGate` SPI 포함)
  - **`M4` · `M5-3` `[구현 완료]`**: `:suit-vessel-core` (`vessel V1`) / `:suit-mothership` (`mothership V1~V3`) / `:suit-guild-ships` (`guild_ships V1~V2`, 3D 건축 제외) · `:suit-news-quest` (`news_quest V1~V3`, 선에스크로 계약·3대 캠페인 퀘스트 원장 한정)
  - **전역 전 동결 → 전역 후 3단계 확장 `[향후 계획]`**: `:suit-news-quest`(3축 언론·광고·수동 승인·아이템 보상) · `:suit-construction` · `:suit-robotics`
- **선행 문서**: [modular_jar_architecture_spec.md](modular_jar_architecture_spec.md) (`ADR-017`), [decisions.md](../memory/decisions.md) (`ADR-011 ~ ADR-023`), [roadmap.md](../plans/roadmap.md), [invariants.md](../invariants.md)

---

## 1. `suit-storage`: 2계층 저장소 (DB 가상 Cargo/선반 + Item 내부 저장소) `[구현 완료 / 일부 미배선]`

### 1.1. 목적 및 세계관 배경
- 서버 내 외부 행성·야생에는 절대 안전이 보장되는 영구 개인 공간이 존재하지 않는다. 따라서 **모선(Mothership)** 자체가 공용 물류 시설인 **Cargo(가상 창고/선반)**를 운영하며, 바자 판매 등록 아이템 역시 세계관 컨셉상 모선 Cargo로 이관되는 것으로 서술한다.
- **바자 원장 분리 원칙**: 바자 매도 에스크로(`bazaar_escrow_ledger`)와 정산함(`bazaar_settlements`)은 기존 검증된 바자 `INV-*` 무결성(전체 `60/60 INV-* VERIFIED`)을 보존하기 위해 실제 DB 테이블을 `suit-storage`에 물리 통합하지 않고 독립 원장으로 유지한다(세계관 서사상 동일 모선 Cargo 물류망으로 표현).

### 1.2. 2계층 스토리지 백엔드 아키텍처

| 백엔드 | 적용 대상 | 저장 위치 & 동기화 | 지원 페이로드 | 무결성 / 약탈 경계 |
|---|---|---|---|---|
| **DB-backed Virtual Storage** `[구현 완료]` *(입출고 UI `[일부 미배선]`)* | 모선 개인 Cargo, 길드 함선/거점 Cargo, 선반 설비, `[opt]` 보급 스파이더 연동 포드(`[향후 계획]`) | PostgreSQL SSOT (`storage_containers`, `storage_entries`, `storage_deliveries`, `storage_deposit_idempotency`) — `ioScope` 비동기 I/O + 서버 스레드 3단계 지급 | 바닐라 `ItemStack`, Polymer 슈트/코어/부품, Typed 가상 리소스 | 바자 정산과 동일한 **`AVAILABLE -> DELIVERING -> DELIVERED`** 3단계 인출 예약 + 행위자 스코핑 멱등 입고 키(`INV-STR-001`) |
| **Item-Component Storage** *(설치형 `[구현 완료]` · 휴대 가방/슈트 파우치 `[향후 계획]`)* | **설치형 NBT `Storage`(`suit:nbt_storage`, `NbtStorageBlock`, PR #29 `[구현 완료]`)**, 가방(Backpack)·착용 슈트 내부 저장소(`[opt: suit-exosuit]`)·휴대 파우치(`[향후 계획]`) | 아이템 `CUSTOM_DATA["suit_storage"]` 직접 내장 (DB 라운드트립 0건) | 바닐라 `ItemStack`, 허용된 경량 리소스 (깊이 1, 64 KiB 제한) | 아이템/캐리어와 수명 공유(드롭/약탈/파괴 시 동반). **중첩 깊이 1 강제**(`canFitInsideContainerItems()=false` + `ShulkerBoxNestingGuardMixin`, `INV-STR-003`) |

> **PR #29 / PR #30 구현 델타**:
> - `[구현 완료]` **설치형 NBT `Storage` (`suit:nbt_storage`, `NbtStorageBlock`, `ADR-023`)**: `minecraft:barrel` Polymer 투영 27칸 셜커형 회수 보관함(빈 상태 `MAX_STACK=16`, 내용물 봉인 시 `MAX_STACK=1`), `PushReaction.IMMOVEABLE`, `sealAndClearOnce` 단일 봉인 드롭(인코딩 실패 시 원본 스필), `SingleBlockEditorLock` 토큰 결합 단일 편집자 락, `ShulkerBoxNestingGuardMixin`(`suit-storage.mixins.json`)으로 호퍼/드로퍼의 셜커 중첩 우회 차단.
> - `[향후 계획]` / `[일부 미배선]`: 휴대용 가방(Backpack)·슈트 내부 파우치 아이템은 아직 미구현이다. DB `Cargo`의 `StorageService` API는 완결되었으나, 현재 `/cargo` · `/cargo info` 명령은 요약 조회 전용이며(`/ops storage audit` 포함) 플레이어용 `/cargo` 입출고 UI는 미구현이다.

### 1.3. 모선 개인 Cargo 동적 용량 및 공권력 범죄 제재 (`ADR-012` 소형 개인 락커 개정)
- **초기 할당 및 확장**: 모든 플레이어는 첫 접속 시 모선 Cargo 내 기초 개인 슬롯을 할당받는다. 모선 내 공헌도·작위(Title/Rank) 상승, 연구 해금 또는 정책에 따라 개인 Cargo 용량이 동적으로 확장된다.
- **타 유저 약탈 영구 불가 (절대 보호 계승)**: 모선 개인 Cargo는 타 플레이어나 길드의 습격·피습 시에도 **절대 약탈되지 않는다**.
- **모선 공권력 범죄 제재 허용 (`ADR-018`)**: 보존 문화재 훼손, 중범죄, 모선 규정 위반 등 공식 범죄 판정 시 수위에 따라 아래 3단계 제재가 적용된다(전 과정 감사 로그 영속화):
  1. **용량 축소 (Quota Reduction)**: 축소된 상한을 초과해 이미 적재된 슬롯은 즉시 삭제되지 않고 **`WITHDRAW_ONLY`(반출 전용 동결)** 상태로 전환되며, 신규 입고가 차단된다.
  2. **일시 접근 정지 (Temporary Freeze / Seizure)**: 지정 기간 동안 모선 Cargo 입출고 전면 동결(해제 시 `UNFREEZE` 감사 기록).
  3. **몰수 (Confiscation)**: 중범죄 확정 시 지정 품목 또는 구획을 압류·몰수하여 **모선 국고 또는 공공 비정형 경매장(`[opt: suit-economy]`, `[향후 계획]`)**으로 귀속한다(단순 증발 금지, 원장 감사 추적 유지).

### 1.4. 길드 함선/거점 DB Cargo 및 `BREACHED` 약탈
- 길드 함선(`suit-guild-ships`) 및 행성 길드 거점(`GUILD_OUTPOST`)에도 DB 기반 Cargo 단말기/선반을 설치할 수 있다.
- 평시(`SAFE_HARBOR`/`RESTRICTED`/`SHIELD_ENGAGED`)에는 길드 RBAC(`ZONE_CONTAINER` 등) 인가자만 접근 가능하다.
- 공성으로 방어막이 붕괴되어 **`BREACHED`** 상태에 돌입하면 침입자가 Cargo 단말기에 접근해 보관 품목을 약탈할 수 있다. 이때 여러 침입자가 동시에 동일 항목을 인출하더라도 **`storage_entries` `FOR UPDATE` + `storage_deliveries` 3단계 `AVAILABLE -> DELIVERING -> DELIVERED`** 잠금을 경유해 복제나 유실을 원천 차단한다.

### 1.5. Item 내부 저장소 중첩 및 페이로드 제한
- Item-Component Storage는 **중첩 깊이 1(Depth = 1)**을 엄격히 강제한다: 내부 저장소 컴포넌트를 가진 아이템(설치형 NBT `Storage`, 향후 가방·내부 창고 장착 슈트, 바닐라 셜커 박스 등)은 다른 Item-Component Storage나 셜커 박스 안에 수납할 수 없다(`ShulkerBoxNestingGuardMixin` 포함).
- Item-Component Storage 보유 아이템을 DB Cargo에 입고할 때는 직렬화 페이로드 크기 상한(`payload_bytes <= 65_536`, NBT 폭탄/청크 밴 방지) 및 깊이 1 검증을 통과해야 한다.

### 1.6. 구현된 DB 스키마 및 롤백 (`flyway_history_storage`, **`V1 ~ V3` `[구현 완료]`**)
- `storage_containers` (`container_uuid`, `container_type` [`MOTHERSHIP_PERSONAL`/`GUILD_CARGO`/`SHELF`], `owner_type`, `owner_id`, `zone_id`, `max_slots`, `access_state` [`ACTIVE`/`WITHDRAW_ONLY`/`FROZEN`], `freeze_until`)
- `storage_entries` (`entry_id`, `container_uuid`, `slot_index`, `resource_kind` [`ITEM_STACK`/`TYPED_RESOURCE`], `resource_key`, `payload_bytes <= 65536`, `quantity`, `revision`)
- `storage_deposit_idempotency`: **`storage V3`**에서 PK를 **`(actor_uuid, idempotency_key)`**로 스코핑하여 타인 길드 입고 멱등키 충돌·재사용을 차단(레거시 행 sentinel UUID 백필 포함).
- `storage_deliveries` (`delivery_id`, `entry_id`, `actor_uuid`, `status` [`AVAILABLE`/`DELIVERING`/`DELIVERED`], `delivery_token`, `idempotency_key`, `created_at`): **`storage V2`**에서 `storage_deliveries.entry_id` FK(`ON DELETE SET NULL`)를 제거하고 불변 감사 출처 UUID로 유지(`AUD-05` 부분 `finishDelivery` ↔ 전량 `reserveWithdrawal`/`confiscateEntry` 간 2-TX `40P01` 데드락 및 무인덱스 스캔 해소).
- `storage_sanction_audit` (`sanction_id`, `container_uuid`, `target_uuid`, `action_type` [`QUOTA_CHANGE`/`FREEZE`/`UNFREEZE`/`CONFISCATE`], `reason`, `destination_ref`, `created_at`) — `UNFREEZE` 포함, `CONFISCATE` 시 `destination_ref` 필수 CHECK.
- 롤백 SQL(`db/rollback/storage/V1__rollback.sql ~ V3__rollback.sql`) 구비.

---

## 2. `suit-vessel-core` · `suit-mothership` · `suit-research`: 공통 함선 · 모선 허브 · 시즌 전역 연구 `[구현 완료 / 일부 미배선]`

### 2.1. `suit-vessel-core` (공통 함선 기반) ← `suit-guild-ships` / `suit-mothership`
- **철학**: 모선은 본질적으로 길드 함선과 동일한 함선 구조체이지만, 모든 유저가 처음 접근하고 지속적으로 이용하는 공공 서비스·커뮤니티 허브라는 점에서 예외적 서비스를 호스팅한다.
- **`suit-vessel-core` 공통 컴포넌트 (`vessel V1` `[구현 완료]`)**:
  - 함선 코어(Vessel Core & 연료/쿨다운 상태, 오버플로 포화 연산), 함교(Bridge — 항로/궤도 좌표 제어), 차원추진기(워프 잔류 파동 `vessel_warp_waves` 원장 `[구현 완료]`, **물리 차원추진체 체력/파괴 시 워프 불가 `[향후 계획]`**), 방어막 브릿지(`suit-zone` 연동 및 가상 안전구역 폴백 `[구현 완료]`), **가상 격납고 포트(`[향후 계획]`)**.
- **`:suit-guild-ships` (`guild_ships V1~V2` `[구현 완료]`)**:
  - 길드 함선 등록(`guild_ship_registry`), 상호 동의 결투 계약(`guild_ship_duel_contracts`), `ZoneDuelVerifier` 무잠금 구현체(`GuildShipDuelVerifier`).
  - **`guild_ships V2`**: 과거/제안 결투 이력이 길드 해산·구역 삭제를 영구 차단(`23503`)하지 않도록 `guild_ship_duel_contracts`의 `guilds`·`zones` FK를 **`ON DELETE CASCADE`**로 완화했다(`AUD-19`). 활성 함선·활성 결투 해산 차단은 **`GuildDisbandGuard` (priority `0` — `:suit-zone` 삭제 훅 priority `100` 이전 실행)**가 담당한다. *(물리 차원추진체 HP·가상 격납고·`guild_id` 1함선 `UNIQUE`·판돈 코인 에스크로는 `[향후 계획]`)*
- **`suit-mothership` 고유 공공 서비스 호스팅 (`mothership V1~V3` `[구현 완료 / 일부 미배선]`)**:
  - `suit-vessel-core`를 확장하며 모선 전용 서비스 마운트 지점을 제공한다(설계 7종: **중앙은행(Bank)**, **바자(Bazaar)**, **의회(Council — 개인 1인 1표/명성)**, **조선소(Shipyard — 신규 길드 함선 및 소형 개인정 건조/진수)**, **모선 Cargo 허브**, **연구소(Research Lab)**, **뉴스/퀘스트 게시판**).
  - **현재 마운트 현황 `[일부 미배선]`**: `MothershipModuleBootstrap`은 현재 **2/7종(`COUNCIL`, `SHIPYARD`)만 마운트**한다(나머지 모듈은 `SuitCommandRegistry`를 직접 사용하며, 모선 레이드/대격변 시 서비스 단위 셧다운 및 공공 복구 이벤트는 `[향후 계획]`).
  - **스키마 델타 (`mothership V2~V3`)**: `V2`는 조선소 멱등 인덱스를 `(buyer_uuid, idempotency_key)`로 스코핑(`AUD-34`). **`V3`**는 비인플레이션 공공 국고(**`mothership_treasury`**, `mothership_treasury_ledger` — `MothershipTreasuryPort` SPI)와 의회 안건 역할 컬럼(`proposal_type`, `target_user_uuid`, `target_role`, `role_ttl_seconds`)을 추가했다. 단, **`MothershipService.createProposal`은 현재 `proposal_type` 기본값 `GENERAL`만 기록**한다(`[일부 미배선]`).
  - **`ADR-024` Phase 4 확장 (`[향후 계획]`)**: 단일 모선 체제를 유지한 채 내부 권력을 **시스템(자동 방위·보안 사무소·상시 `1.0` 구역)**과 **모선 의회(유저 정치·외교 기구)**로 이원화한다. 모선 직접 공격자(`-10.1 ~ -20.0`)는 시스템 금전 복구가 차단되며, 중립 외교 채널을 통한 모선 의회의 표준 외교 계약(`-10.1 ~ -15.0`) 및 본회의 사면 투표(`-15.1 ~ -20.0`, 장기 보복 방지용 법정 속죄 병행)로만 복권한다([orbital_security_and_cataclysm_spec.md](orbital_security_and_cataclysm_spec.md)).

### 2.2. `suit-research`: 시즌 전역 기술 해금 & EULA 준수 현금 후원 가속 (`ADR-018`) `[구현 완료 / 일부 미배선]`
- **역할**: 시즌 내 시간 흐름에 따라 서버 전역의 기술·서비스·부품·설계도·터렛 티어·행성 워프 좌표를 순차 개방하는 **모선 전용 연구소 서비스**이자, 유저가 시즌 기술 성숙도를 직관적으로 확인하는 지표다.
- **`ResearchGate` SPI (`suit-core` 노출 — `[일부 미배선]`)**:
  - `suit-exosuit`(신규 코어/나노/전개 모드), `suit-robotics`(스파이더 무장·궤도 투하·하우스 파티 상한), `suit-guild-ships`(대형 선체/조선소 티어), `suit-industry`(고급 설비), `suit-planets`(중/고위험 행성 좌표) 등 모든 모듈은 특정 콘텐츠에 `researchNodeKey` 게이트를 선언할 수 있다.
  - `suit-research` JAR이 미로드된 서버에서는 모든 게이트가 기본 개방(`UNLOCKED`)으로 폴백한다(`INV-MOD-001`).
  - **현재 배선 상태**: `ResearchGate`(`SuitResearchApi`) 구현 및 무잠금 `ResearchSnapshotCache`는 완료되었으나, 현재 **외부 프로덕션 모듈 호출부는 0건**이다.
- **진행 메커니즘**:
  1. **시간 경과 기본 축적 `[일부 미배선]`**: 시즌 경과 시간에 비례해 기본 연구 포인트가 자연 축적되도록 설계되었으나, 현재 **`TIME` 기여 및 `min_unlock_at` 도래 시 `tryFinalizeEligibleUnlock`을 호출하는 자동 스케줄러는 미연결** 상태다.
  2. **인게임 유저 기여**: 전 서버 유저의 자원/데이터칩/코인 납품 및 모선 연구 퀘스트(`[opt: suit-news-quest]`) 완료로 연구 진행도 가속(기여자는 모선 공헌도/작위 포인트 획득 → Cargo 확장 등과 선순환).
  3. **실제 현금 후원 가속 (Minecraft EULA 준수) `[구현 완료]`**:
     - 현금 후원은 **전 서버 모든 플레이어에게 동일하게 개방되는 공용 연구 게이지**만 가속한다(개인별 능력치·장비·코인·자원 P2W 지급 전면 금지).
     - 후원자 보상: **칭호(Title)** 및 **해당 해금 기능의 순수 외형 전속 스킨(능력치 0, 예: Polymer 커스텀 모델/트림)**만 지급하며, 후원자 칭호·스킨은 **계정 영구 귀속(시즌 초기화 시에도 영구 계승)**으로 영속적 명예와 소장 가치를 보장한다.
     - **페이싱 가드레일 (Pacing Cap)**: 고래 유저 1명이 시즌 1일차에 엔드게임 기술을 모두 열어 시즌 호흡을 망치는 현상을 막기 위해, 각 연구 노드는 **현금 후원으로 단축 가능한 최대 비율(실제 기본값 `max_donation_ratio = 0.30` — 노드별 DB 컬럼 저장; 초안 예시 `50%` / `system_parameters` 동적 연동 미사용)** 및 **노드별 최소 해금 시각(`min_unlock_at`)**을 강제한다.
     - 외부 결제 웹훅/어드민 적립은 **멱등 영수증 ID(`receipt_id` UNIQUE + 소유자/노드 일치 검증)**로 PostgreSQL에 1회만 반영해 중복 적립·누락·도용을 방지한다(`INV-RES-001`).

### 2.3. 구현된 DB 스키마 (`flyway_history_research`, **`V1` `[구현 완료]`**)
- `research_nodes` (`node_key`, `season_id`, `tier`, `status` [`LOCKED`/`ACTIVE`/`UNLOCKED`], `required_points`, `current_points`, `donation_points_applied`, `max_donation_ratio` DEFAULT `0.30`, `min_unlock_at`, `unlocked_at`)
- `research_contributions` (`contribution_id`, `node_key`, `actor_uuid`, `source_type` [`TIME`/`INGAME_RESOURCE`/`QUEST`/`DONATION`], `points_delta`, `receipt_id` UNIQUE, `created_at`)
- `account_cosmetic_entitlements` (`entitlement_id`, `account_uuid`, `cosmetic_key`, `kind` [`TITLE`/`SKIN`], `source_node_key`, `permanent` DEFAULT TRUE `CHECK (permanent = TRUE)`, `granted_at`)

---

## 3. `suit-news-quest`: 계약형 퀘스트 · 이원화 언론 · 스폰서 광고 (`ADR-019`, `ADR-021`)

### 3.1. 계약형 퀘스트 시스템 (Contract & Fixed Quest) `[구현 완료]` *(수동 승인·아이템 보상 `[향후 계획]`)*
- **4종 발행 주체** (`issuer_type`):
  1. **서버 / 고정 NPC 퀘스트 (`FIXED_NPC`)**: RPG식 온보딩·튜토리얼(시드 3종 포함)·모선 복구·스토리 진행용 고정 퀘스트(화폐 Faucet → 계정/시즌 수령 상한 엄격 관리).
  2. **공장 AI 조달 퀘스트 (`FACTORY_AI`)**: 원자재·부품 수급용 자동 발행 계약(`ADR-012` 하드 지출 가드레일 적용).
  3. **길드 발행 퀘스트 (`GUILD`)**: 자원 조달, 함선 호위, 적대 목표 토벌/현상금, 건축 커미션 계약.
  4. **유저 개인 발행 퀘스트 (`PLAYER`)**: 개인 의뢰(물품 납품, 탐사, 현상금, 맞춤 제작 등).
- **전액 선(先)에스크로 원칙 (`INV-QST-001`)**:
  - 모든 유저·길드 발행 퀘스트는 발행 시점에 보상 코인(`users FOR NO KEY UPDATE`, `escrowed_coins = reward_coins * max_completions` DB CHECK)을 PostgreSQL 계약 에스크로에 전액 선예치해야 `OPEN` 상태가 된다. *(보상 아이템 에스크로는 `ADR-020` 범위 동결 `[향후 계획]`)*
  - 수락자가 조건을 달성해 확정되면 에스크로에서 원자적 지급, 기한 만료·미수락 취소 시 발행자에게 잔여 에스크로 전액 환불(`paid + refunded == escrowed`).
- **3대 캠페인 모드 (`news_quest V3`, `ADR-021` `[구현 완료]`)**:
  - `INDIVIDUAL` 외에 **`GLOBAL_COOP`**(전 서버 협동·`BigInteger` 비례 배분·목표 미달 시 100% 환불), **`COMPETITIVE_RANKED`**(고정 순위표·어뷰징 방지로 `DELIVERY`/`RESEARCH_CONTRIBUTION`만 허용), **`PHASED_CAMPAIGN`**(목표 달성 시 `phase_index + 1` `LOCKED_STAGE -> OPEN` 원자 해금) 3종 캠페인과 `quest_campaign_contributions` 테이블을 지원한다(`QuestCampaignService`).
- **검증 모델**:
  - **1차 우선 — 자동 검증(Deterministic)**: `QuestVerificationEngine`은 `COORDINATE_REACH`/`DELIVERY`/`MINING` 헬퍼를 제공한다(`KILL`/`RESEARCH_CONTRIBUTION` 및 Fabric 게임 이벤트 자동 배선은 `[일부 미배선]`).
  - **확장 — 수동 승인 계약(Freelance / Commission) `[향후 계획]` (`ADR-020` 동결)**: 건축 커미션·취재 의뢰 등 자동 판정이 불가능한 임무. 수락자가 '납품 완료 보고'를 제출하면 발행자 승인 대기 기간(예: 72시간)에 진입하며, 발행자의 무응답 먹튀 방지용 타임아웃/분쟁 중재(의회·운영진 감사 로그 + 에스크로 동결 해제 규칙)를 둔다.

### 3.2. 뉴스(News) & 광고비 기반 스폰서 퀘스트 (`ADR-012` 이원화 언론 확장) `[향후 계획]` *(`ADR-020` 범위 동결)*
- **뉴스 발행 주체 3축**:
  1. **크로니클러 AI (자동 사건 클로닝)**: 바자 시세 급변, 함선 결투/공성 결과, 연구 해금, 슈트 영구 파괴, 대격변 등 **공개 DB 원장·공식 도메인 이벤트(`DomainAsyncEvent`)만** 수집해 기사화(비공개 채팅·DM·비밀 야생 좌표 수집 금지 불변).
  2. **모선 전속 작가 / 기자**: 서버 대형 사건·공식 발표·인터뷰를 직접 집필·편집·게재.
  3. **독립 플레이어 언론사**: 플레이어 기자가 사설·탐사 보도·여론전을 발행하고 구독/후원/광고 수익 창출.
- **퀘스트 스폰서 광고 (Sponsored Quest Listing)**:
  - 퀘스트 발행자는 추가 광고비를 지불해 특정 계약을 뉴스 지면(인게임 `sgui` 뉴스 단말기 + 서적/디스코드 웹훅 연동)의 추천·특집 슬롯에 게재할 수 있다.
  - **광고비 정산 규칙**:
    - 모선 공식지(크로니클러 AI / 전속 기자) 게재 → **전액 소각 / 모선 국고(Sink)**.
    - 플레이어 언론사 게재 → **해당 언론사 계좌로 수익 정산 (일정 플랫폼 수수료율 소각 Sink)**.

### 3.3. DB 스키마 현황 (`flyway_history_news_quest`, **`V1 ~ V3` `[구현 완료]`** / 뉴스·광고 `[향후 계획]`)
- **`quest_contracts`** `[구현 완료]` (`contract_id` PK — 초안의 `quest_id` 아님, `issuer_type` [`FIXED_NPC`/`FACTORY_AI`/`GUILD`/`PLAYER` — 초안의 `SERVER_NPC` 아님], `issuer_uuid`, `reward_coins`, `escrowed_coins`, `remaining_escrow_coins`, `expires_at`; `V2`에서 멱등키 `(issuer_uuid, idempotency_key)` 스코핑; `V3`에서 `campaign_mode` [`INDIVIDUAL`/`GLOBAL_COOP`/`COMPETITIVE_RANKED`/`PHASED_CAMPAIGN`]·`parent_event_id`·`phase_index`·`rank_payouts_json`·`LOCKED_STAGE` 상태·`RESEARCH_CONTRIBUTION` 목표 추가. *수동 승인 `MANUAL`/`SUBMITTED`/`DISPUTED` 및 `reward_items_json`은 `[향후 계획]`*)
- **`quest_claims`** `[구현 완료]` (`claim_id`, `contract_id`, `claimer_uuid`, `status` [`ACTIVE`/`PAID`/`ABANDONED`], ...)
- **`quest_campaign_contributions`** `[구현 완료]` (`V3`, `PK (contract_id, contributor_uuid)`, `contribution_amount`, `settled`)
- `news_articles` `[향후 계획]` (`ADR-020` 동결 — `article_id`, `outlet_type` [`CHRONICLE_AI`/`MOTHERSHIP_PRESS`/`PLAYER_PRESS`], `outlet_id`, `author_uuid`, `title`, `body`, `published_at`)
- `news_quest_ads` `[향후 계획]` (`ADR-020` 동결 — `ad_id`, `contract_id`, `outlet_type`, `outlet_id`, `ad_fee_paid`, `sink_amount`, `starts_at`, `ends_at`)

---

## 4. `suit-construction`: 건축 청사진 자동 시공 & 구조물 텔레포트 이설 (`ADR-019`) `[향후 계획]`

- **오픈 청사진 틱 분할 자동 시공 (`ADR-012` 계승)**:
  - 유저 건축물을 오픈형 청사진으로 저장·유통하고, 자재·재화를 투입하면 서버 틱당 블록 배치 상한(예: 16~64 blocks/tick)을 지켜 점진적으로 자동 시공한다.
  - 궤도 내 모선 상주 시 현장 부족 자재를 바자(`[opt: suit-economy]`)에서 즉시 매수해 시공 큐에 투입할 수 있다.
- **제한적 구조물 텔레포트 이설**:
  - 고비용 차원 에너지 소모 · 비전투 상태 · 결투 유예 시간 외 조건 하에 공장·박물관·문화재·거점 등의 구조물 자체를 함선↔행성 또는 행성 내 좌표로 텔레포트 이설한다.
- **컨테이너 및 구역 안전 경계 (`INV-CST-001`)**:
  - **바닐라 컨테이너(상자·배럴·호퍼·셜커 등)**: 내용물 이동을 원천 배제한다(빈 프레임으로만 이설하거나 내용물 잔존 시 사전 거부).
  - **DB Cargo 단말기 블록(`[opt: suit-storage]`)**: 이설 직전 자동으로 **`Unbind`(연결 해제)** 처리해 단말기 물리 프레임만 이동시키고, 이설 완료 후 새 좌표의 구역 권한을 재검증한 뒤 소유자가 재연동하도록 한다(이설 중 원격 약탈·이중 바인딩 방지).
  - **교전 및 보호구역 경계 강제**: 출발지 또는 목적지가 `SHIELD_ENGAGED` / `BREACHED` / `DUEL_COMBAT` 상태이거나, 행위자가 `suit-zone` `BLOCK_PLACE`/`BLOCK_BREAK` 권한이 없는 구역 경계를 1블록이라도 침범하면 자동 시공·이설을 즉시 차단한다(`INV-ZONE-001`).

---

## 5. `suit-robotics`: 통합 터렛 · Cymaera 프로시저럴 스파이더 로봇 · 하우스 파티 프로토콜 (`ADR-019`) `[향후 계획]`

### 5.1. 레퍼런스 및 바닐라 서버사이드 구현 철학
- **핵심 시각·물리 레퍼런스**: Cymaera — *Procedurally Animated Robots in Minecraft* (`https://www.youtube.com/watch?v=PSnPOYeTW-0`).
- 바닐라 클라이언트 무결성을 유지한 채 서버사이드 `BlockDisplay` / `ItemDisplay` 다관절 조합 + 서버사이드 역기구학(IK) 발 디딤 판정(레이캐스트 지형 적응·등반·선회 포탑·선택적 적응형 위장 Cloak)으로 프로시저럴 로봇을 구현한다.

### 5.2. 3대 자동화 로봇 아키타입 및 선택 모듈 시너지

| 아키타입 | 역할 및 기능 | 필수 의존 | 선택 모듈 시너지 (`suggests`) |
|---|---|---|---|
| **고정형 터렛 (Static Turret)** | 거점·함선 대공(AA)·대지 자동 방어 포탑, 탄약 버퍼·열 관리 | `suit-core`, `suit-combat` | `suit-zone` (구역 방어 연동), `suit-research` (고급 포탑 해금) |
| **모듈형 스파이더 로봇 (Procedural Spider Bot)** | 4~8족 프로시저럴 IK 보행·벽면/험지 등반 + **로켓 추진 점프(Rocket Thruster)**로 애매한 지형·고저차 돌파 + 상부 모듈 슬롯(**대공무기(AA)**, 기관포/레일건, **자폭 탄두(Self-Destruct)**, 정찰/수리 모듈) | `suit-core`, `suit-combat` | **`suit-storage` 로드 시**: 보급용 Storage 포드 장착(전장 탄약·연료·물자 보급 스파이더) 활성화 · **`suit-vessel-core` 로드 시**: 함선 궤도 격납고 및 궤도 투하 포드 활성화 |
| **자율 전투 슈트 ("하우스 파티 프로토콜")** | 아이언맨 2/3 하우스 파티 프로토콜처럼 무인 슈트가 자율 비행·추적·교전·호위를 수행 | `suit-core`, `suit-combat` | **`suit-exosuit` 로드 시에만 자동 활성화**(`AutonomousSuitCapability`). `suit-exosuit` 미설치 시에도 `suit-robotics` 단독 정상 구동 |

### 5.3. 함선 수백 대 궤도 격납고 · 순차 투하 · 3단계 IK LOD (20 TPS 보호)
- **가상 격납고 (0 Live Entity)**: 함선에 적재된 수백 대의 스파이더 로봇은 실제 월드 엔티티로 스폰하지 않고 PostgreSQL + 경량 인메모리 캐시의 **가상 격납고 데이터**로 보관한다(함선 평시 TPS 오버헤드 0).
- **궤도 투하 & 자동 순차 증원 (Orbital Drop Wave)**:
  - 궤도 상공 함선에서 투하 명령 시 낙하 포드(Orbital Drop Pod) 연출과 함께 스파이더 로봇을 지상에 강하한다.
  - 서버·클라이언트 부하를 보호하기 위해 **플레이어당 / 길드당 / 청크당 동시 활성 기체 상한**(동적 파라미터)을 강제하며, 활성 기체가 격파·자폭해 상한 여유가 생기면 격납고 예비대에서 **후속 웨이브가 자동 순차 투하**되어 "수백 대 물량 강하" 전술 감성과 20 TPS 안정성을 양립한다.
- **거리별 3단계 IK LOD (Level of Detail)**:
  1. **LOD 0 (근거리, 예: 0~32블록)**: 풀 다관절 `BlockDisplay`/`ItemDisplay` + 20 TPS 역기구학(IK) 보간 및 지형 발 디딤.
  2. **LOD 1 (중거리, 예: 32~72블록)**: 저주파 IK 갱신(5~10 TPS) + 간소화 관절 수.
  3. **LOD 2 (원거리 / 다수 군집, 72블록+)**: 단일 경량 섀시 Display + 서버 탄도/자폭/이동 논리 연산 유지.

### 5.4. 하우스 파티 프로토콜(자율 슈트) 밸런스 및 불변조건 승계
- **실물 슈트 투입 & 암호키 권한**: 자율 출격에는 무기고에서 조립된 **실물 `ExosuitCarrier` 코어(`INV-CORE-ONCE`)**가 필요하며, 암호화된 슈트는 소유자의 물리 `CipherKeyItem` 인가(`INV-CIPHER-KEY`)를 거쳐 격납고/출격 슬롯에 등록한다.
- **동시 출격 상한**: 1인의 부유한 유저가 무한 드론 군단으로 전장을 압도하지 않도록 **플레이어당 동시 자율 출격 상한(기본 2~4기, 모선 연구·전용 지휘 모듈로 제한적 확장)**을 강제한다.
- **Permadeath 100% 동일 적용 (`INV-DEATH-LOOT-ONCE`)**: 자율 슈트가 전투 중 격파되면 파일럿 착용 중 확정 사망과 완전히 동일하게 **코어(`suit_uuid` + `suit_cores`)가 1회 영구 파괴(`ACTIVE -> DESTROYED`)**되며, 장착 중이던 4부위 실물 갑옷과 `RECOVERABLE` 기능 부품이 정확히 1회 전리품으로 드롭된다.

### 5.5. 전투 · IFF · 보호구역 통합 파이프라인 의무화
- 모든 고정 터렛, 스파이더 로봇(대공/기관포/자폭), 자율 슈트의 공격·폭발은 단 1건의 예외도 없이 **`suit-combat` `CombatResolutionPipeline`(`INV-CMB-001`)**을 경유한다.
- 피아 식별은 소유자/길드 주체 기준 **`suit-social` `SocialIffResolver`(`INV-SOC-002`)**를 사용하여 아군 오사를 차단하고, **`suit-zone` `ZonePolicyEvaluator` / `ZoneShieldCombatEngine`(`INV-ZONE-001`, `INV-ZONE-004`)**를 경유해 안전구역 침범 차단 및 `SHIELD_ENGAGED` 플라즈마 방어막 배율 흡수를 동일하게 적용한다.
- **`ADR-024` 모선 고보안 응징 AI 슈트 (`[향후 계획]`)**: Phase 4 고보안(`1.0 ~ 0.5`) 범법자 및 금지 구역(`-0.5` 이하 모선 등) 침입자 요격에 투입되는 모선 AI 슈트 강하 역시 동일한 동시 활성 상한·3단계 LOD(`INV-ROB-002`)와 `CombatResolutionPipeline`을 준수해 20 TPS를 보호한다.

---

## 6. 도메인 불변조건 추적표 (`develop` @ `3400638` 기준 — `.agent/invariants.md` 연동)

| Invariant ID | 도메인 | 상태 | 규칙 정의 | DB / 동시성 / 스레드 경계 | 검증 테스트 |
|---|---|---|---|---|---|
| **INV-STR-001** | `suit-storage` | `VERIFIED` `[구현 완료]` | DB 가상 Cargo의 입고·인출·`BREACHED` 약탈은 `FOR UPDATE` 및 3단계 `AVAILABLE -> DELIVERING -> DELIVERED`를 경유해 아이템/리소스 복제·증발이 발생하지 않는다. | `storage_entries` `FOR UPDATE` + `storage_deliveries`(V2 FK 제거) + `storage_deposit_idempotency` V3 `(actor_uuid, idempotency_key)` | 동시 다중 인출/약탈 경합 + 크래시 Stale 미자동재지급 PostgreSQL 테스트 |
| **INV-STR-002** | `suit-storage` | `VERIFIED` `[구현 완료]` | 모선 개인 Cargo는 타 유저·길드 약탈이 영구 불가하며, 범죄 제재 시 용량 초과분은 `WITHDRAW_ONLY`로 동결되고 몰수 자산은 감사 로그와 함께 국고/공공 경매(`[향후 계획]`)로만 이전된다. | `storage_containers.access_state` + `storage_sanction_audit`(`UNFREEZE` 포함) 단일 TX | 약탈 차단 + 용량 축소 `WITHDRAW_ONLY` + 몰수 감사 추적 통합 테스트 |
| **INV-STR-003** | `suit-storage` | `VERIFIED` `[구현 완료]` | Item 내부 컴포넌트 저장소는 중첩 깊이 1을 강제하며 DB Cargo 보관 시에도 페이로드 크기(64 KiB)·깊이 상한을 초과할 수 없다. *(PR #29 `suit:nbt_storage` + `ShulkerBoxNestingGuardMixin` 포함)* | `ItemComponentStorageCodec` + `canFitInsideContainerItems()=false` + `ShulkerBoxNestingGuardMixin` | 중첩 차단 + 호퍼/셜커 회귀 GameTest + 대용량 NBT 거부 테스트 |
| **INV-RES-001** | `suit-research` | `VERIFIED` `[구현 완료]` | 연구 해금은 단조 증가하며 현금 후원은 멱등 영수증 1회 반영·노드별 Pacing Cap 상한(기본 `0.30`)·전 서버 공용 해금 및 순수 코스메틱(영구 계승) 격리를 준수한다. | `research_nodes` `FOR UPDATE` + `receipt_id UNIQUE` + `max_donation_ratio`/`min_unlock_at` CHECK | 동시 후원 멱등성 + Pacing Cap 초과 거부 + 코스메틱 영구 계승 테스트 |
| **INV-QST-001** | `suit-news-quest` | `VERIFIED` `[구현 완료]` | 유저·길드 발행 계약은 발행 시 보상 전액 선에스크로가 강제되며, 완료 지급·만료 환불·캠페인 정산 과정에서 코인 중복 생성이나 먹튀가 발생하지 않는다. *(광고비·아이템 보상은 `[향후 계획]`)* | `users FOR NO KEY UPDATE` + `quest_contracts` `FOR UPDATE` (`V1~V3`, `contract_id`/`FIXED_NPC`) | 동시 완료/취소 경합 + 만료 환불 + 3대 캠페인 정산 테스트 |
| **INV-CST-001** | `suit-construction` | `[향후 계획]` | 청사진 자동 시공과 구조물 텔레포트 이설은 `SHIELD_ENGAGED`/`BREACHED`/`DUEL_COMBAT` 및 미인가 구역에서 전면 차단되며, 바닐라 상자 내용물을 제외하고 DB Cargo 단말기를 `Unbind` 후 이설한다. | `ZonePolicyEvaluator` 전 블록 검증 + `storage_containers` Unbind TX | 교전 중 시공 차단 + 경계 침범 차단 + 바닐라 상자/Cargo 단말기 이설 테스트 |
| **INV-ROB-001** | `suit-robotics` | `[향후 계획]` | 모든 터렛·스파이더·자율 슈트의 사격과 자폭은 `CombatResolutionPipeline`, `SocialIffResolver`, `ZonePolicyEvaluator`/`ZoneShieldCombatEngine`을 우회할 수 없다. | `suit-combat` 단일 파이프라인 강제, `suit-social`/`suit-zone` O(1) 스냅샷 | 아군 IFF 오사 차단 + 안전구역 경계 차단 + `SHIELD_ENGAGED` 실드 흡수 테스트 |
| **INV-ROB-002** | `suit-robotics` | `[향후 계획]` | 함선 격납고 로봇은 0 엔티티 가상 보관되며, 궤도 투하는 동시 활성 상한·예비대 순차 증원·3단계 IK LOD를 강제해 20 TPS를 보호한다. | `robotics_hangars` 가상 원장 + 활성 상한 카운터 + 거리별 LOD 스케줄러 | 대량 투하 상한 클램핑 + 격파 시 예비대 순차 증원 + LOD 전환 단위 테스트 |
| **INV-ROB-003** | `suit-robotics` + `suit-exosuit` | `[향후 계획]` | 하우스 파티 프로토콜 자율 슈트는 실물 코어(`INV-CORE-ONCE`)와 암호키 인가(`INV-CIPHER-KEY`), 동시 출격 상한, 격파 시 영구 파괴 및 1회 전리품 드롭(`INV-DEATH-LOOT-ONCE`)을 100% 보존한다. | `suits`/`suit_cores` `FOR UPDATE` + `ActiveSuitOwnershipTracker` 자율 슬롯 통합 | 중복 출격 차단 + 격파 시 코어 영구 파괴 및 1회 드롭 동시성 테스트 |
