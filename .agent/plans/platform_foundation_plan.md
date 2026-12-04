# Platform Foundation Plan — 통합 사회·보호구역·전투(TaCZ) 멀티모듈 플랫폼 설계서

> 작성일: `2026-12-01` (개정 `2026-12-03` — Stage 0~2 완료 + 2026-12-03 전수 감사 57/57 하드닝·최적화 반영 및 Stage 3 착수 기준 최신화) | 상태: **Stage 0~2 + 57/57 감사 하드닝 완료 · Stage 3 (`combat-ballistics`) 착수 대기**
> 선행 문서: [decisions.md](../memory/decisions.md) (`ADR-010 ~ ADR-016`), [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md), [masterplan_v3.md](../specs/masterplan_v3.md)

---

## 1. 목적 및 배경

`Phase 3A-1.5` 및 글리치 감사 `CRITICAL(C-1, C-3~C-9)` / `HIGH(H-1~H-10)` 하드닝을 거치며 다음 구조적 요구가 명확해졌다.

1. 모선 안전구역(`C-2`, `H-10` 일부)은 단발성 반경 검사가 아니라 **모선·길드 함선·임대 객실·개인정·행성 길드 거점(`ADR-015`)을 모두 아우르는 통합 보호구역 엔진**으로 설계해야 한다.
2. 슈트 포구 무장·독립 보병 총기·포탑·함선 무장은 각자 레이캐스트를 중복 구현하지 않고 **Timeless and Classics Zero(TaCZ) 총기 이론에 기반한 단일 서버사이드 전투·탄도 서비스**로 통합해야 한다.
3. 보호구역 출입/임대 권한과 전투 오사(IFF) 판정 모두 **친구·파티·길드·외교를 관장하는 단일 사회적 관계(Social Graph) 서비스**를 SSOT로 참조해야 한다.
4. `디자인 언어(core-design)`는 별도 후속 정렬 단계로 분리하여, 먼저 플랫폼 핵심 3축(`social` → `zone-protection` → `combat-ballistics`)을 단단하게 세운다.

---

## 2. 아키텍처 및 Gradle 멀티모듈 경계 (Stage 0 — ✅ 구현 완료)

단일 저장소 내에서 **Gradle 멀티모듈**로 컴파일 타임 의존성 경계를 강제한다. (단일 빌드·통합 Flyway/PostgreSQL 테스트 하네스·Fabric 서버 JAR 패키징 유지 + 모듈별 재사용성 확보)

```mermaid
flowchart TD
    Core["core-design (후속 확장 / 공통 테마·텔레메트리·세션 유틸)"]
    Social["social (친구 · 파티 · 길드 RBAC · 외교 · IFF)"]
    Zone["zone-protection (계층형 3D 구역 · 함선 상태 · 임대/승선권 ACL · 경계 방어)"]
    Combat["combat-ballistics (TaCZ 가상 탄도 · 장전/탄약/부착물 · 반동/ADS · i-frame/핑보정)"]
    Suit["suit-game (바자 경제 · 외골격 슈트 · 무기고 · 함선 · 행성 · AI)"]

    Social --> Core
    Zone --> Social
    Zone --> Core
    Combat --> Social
    Combat --> Zone
    Combat --> Core
    Suit --> Combat
    Suit --> Zone
    Suit --> Social
    Suit --> Core
```

### 모듈 경계 원칙
- **단방향 DAG 엄수**: `social`은 `zone-protection`이나 `combat-ballistics`를 모른다. `zone-protection`은 `social`의 IFF/멤버십 인터페이스만 조회한다. `combat-ballistics`는 `social`(IFF)과 `zone-protection`(PvP/경계/엄폐물 파괴 정책)을 조회하되, `suit-game`의 구체 구현(슈트 NBT·바자)에 역의존하지 않고 포트 인터페이스로 결합한다.
- **DB/스레드 불변조건 계승**: 모든 신규 모듈은 `INV-THR-001 ~ 003` (서버 스레드 DB I/O 금지, 게임 상태는 서버 스레드에서만 변경, 세션 재검증)과 PostgreSQL SSOT + Flyway 마이그레이션(롤백 SQL 포함)을 동일하게 준수한다.
- **Hot-path O(1) 메모리 캐시**: 틱당 수십~수백 회 호출되는 IFF 판정과 구역 조회는 PostgreSQL을 직접 치지 않고, DB 트랜잭션 커밋 후 원자적 스냅샷/인덱스로 동기화되는 무잠금 메모리 캐시에서 O(1)로 응답한다.

---

## 3. Stage 1 — `social`: 통합 사회적 관계 및 IFF 서비스 (✅ 구현 완료 — PR #2/#3 + PR #10 하드닝, `V7`/`V7_1`/`V8_2`, `INV-SOC-001 ~ 002 VERIFIED`)

### 3.1. 4계층 관계 모델
> `ADR-015`: 길드 RBAC·외교·용병 계약은 이 Stage가 단독 소유한다(구 `Phase 3B` 범위에서 이관). 길드 공동 금고·함선 인스턴스는 `Phase 3B`에 남는다.

| 계층 | 성격 | 영속성 | 핵심 기능 |
|---|---|---|---|
| **친구 (Friend)** | 영구 1:1 양방향 소셜 | PostgreSQL (`social_friends`, `social_blocks`) | 접속 알림, DM, 파티/승선 초대, 차단(DM·초대 원천 차단) |
| **파티 / 소대 (Party / Squad)** | 임시 전투·탐사 분대 (최대 4~8인, 타 길드원 합류 가능) | 인메모리(서버 런타임, 재접속 유예) | 소대 채팅, 소대원 HUD/위치 공유, 오사(Friendly Fire) 기본 차단(파티장 토글) |
| **길드 (Guild)** | 영구 산업·군사 조직 (`ADR-012` 의회와 분리) | PostgreSQL (`guilds`, `guild_roles`, `guild_members`, `guild_invitations`) | 커스텀 역할(RBAC 권한 비트마스크: `ZONE_BUILD`, `ZONE_CONTAINER`, `ZONE_MANAGE`, `SHIP_PILOT`, `DIPLOMACY`, `TREASURY`, `RECRUIT`, `KICK`), 2단계 초대(`V8_2`), `GuildDisbandGuard` SPI, 길드 금고·함선 소유 주체 |
| **길드 외교 (Diplomacy)** | 길드↔길드 관계 및 용병 계약 | PostgreSQL (`guild_diplomacy`, `guild_mercenary_contracts`) | `ALLY`(동맹), `NEUTRAL`(중립), `HOSTILE`(적대), `WAR`(선전포고/전쟁), `MERCENARY`(기간제 용병 계약 — 만료 시각 포함) |

### 3.2. 결정론적 IFF (아군/오사) 우선순위 규칙
두 플레이어 `(actor, target)` 간 관계 판정(`SocialIffResolver.resolve(actorUuid, targetUuid, context)`)은 아래 **고정 우선순위**를 따른다.

1. **1순위 — 파티 / 소대원 (`SAME_PARTY`)**: 타 길드원이라도 같은 파티면 아군 판정. 기본 오사 차단(파티장이 친선 사격 허용 시에만 피해 가능).
2. **2순위 — 동일 길드 / 활성 용병 계약 (`SAME_GUILD_OR_MERC`)**: 같은 길드원 또는 만료되지 않은 용병 계약 소속원은 아군 판정(보호구역 기본 길드 권한·전투 IFF 연계).
3. **3순위 — 동맹 길드 (`ALLIED_GUILD`)**: 외교 상태가 `ALLY`인 길드원. 구역 정책 및 전쟁 상태에 따라 오사 차단/협동 권한 적용.
4. **친구 (`FRIEND`) — 소셜 편의 전용**: 전투 IFF 우회나 보호구역 자동 통과 권한을 **절대 부여하지 않는다.** (보호구역 접근이 필요하면 구역 ACL에 명시적으로 등록)
5. **적대/전쟁 (`HOSTILE` / `WAR`) 및 중립 (`NEUTRAL`)**: 기본 교전 가능.

### 3.3. 예정 DB 마이그레이션 및 불변조건
- `social_friends`, `social_blocks`, `guilds`, `guild_roles`, `guild_members`, `guild_diplomacy`, `guild_mercenary_contracts`, `guild_diplomacy_proposals`(`V7_1`), `guild_invitations`(`V8_2`) (Flyway 마이그레이션 + 롤백 SQL).
- **`INV-SOC-001`**: 1인 1길드 소속, 길드장 위임/해산 시 `FOR UPDATE` 원자성 보장(고아 길드 방지).
- **`INV-SOC-002`**: IFF 조회는 서버 스레드에서 DB I/O 없이 O(1) 스냅샷 캐시로 결정론적 반환.

---

## 4. Stage 2 — `zone-protection`: 통합 계층형 3D 보호구역 및 함선 보호 엔진 (✅ 구현 완료 — PR #4 `28b399a` + PR #10 `6ac7db7` 하드닝)

> 이 단계 구현 완료 시 글리치 감사의 보류 항목 **`C-2` (모선 안전구역 전면 보호)** 및 **`H-10` 안전구역 경계 캠핑·NPC 보호**를 완전히 종결하고 기존 `MothershipSafezone`을 이 엔진으로 대체한다.
>
> **구현 결과 (`ADR-016` + PR #10 하드닝)**: 아래 4.1~4.4는 최초 설계 기록이며, 실제 구현은 이를 확장했다 — 형상 `CYLINDER_Y` 추가(4종), 구역 타입 6종(`DIMENSION`/`MOTHERSHIP`/`ADMIN_PUBLIC`/`GUILD_SHIP`/`GUILD_OUTPOST`/`GUILD_SUBZONE`), 상태 머신에 **`SHIELD_ENGAGED`(프로토스 플라즈마 방어막)** 추가(5상태), `V8_3` `shield_epoch` CAS·자원 소모형 실드 배터리(`users FOR NO KEY UPDATE`)·30초 과부하 락아웃·25% 재가동, `ZoneDuelVerifier`/`GuildDisbandGuard` SPI, 선체 보존형 약탈, 검문소, `ACTIVE`/`EVICTION_GRACE` 배타 임대 최우선 보호 및 정밀 `WITHDRAW_ONLY` 임대(`INV-ZONE-005`), **19종 구역 경계 방어 Mixin**(Stage 2 초기 11종 + PR #10 8종 추가, 전체 24종 Mixin). `MothershipSafezone`은 DB `MOTHERSHIP` 구역 부재 시 가상 `CYLINDER_Y` 구역으로 투영되는 하위 호환 브릿지로 유지된다. 상세 구현 계획·추적표는 [phase3p_stage2_zone_protection_plan.md](../history/plans/phase3p_stage2_zone_protection_plan.md) 및 [audit_hardening_52_plan.md](../history/plans/audit_hardening_52_plan.md), 검증 이력은 [phases.md](../history/phases.md)를 따른다.

### 4.1. 공간 모델 및 계층 구조
- **지원 형상**:
  - `DIMENSION`: 차원 전역 기본 규칙(예: 야생/외부 행성 무법지대 기본값)
  - `AABB_3D`: 3차원 직육면체 구역(함선 전체, 층별 갑판, 개인 임대 객실, 락커실, 코어실)
  - `POLYGON_2D_WITH_Y`: 원형·다각형 기지/모선 구획(`minY..maxY`)
- **부모-자식 상속 & 우선순위 (`parent_zone_id`, `priority`)**:
  - 예시: `모선(priority=10)` > `길드 도크(priority=50)` > `개인 락커실(priority=100)`
  - 예시: `길드 함선(priority=20)` > `공용 갑판(priority=40)` / `임대 객실 #3(priority=80)` / `코어실(priority=90)`
  - 예시: `행성 차원 기본값(DIMENSION, 무보호)` > `길드 거점 GUILD_OUTPOST(priority=30)` > `거점 창고/코어실(priority=90)`
  - 자식 구역에서 명시하지 않은 플래그는 부모 구역에서 상속(`INHERIT` / `ALLOW` / `DENY`).
- **행성 길드 거점 (`GUILD_OUTPOST` — `ADR-015`)**:
  - 행성 위 길드 소유 거점만 보호 구역으로 등록할 수 있으며, 아래 함선 동적 상태 머신을 **길드 함선과 동일하게** 적용한다(평시 `SAFE_HARBOR`, 판돈 결투 또는 외교 `WAR` 유예 종료 시 `BREACHED`).
  - 등록되지 않은 야생 기지·창고·시설은 `DIMENSION` 기본 규칙(무보호 약탈)을 그대로 따른다.
  - 보존 문화재는 물리 보호 구역으로 등록하지 않는다(모선 차단·현상금 사후 응징은 별도 시스템).
  - 유지비·행성 등급별 차등·거점 수/면적 상한·무소속 개인 거점 보호는 현 시점 미채택.
- **공간 인덱싱**: `(dimension, chunkX, chunkZ) -> List<Zone>` 청크 해시 인덱스를 인메모리에 유지해 틱당 수천 회 발생하는 블록/피격/이동 검사를 O(1)로 처리.

### 4.2. 통합 플래그 · 함선 동적 상태 머신 · 경계 교차 방어
- **세분 보호 플래그**:
  - `BLOCK_BREAK`, `BLOCK_PLACE`, `CONTAINER_ACCESS`, `INTERACT` (버튼/레버/문/설비)
  - `PVP_DAMAGE`, `PVE_DAMAGE`, `NON_HOSTILE_ENTITY_PROTECT` (주민·펫·철 골렘·갑옷 거치대·아이템 액자 보호 — `H-10` 해소)
  - `EXPLOSION_BLOCK_DAMAGE`, `EXPLOSION_ENTITY_DAMAGE`, `FIRE_SPREAD`, `FLUID_FLOW`, `PISTON_CROSS_BOUNDARY`, `PROJECTILE_ENTRY`
  - `ITEM_PICKUP_DROP`, `CHORUS_PEARL_TELEPORT`, `ENTRY`
- **함선·길드 거점 동적 상태 머신 (`ZoneOperationalState`)**:
  - `SAFE_HARBOR`: 정박/평시 보호(선체·설비·비전투 보호)
  - `RESTRICTED`: 경계/인가자 전용 출입
  - `DUEL_COMBAT`: `ADR-012` 함선 결투 활성 상태 — 선체 영속 규칙은 유지하되 지정된 모듈/장비 구획만 피격·파손 허용
  - `BREACHED`: 방어막 붕괴/강습 상태 — 침입자 교전 및 약탈 규칙 전환
- **경계 교차 방어 (Boundary Hardening — `C-2` / `H-10` 종결)**:
  - **쌍방향 PvP 차단**: 안전구역 밖 → 안, **안 → 밖** 공격 및 투사체/광선/AoE 모두 차단(안전구역 경계 캠핑 저격 원천 봉쇄).
  - **전투 태그 진입 차단**: 전투/피격 태그(10초) 활성 중인 플레이어는 안전구역 경계 진입 시 넉백/차단(전투 도주 악용 방지).
  - **물리 경계 유입 차단**: 구역 외부 피스톤 밀기/당기기, TNT/크리퍼/엔더크리스탈 폭발, 용암/물 유입, 불 번짐, 위더/엔더드래곤 파괴를 Mixin/Fabric 이벤트로 경계선에서 일괄 차단.

### 4.3. 통합 ACL 주체 및 만료형 임대·승선권
- **ACL 주체(`ZoneAclSubject`)**:
  - `PLAYER(uuid)`
  - `GUILD(guildId)`
  - `GUILD_ROLE(guildId, roleId)`
  - `PARTY_OF(ownerUuid)`
  - `ALLIED_GUILDS(guildId)`
  - `EVERYONE`
- **만료형 임대권 / 승선권 (`zone_leases` — `expires_at`)**:
  - 길드 함선 승선권(Boarding Pass) 및 객실 임대(Cabin Lease)를 구역 엔진의 1급 권한 모델로 내장.
  - 만료 시각 도래 시 백그라운드 워커 + 조회 시점 즉시 만료 판정으로 권한 자동 회수.
  - 객실 임대 만료 시 잔여 개인 물품 처리는 정산함/보관함 안전 이관 경로(에스크로 정책)와 연계해 무단 증발·약탈 분쟁을 방지.

### 4.4. 예정 불변조건
- **`INV-ZONE-001`**: 구역 경계(블록/폭발/피스톤/유체/화재/쌍방향 PvP/NPC)는 Mixin 포함 전 경로에서 일관되게 강제된다.
- **`INV-ZONE-002`**: 만료된 `zone_leases`는 만료 워커 실행 전이라도 조회 시점(`now >= expiresAt`)에 즉시 효력이 소멸된다.
- **`INV-ZONE-003`**: 구역 공간 인덱스 조회는 서버 스레드에서 DB I/O 없이 O(1)로 수행된다.
- **`INV-ZONE-004`** (`ADR-015`): 길드 함선·행성 길드 거점의 `BREACHED` 전이는 판돈 결투 또는 외교 `WAR`의 유예 시간 종료로만 발생하며, 그 외 경로로는 평시 보호(`SAFE_HARBOR`)가 해제되지 않는다.

---

## 5. Stage 3 — `combat-ballistics`: TaCZ 총기 이론 기반 통합 서버사이드 전투 서비스

> **클라이언트 원칙**: 순수 바닐라 클라이언트 + Polymer + 서버 리소스팩(`ADR-012` 유지).
> **통합 대상**: 외골격 슈트 포구 무장 · 독립 보병 총기 · 설치형 포탑 · 함선 무장 전부를 단일 탄도·피해 파이프라인으로 통합한다.

### 5.0. 착수 기준선 및 Stage 1/2 연동 계약 (`2026-12-03` 최신화)
- **현재 모듈 상태**: `:combat-ballistics`는 마커(`CombatBallisticsModule`)와 스모크 테스트만 존재한다. 다음 Flyway 버전은 **`V9`** (`V1`~`V8`, `V7_1`, `V8_1`~`V8_4` 사용 중, 롤백 SQL `rollback/V9__*.sql` 동시 작성).
- **이관 대상 기존 코드 (`:suit-game`)**:
  - `SuitWeaponController` — 포구 무장 스윕 AABB 판정, `SocialIffResolver` 아군 오사 차단(`C-10`), `ZoneRuntime` 사격자/대상자 검사, `SHIELD_ENGAGED` 비대칭 벙커 판정, `CORROSIVE_AOE` LoS+샷당 실드 1회 중복 제거(`H-07`) 및 `ZoneShieldDamageKind.SUIT_WEAPON` 실드 흡수 호출.
  - `SuitDefenseMitigation` — `applyBallisticMitigation`/`applyExplosionMitigation`/`computeRecoilVelocityScale`(슈트 장갑 경감·반동 저감). 5.1 `armor_ignore` 단일 공식으로 흡수·통합한다.
  - `LivingEntityHurtMixin` — `hurtServer` `applyItemBlocking` 직전(`ALLOW_DAMAGE` 이후, `H-18`) 피해량 경감(`@ModifyVariable`) + `RETURN` 전투/PvP 태그 기록. 5.3 탄환 i-frame 우회는 이 Mixin을 확장하되 **안전구역/실드/IFF 차단 피해에 대한 미소비 계약과 PvP/PvE 태그 분리(`recordPvpCombatActivity`) 계약을 보존**한다.
- **`zone-protection` 연동 (`ADR-016`)**:
  - 사수/피격자 구역 판정은 `ZoneRuntime`·`ZonePolicyEvaluator.evaluateEntityDamage`/`evaluateBoundaryCross`의 O(1) 스냅샷만 사용한다(`INV-ZONE-003`, 서버 스레드 DB I/O 0건).
  - `SHIELD_ENGAGED` 구역 경계에 닿는 적대 탄도는 `ZoneShieldCombatEngine.absorbHostileHit`로 흡수하며, 탄종 → `ZoneShieldDamageKind` 매핑을 데이터로 정의한다: 경화기(`9mm`/`5.56mm`) → `BALLISTIC_LIGHT(1.0x)`, 중화기(`.50 BMG`/`Rail Slug`) → `BALLISTIC_HEAVY(2.0x)`, 폭발탄·함포 → `SIEGE_EXPLOSION(2.5x)`, 슈트 포구 → `SUIT_WEAPON(2.0x)`.
  - 비대칭 벙커 방어(내부 인가 방어자 → 외부 사격 허용) 및 Lock-in CQB(돔 내부 잔류 적과의 교전 유지)를 파이프라인 2·4단계에서 그대로 재현한다.
  - 엄폐물 관통(5.1)이 블록을 파괴/변형하는 경우 `ZonePolicyEvaluator.evaluateBlockBreak`(선체 보존·브리칭 태그 규칙)를 반드시 경유한다.
- **`social` 연동**: 오사 판정은 `SocialIffResolver`(O(1), `INV-SOC-002`) 전투 컨텍스트를 사용하며 `FRIEND`는 IFF를 우회하지 않는다.

### 5.1. 가상 탄도 물리 시뮬레이터 (TaCZ Ballistics)
엔티티 스폰 오버헤드 없이 순수 Kotlin 경량 구조체(`VirtualProjectile`)를 20 TPS로 시뮬레이션한다.

- **이동 & 스웹트 레이캐스트 (Swept Segment Raycast)**:
  - 매 틱 `prevPos -> nextPos` 구간을 `velocity`, `gravityDrop`, `airDrag`로 적분하고 블록/엔티티 교차를 연속 판정(고속탄 벽 뚫기 방지).
  - `velocity == INFINITE` 설정 시 레이저·음파·극초음속 레일건용 즉시 히트스캔 모드로 동일 파이프라인 실행.
- **거리별 피해 감쇠 곡선 (`DistanceDamageFalloff`)**:
  - TaCZ식 다중 거리 구간 보간(예: `0~20m: 100%`, `20~50m: 선형 감쇠`, `50m+: 45%`)으로 SMG/샷건/돌격소총/DMR/저격총/포구 역할군 차별화.
- **부위별 히트박스 판정 (`HitZone`)**:
  - 피격점의 상대 높이(`(hitY - minY) / height`) 및 스윙 보정으로 `HEAD`(헤드샷 배율), `TORSO`(1.0x), `LIMB`(0.75~0.85x) 구분. (슈트 `scaleModifier` 변경 시 실제 바운딩 박스 비율에 자동 비례)
- **TaCZ 장갑 관통(`armor_ignore`) & 슈트 방호 통합**:
  - 탄환/탄종별 `armorIgnore` (0.0 ~ 1.0) 및 `headshotArmorIgnore`를 바닐라 방어력 + 슈트 장갑 모듈(`Spaced Hull`, `ERA Cassette`, `STF` — **실제 탄속 `>= 3.0 block/tick` 기반 판정!**)과 단일 공식으로 결합.
- **엄폐물 및 엔티티 관통 (`pierce` & `MaterialPenetration`)**:
  - 유리·나뭇잎·목재 판자·울타리 등 얇은/저밀도 블록은 관통 계수에 따라 피해 감쇠 후 통과, 석재·철·흑요석 등 고밀도 엄폐물은 차단.
  - 철갑탄/레일건은 `maxEntityPierce`만큼 엔티티 관통 가능(관통당 피해 감쇠).

### 5.2. TaCZ 총기 조작·장전·탄약·부착물 상태 머신
바닐라 클라이언트 조작 제약을 고려한 표준 키 바인딩(전투 모드 `웅크리기+F`와 충돌 없음):

| 조작 | 보병 총기(비전투모드) | 슈트 포구(전투모드) |
|---|---|---|
| **우클릭 (유지/단발)** | 사격 (단발 `SEMI` / 점사 `BURST` / 연사 `AUTO`, 서브틱 RPM 보정) | 슈트 포구 사격 / 전술 슬롯 발동 |
| **좌클릭** | ADS 정밀조준 토글 (집탄 대폭 향상 + 이동속도/패킷 FOV 줌 + 반동 감소) | (전투모드 가상 핫바 보호 유지) |
| **`F` (비웅크리기)** | 재장전 (**전술 재장전** vs **완전 공탄 재장전** 시간 차등, 폐쇄 볼트 약실 `+1` 지원, 샷건 단발 장전) | (전투모드 외 일반 오프핸드) |
| **`웅크리기 + F`** | 슈트 착용 시 전투 모드 토글 (미착용 시 사격 모드 전환 `SEMI/BURST/AUTO`) | 전투 모드 종료 |

- **탄약 경제 연동**: 구경별 실물 탄약 아이템(`9mm`, `5.56mm`, `7.62mm`, `.50 BMG`, `Rail Slug`, `Energy Cell` 및 탄종 `FMJ`/`AP`/`HP`/`Tracer`)을 Polymer 아이템으로 제공하여 바자 경제(`Bazaar`)와 직접 연결.
- **패킷 카메라 반동 & 집탄(Spread)**:
  - 무기별 수직/수평 반동 패턴 + 연속 사격 누적 블룸 + 이동/공중 점프 집탄 페널티.
  - 서버에서 상대 회전 패킷(및 반동 저감 프레임/부착물 계수 적용)으로 반동 체감 제공.
- **부착물 슬롯 (`WeaponAttachments`)**:
  - `OPTIC`(조준경/배율), `MUZZLE`(소음기/보정기), `GRIP`(반동/ADS), `MAGAZINE`(확장/고속 탄창), `STOCK`(안정성/기동성) 5슬롯 데이터 주도 보정치 합산. (기존 무기고 워크벤치/에스크로 아키텍처 재활용)
- **전개/교체 지연 (`drawTimeMs`)**: 총기 스왑 직후 사격 지연(더블 펌프/다중 총기 스왑 글리치 원천 차단 — `H-5` 슈트 3초 워밍업의 일반화).

### 5.3. 연사 무적시간(i-frame) 우회 · 핑 보정 · 피드백 파이프라인
- **탄환 전용 i-frame 우회 (`LivingEntityHurtMixin` 확장)**:
  - `CombatDamageSource` 탄도 피해 적용 시 바닐라 10틱 피격 무적시간(`invulnerableTime`)을 탄환에 한해 우회하여 600~1200 RPM 연사 화기가 전탄 정상 적중하도록 보장(근접/용암/낙하 등 바닐라 무적시간은 100% 보존).
- **경량 핑 보정 (Bounded Lag Compensation — 최대 150ms)**:
  - 온라인 `LivingEntity`의 최근 4틱(200ms) 바운딩 박스 히스토리 링 버퍼를 유지.
  - 사수의 `player.connection.latency()`를 `0..150ms`로 클램핑해 히트스캔/초기 탄도 피격 판정을 보정하되, **블록 벽 차폐 검사는 반드시 현재 월드 상태 기준으로 엄격 검증**하여 벽 너머 역판정 악용을 차단.
- **통합 전투 파이프라인 (`CombatResolutionPipeline`)**:
  1. 무기 상태/자원/쿨타임/전개 지연 검증
  2. `zone-protection` 사수 위치 공격 허용 여부 검사
  3. `VirtualProjectile` / `Hitscan` 탄도 시뮬레이션 (+ 핑 보정)
  4. `social` IFF 판정 + `zone-protection` 피격자/경계 쌍방향 보호 검사 (+ `SHIELD_ENGAGED` 경계 충돌 시 `ZoneShieldCombatEngine.absorbHostileHit` 흡수 후 탄도 소멸)
  5. `HitZone` + 거리 감쇠 + `armor_ignore` + 슈트/바닐라 방호 계산
  6. `LivingEntity` 피해 적용 (탄환 i-frame 우회) + 전투 태그(10초) 갱신
  7. 히트마커/헤드샷/방호파괴/킬피드 사운드·파티클·HUD 피드백 송출

### 5.4. 예정 불변조건
- **`INV-CMB-001`**: 모든 탄도/무기 피해는 `CombatResolutionPipeline`을 경유하여 `social` IFF와 `zone-protection` 경계 규칙을 단 1회도 우회할 수 없다.
- **`INV-CMB-002`**: 탄환 i-frame 우회는 `combat-ballistics` 탄도 피해에만 한정되며 바닐라 근접/환경 피해 무적시간을 침해하지 않는다.
- **`INV-CMB-003`**: 핑 보정 리와인드는 최대 `150ms` 상한 및 현재 월드 블록 차폐 검증을 강제한다.
- **`INV-CMB-004`**: 총기 재장전·탄약 차감은 서버 스레드에서 원자적으로 처리되며, 스왑/중단 시 탄약 복제·증발이 발생하지 않는다.
- **`INV-CMB-005`** (`ADR-016` 연동): `SHIELD_ENGAGED` 구역 경계를 통과하려는 적대 탄도는 실드 HP가 0보다 큰 동안 반드시 실드에 흡수되며(탄종별 `ZoneShieldDamageKind` 배율 1회 적용), 내부 피격자에게 피해가 전달되지 않는다. 엄폐물 관통에 의한 블록 변형은 `zone-protection` 블록 정책을 우회하지 않는다.

> Stage 3 착수 시 위 `INV-CMB-*`를 [invariants.md](../invariants.md)에 `MISSING`으로 등록한 뒤 구현·테스트에 따라 `VERIFIED`로 승격한다. 탄약 아이템 바자 상장(5.2)은 `Users.balance`/`BazaarOrders`를 변경하지 않는 기존 아이템 상장 경로를 재사용하되, 경제 테이블 변경이 생기면 필수 동시성 테스트 트리거를 적용한다.

---

## 6. Stage 4 (보류 → `Phase 3M` `suit-core` GUI/Interaction API 통합) — 디자인 언어 및 텔레메트리 UX 시스템

- 색상 토큰(24비트 RGB 시맨틱 팔레트), ActionBar/BossBar/Title/Chat 채널 충돌 방지 규칙, Polymer 리소스팩 커스텀 글리프, 툴팁·사운드 표준화는 **Stage 3 완료 직후 `Phase 3M` (`ADR-017`, [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md))의 `suit-core` GUI/Interaction API에 통합해 착수**한다.
- 단, Stage 0 멀티모듈 구조에서 `core-design` 경계 슬롯만 미리 확보하여 이후 마이그레이션 비용을 최소화한다.
- Stage 1에서 공용 DB/스레드 기반(`DatabaseManager`, `UsersTable`, `ServerSessionGuard`, `V1`)이 이미 `:core-design`으로 추출되었으므로, `Phase 3M`에서 7대 Core API와 디자인 언어를 이 공용 계층 위에 정립한다.

---

## 7. 전체 구현 로드맵 및 의존성 순서

1. ✅ **Stage 0 — Gradle 멀티모듈 전환**: 기존 `suit` 코드를 `suit-game`으로 재배치하고 `core-design`, `social`, `zone-protection`, `combat-ballistics` 빈 모듈·빌드·테스트 하네스 검증 (29개 스위트 121/121, 회귀 0건).
2. ✅ **Stage 1 — `social` 구현 & 검증**: DB 마이그레이션(`V7`/`V7_1`), 친구·차단·파티·길드 RBAC·외교·용병 계약, O(1) IFF 리졸버, 동시성 PostgreSQL 테스트 (PR #2/#3, 31개 스위트 133/133).
3. ✅ **Stage 2 — `zone-protection` 구현 & 검증**: DB 마이그레이션(`V8`), 계층형 3D 구역·청크 공간 인덱스·프로토스 실드 5상태 머신·만료형 임대/승선권·11종 경계 교차 방어 Mixin, `MothershipSafezone` 브릿지(`C-2`, `H-10` 안전구역 완전 종결) (PR #4, 34개 스위트 152/152, `36/36 INV VERIFIED`).
4. ✅ **2026-12-03 전수 감사 하드닝·최적화 (57/57 전 항목 완료)**: PR #10(`6ac7db7`)에서 `V8_1`~`V8_4`(+롤백), `users FOR NO KEY UPDATE` 전역 락 DAG, `PROD` fail-closed/종료 드레인, Fabric JiJ 16 JAR(`verifyJarInJar`), `GuildDisbandGuard`/`ZoneDuelVerifier` SPI, 구역 방어 Mixin 19종 확장(총 24종), 핫패스 최적화 완결 (**45개 스위트 185/185, `36/36 INV VERIFIED`**).
5. ⏳ **Stage 3 — `combat-ballistics` 구현 & 검증 (다음 착수)**: DB 마이그레이션(`V9` 탄약/총기/부착물 정의 + 롤백), 가상 탄도 시뮬레이터·히트박스·관통·장전/ADS/반동·i-frame 우회·150ms 핑 보정, 5.0 연동 계약에 따른 `SuitWeaponController`/`SuitDefenseMitigation`/`LivingEntityHurtMixin` 통합 파이프라인 이관 및 실드 흡수 연동, 단위·동시성 테스트.
6. **후속 단계 (`Phase 3M` → `Phase 3A-2` → `Phase 3B` → `Phase 4`)**: `Stage 3` 완료 직후 `Phase 3M`(`ADR-017`, Core 1 + Service 10 + Feature 5 = 표준 16모듈 독립 Fabric JAR 전환 및 모듈별 독립 Flyway 히스토리·`suit-core` 디자인 언어 통합)을 수행하고, 이후 `Phase 3A-2`(나노입자·4대 전개 모드·비전투 유틸) 및 `ADR-018 ~ ADR-019` 확장 모듈(`storage` · `vessel-core`/`mothership`/`research` · `news-quest` · `construction` · `robotics`)을 순차 구축한다.
   - *(글리치 감사 `MEDIUM` `M-1 ~ M-9` 및 `LOW` `L-3`/`L-4`는 `80bdc27`에서 처리 완료; 2026-12-03 5모듈 전수 감사 57건은 PR #10 `6ac7db7`에서 전수 종결)*
