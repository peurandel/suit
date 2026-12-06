# GUI & Armory Loadout Redesign Plan (`ADR-021` 초안)

> **목표**: 무기고(Armory)·소프트웨어·설계 청사진·하이픽셀형 바자·공용 표지판 입력 GUI를 일관된 9×6 `sgui` + `SignGui` 체계로 재설계한다.
> **착수 시점**: 기존 PR 2건(`fix/suit-studio-review-hardening`, `fix/audit-2026-12-06-must-fix`)이 `develop`에 병합된 뒤 신규 `feature/gui-redesign` 브랜치에서 Stage 1 → 4 순차 구현.
> **선행 합의 요약**: Ponytail 원칙에 따라 기존 DB/코어/전투 불변조건(`INV-*`)을 보존하면서 최소한의 새 스키마(`exosuit V5` 1종)와 공용 입력 컴포넌트(`:suit-core` `SuitInputGui`)로 전체 요구를 완결한다.

---

## 1. `:suit-core` 공용 입력 GUI (`SuitInputGui`)

- **위치**: `suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitInputGui.kt` (`eu.pb4.sgui.api.gui.SignGui` 래핑, 신규 의존성 0)
- **역할**: 숫자·단가·검색어·짧은 이름 입력을 전 모듈(`:suit-economy`, `:suit-exosuit`, `:suit-zone`, `:suit-social`)에서 재사용하는 단일 진입점.
- **API 설계**:
  - `promptText(player, promptLines, maxLength, onSubmit, onCancel)`
  - `promptPositiveInt(player, label, min = 1, max, onSubmit, onCancel)`
  - `promptPositiveLong(player, label, min = 1L, max, onSubmit, onCancel)`
- **안전 경계**:
  - 1행=입력란, 2~4행=고정 안내 문구(`^^^^^^^^^^^^^^^`, 범위/취소 안내).
  - 빈 문자열 완료 → 취소(`onCancel()` 실행으로 부모 GUI 안전 복귀).
  - 파싱 실패/범위 초과 → 적색 오류 안내 후 `onCancel()`(부모 GUI 복귀).
  - 완료 콜백 시 `ServerSessionGuard.isLivePlayer(player)` 재검증 (`INV-THR-002`, `INV-THR-003`).
  - **길이 제한 정책**: 마인크래프트 표지판 1행 한계(~15자)를 초과하는 긴 `SLB1:` 공유 코드는 표지판에 넣지 않고 물리 청사진 아이템 또는 채팅 클릭 명령(`ClickEvent.CopyToClipboard` / `SuggestCommand`)으로 처리.

---

## 2. `:suit-exosuit` 무기고·핫바·소프트웨어·청사진 재설계

### 2.1 도메인 모델 개편 (필수 총구 폐지 → 통합 핫바 1~8 + 역할별 용량 귀속)
- **필수 골격 3부품**: `CORE`(중앙) + `ARMOR`(장갑판) + `PROPULSION`(추진체) + `FRAME`(프레임). **무장(`MUZZLE`)은 필수에서 제거(0개 조립 허용 — 비무장 채굴/수송/기동 슈트 지원).**
- **역할별 용량 귀속 (`spec_json` JSONB 기반, 기존 `slot_type` CHECK 유지)**:
  - **코어 (`CORE`)**: `active_slot_count` (`1..8`, 구형 `tactical_slot_count` 자동 폴백) + `software_slot_count` (`0..27`).
  - **프레임 (`FRAME`)**: `weapon_hardpoint_count` (기본 무기 최대 장착 수 `0..8`, 구형 빈티지 파츠 부재 시 기본 `1` 폴백).
  - **장갑판 (`ARMOR`)**: `weapon_hardpoint_modifier` (외장 하드포인트 보정치 예: `-1..+2`, 최종 `maxWeapons = (frameBase + armorMod).coerceIn(0, activeSlotCapacity)`).
- **통합 핫바 매핑 (`activeSlots: Map<Int, String>`)**:
  - 키 `0..7` = 전투 모드 핫바 `1..8번` 슬롯(플레이어가 원하는 칸에 `MUZZLE` 무기 또는 `TACTICAL` 액티브를 자유 배치). 키 `8` = `[9] 슈트 해제/도킹` 고정.
  - 장착된 `MUZZLE` 수 <= `maxWeapons`, 모든 키 `0 until activeSlotCapacity`.
  - **구형 캐리어 NBT/DB 하위호환 (`INV-SPEC-IMMUTABLE`)**: `activeSlots`가 없는 기존 슈트는 읽기 시 `muzzlePartId -> slot 0`, `tacticalPartIds[i] -> slot i + 1`로 투명 변환.

### 2.2 세션 공유형 3화면 무기고 GUI (`INV-PART-CONSERVATION`)
- **핵심 안전 규칙**: 메인(`SuitArmoryGui`) ↔ 소프트웨어(`ArmorySoftwareGui`) ↔ 청사진(`ArmoryBlueprintGui`) 전환 시 **동일 `ArmoryWorkbenchSession`을 공유**하고 `session.beginSubGuiSwitch()` 플래그로 `onRemoved()`의 조기 환불을 억제한다. 서브 GUI가 열린 상태에서 플레이어 사망·접속 종료 시에도 기존 `openGuis` 레지스트리가 현재 활성 창을 추적해 `C-5`/`C-6` 에스크로 정산을 100% 동일하게 수행한다.

1. **메인 창 — `SuitArmoryGui` (9×6)**:
   - **Row 0 (`0..8`)**: `0..3` 실물 갑옷 4부위 · `4` 중앙 코어/기존 슈트 · `8` 무기고 사용 안내(`BOOK`).
   - **Row 1 (`9..17`)**: `10` 장갑판(`ARMOR`) · `13` 추진체(`PROPULSION`) · `16` 프레임(`FRAME`) (필수 3대 골격).
   - **Row 2 (`18..26`)**: **전투 핫바 1~8번(`18..25`)** 직접 배치 슬롯(코어 용량만큼 해금, 잠김 `IRON_BARS`, 상단 로어에 `무장 W/maxWeapons` 표시) + `26` `[9] 슈트 해제/도킹` 고정 미리보기.
   - **Row 4 (`36..44`)**: `39` **설계 청사진 창 열기** · `40` **조립/튜닝 예상 스펙(`NETHER_STAR`)** · `41` **소프트웨어 베이 열기(`N/M 칩`)**.
   - **Row 5 (`45..53`)**: `45` 취소 및 전체 반환(`REDSTONE_BLOCK`) · `49` 조립/튜닝 확정(`ANVIL`/`BARRIER`).
   - **하단 인벤토리 클릭 투입**: `MUZZLE` 또는 `TACTICAL` 부품 클릭 시 빈 핫바 슬롯 중 가장 앞 칸에 자동 배치(또는 핫바 슬롯 클릭 회수 / 스왑).

2. **서브 창 1 — `ArmorySoftwareGui` (9×6, 단일 화면 최대 27칸)**:
   - **Row 0**: 상단 상태 요약(`코어 소프트웨어 용량: N / M`, 동일 `partId` 중복 장착 불가 안내).
   - **Row 1~3 (`9..35`, 27칸)**: 코어 `softwareSlotCount`(최대 `27`, `SuitSlotLimits.MAX_SOFTWARE_SLOTS = 27`)만큼 `GLASS_PANE`(빈 슬롯)으로 해금, 나머지는 `IRON_BARS`(잠김). 동일 `partId` 2개 투입 즉시 거부.
   - **Row 5**: `45` 무기고 메인으로 돌아가기(`ARROW`) · `49` 장착 중인 칩 스탯 합산 요약.

3. **서브 창 2 — `ArmoryBlueprintGui` (9×6, 공식 프리셋 + 개인 DB 18칸 + 공유)**:
   - **신규 DB 마이그레이션 (`exosuit V5` + `db/rollback/exosuit/V5__rollback.sql`)**:
     - `suit_loadout_blueprints (blueprint_uuid PK, owner_uuid FK users, name VARCHAR(32), payload_json JSONB, created_at, updated_at)` + 계정당 최대 18개 애플리케이션·트랜잭션 상한.
   - **레이아웃**:
     - **Row 0 (`0..2`)**: 공식 기본 프리셋 3종(기동형/중장갑형/지원형).
     - **Row 1~2 (`9..26`, 18칸)**: 내 저장 청사진 슬롯(좌클릭: 인벤토리 보유 실물 부품 원클릭 자동 배치 + 부족 부품 체크리스트 표시 / 우클릭: 삭제 확인).
     - **Row 5**: `45` 무기고 복귀 · `48` 현재 배치를 내 청사진으로 저장(`SuitInputGui` 표지판 이름 입력) · `49` 거래용 물리 청사진 종이 발급(종이 1장 소모, `CUSTOM_DATA["suit_loadout_blueprint"]` 저장, 무료 부품 생성 0%) · `50` `SLB1:` 공유 코드 채팅 출력(클릭 복사) / 불러오기 명령 안내(`/suit blueprint import <SLB1:...>`).

---

## 3. `:suit-economy` 하이픽셀형 바자 GUI 재설계

- **DB 스키마 변경**: **0건** (기존 `bazaar_items.category VARCHAR(64)` 그대로 활용).
- **카탈로그 창 — `BazaarMarketGui` (9×6)**:
  - **좌측 1열 (`0, 9, 18, 27, 36`)**: 카테고리 탭 (`전체`, `EXOSUIT_PARTS`, `AMMO_FUEL`, `MATERIALS`, `GENERAL` + DB에 등록된 커스텀 카테고리 자동 수용). 선택된 탭은 `glow()`.
  - **2열 (`1, 10, 19, 28, 37`)**: 구분선 유리판.
  - **우측 7×4 영역 (페이지당 28품목)**: 선택 카테고리(+검색어 필터) 품목 목록. 클릭 시 상세 거래 화면 전환.
  - **하단 바 (Row 5)**: `45` 이전 페이지 · `46` **품목 검색(`SuitInputGui` 표지판)** / 검색 초기화 · `48` 정산함(`/bazaar history`) · `49` 새로고침 · `50` 닫기 · `53` 다음 페이지.
- **상세 거래 창 — `BazaarMarketGui` Detail (9×6)**:
  - **Row 1 (`13`)**: 선택 품목 요약 카드(최저 매도가/최고 매수가/스프레드/잔량).
  - **Row 2 (`19..24`) — 즉시 구매**: `x1`, `x16`, `x64`, **`x128`**, **`x256`**, **`직접 입력(표지판)`** (`SuitInputGui.promptPositiveInt`, `INV-INST-001` 36칸 수용량 검사 그대로 적용; 비-64스택 품목은 로어에 최대 수용량 표기).
  - **Row 3 (`28..33`) — 즉시 판매**: `x1`, `x16`, `x64`, **`x128`**, **`x256`**, **`직접 입력(표지판)`**.
  - **Row 4 (`39`, `41`) — 지정가 주문 (2단계 표지판 입력)**:
    - `39` **지정가 매수 주문(Buy Order)**: 표지판 1(수량) → 표지판 2(개당 단가, 최고 매수가 추천 힌트) → 기존 `BazaarCoordinator.placeBuyOrder` 호출.
    - `41` **지정가 매도 주문(Sell Order)**: 표지판 1(수량) → 표지판 2(개당 단가, 최저 매도가 추천 힌트) → 기존 `BazaarCoordinator.placeSellOrder` 호출.
  - **Row 5**: `45` 목록 복귀 · `48` 정산함 · `49` 새로고침 · `50` 닫기.

---

## 4. 단계별 구현 순서 및 요구사항-구현-테스트 추적표

1. **Stage 1 (`:suit-core`)**: `SuitInputGui` (`SignGui` 래퍼) 구현 + 입력 파싱·세션 가드 단위 테스트.
2. **Stage 2 (`:suit-economy`)**: 하이픽셀형 `BazaarMarketGui` (카테고리 탭, 검색, `128/256/직접입력`, 2단계 지정가 주문) + `BazaarMarketGui` 필터·입력 검증 테스트.
3. **Stage 3 (`:suit-exosuit` 도메인·DB)**: `SuitSlotLimits`(`MAX_SOFTWARE_SLOTS = 27`), 역할별 용량(`weapon_hardpoint_count`/`modifier`), `activeSlots` 통합 핫바 모델 + 구형 NBT 마이그레이션 + `SuitCombatModeController`/`SuitWeaponController` 연동 + `exosuit V5`(+롤백) `suit_loadout_blueprints` + 동시성/하위호환 테스트.
4. **Stage 4 (`:suit-exosuit` GUI 3종 + Studio 동기화)**: `SuitArmoryGui` 개편 + `ArmorySoftwareGui` + `ArmoryBlueprintGui` + 세션 전환 에스크로/사망·종료 회귀 테스트 + Suit Studio 최종 동기화.

| Requirement / INV ID | 구현 경계 | 검증 테스트 |
|---|---|---|
| `INV-THR-002` / `INV-THR-003` | `SuitInputGui` (`ServerSessionGuard` 검증, `server.execute` 복귀) | `SuitInputGuiUnitTest` (파싱·범위·빈 입력·끊긴 세션 차단) |
| `INV-INST-001 ~ 005` / `INV-CONS-002` | `BazaarMarketGui` `128/256/직접입력` & 2단계 지정가 주문 → `BazaarCoordinator` 기존 경계 재사용 | `BazaarMarketGuiTest` + 기존 `BazaarPostgresConcurrencyIntegrationTest` |
| `INV-SPEC-IMMUTABLE` | `SuitCarrierCodec` 구형 `muzzlePartId`+`tacticalPartIds` ↔ `activeSlots` 무손실 변환 + 빈티지 파츠 기본 하드포인트 폴백 | `Phase25CarrierAndCipherTest` + `SuitArmoryAndWeaponTest` |
| `INV-PART-CONSERVATION` | `WorkbenchEscrow` 서브 GUI 전환 플래그 + `ArmorySoftwareGui` 중복 `partId` 차단 + `ArmoryBlueprintGui` 실물 부품 전용 자동 배치 | `ArmoryCommitAtomicityPostgresIntegrationTest` (서브 GUI 전환 중 사망·종료·취소 에스크로 보존) |
| `INV-COMBAT-HUD-SAFE` | `SuitCombatModeController` `activeSlots[0..7]` 직접 투영 + `8=도킹` 고정 | `SuitArmoryAndWeaponTest` (0무장/다중무장/임의 슬롯 배치) |
| `INV-MOD-002` | `exosuit V5__create_loadout_blueprints.sql` + `V5__rollback.sql` | `ModularJarArchitectureIntegrationTest` (25 UP → 25 DOWN → 25 RE-UP) |
