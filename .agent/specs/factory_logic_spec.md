# Suit 공장 · 산업 로직 설계서 (`:suit-industry`, 세션 초안 v1.0)

> **상태**: **`[설계 확정]`** (`ADR-023` Design Baseline — `2026-12-06`; `:suit-industry` 미구현, 단 §2 월드 설치형 `Storage`는 **PR #29 @ `10049c3` 선구현 완료** · 동기화 기준 `develop` @ `3400638`)
> **적용 원칙**: `/ponytail` (`full`) · `ADR-017` · `ADR-018` · `ADR-020` · `20 TPS` 노-레드스톤 지연 연산
> **모듈 위치 (예정 Feature JAR)**: `:suit-industry` (`depends: suit-core, suit-zone` · `suggests: suit-vessel-core, suit-mothership, suit-guild-ships, suit-storage, suit-economy, suit-research, suit-news-quest` · 독립 Flyway `flyway_history_industry`)
> **연계 문서**: [gun_physics_v2_spec.md](gun_physics_v2_spec.md) · [design_language_spec.md](design_language_spec.md) · [command_system_v2_spec.md](command_system_v2_spec.md)
> **진행 현황 (`develop` @ `3400638`)**: `ADR-023` 4대 스펙 확정 완료 및 PR #28(`:suit-combat` v2)·PR #29(NBT `Storage` & 영구 `Armory`)·PR #30(명령어 v2) 머지 완료. 별도 대기 주제: 신규 유저 오리진(비대칭 출신 선택) & 첫 5분 온보딩

---

## 1. 핵심 결정 요약표

| # | 영역 | 확정 결정 |
|---|---|---|
| 1 | 범위 & 오픈 단계 | **소유자 중립(`MOTHERSHIP` / `GUILD` / `PLAYER`) 모듈형 엔진**으로 설계하되, **초기는 `MOTHERSHIP` 단독 소유·운영** (`GUILD`/`PLAYER` 직접 설치는 `DynamicParameter`·`ResearchGate` 스위치 뒤로 잠금). 모선 공장 AI는 바자·계약 분업 경계만 정의(Hermes LLM은 3단계 유지) |
| 2 | 초기 유저·의회 상호작용 | **① 바자·조달 계약 연동** + **② 공용 위탁 가공**(개인 격리 슬롯, 수수료→모선 국고) + **③ 의회 생산 정책 투표**(우선순위·수수료율·예산 배분, Min/Max 가드레일) |
| 3 | 설치 위치 & 확장 계약 | **데이터 상한 기반 전역 허용** (`maxMachinesByZoneType` 표 1개로 제어 — 초기는 모선 외 전부 `0`). 모든 설비는 고유 `machine_uuid` + 고유 버퍼 + 좌표/개체 바인딩 |
| 4 | 연산 주기 & 오프라인 | **하이브리드 지연 연산**: GUI 오픈/수령 시 즉시 정산 + 연결 물류·모선 공장은 `30~60초` 비동기 `ioScope` 배치(`FOR UPDATE SKIP LOCKED`), 향후 `GUILD`/`PLAYER` 설비는 **최대 24시간 오프라인 캡**(버퍼 한도 내) |
| 5 | 물류 & 저장소 이원화 | **가상 링크**(렌치 우클릭 `source → target`, 반경 제한, 품목 필터, 렌치 보유 시에만 파티클 선 표시) + **`Cargo`(모선 전용 DB SSOT) vs `Storage`(월드 설치형 NBT)** 엄격 분리 |
| 6 | 전력 · 배터리 · 함선 코어 | **구역/파일런 통합 전력망(전선 없음)** + **발전기**(연료 소비) + **배터리**(잉여 저장·피크 완충). **모선 최상위 함선 코어**는 `:suit-research`로 **업그레이드**(전력 `W` ↑ → 방어막·공장 상한 ↑) |
| 7 | 설비 라인업 & 레시피 | **핵심 6종** (`발전기 · 배터리 · 정련기 · 수경 농장 · 촉매 배양기 · 조립기`) + **2~3단계 데이터 주도 레시피** (원자재 → 중간재 → 연료·탄약·촉매·부품) |
| 8 | 블록 형태 · 레드스톤 · 전환 효율 | **단일 Polymer 블록(`1×1`, 상태 발광·파티클)** + **소형 생활 레드스톤/호퍼 허용**(청크 상한으로 대형 팜만 억제) + **설비/레시피 전환 시 효율 하강 → 점진 복구 곡선** |

---

## 2. 용어 및 저장 백엔드 이원화 (`Cargo` vs `Storage`)

> `[5/8]`에서 확정된 저장소 명칭/백엔드 분리 원칙입니다. ([command_system_v2_spec.md](command_system_v2_spec.md)에도 동기화됨)
> **`[구현 현황 — PR #29 @ 10049c3]`**: 아래 월드 설치형 **`Storage`**는 `:suit-storage`에 `suit:nbt_storage`(`NbtStorageBlock`, `ShulkerBoxNestingGuardMixin` 포함)로 **선구현 완료**되었습니다. `:suit-industry` 공장 설비·가상 링크 연동은 여전히 **`[설계 확정]`** 상태입니다.

| 명칭 | 설치·사용 위치 | 저장 백엔드 | 약탈 / 제재 | 공장 가상 링크 연동 |
|---|---|---|---|---|
| **`Cargo` (카고)** | **모선 전용** (개인 금고 `MOTHERSHIP_PERSONAL` + 모선 공장·바자 화물고) | **PostgreSQL SSOT** (`storage_containers`, `storage_entries`, `storage_deliveries` 3단계 인출 `INV-STR-001`) | 타 유저 약탈 **영구 불가** · 모선 범죄 제재(`WITHDRAW_ONLY`/동결/몰수) 적용 | 청크 언로드와 무관하게 `ioScope` 배치 워커가 DB에서 직접 원자 이송 |
| **`Storage` (스토리지)** *(PR #29 구현 완료)* | **월드 어디서든** 유저/길드가 설치하는 Polymer 보관 장치 (`suit:nbt_storage` · 함선·행성·야생) | **월드 NBT** (`NbtStorageBlock` BlockEntity + 회수 시 `CUSTOM_DATA["suit_storage"]`, **`INV-STR-003` 깊이 1 & 64 KiB + `ShulkerBoxNestingGuardMixin` 가드**) | 야생 및 `BREACHED` 구역에서 약탈 가능 · **파괴 시 셜커식 회수**(`CUSTOM_DATA["suit_storage"]` 내장) · 평시 보호구역 권한 검사 | **청크 로드 강제 금지**: 청크 로드 시/GUI 오픈 시 서버 스레드(`INV-THR-002`)에서 설비 버퍼 ↔ NBT 일괄 반영 *(미구현)* |

- **DB↔NBT 경계 안전 규칙**: 향후 유저 공장의 DB 버퍼와 월드 NBT `Storage` 간 이송 시, 서버 스레드에서 `BlockEntity.setChanged()`와 1회성 멱등 토큰을 결합하고, `ops/scripts/backup-dual-store.sh`의 이중 저장소 시점 동기화 계약을 준수합니다.

---

## 3. 전체 아키텍처 & 모선 경제 루프

```mermaid
flowchart TD
    RES[":suit-research (ResearchGate)"] -->|"코어 티어 업그레이드"| CORE["모선 최상위 함선 코어 (:suit-vessel-core)"]
    CORE -->|"전력 예산 W"| SHD[":suit-zone 모선 방어막 상한/회복"]
    CORE -->|"전력 예산 W + 설비 상한"| GRID["구역/파일런 통합 전력망 (전선 없음)"]
    GEN["발전기 (연료 소비)"] --> GRID
    BAT["배터리 (잉여 저장 · 피크 방전)"] <--> GRID

    COUNCIL["모선 의회 투표 (우선순위 · 수수료 · 예산, Min/Max 가드)"] --> LINE
    BZ[":suit-economy 바자 / ColdStartMarketMaker"] -->|"원자재 매입 (예산 하드캡)"| CARGO_IN["모선 Cargo (입력 화물고, DB)"]
    QST[":suit-news-quest 조달 계약"] -->|"유저 납품"| CARGO_IN

    CARGO_IN -->|"가상 링크 (industry_links)"| LINE["모선 공장 6종 설비 (지연 연산 · 전환 효율 곡선)"]
    GRID --> LINE
    LINE -->|"가상 링크"| CARGO_OUT["모선 Cargo (출력 화물고, DB)"]
    CARGO_OUT -->|"실물 가공품만 매도"| BZ

    PLAYER["일반 유저"] -->|"재료 + 수수료 투입"| COMM["공용 위탁 가공 (개인 격리 슬롯)"]
    COMM -->|"수수료 귀속"| TREAS[":suit-mothership 공공 국고 (V3)"]
    COMM -->|"3단계 인출 (AVAILABLE->DELIVERING->DELIVERED)"| PLAYER
```

### 3.1 모선 공장 AI 분업 경계 (`INV-MM-001` 정합)
- **무한 공짜 아이템 생성 금지**: 모선 공장은 [`ColdStartMarketMaker`](../../suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/ColdStartMarketMaker.kt)의 일일 코인 예산 하드캡(`INV-MM-001`)과 의회 예산 범위 안에서 **실제로 매입·납품받은 원자재만 가공해 바자에 매도**합니다 (`sum(inputs) -> outputs` 보존).
- **초기 콜드스타트 예외**: 오픈 직후 유저 공급이 0에 가까운 극초기 기초 품목만 `ColdStartMarketMaker` 안전 하한 유동성으로 보완하며, 유저 납품량이 올라오면 자동 축소합니다.
- **의회 정책 트롤 방지 가드레일**: 의회는 `DynamicParameterRegistry`가 정한 **Min/Max 구간** 안에서만 위탁 수수료율(예: `1% ~ 20%`), 생산 라인 우선순위, 일일 조달 예산을 조정할 수 있습니다.
- **공용 위탁 가공 격리**: 유저가 위탁 가공을 맡기면 재료와 수수료를 **단일 DB 트랜잭션**으로 원자 예치(수수료는 `mothership_treasury` 귀속)하고, 완료 시 해당 유저만 수령 가능한 3단계 정산(`AVAILABLE -> DELIVERING -> DELIVERED`)으로 지급합니다. *(타 유저의 도난 불가, 메인 라인의 의회 레시피 전환 효율과 분리해 대기 시간 예측성 보장)*

---

## 4. 지연 연산 · 전력망 · 전환 효율 수학 모델 (`20 TPS`)

모든 계산은 **타임스탬프 차이(`elapsedSec`) 기반 순수 수식**으로 처리하여 서버 틱 부하를 0에 가깝게 유지합니다.

### 4.1 통합 전력망 & 배터리 적분
구역(또는 파일런 그룹) 내 `P_supply = P_vesselCore(tier) + sum(P_generators_active)`, `P_demand = sum(P_machines_active)`에 대해:

$$\Delta E = (P_{\text{supply}} - P_{\text{demand}}) \cdot \Delta t$$

- **잉여 (`ΔE >= 0`)**: 배터리에 `stored = min(capacity, stored + ΔE)` 충전, 전력 효율 $r_{\text{power}} = 1.0$.
- **부족 (`ΔE < 0`)**:
  - 배터리가 부족분 `|ΔE|`를 전부 감당하면 `stored -= |ΔE|`, $r_{\text{power}} = 1.0$.
  - 배터리가 도중에 고갈되면(고갈까지 시간 $t_b = \text{stored} / (P_{\text{demand}} - P_{\text{supply}})$), $[0, t_b]$는 $1.0$, 나머지 $[\Delta t - t_b]$는 **비례 감속** $r_{\text{power}} = P_{\text{supply}} / P_{\text{demand}}$ 적용(`P_supply == 0`이면 `NO_POWER` 정지).

### 4.2 설비·레시피 전환 효율 곡선 (하강 → 점진 복구)
> **유저 추가 요구**: *"공장이 설비를 바꿀 경우 효율성이 차츰 떨어지다 추후 복구되는 식"* — **2개 타임스탬프/상태 값만으로 지연 연산 완결!**

설비의 레시피(`active_recipe_key`)를 변경하거나 설비를 교체/재설치하면:
1. **1단계 — 전환 하강기 ($t \in [0, T_{\text{dip}}]$)**: 잔여 공정 정리·라인 재세팅으로 효율이 $E_{\text{start}} \to E_{\text{min}}$까지 선형 하락.
   $$E(t) = E_{\text{start}} - (E_{\text{start}} - E_{\text{min}}) \cdot \frac{t}{T_{\text{dip}}}$$
2. **2단계 — 숙련 복구기 ($t \in [T_{\text{dip}},\, T_{\text{dip}} + T_{\text{rec}}]$)**: 새 라인의 **실제 가동 시간**(전력·재료 보유 시에만 증가)이 쌓이며 $E_{\text{min}} \to 1.0$으로 선형(또는 완만한 로그/루트) 회복.
   $$E(t) = E_{\text{min}} + (1.0 - E_{\text{min}}) \cdot \frac{t - T_{\text{dip}}}{T_{\text{rec}}}$$
3. **안정기 ($t \ge T_{\text{dip}} + T_{\text{rec}}$)**: $E(t) = 1.0$.

| 전환 유형 | 잠정 `E_min` | 잠정 `T_dip` (하강) | 잠정 `T_rec` (복구) |
|---|---|---|---|
| **동일 계열 레시피 변경** *(예: 일반 펄스탄 → 철갑 펄스탄)* | `0.65` | `15분` | `2시간` |
| **타 계열 레시피 변경** *(예: 연료 → 합금)* | `0.35` | `30분` | `6시간` |
| **신규 설치 / 설비 교체** *(철거-재설치 우회 차단!)* | `0.45` *(초기 시작점)* | `0분` | `4시간` |

> **우회 방지 가드**: 설비를 철거했다가 다시 설치해 효율 하락을 초기화하는 꼼수를 막기 위해, **신규 설치 설비도 `0.45` 워밍업에서 시작**합니다.
> **구간 평균 효율**: 지연 정산 구간 $[t_0, t_1]$의 유효 작업 시간은 사다리꼴 면적 $\int_{t_0}^{t_1} E(u)\,du$로 정확히 닫힌 식(closed-form) 계산합니다(루프 0!).

### 4.3 원자 사이클 정산
$$\Delta t_{\text{eff}} = \min(\text{now} - t_{\text{last}},\, T_{\text{offlineCap}}) \cdot r_{\text{power}} \cdot \bar{E}_{\text{changeover}} \cdot m_{\text{env}}$$

$$\text{cycles} = \min\!\left(\left\lfloor \frac{\Delta t_{\text{eff}} + r_{\text{rem}}}{T_{\text{cycle}}} \right\rfloor,\; C_{\text{input}},\; C_{\text{output}}\right)$$

- `T_offlineCap`: `MOTHERSHIP`은 무제한(상시 30~60초 배치), 향후 `GUILD`/`PLAYER`는 기본 **`24시간`**.
- `m_env`: 행성/구역 환경 보너스 배율(기본 `1.0`).
- **원자성**: `industry_machines FOR UPDATE` 잠금 안에서 `cycles * inputs` 차감 + `cycles * outputs` 적재 + `remainder_ms`·`efficiency_cursor_sec`·`last_evaluated_at` 갱신을 단일 트랜잭션으로 커밋합니다.

---

## 5. 1차 핵심 설비 6종 & 2~3단계 레시피 체계

> 모든 설비는 **단일 `1×1` Polymer 블록**(`16×16` 바닐라+ 생활형 SF 텍스처)이며, 모선 산업 지구에서는 주변을 대형 장식 건축으로 감싸 웅장함을 연출합니다.

| 설비 (`machine_type`) | 역할 | 상태 시각화 (바닐라+ 직관) | 대표 2~3단계 공정 예시 |
|---|---|---|---|
| **발전기 (`GENERATOR`)** | 연료·촉매 → 전력 `W` | 가동 시 따뜻한 주황 발광 + 소량 연기 | 석탄/바이오연료/정제연료 → `W` |
| **배터리 (`BATTERY`)** | 잉여 `Wh` 저장 · 피크 방전 | 충전 단계별 청록 발광/구리전구 톤 | 잉여 전력 저장 · 방어막/피크 완충 |
| **정련기 (`REFINERY`)** | 광물·원유/원자재 → 중간재·연료 | 가열 불빛 + 스파크 | 원광 → 고밀도 합금 · 원료 → 정제 슈트 연료 |
| **수경 농장 (`HYDROPONICS`)** | 물·씨앗·전력 → 식량·바이오 원료 | 은은한 녹색/백색 재배등 | 작물 → 식량 · 바이오매스 → 연료/섬유 |
| **촉매 배양기 (`CATALYST_LAB`)** | 크리스탈/광물 → 특수 에너지·나노 셀 | 청록/자수정 입자 | 마나 크리스탈 → 빙결 촉매 셀 · 나노입자 카트리지 |
| **조립기 (`ASSEMBLER`)** | 중간재 → **완제품(탄약·총기·부품)** | 작업 펄스 불빛 + 짧은 모루/피스턴음 | 합금+에너지 셀 → `pulse_cell_std`/AP/HE · 총기 · 슈트 부품 |

- **GUI 설계** ([design_language_spec.md](design_language_spec.md) 정렬): 무테두리 `sgui` + 바닐라 화로형 좌(입력) → 중(진행률·현재 효율 `%`·전력 상태) → 우(출력) 레이아웃 + 고정 하단 바.

---

## 6. 가상 링크 물류 · 바닐라 레드스톤 · 수명주기

### 6.1 가상 링크 (`industry_links`)
- **조작**: 렌치 아이템으로 **출력 설비/Cargo/Storage 우클릭 → 입력 설비/Cargo/Storage 우클릭** (최대 반경 예: `32블록`, `DynamicParameter` 조정).
- **시각화**: 평소엔 파티클 **0**(화면 깔끔 유지). **렌치를 손에 들었을 때만** 반경 내 연결선이 청록/호박 점선 파티클로 표시됩니다.
- **필터 & 우선순위**: 링크당 선택적 `item_filter`(비우면 전체 이송) + `priority` + 1:N 분배(라운드 로빈 또는 우선순위).
- **배치 순서**: `30~60초` 배치 워커가 `machine` 정산 후 `industry_links`를 따라 1홉 원자 이송(정규 UUID 오름차순 `FOR UPDATE` 잠금으로 교착 `40P01` 원천 방지!).

### 6.2 바닐라 레드스톤 · 호퍼 정책
- **소형 생활용 허용**: 자동 문, 조명 스위치, 소규모 상자 분류 등은 바닐라 그대로 작동("익숙함" 보존).
- **대형 팜만 청크 상한 제한** (`DynamicParameter`): 청크당 호퍼/피스톤/관측기 최대 개수 상한 + 과밀 몹팜 스폰/틱 억제 → 대규모 생산은 자연스럽게 Polymer 공장 설비로 유도.

### 6.3 파괴 · 약탈 · 이설 · 대격변 계승
- **`MOTHERSHIP` 설비**: 안전구역 보호(파괴·약탈 불가). 운영자/의회 권한으로만 재배치.
- **향후 `GUILD` / `PLAYER` 설비 (해금 후)**:
  - **소유자 철거/회수**: 미정산 사이클 먼저 정산 후 내부 버퍼 아이템 안전 반환, 연결된 `industry_links` 자동 삭제. *(재설치 시 효율 `0.45`부터 워밍업)*
  - **야생 / `BREACHED` 공성 약탈**: 내부 버퍼를 `FOR UPDATE` + 3단계 인출로 단일 약탈 가능(복제 0).
  - **청사진 이설 (`:suit-construction`, `INV-CST-001`)**: 이설 직전 가상 링크 자동 `Unbind`, 새 좌표 구역 권한 재검증 후 재연동.
  - **대격변 계승**: 방어 성공한 핵심 공장 라인(설비·레시피·숙련 효율 포함)을 다음 시즌으로 계승 가능.

---

## 7. DB 스키마 초안 (`flyway_history_industry`, `industry V1`)

> *향후 구현 시 `suit-industry/src/main/resources/db/migration/industry/V1__industry_core.sql` + `rollback` 동시 작성 (`INV-MOD-002`).*

| 테이블 | 핵심 컬럼 |
|---|---|
| `industry_recipes` | `recipe_key PK`, `recipe_family`, `machine_type`, `inputs_json`, `outputs_json`, `cycle_ms`, `power_watts`, `research_node_key` *(nullable)*, `commission_allowed`, `base_fee_coins` |
| `industry_power_grids` | `grid_uuid PK`, `owner_type` (`MOTHERSHIP`/`GUILD`/`PLAYER`), `owner_id`, `zone_id`, `vessel_core_tier`, `battery_stored_wh`, `battery_capacity_wh`, `last_evaluated_at` |
| `industry_machines` | `machine_uuid PK`, `owner_type`, `owner_id`, `grid_uuid FK`, `machine_type`, `dimension_id`, `bx`, `by`, `bz`, `active_recipe_key FK`, `status`, `remainder_ms`, `efficiency_start`, `efficiency_min`, `efficiency_dip_sec`, `efficiency_recover_sec`, `efficiency_elapsed_sec`, `last_evaluated_at`, `created_at` |
| `industry_machine_buffers` | `(machine_uuid, io_kind ['INPUT'\|'OUTPUT'], resource_key) PK`, `quantity BIGINT CHECK (quantity >= 0)`, `capacity BIGINT` |
| `industry_links` | `link_id PK`, `source_kind` (`MACHINE`/`CARGO`/`STORAGE_NBT`), `source_ref`, `target_kind`, `target_ref`, `item_filter`, `priority INT`, `active BOOLEAN` |
| `industry_commission_jobs` | `job_uuid PK`, `machine_uuid FK`, `customer_uuid FK users`, `recipe_key`, `quantity`, `fee_paid_coins`, `status` (`QUEUED`/`AVAILABLE`/`DELIVERING`/`DELIVERED`/`CANCELLED`), `delivery_token`, `idempotency_key`, `completes_at` |
| `industry_policy_audit` | `audit_id PK`, `proposal_id`, `actor_uuid`, `policy_key`, `old_value`, `new_value`, `created_at` |

- **전역 락 순서 (`INV-MOD-003`)**: `users (FOR NO KEY UPDATE)` → `guilds` → `zones` → `industry_power_grids` → `industry_machines (UUID 오름차순 FOR UPDATE)` → `industry_machine_buffers` → `industry_commission_jobs`.

---

## 8. 불변조건 · 테스트 추적표 & 리스크

| ID *(제안)* | 핵심 보장 | 구현 경계 | 검증 테스트 |
|---|---|---|---|
| `INV-IND-001` | **질량/아이템 보존**: 입력 없이 출력 생성 불가, 동시 정산·수령·약탈 시 복제/증발 0 | `IndustryEvaluationService`, `industry_machines FOR UPDATE` | 16-way 동시 GUI 오픈+배치 정산 경합, 위탁 3단계 `DELIVERING` 테스트 |
| `INV-IND-002` | **락 DAG 무교착**: 순환/양방향 가상 링크(`A↔B`) 이송 시 PostgreSQL `40P01` 0건 | `IndustryLogisticsWorker` (UUID 오름차순 잠금) | 순환 링크 동시 배치 이송 통합 테스트 |
| `INV-IND-003` | **전환 효율 & 우회 차단**: 레시피 변경 시 `하강→복구` 단조 정합, 철거-재설치 리셋 불가 | `ChangeoverEfficiencyCurve` (순수 닫힌 식 적분) | `t_dip`/`t_rec` 경계값·중복 변경·신규 설치 워밍업 단위 테스트 |
| `INV-IND-004` | **DB↔NBT 격리 & 비강제 로드**: `Storage`(NBT) 링크는 언로드 청크를 강제 로드하지 않음 + `INV-STR-003` 깊이 1 / 64 KiB 준수 | `StorageNbtBridge` (서버 스레드 전용) | 언로드 청크 스킵, 로드 시 반영, 깊이 2 중첩 차단 GameTest |
| `INV-IND-005` | **모선 단독 잠금 & 의회 가드레일**: `maxMachinesByZoneType=0`일 때 설치 거부, 의회 수수료/예산 Min/Max 강제 | `IndustryPlacementGuard`, `IndustryPolicyService` | 초기 모선 외 설치 차단, 범위 밖 의회 정책 거부 테스트 |

- **핵심 리스크**:
  1. **DB(`Cargo`/공장) ↔ NBT(`Storage`) 이중 저장소 크래시**: 비정상 종료로 청크 NBT만 직전 저장본으로 롤백되면 아이템 복제/소실 위험이 있습니다. 초기엔 `MOTHERSHIP` 공장 ↔ `Cargo`(100% DB)만 가동되므로 안전하며, 향후 `GUILD`/`PLAYER` 해금 전에 `setChanged()` + 멱등 이송 로그를 반드시 검증해야 합니다.
  2. **모선 코어 전력 병목**: 방어막과 공장이 같은 모선 코어 전력을 공유하므로, 레이드/전투 중 방어막에 전력을 뺏겨 공장이 자동 감속되는 우선순위 규칙(`방어막 우선 > 위탁 가공 > 자동 생산`)을 명확히 두어야 합니다.
  3. **전환 효율 튜닝**: `T_dip`/`T_rec`가 너무 길면 의회 정책 변경이 답답하고, 너무 짧으면 단타 스위칭 억제가 약합니다. 전부 `DynamicParameterRegistry`로 노출해 라이브 데이터로 조정합니다.
