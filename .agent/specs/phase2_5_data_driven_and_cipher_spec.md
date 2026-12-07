# Feature Spec: Phase 2.5 데이터 주도 기반 개편 및 슈트 암호화·복호화 체계

- **상태**: Implemented & Verified (2026-11-28 — 13개 스위트 48/48 통과, `0 skipped`)
- **작성일**: 2026-11-27 (최종 검증: 2026-11-28)
- **관련 로드맵 Phase**: Phase 2.5 (코어 기반 구축) & Phase 3 (복호화·재설정·명령어 확장 계획)

> [!NOTE] 구현 기준선 안내 (`develop` @ `3400638`)
> 본 문서는 Phase 2.5 역사적 스펙 원문입니다. 현재는 명령어(`SuitBlueprintSubcommand`·`SuitCipherSubcommand`, `/suit`·`/ops suit`·`/suitdev suit`)가 완비되었으며, `Suit.ioScope` → `SuitCoreRuntime.ioScope`, 단일 Flyway `V4` → 독립 14도메인 Flyway(`system_parameters`는 `:suit-core`, `suit_blueprints`는 `exosuit V1`)로 이관되었습니다. 설계도 포맷은 본문의 완제품 스펙 `SBP1:`(`suit_blueprints`)과 PR #26 `ADR-022` 무기고 로드아웃 청사진 **`SLB1:`**(`suit_loadout_blueprints`, 개인 18칸)이 공존합니다. *(길드 복호화 전용 월드 설비 블록/GUI는 미구현)*

---

## 1. 목적 및 범위 (Scope)

현재 코드베이스의 하드코딩 지점(고정 `SuitMk1Spec.DEFAULT`, 바자 2% 수수료·0% 보관료 상수, 슈트 스펙에 혼재된 차원 대기 상수, 비영속 모선 안전구역, 미착용 슈트의 전역 메모리 적재)을 제거하고, **서버 재시작/코드 배포 없이 데이터와 운영 변수를 관리·확장할 수 있는 기반**을 구축한다.

### In-Scope (Phase 2.5 코어 기반)
1. **캐리어(`ItemStack` / 착용 개체) 내부 `suit` 데이터 자기완결 스키마 및 착용 중 전용 연산**:
   - 개별 슈트의 모든 실체 데이터(발급 시점 고정 스펙 스냅샷, 연료·발열·충전 상태, 암호화 슬롯, 복호화 진행도)를 아이템/착용 개체의 커스텀 데이터 내 `suit` 변수(`CUSTOM_DATA["suit"]`)에 저장한다.
   - 서버 런타임은 유저/개체가 보유한 미착용 슈트를 메모리에 올려두지 않으며, **착용 중인 슬롯·개체만 틱 연산**하고 탈착 즉시 런타임 캐시에서 제거한다.
2. **발급 시점 스펙 영구 고정(Immutable Vintage Spec) & 영구 설계도 저장소(`suit_blueprints`)**:
   - PostgreSQL `suit_blueprints` 테이블을 "언제든 꺼내 쓸 수 있는 영구 설계도 도서관"으로 운영하고, 압축 인코딩 문자열(`SBP1:...`) 직렬화/역직렬화 코덱을 제공한다.
   - 슈트 발급 시 당시 설계도의 물리/외형 스펙을 `suit` 데이터에 영구 박제하여, 이후 설계도 수정·단종이 일어나도 기존 발급 슈트는 원형 스펙을 그대로 유지한다(빈티지/프리미엄 수집 경제).
3. **차원 대기 상수 분리 및 무중단 동적 시스템·거버넌스 변수 엔진 (`system_parameters`)**:
   - `yBase`, `rho0`, `atmosphereHeight`를 슈트 스펙에서 분리해 차원별 동적 환경 변수로 이관한다.
   - 바자 거래세율(`trade_tax_rate`, 의회 의결로 1%~50% 등 동적 조정)·지연 보관료율, 모선 안전구역(활성 여부·좌표·반경), 비행 물리 보정치, `StaleDeliveryMonitor` 주기를 PostgreSQL `system_parameters` + `parameter_audit_log` + 무잠금 인메모리 스냅샷(`AtomicReference`)으로 관리해 리로드 없이 즉시 반영한다.
4. **물리 '암호화 키 아이템' 및 암호화/복호화 데이터 기반**:
   - 슈트 `suit` 데이터 내 암호화 슬롯(`encryption_uuid`, `encryption_strength`, `decryption_progress`), 암호화 코드(`CipherCodeSpec`), 복호화 코드(`DecryptionCodeSpec`) 모델을 정의한다.
   - 물리 '암호화 키 아이템'(`CipherKeyItem`, `CUSTOM_DATA`에 `encryption_uuid` 내장)을 정의하고, 암호화된 슈트는 착용자가 대응하는 `encryption_uuid` 키 아이템을 소지할 때만 추진체를 기동하도록 검증한다.

### Out-of-Scope (명시적 제외)
- **인게임 명령어(`prd.minecraft.suit.command.*`) 일체 수정 및 신규 명령어 추가 금지** *(사용자 지침: "명령어는 아직 건들지마" — Phase 2.5에서는 코어 데이터/서비스/물리 계층만 구축하며, 명령어/의회·디버그 CLI 연결은 후속 단계에서 별도 승인 후 수행한다).*
- **길드 복호화(해킹) 실행 설비/UI 및 슈트 암호 재설정(Rekey) 실행 컨텐츠** → 본 문서 §4.2 및 Phase 3 로드맵에 상세 설계로만 명문화한다.

---

## 2. 캐리어 `suit` 데이터 스키마 & 메모리 수명주기

### 2.1. `CUSTOM_DATA["suit"]` 자기완결 구조
아이템 스택(`ItemStack`) 또는 착용 개체의 커스텀 데이터 아래 `suit` 컴파운드에 아래 4개 영역을 직렬화한다.

1. **식별·계보 (`identity`)**:
   - `suit_uuid`: PostgreSQL `suits` 감사 원장(구매·3단계 지급·Permadeath)과 연결되는 고유 UUID
   - `blueprint_id`: 발급 원본 설계도 ID (예: `standard_mk1`, `guild_vanguard_a`)
   - `blueprint_revision`: 발급 당시 설계도 리비전 번호 (빈티지 판별용)
   - `display_name`, `projection_item_id`, `tint_rgb`, `trim_pattern`, `trim_material`: 서버 재시작 없이 단일 범용 Polymer 캐리어 아이템으로 외형을 패킷 투영하기 위한 메타데이터
2. **발급 시점 고정 스펙 스냅샷 (`baked_spec` — 발급 후 영구 불변)**:
   - `max_fuel`, `impulse_fuel_cost`, `impulse_heat_gain`, `max_heat`, `passive_cooling_per_sec`, `max_impulse_charges`, `charge_regen_ms`, `alpha`, `beta`, `base_thrust_speed`, `vertical_lift`
   - *환경 상수 제외*: `y_base`, `rho0`, `atmosphere_height`는 행성/차원 속성이므로 슈트 스펙에 포함하지 않는다.
3. **가변 가동 상태 (`runtime_state`)**:
   - `fuel`, `heat`, `charges`, `last_updated_ms`, `last_charge_regen_ms`
4. **암호화·복호화 진행도 및 파괴 상태 (`cipher`, `destroyed`)**:
   - `encryption_uuid`: `UUID?` (`null`이면 비암호화 슈트 — 키 아이템 없이 누구나 사용 가능)
   - `encryption_strength`: `Long` (암호 해독에 필요한 총 작업량/저항치, 비암호화 시 `0`)
   - `decryption_progress`: `Long` (현재까지 누적된 복호화 진행도 `0 .. encryption_strength`)
   - `destroyed`: `Boolean` (`SuitDeathListener`가 슬롯 제거 직전 스탬프하며, 코덱·컨트롤러는 `destroyed == true` 캐리어의 재사용·연료 보충을 차단)

### 2.2. 캐리어 단일 진실 원천, 무복사 틱 캐싱 & 사망·복제 방어 원칙
- **캐리어 SSOT & 미착용/파괴 UUID 비적재**: 미착용 슈트는 물론 파괴된 슈트 UUID도 서버 힙 메모리에 영구 보관하지 않는다. `SuitFlightController`는 온라인 착용자에 한해 `CustomData` 컴포넌트 참조 동일성(`===`) 캐시만 유지하고(20 TPS 매 틱 `copyTag()` 역직렬화 배제), 착용 해제·사망·로그아웃·서버 종료 시 즉시 해제한다.
- **중복 `suit_uuid` 단일 가동 원칙**: 동일 `suit_uuid`가 복제되어 2인 이상이 동시에 착용·기동하려 하면 `ActiveSuitOwnershipTracker`가 최초 가동자 1명만 허용하고 후발 중복 슈트의 구동을 차단한다(UUID 임의 재발급은 복제 세탁을 허용하므로 금지).
- **암호 필드 자가 복구**: `CUSTOM_DATA["suit"].cipher`가 누락되거나 `encryption_uuid` / `encryption_strength`가 손상된 경우 슈트를 폐기하지 않고 안전하게 `SuitCipherSlot.UNENCRYPTED`(비암호화)로 전환한다.
- **재접속·재시작 상태 보존 & 크래시 좀비 회수**: 로그아웃(`DISCONNECT`)과 서버 종료(`SERVER_STOPPING`) 시 착용 중인 슈트의 최신 연료·발열·충전 상태를 `CUSTOM_DATA["suit"].runtime_state`에 플러시하여 재접속/재시작 후에도 그대로 복원한다. 또한 서버 크래시로 인해 PostgreSQL `suits.status = 'DESTROYED'`만 커밋되고 월드 세이브가 롤백된 경우, 재착용 시 비동기 DB 대조(`triggerAsyncDestroyReconciliation`)로 해당 좀비 슈트를 즉시 회수·소거한다.
- **확정 사망(`ServerPlayer.die` `HEAD`) 전용 영구 파괴**: `ServerPlayerDeathMixin`이 취소 가능한 `ALLOW_DEATH` 및 불사의 토템 보호를 모두 통과한 뒤 `dropAllDeathLoot` 직전에 `SuitDeathListener.onConfirmedPlayerDeath`를 호출하므로, 취소된 사망에서는 슈트가 절대 소거·파괴되지 않는다. (향후 Phase 3 블랙박스/칩 드롭 역시 동일 1회 확정 사망 훅 + PostgreSQL `ACTIVE -> DESTROYED` 단일 전이 조건으로 크래시 복제를 차단한다.)
- PostgreSQL `suits` / `suit_events` 테이블은 **구매, 3단계 지급 보존(`AVAILABLE -> DELIVERING -> DELIVERED`), 및 Permadeath(`ACTIVE -> DESTROYED`) 감사 원장** 역할만 수행하며, 틱 단위 비행 상태를 DB에 저장·조회하지 않는다.

---

## 3. 영구 설계도 저장소(`suit_blueprints`) & 무중단 동적 변수(`system_parameters`)

### 3.1. `suit_blueprints` (설계도 도서관 + 인코딩 코덱)
- 특정 길드나 이벤트가 요청한 신규/커스텀 슈트 설계도를 코드 수정·재배포 없이 PostgreSQL에 영구 저장하고 언제든 꺼내 쓸 수 있다.
- **인코딩 문자열 포맷 (`SBP1:<Base64Url>`)**: 설계도 스펙 + 외형 메타데이터 + CRC32 체크섬을 포함한 휴대용 인코딩 포맷을 정의하여 저장소 등록(Import) 및 백업/추출(Export)을 지원한다.
- **불변성 보장**: 동일 `blueprint_id`를 새 리비전으로 수정하거나 `active = false`(단종) 처리해도, 이미 발급된 슈트 아이템의 `CUSTOM_DATA["suit"].baked_spec`은 절대 변경되지 않는다.

### 3.2. `system_parameters` & `parameter_audit_log`
- 코드에 흩어져 있던 하드코딩 상수들을 타입·허용 범위(`min_value`, `max_value`)·권한 등급(`COUNCIL` / `DEV_DEBUG`)이 정의된 중앙 레지스트리로 통합한다.
- **20 TPS 무부하 읽기**: 서버 스레드는 `AtomicReference<SystemParameterSnapshot>`만 O(1)로 읽는다(`INV-THR-001` 준수). 변경은 `Suit.ioScope`에서 PostgreSQL 트랜잭션 커밋 + `parameter_audit_log` 기록 후 즉시 인메모리 스냅샷을 교체한다.
- **주요 동적 변수 대상**:
  - **거시경제 (`COUNCIL`)**: `bazaar.trade_tax_rate` (예: `0.00 ~ 0.50`, 의회가 1%~50% 등 실시간 운영 가능), `bazaar.storage_fee_rate_per_hour`
  - **안전구역 (`COUNCIL` / `DEV_DEBUG`)**: `mothership.safezone.enabled`, `mothership.safezone.dimension_id`, `mothership.safezone.center_x`, `mothership.safezone.center_z`, `mothership.safezone.radius`
  - **차원 대기 환경 (`DEV_DEBUG`)**: `atmosphere.<dimension>.y_base`, `atmosphere.<dimension>.rho0`, `atmosphere.<dimension>.atmosphere_height`
  - **비행·감시 튜닝 (`DEV_DEBUG`)**: `physics.impulse.max_thrust_density_cap` (기존 `1.5`), `physics.impulse.min_vertical_boost_offset` (기존 `0.35`), `physics.flight.sneak_cooldown_ms` (`600`), `physics.flight.hud_interval_ticks` (`10`), `monitor.stale.threshold_minutes` (`5`), `monitor.stale.check_interval_ms` (`900000`)

---

## 4. 물리 '암호화 키 아이템' 및 Phase 3 복호화·재설정 계획

### 4.1. Phase 2.5 기반 (암호 잠금 & 물리 키 아이템 검증)
- **암호화 코드(`CipherCodeSpec`)**: `encryption_uuid: UUID`, `encryption_strength: Long (> 0)`
- **복호화 코드(`DecryptionCodeSpec`)**: `code_id: String`, `decryption_power: Long (> 0)`
- **물리 암호화 키 아이템(`CipherKeyItem`)**: Polymer 기반 서버사이드 아이템으로, `CUSTOM_DATA`에 `encryption_uuid`를 저장한다.
- **기동 권한 판정**: 슈트의 `encryption_uuid`가 `null`이 아닐 경우, 착용자의 인벤토리(메인 슬롯/보조 슬롯 등 지정 탐색 범위)에 **동일한 `encryption_uuid`를 가진 `CipherKeyItem`이 존재하는지** 확인하고, 없으면 Impulse 추진체 기동을 차단한다.

### 4.2. Phase 3 계획 (길드 복호화 해킹 & 암호 재설정)
- **길드 복호화 진행도 루프**:
  - 길드(또는 해독 설비)가 암호화된 슈트에 `decryption_power`를 가진 복호화 코드를 투입·가동하면 슈트 데이터 내 `decryption_progress`가 누적된다(`0` → `encryption_strength`).
  - `decryption_progress >= encryption_strength`에 도달하면 해독이 완료되며, **대상 슈트와 동일한 `encryption_uuid`를 가진 물리 '암호화 키 아이템'을 생성해 지급**한다.
  - 이 키 아이템을 확보한 길드는 동일한 `encryption_uuid`로 잠긴 모든 슈트를 즉시 기동·운용할 수 있다.
- **유출 대응 암호 재설정 (Rekey / Key Rotation)**:
  - 키가 탈취·복호화된 길드는 새 `encryption_uuid`(및 강화된 `encryption_strength`)를 가진 신규 암호화 코드로 슈트의 암호를 재설정하고, 새 키 아이템을 길드원에게 재배포해 기존 유출 키를 무력화할 수 있다.
  - **보안 규칙**: 암호 재설정은 **현재 슈트의 유효한 `encryption_uuid` 키 아이템을 실제로 소지한 상태(또는 비암호화 상태)에서만 허용**하여, 해독 없이 노획 슈트를 무단 재암호화하는 우회를 차단한다.

---

## 5. 영향받는 불변조건 및 추적표

| Requirement / INV ID | 구현 대상 컴포넌트 | DB / 스레드 / 캐리어 경계 | 검증 결과 |
|---|---|---|---|
| `INV-THR-001` | `DynamicParameterRegistry`, `SuitBlueprintRegistry`, `Suit` | 서버 스레드 DB 호출 금지, `AtomicReference` O(1) 조회 + `Suit.ioScope` 갱신 | `Phase25PostgresIntegrationTest` (`VERIFIED`) |
| `INV-THR-002`, `INV-THR-003` | `SuitFlightController`, `BazaarCoordinator`, `MothershipSafezone` | 착용 개체 슬롯 조회·수정은 서버 스레드 전용; 미등록 차원 진공(`rho0=0.0`) 기본값 | `Phase25CarrierAndCipherTest`, `ServerThreadSessionPostgresIntegrationTest` (`VERIFIED`) |
| `INV-CONS-001`, `INV-CONS-005`, `INV-CNC-001` | `BazaarService` (`pricingProvider`), `BazaarCoordinator` | 트랜잭션 시작 시 스냅샷 세율·보관료율 캡처 후 `trade_tax`·`storage_fee` 원자 기록 + `CHECK` 보존 | `Phase25PostgresIntegrationTest` 동시 세율/보관료 변경 경쟁 테스트 (`VERIFIED`) |
| `INV-SPEC-IMMUTABLE` | `SuitCarrierCodec`, `SuitBlueprintCodec`, `SuitBlueprintRegistry`, `ExosuitCarrierItem`, `SuitService` | 설계도 개정·단종 후에도 기존 발급 슈트 `CUSTOM_DATA["suit"].baked_spec` 영구 불변 (`suits.blueprint_revision`) | `Phase25CarrierAndCipherTest`, `Phase25PostgresIntegrationTest` (`VERIFIED`) |
| `INV-CIPHER-KEY` | `CipherKeyItem`, `CipherKeyAuthorization`, `SuitCipherSlot`, `SuitFlightController` | 비암호화(`null`) 허용, 암호화 시 메인 36칸/오프핸드 동일 `encryption_uuid` 키 소지 시에만 기동, Rekey 시 기존 키 검증 | `Phase25CarrierAndCipherTest` (`VERIFIED`) |

---

## 6. 적용 스키마 변경 및 롤백 계획 (Flyway `V4`)
- `V4__create_blueprints_and_system_parameters.sql`:
  - `suit_blueprints` (`blueprint_id VARCHAR(64) PK`, `revision INTEGER`, `display_name`, `purchase_price BIGINT`, `spec_json JSONB`, `encoded_blueprint TEXT`, `active BOOLEAN`, `created_at`, `updated_at`)
  - `system_parameters` (`param_key VARCHAR(128) PK`, `category VARCHAR(32)`, `access_tier VARCHAR(16)`, `value_type VARCHAR(16)`, `param_value TEXT`, `min_value TEXT NULL`, `max_value TEXT NULL`, `description TEXT`, `updated_by UUID NULL`, `updated_at TIMESTAMPTZ`)
  - `parameter_audit_log` (`id BIGSERIAL PK`, `param_key`, `old_value`, `new_value`, `actor_uuid NULL`, `reason TEXT`, `changed_at TIMESTAMPTZ`)
  - `suits.blueprint_revision INTEGER NOT NULL DEFAULT 1` (`chk_suits_blueprint_revision_positive`)
  - 초기 시드: `standard_mk1` 설계도 및 Phase 2.5 기본값 19종(`bazaar.*`, `mothership.safezone.*`, `atmosphere.default.*` 진공 기본값, `atmosphere.minecraft:overworld.*`, `physics.*`, `monitor.stale.*`) 마이그레이션.
- **롤백 SQL**: `src/main/resources/db/rollback/V4__rollback_blueprints_and_system_parameters.sql` (`parameter_audit_log`, `system_parameters`, `suit_blueprints` `DROP` 및 `suits.blueprint_revision` 컬럼/제약 제거).
