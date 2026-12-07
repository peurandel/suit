# Feature Spec: Phase 3A — 물리 코어·부품·4부위 갑옷 무기고 워크벤치, 4대 전개 모드, 나노입자 및 전투 모드 핫바 체계

- **상태**: `Phase 3A-1` (`64/64`) · `Phase 3A-1.5` (`ADR-013`, `81/81`) 완료 / `Phase 3A-2` **순수 엔진·DB(`exosuit V4`)·유틸 4종·`ARMORY_GANTRY` 완료, 일부 월드·UI 배선 대기** (`develop` @ `3400638`)
- **작성일**: 2026-11-29 (철학 재정렬 개정) / 2026-12-02 (`ADR-012 ~ ADR-016` 동기화) / 2026-12-07 (`develop` @ `3400638` 기준선 동기화)
- **관련 로드맵 Phase**: Phase 3A (`3A-1`/`3A-1.5` 완료, `3A-2` 도메인·DB 완료, 후속 PR #26 `ADR-022` · PR #29 · PR #30 반영)
- **상위 기획서**: [suit_and_weapon_design_v1.1.md](suit_and_weapon_design_v1.1.md), [system_design_v2.md](system_design_v2.md), [phase2_5_data_driven_and_cipher_spec.md](phase2_5_data_driven_and_cipher_spec.md)
- **선행 결정 기록**: [ADR-011 ~ ADR-016](../memory/decisions.md) · `ADR-017` · `ADR-020` · `ADR-022` · `ADR-023`

> [!NOTE]
> **구현 기준선 동기화 (`develop` @ `3400638`)**:
> - **영구 워크벤치 (PR #29 @ `10049c3`)**: `ArmoryStationBlock`이 `ArmoryStationBlockEntity`로 전환되어 GUI 닫기/접속종료/종료 시 미적용 작업 공간이 **블록에 영구 보관**됩니다(1-place 보존, `SingleBlockEditorLock` 토큰 락). **명시적 취소 버튼(`isExplicitCancel = true`)**만 인벤토리로 반환하며, 블록 파괴 시 강제 종료·드레인 후 1회 드롭됩니다.
> - **통합 가상 핫바 (PR #26 `ADR-022`)**: 전투 모드 핫바가 `activeSlots[0..7]`(1~8번 자유 배치, `0`무장 허용, 동일 `MUZZLE` 중복 장착 및 `lastMuzzleFireByPartId` 공유 쿨다운) + `8`(9번)=해제/도킹, 소프트웨어 베이 **27칸**, `SLB1:` 개인 청사진 **18칸**으로 확장되었습니다.
> - **명령어 (PR #30 @ `3400638`)**: `/suit armory`·`/suit fire`·`/suit tactical` → **`/suitdev suit armory|fire|tactical`**(비PROD 전용), `/suit admin ...` → **`/ops suit ...`**로 3계층 분리되었습니다.
> - **스키마 (`ADR-017`)**: 본문의 구 단일 `V5`/`V6` → 독립 `flyway_history_exosuit` **`V2`/`V3`**로 이관(현재 **`V1~V5`**; `V4` 도킹·유틸 4종, `V5` `activeSlots`·`suit_loadout_blueprints`). `Suit.ioScope` → `SuitCoreRuntime.ioScope`.
> - **Phase 3A-2 엔진 vs 월드 배선**: `SuitUtilityController`(4종)·`ARMORY_GANTRY` 가드 배선 완료; `SuitNanoparticleEngine`은 `retractNanoArmor`만 배선(`remainingDurabilityRatios = 1.0` 하드코딩, 나노 카트리지 아이템·다이얼 UI 미배선), `SuitDockService`는 DB/동시성만 완료(월드 아머스탠드 리스너 대기), `REMOTE_PARTS_SUMMON` Display 연출은 `ADR-020` CBT 유예.

---

## 1. 목적 및 범위 (Scope)

기존 Phase 3A 미커밋 v1 초안(DB 코어 1개 소모 + GUI 버튼 순환 무료 파츠 선택 + 일회성 영구 봉인 + `/suit fire` 명령어 사격)은 원형 프로젝트(`Customizable-IronMan-DataPack`)의 **"실물 코어·부품·갑옷을 직접 모아 무기고 작업대에 꽂고 빼며 튜닝하고 핫바로 운용하는"** 철학 및 본 서버의 바자/공장 AI 부품 경제 순환과 괴리가 있었다.

본 스펙은 **Phase 3A를 `3A-1`과 `3A-2` 두 단계로 재설계**하여, 물리 자산 기반 커스터마이징·데이터 주도 부품 레지스트리·전투 모드 핫바 우클릭·코어별 4대 전개 모드·나노입자 자원을 PostgreSQL SSOT 및 서버사이드 20 TPS 경계 위에서 완결한다.

### In-Scope — Phase 3A-1 (핵심 물리 조립·데이터 주도 부품·전투 모드·사망 드롭)
1. **완전 데이터 주도 부품·코어 레지스트리 (`suit_part_definitions`, `Flyway V5` 재설계)**:
   - 기존 `SuitPartCatalog` / `SuitWeaponController`의 Kotlin 코드 하드코딩을 제거하고, 모든 코어·장갑 모듈·추진계·골격·포구·전술 액티브·소프트웨어/패시브 칩 정의를 PostgreSQL `suit_part_definitions` + 무잠금 인메모리 스냅샷(`AtomicReference`)으로 관리한다.
   - 코드에는 순수 실행 핸들러(`behavior_key`: 예 `RAYCAST_RAIL`, `RAYCAST_ROTARY`, `ACOUSTIC_PULSE`, `NANO_CORROSIVE_BEAM`, `CORROSIVE_AOE`, `PHASE_BLINK`, `NANO_COATING`, `THERMAL_FEEDBACK`, `PASSIVE_REGEN` 등)만 유지하고, 피해량·사거리·연료·발열·쿨다운·`Scale`·방호·반동·갑옷 제약·봉인 정책·전개 모드·슬롯 용량은 전부 DB 데이터로 주입한다.
2. **거래 가능한 물리 코어 & 물리 부품 (`SuitPartItem`) + 부품 단위 빈티지 박제**:
   - 코어와 모든 기능 부품은 제작·바자·유저 간 거래가 가능한 **실물 아이템**으로 발급되며, 발급 시점의 스펙 스냅샷이 아이템 `CUSTOM_DATA`에 박제된다(`INV-SPEC-IMMUTABLE`).
   - 코어는 최초 발급 시 PostgreSQL에 `suit_uuid`(또는 물리 코어 `core_uuid` → 단일 `suit_uuid` 승격)를 등록하되 계정 귀속(`owner_uuid` 고정)을 강제하지 않아 유저 간 거래/양도가 가능하며, 중복 복제 코어로 2기 이상 슈트를 가동·출하하는 행위는 DB 유니크 제약과 `ActiveSuitOwnershipTracker`로 차단한다(`INV-CORE-ONCE`).
3. **4부위 실물 갑옷 슬롯 + 장갑 기능 모듈 분리 & 코어별 갑옷 제약 (`ArmorConstraint`)**:
   - 유저가 야생/경제에서 직접 제작·염색·트림·인챈트·플레이어 헤드까지 꾸민 **실제 4부위 갑옷(투구·흉갑·각반·부츠)**을 무기고 갑옷 슬롯에 물리적으로 투입한다.
   - 각 코어 정의는 `ArmorConstraint`(예: `ANY`, `LEATHER_ONLY`, `NETHERITE_ONLY`, `TAG/WHITELIST`, 필수/금지 슬롯 등)를 데이터로 보유하여, 특정 코어가 지정 유형의 갑옷만 요구하는 유연한 규칙을 강제한다.
   - 이와 별개로 **장갑 기능 모듈 슬롯(`ARMOR`)**에 물리 부품(공간 장갑 `Scale 1.35`, ERA, STF 등)을 투입해 SF 물리·열역학 트레이드오프를 합산 적용한다.
4. **v1.1 5대 파츠 골격 + 코어별 가변 슬롯**:
   - 기본 골격(4부위 실물 갑옷 + 장갑·추진·골격·포구 4기능 슬롯) 위에, 코어 데이터로 **전술 액티브 슬롯 수(기본 2개, 예: 1~4개 가변)** 및 **소프트웨어/패시브 칩 슬롯 수(0~N개)**를 정의한다.
5. **Polymer 무기고 설비 블록 (`Armory Station`) + 개인별 트랜잭션 `sgui` 워크벤치**:
   - 일반 유저는 월드에 설치된 Polymer 무기고 설비 블록을 우클릭해 **개인별 트랜잭션 `sgui` 워크벤치 세션**을 연다(모선 공용 구역에서도 타인 약탈·동시성 충돌 차단, GUI 종료 시 미적용 투입 부품·갑옷 자동 반환).
   - **봉인 및 재튜닝 규칙**:
     - 코어 속성 `mutability_policy`: `MUTABLE_AT_ARMORY`(기본: 약간의 튜닝 수수료 지불로 기존 슈트를 다시 올려 파츠/갑옷 교체 가능) vs `SEALED_ON_SHIP`(최초 조립 출하 후 영구 봉인).
     - 부품 속성 `detach_policy`: `RECOVERABLE`(기본: 탈착 시 발급 시점 빈티지 스펙 그대로 물리 부품 100% 회수) vs `DESTROY_ON_REMOVE`(탈착·교체 시 소각).
   - **초보자 프리셋(기동형/중장갑형/지원형)**: 무료 생성 버튼 폐지 → **"필요 부품 체크리스트 가이드 + 내 인벤토리 보유 실물 부품 원클릭 자동 배치"**로 전환.
   - **출하 시점 스냅샷 완전 영속화**: 조립/튜닝 확정 시 최종 `baked_spec_json`, `loadout_json`, `armor_snapshot`, `sealed` 상태를 PostgreSQL `suits`와 캐리어 `CUSTOM_DATA["suit"]`에 동시에 박제하여, `/suit claim` 지연 수령 시 카탈로그 재계산으로 스펙·외형이 변질되는 버그를 원천 제거한다.
   - `/suit armory` 명령어는 **OP(운영자/테스트) 전용**으로 제한한다.
6. **전투 모드 토글(`웅크리기 + F`) 기반 핫바 우클릭 조작**:
   - 슈트 착용 상태에서 **`웅크리기 + F`(Swap Hands 패킷 서버사이드 가로채기)**로 `일반 야생 모드 ↔ 슈트 전투 모드`를 전환한다.
   - 전투 모드에서는 플레이어의 실제 야생 인벤토리를 건드리지 않는 **서버사이드 가상 핫바 오버레이(Zero-Inventory-Mutation)**로 `1번=주장비`(현재 구현은 주무장 포구, `Phase 3A-2`부터 유틸 주모듈 배치 가능 — `ADR-015`), `2번=전술/유틸#1`, `3번=전술/유틸#2`(코어 전술 슬롯 수만큼 동적 확장), `9번(또는 설정된 offslot)=슈트 해제/도킹`을 매핑하고 우클릭으로 즉시 발동한다.
   - 기존 `/suit fire`, `/suit tactical <1|2>`는 OP/디버그·접근성 보조 명령어로 유지할 수 있으나 기본 플레이 루프는 전투 모드 우클릭으로 일원화한다.
7. **착용 중 확정 사망 처리 (코어 Permadeath + 4부위 갑옷·부품 1회 드롭)**:
   - `ServerPlayer.die` `HEAD` 확정 사망 훅에서 **코어(`suit_uuid`)만 영구 파괴(`ACTIVE -> DESTROYED`)**하고, 장착 중이던 4부위 실물 갑옷과 회수 가능 기능 부품(`RECOVERABLE`, 동적 파라미터 `suit.death.part_drop_rate` 기본 `1.0` 적용)을 사망 지점에 **정확히 1회만 전리품으로 드롭**한다(`INV-DEATH-LOOT-ONCE`, 바닐라 방어구 슬롯과 이중 드롭 차단).

### In-Scope — Phase 3A-2 (나노입자 제3 자원, 4대 전개 모드 & 비전투 유틸 모듈 기초)
1. **나노입자 (`Nanoparticle`) — 나노 코어 계열 전용 제3 자원**:
   - 일반 코어 슈트는 기존대로 연료·발열 2게이지의 단순성을 유지한다.
   - `uses_nanoparticles = true`인 나노 코어 계열만 3번째 게이지 **나노입자(`nano / max_nano`)**를 운용한다.
   - **역할**: ① 4부위 갑옷 전개 및 무기고 내 **부위별 내구도 ↔ 나노 비용·착장 지연 다이얼** 조정(`mk61` `armorcost` 계승), ② 슈트 해제 시 4부위 잔여 내구도를 나노입자로 환수, ③ 전투 중 파손 갑옷 현장 수복 및 나노 기반 형태/기능 전환, ④ 바자/공장 AI에서 유통되는 **나노입자 카트리지** 아이템으로 보급.
2. **4대 코어 전개·착탈 모드 (`SuitDeploymentMode`)**:
   - `ARMORY_GANTRY` (구형 아머리 전용): 월드 무기고 설비 블록에서만 슈트 착탈 가능(야외 즉석 착탈 차단).
   - `ARMOR_STAND_DOCK` (아머스탠드 도킹형): 전투 모드 9번(해제/도킹) 시 월드에 4부위 갑옷을 전부 입은 아머스탠드가 생성되어 슈트를 거치하고, 다시 우클릭하면 아머스탠드가 사라지며 플레이어에게 착장.
     - **소유·노획 규칙**: 비암호화 시 누구나 착용/회수 가능. 암호화 시 **동일 `encryption_uuid` 물리 키 소지자만 즉시 착용** 가능하며, 모선/보호 안전구역 밖에서 타인이 파괴·해체하면 **암호 잠긴 캐리어 아이템으로 드롭**되어 적 길드 복호화(해킹) 대상 자산으로 노획 가능.
   - `REMOTE_PARTS_SUMMON` (Mk.42 원격 파츠 호출형): 흉갑 코어(또는 호출기)를 기준으로 호출 시 4부위 갑옷을 입힌 4마리 아머스탠드(또는 Display 엔티티)가 날아와 순차 착장되는 연출 및 물리 동기화.
   - `NANO_DEPLOY` (나노 전개형): 단일 코어 아이템 1칸만 휴대하다 우클릭 시 나노입자를 소모해 4부위 갑옷을 몸에 순차 전개하고, 해제 시 잔여 내구도를 나노로 환수하며 다시 단일 코어 아이템으로 수납.
3. **다목적 비전투 유틸리티 슈트 모듈 기초 (`ADR-012`)**:
   - 슈트가 전투 전용 장비에 머무르지 않도록 `suit_part_definitions` + `behavior_key` 체계를 확장해 **채굴(광산 레이저·광맥 스캐너)**, **건축(정밀 호버·도달 보조)**, **공병/지원(아군 수리 빔)** 기초 모듈 시드를 추가하고, 전투/운용 모드 가상 핫바(`1=주장비, 2..N=전술/유틸`) 및 모선 안전구역 PvP 보호 경계와 정합적으로 연동한다.

### Out-of-Scope (Phase 3B / Phase 4 후속 범위)
- 모선 소형 개인 락커, 길드 슈트 복호화/Rekey 전용 월드 설비 블록 및 GUI, 무법자 누더기 리그 4슬롯 비트마스크, 비정형 경매장, 길드·3계층 함선 인스턴스·노-레드스톤 Polymer 산업 설비 기초 (`Phase 3B`)
- 등급별 외부 행성·공장 AI 2-Tier & 탄력 통화·개인 기반 의회·이원화 언론·틱 분할 청사진/제한적 구조물 이설·대격변 소프트 시즌 (`Phase 4`)

---

## 2. 기능 요구사항 (Functional Requirements)

### Phase 3A-1 (완료)
- [x] `REQ-3A1-001` (DB 부품·코어 레지스트리): PostgreSQL `suit_part_definitions` 테이블과 `AtomicReference` 무잠금 스냅샷으로 코어·장갑·추진·골격·포구·전술·소프트웨어 정의를 관리하며, 코드에 하드코딩된 스펙 상수를 제거하고 `behavior_key` 실행기만 유지한다.
- [x] `REQ-3A1-002` (물리 코어 & 부품 빈티지): 코어와 기능 부품은 모두 거래 가능한 물리 아이템으로 발급되며, 발급 시점 스펙(`baked_part_spec`)을 아이템 NBT에 영구 박제한다.
- [x] `REQ-3A1-003` (4부위 실물 갑옷 & 코어별 갑옷 제약): 무기고에서 4부위 실물 갑옷(투구·흉갑·각반·부츠)을 직접 투입하고, 코어의 `ArmorConstraint` 규칙에 맞지 않는 갑옷 투입을 즉시 거부한다.
- [x] `REQ-3A1-004` (코어별 가변 슬롯): 기본 4기능 슬롯 + 코어 정의에 따른 전술 액티브 슬롯(기본 2개, 가변) 및 소프트웨어/패시브 칩 슬롯을 워크벤치와 런타임에 동적 반영한다.
- [x] `REQ-3A1-005` (Polymer 무기고 설비 & 트랜잭션 세션): Polymer 무기고 설비 블록 우클릭으로 `sgui` 워크벤치를 연다. *(`[현황]` PR #29 이후 일반 닫기·접속종료 시 `ArmoryStationBlockEntity`에 영구 보관, 명시적 취소 버튼만 인벤토리 반환; PR #30 이후 명령어는 `/suitdev suit armory`)*
- [x] `REQ-3A1-006` (탈부착 회수·봉인·튜닝 수수료·프리셋 가이드): `MUTABLE_AT_ARMORY` 슈트는 튜닝 수수료 지불로 재편집 및 `RECOVERABLE` 부품 100% 회수가 가능하고, `SEALED_ON_SHIP` 슈트는 출하 즉시 영구 봉인된다. 프리셋 버튼은 보유 부품 체크리스트 안내 및 인벤토리 보유분 자동 배치만 수행한다.
- [x] `REQ-3A1-007` (출하 스냅샷 DB+NBT 영속화): 출하/튜닝 확정 시 확정된 `baked_spec_json`, `loadout_json`, `armor_snapshot`, `sealed` 상태를 PostgreSQL `suits`와 캐리어 NBT에 동시 기록하여 지연 수령(`/suit claim`) 시 재계산 변질을 차단한다.
- [x] `REQ-3A1-008` (전투 모드 핫바 우클릭): 슈트 착용 중 `웅크리기 + F`로 야생 모드 ↔ 전투 모드를 토글하며, 서버사이드 가상 핫바 오버레이 우클릭으로 발동한다. *(`[현황 — PR #26 ADR-022]` `1..8 = activeSlots[0..7]` 자유 배치, 0무장·중복 `MUZZLE` 공유 쿨다운 허용, `9 = 해제/도킹`)*
- [x] `REQ-3A1-009` (확정 사망 코어 파괴 + 갑옷/부품 1회 드롭): `ServerPlayer.die` `HEAD` 확정 사망 시 코어(`suit_uuid`)만 `ACTIVE -> DESTROYED` 영구 파괴하고, 장착 중이던 4부위 실물 갑옷과 `RECOVERABLE` 기능 부품을 중복 없이 1회 전리품 드롭한다.

### Phase 3A-2 (순수 엔진·DB `exosuit V4` 완료 / 일부 월드·UI 배선 대기)
- [ ] `REQ-3A2-001` (나노입자 제3 자원): 나노 코어 계열 전용 `nano / max_nano` 상태·HUD·지연 보충 및 바자 나노 카트리지 충전 아이템. *(`[현황]` `SuitNanoparticleEngine` 순수 엔진·`INV-NANO-001` 테스트 완료; 전용 카트리지 Polymer 아이템 `SuitItems.kt` 미등록 및 `rechargeFromCartridge`·`fieldRepairPiece` 미배선)*
- [ ] `REQ-3A2-002` (나노 내구도 다이얼 & `NANO_DEPLOY`): 부위별 내구도↔나노 비용 다이얼(`ArmorDurabilityDial`), 단일 코어 우클릭 전개 및 해제 시 잔여 내구도 환수. *(`[현황]` `retractNanoArmor`만 `SuitCombatModeController.kt:355` 배선[`remainingDurabilityRatios = 1.0` 하드코딩]; `deployNanoArmor`·무기고 `-10/+10` 다이얼 UI 대기)*
- [ ] `REQ-3A2-003` (`ARMOR_STAND_DOCK` 거치 & 노획): 슈트 아머스탠드 도킹·영속 보존, 암호키 접근 제어, 타인 파괴 시 잠긴 캐리어 드롭. *(`[현황]` `SuitDockService` + `suit_docked_stands` `exosuit V4` DB/동시성 완료; 실제 월드 아머스탠드 스폰·우클릭 리스너 대기)*
- [x] `REQ-3A2-004` (`ARMORY_GANTRY` 설비 전용 착탈): 구형 아머리 전용 코어의 야외 탈착/착용 차단 (`SuitDeploymentController.checkEquipOrUnequipForPlayer`가 `ArmorSlotCipherMixin`·`EquippableSwapMixin`·`SuitCombatModeController`에 배선 완료).
- [ ] `REQ-3A2-005` (`REMOTE_PARTS_SUMMON` Mk.42 원격 호출): 흉갑 코어 호출 시 4마리 Display/아머스탠드 파츠 비행 착장 연출. *(`[현황]` `SuitDeploymentController` 상태 머신 완료; Display 비행 연출은 `ADR-020` 전역 후 CBT 유예)*
- [x] `REQ-3A2-006` (다목적 비전투 유틸리티 모듈 기초 — `ADR-012`): `exosuit V4` 시드 4종(`muzzle_mining_laser`, `tac_ore_scanner`, `tac_precision_hover`, `tac_repair_beam`) 및 `SuitUtilityController` → `SuitWeaponController` 배선 완료.

---

## 3. 아키텍처·동시성·복구 경계

- **스레드 경계 (`INV-THR-001 ~ 003`)**:
  - `suit_part_definitions` 조회, `suits` 조립/튜닝/봉인 커밋, 튜닝 수수료 `users.balance` 차감은 모두 `SuitCoreRuntime.ioScope` *(구 `Suit.ioScope`)*(`Dispatchers.IO`)에서 실행한다.
  - 서버 스레드는 `SuitPartRegistry.snapshot()` (`AtomicReference`)만 O(1) 무잠금으로 읽으며, 워크벤치 인벤토리 입출력, 4부위 갑옷 착탈, 가상 핫바 패킷 전송, 레이캐스트, 아머스탠드 스폰/제거는 100% 서버 스레드(`server.execute`) 및 세션 재검증(`ServerSessionGuard`) 하에 실행한다.
- **무기고 트랜잭션 & 부품 보존 경계 (`INV-PART-CONSERVATION`)**:
  - 워크벤치 슬롯에 투입된 물리 아이템은 GUI가 열려 있는 동안 서버 스레드 단일 편집자 세션(`SingleBlockEditorLock` 토큰 바인딩)에 에스크로되며, **DB 커밋(수수료 차감 + `suits` 조립/튜닝 기록) 전에 아이템을 소멸시키지 않는다.**
  - DB 커밋이 실패하거나 **명시적 취소 버튼(`isExplicitCancel = true`)**을 누르면 미적용 투입 아이템 전체를 인벤토리로 반환(공간 부족 시 발밑 안전 드롭 또는 정산함 폴백)한다. *(`[현황 — PR #29]` 일반 GUI 닫기·접속종료·서버 종료 시에는 `ArmoryStationBlockEntity`에 `PersistedArmoryWorkspace`로 영구 보관되며, 블록 파괴 시 강제 종료·드레인 후 1회 드롭된다.)*
  - 동일 코어(`core_uuid`/`suit_uuid`)에 대한 동시 조립/봉인/튜닝 요청은 PostgreSQL `FOR UPDATE` 행 잠금으로 직렬화한다.
- **전투 모드 Zero-Inventory-Mutation (`INV-COMBAT-HUD-SAFE`)**:
  - 전투 모드 중 실제 `player.inventory`의 0~8 슬롯 아이템은 단 한 틱도 이동·교체·삭제하지 않는다.
  - 서버가 클라이언트에게만 가상 슬롯 패킷(`ClientboundContainerSetSlotPacket`)으로 포구/전술/해제 아이콘을 투영하고, 서버 측 패킷/콜백에서 `selectedSlot` 우클릭을 가로채 능력을 발동한다.
  - 전투 모드 해제, 인벤토리 오픈/클릭, 사망, 탈착, 로그아웃 시 실제 인벤토리 스냅샷으로 즉시 재동기화하므로 서버 크래시 시에도 야생 아이템 손실·복사가 원천적으로 0%다.
- **확정 사망 단일 드롭 경계 (`INV-DEATH-LOOT-ONCE`)**:
  - `ServerPlayerDeathMixin` (`ServerPlayer.die` `HEAD`, `ALLOW_DEATH` 및 토템 통과 후 `dropAllDeathLoot` 직전)에서 착용 슬롯의 슈트/전개 갑옷을 먼저 비우고 캐리어 `destroyed = true`를 마킹한 뒤, 내장된 4부위 실물 갑옷 + `RECOVERABLE` 기능 부품만 정확히 1회 월드 드롭한다.
  - 비동기 PostgreSQL `destroySuitOnDeath`가 `ACTIVE -> DESTROYED` 1회 전이를 기록하며, 크래시 롤백 시 재착용 대조(`triggerAsyncDestroyReconciliation`)가 좀비 슈트를 소거한다.
- **아머스탠드 거치 영속성 (`Phase 3A-2`)**:
  - 거치된 아머스탠드 엔티티의 커스텀 데이터에 완전한 `CUSTOM_DATA["suit"]`(내장 부품·갑옷·암호 슬롯 포함)를 직렬화하여 청크 언로드·서버 재시작에도 유실되지 않으며, 동시 우클릭 경합은 서버 스레드 단일 틱 내 원자적 엔티티 제거 + 착용 전이로 중복 복사를 차단한다.

---

## 4. 영향받는 불변조건 및 추적표 (Traceability)

| Requirement / INV ID | 구현 컴포넌트 (계획) | DB / 스레드 / 캐리어 경계 | 검증 테스트 (계획) |
|---|---|---|---|
| `INV-CORE-ONCE` / `REQ-3A1-002` | `SuitArmoryService`, `V5` `suit_cores`/`suits` + `uq_suits_core_uuid`, `ActiveSuitOwnershipTracker` | 물리 거래 허용 + `FOR UPDATE` 1코어=최대 1슈트 및 중복 `suit_uuid` 동시 가동 차단 | `SuitArmoryPostgresConcurrencyIntegrationTest` (20스레드 동일 코어 동시 조립·봉인 경합) |
| `INV-SPEC-IMMUTABLE` / `REQ-3A1-001, 002, 007` | `SuitPartRegistry`, `SuitPartItem`, `SuitCarrierCodec`, `SuitArmoryService`, `SuitCommand` | 물리 부품/코어 발급 시점 스펙 NBT 박제 + 출하 시 `suits.baked_spec_json`/`loadout_json`/`armor_snapshot` DB 영속화(지연 수령 재계산 금지) | `SuitPartRegistryAndVintageTest`, `SuitArmoryPostgresConcurrencyIntegrationTest` |
| `INV-PART-CONSERVATION` / `REQ-3A1-003, 005, 006` | `ArmoryStationBlock`, `SuitArmoryGui`, `SuitArmoryService` | 개인별 트랜잭션 워크벤치 세션, GUI 종료/실패 시 미적용 물리 부품·갑옷 100% 반환, `MUTABLE` 탈착 회수 / `SEALED` 변경 차단 | `SuitArmoryWorkbenchTest`, `SuitArmoryPostgresConcurrencyIntegrationTest` |
| `INV-COMBAT-HUD-SAFE` / `REQ-3A1-008` | `SuitCombatModeController`, `SuitWeaponController` | `웅크리기+F` 서버사이드 가상 핫바 오버레이(실제 인벤토리 무변경), 해제·사망·접속종료 시 즉시 복원 | `SuitCombatModeAndWeaponTest` |
| `INV-DEATH-LOOT-ONCE` / `REQ-3A1-009` | `ServerPlayerDeathMixin`, `SuitDeathListener`, `SuitService.destroySuitOnDeath` | `ServerPlayer.die` `HEAD` 1회 전이: 코어 `DESTROYED` + 4부위 갑옷/`RECOVERABLE` 부품 1회 드롭(이중 드롭 0건) | `SuitDeathLootAndPermadeathTest`, `SuitPostgresConcurrencyIntegrationTest` |
| `INV-CIPHER-KEY` / `REQ-3A2-003` | `CipherKeyAuthorization`, `SuitWeaponController`, `SuitArmorStandDockController` | 암호화 슈트 사격·전술·아머스탠드 재착용 시 물리 키 필수, 안전구역 밖 타인 파괴 시 잠긴 캐리어 드롭 | `SuitDeploymentModeTest` (`Phase 3A-2`) |
| `INV-CNC-002 ~ 005`, `INV-CONS-001, 004`, `INV-THR-001 ~ 003` | `SuitArmoryService`, `SuitService`, `ServerSessionGuard` | `users` `FOR UPDATE` 수수료 차감, 3단계 지급 보존, 서버 스레드 DB 차단 및 세션 재검증 | 전 동시성 통합 테스트 (`SUIT_TEST_DB_*`) |

---

## 5. UX / 설비 / 명령어 / GUI 설계

### 5.1. 무기고 설비 블록 (`suit:armory_station`) & 개인별 `sgui` 워크벤치
- 일반 유저는 모선/길드 함선(동적 구역 정책 `armory.zone.*`) 내 배치된 Polymer 무기고 설비 블록을 우클릭해 54슬롯 `sgui` 워크벤치를 연다.
- **슬롯 배치 구조**:
  - **중앙 투입 슬롯**: 물리 코어 또는 재튜닝할 완성 슈트 캐리어 투입(`SEALED` 슈트는 읽기 전용/잠금 표시).
  - **4부위 실물 갑옷 슬롯 (투구·흉갑·각반·부츠)**: 플레이어 인벤토리에서 실제 갑옷 클릭 투입/회수(`ArmorConstraint` 불일치 시 즉시 안내 및 거부). *(Phase 3A-2 나노 코어 선택 시 각 부위별 `-10/+10` 내구도↔나노 다이얼 버튼 활성화)*
  - **기능 파츠 슬롯**: `ARMOR`(장갑 모듈), `PROPULSION`(추진계), `FRAME`(골격), `MUZZLE`(주무장 포구) — 실제 `SuitPartItem` 투입/회수.
  - **가변 전술/소프트웨어 슬롯**: 투입된 코어 정의의 `tactical_slot_count`(기본 2개) 및 `software_slot_count`만큼 활성 슬롯 개방(초과 슬롯은 잠금 유리판 표시).
  - **프리셋 가이드 버튼 (기동형/중장갑형/지원형)**: 마우스 오버 시 필요 부품·보유 여부 체크리스트 표시, 클릭 시 인벤토리에 보유한 실물 부품만 자동 배치(없는 부품은 생성하지 않고 부족 목록 안내).
  - **실시간 합성 미리보기 & 출하/튜닝 확정 버튼**: 예상 연료·발열·추력·`Scale`·방호·반동·전개 모드·봉인 여부·튜닝 수수료를 표시하고, 클릭 시 원자적 수수료 차감 + DB 스냅샷 기록 + 슈트 캐리어 반환.

### 5.2. 전투 모드 핫바 조작 (`웅크리기 + F`)
- 슈트 착용 중 `웅크리기 + F`(Swap Hands) 입력 시 전투 모드 진입/해제 토글 + 사운드·액션바 피드백.
- 전투 모드 가상 핫바 (`ADR-015` 초기 표기 → **PR #26 `ADR-022` 확장**):
  - `1~8번` (`activeSlots[0..7]`): 포구·전술·유틸 모듈 자유 배치 *(0무장 허용, 동일 `MUZZLE` 중복 장착 시 `lastMuzzleFireByPartId` 공유 쿨다운; 구 초기안 `1=주장비, 2..(1+K)=전술` 대체)*
  - `9번` (인덱스 `8`): 슈트 해제 / 도킹 / 나노 수납 아이콘 (우클릭 또는 웅크리기+우클릭 실행)
- 비전투 모드에서는 100% 일반 마인크래프트 야생 인벤토리·오프핸드 그대로 사용.

### 5.3. 명령어 체계 정리 *(PR #30 @ `3400638` 3계층 분리 반영)*
- **일반 유저 (`/suit`)**: `/suit buy|claim|info|blueprint|cipher|core|part` *(실물 코어·부품 획득은 바자/제작/거래 및 상점 연동)*
- **운영 전용 (`/ops suit`, 구 `/suit admin`)**: `/ops suit mint|blueprint|cipher|armory|core|part|stale split`
- **개발 전용 (`/suitdev suit`, 비PROD 전용, 구 `/suit armory|fire|tactical`)**: `/suitdev suit impulse|armory|fire|tactical`

---

## 6. 스키마 변경 및 롤백 계획 *(구 단일 `V5`/`V6` → 독립 `flyway_history_exosuit` **`V2`/`V3`**, 현재 **`V1~V5`**)*

> *역사적 초안 기록*: 아래 `V5` 설계는 `ADR-017` 이후 `suit-exosuit/src/main/resources/db/migration/exosuit/V2__create_suit_cores_and_armory.sql`(+ `V3` 상호 `DEFERRABLE` FK/`armory_deliveries`, `V4` `suit_docked_stands`·유틸 4종, `V5` `activeSlots`·`suit_loadout_blueprints`) 및 대응 `db/rollback/exosuit/V1~V5`로 이관·구현 완료되었습니다.

1. **`suit_part_definitions` (신규 — 완전 데이터 주도 코어·부품·무기·전술·소프트웨어 레지스트리)**:
   - `part_id VARCHAR(64) PK`, `revision INTEGER NOT NULL DEFAULT 1`, `slot_type VARCHAR(24) NOT NULL` (`CORE`, `ARMOR`, `PROPULSION`, `FRAME`, `MUZZLE`, `TACTICAL`, `SOFTWARE`), `display_name TEXT`, `summary TEXT`, `behavior_key VARCHAR(64) NULL`, `detach_policy VARCHAR(24) NOT NULL DEFAULT 'RECOVERABLE'`, `spec_json JSONB NOT NULL` (물리 보정치·무기/전술 수치·코어 전용 `deployment_mode`/`mutability_policy`/`armor_constraints`/`tactical_slot_count`/`software_slot_count`/`uses_nanoparticles`/`tuning_fee_coins`), `active BOOLEAN NOT NULL DEFAULT TRUE`, `created_at`, `updated_at`.
   - 초기 시드로 기본 코어(표준·MHD·크라이오 + 4대 전개 모드 샘플 코어)·장갑 3종·추진 3종·골격 3종·포구 4종·전술 4종 정의 삽입.
2. **`suit_cores` (물리 코어 안티-듀프 원장 — 거래 허용)**:
   - `core_uuid UUID PRIMARY KEY`, `core_part_id VARCHAR(64) NOT NULL`, `core_part_revision INTEGER NOT NULL DEFAULT 1`, `minted_by_uuid UUID NOT NULL REFERENCES users(uuid)`, `baked_core_spec_json JSONB NOT NULL`, `status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE'` (`AVAILABLE`, `ASSEMBLED`, `DESTROYED`), `assembled_suit_uuid UUID NULL REFERENCES suits(suit_uuid)`, `purchase_price BIGINT NOT NULL DEFAULT 0`, `created_at`, `assembled_at`.
   - 계정 귀속 강제(`owner_uuid` 일치 필수)를 제거해 거래된 물리 코어를 수령인이 무기고에서 조립 가능하게 하되, `core_uuid` 1회 승격(`uq_suits_core_uuid`)으로 복제 악용을 차단한다.
3. **`suits` 테이블 확장**:
   - `core_uuid UUID NULL REFERENCES suit_cores(core_uuid)` + 부분 유니크 인덱스 `uq_suits_core_uuid` (`WHERE core_uuid IS NOT NULL`)
   - `deployment_mode VARCHAR(32) NOT NULL DEFAULT 'DIRECT_CHEST'` (Phase 3A-2 4대 모드 포함)
   - `sealed BOOLEAN NOT NULL DEFAULT FALSE`
   - `tuning_count INTEGER NOT NULL DEFAULT 0` (`CHECK (tuning_count >= 0)`)
   - `baked_spec_json JSONB NULL` (출하/튜닝 시점 확정 물리 스펙 박제 — 지연 수령 시 재계산 금지)
   - `loadout_json JSONB NULL` (장착 부품별 발급 시점 빈티지 스펙 스냅샷 포함)
   - `armor_snapshot_json JSONB NULL` (4부위 실물 갑옷 직렬화 스냅샷 + 나노 내구도 설정)
4. **`suit_events` 확장 & `system_parameters` 시드 추가**:
   - `suit_events.event_type` 제약에 `'ASSEMBLED'`, `'TUNED'`, `'SEALED'` 추가.
   - `system_parameters`에 `suit.armory.default_tuning_fee_coins`, `suit.armory.require_zone`, `suit.death.part_drop_rate` (기본 `1.0`) 시드 추가.
5. **롤백 SQL (`V5__rollback_suit_cores_and_armory.sql`)**:
   - `system_parameters` V5 시드 제거, `suits` 추가 컬럼·인덱스 제거, `suit_events` 제약 원복, `suit_cores` 및 `suit_part_definitions` 테이블 삭제.
