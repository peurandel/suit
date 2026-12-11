# Platform Foundation Plan — 통합 사회·보호구역·SF 탄도 전투 멀티모듈 플랫폼 설계서

> 작성일: `2026-12-01` (개정 `2026-12-07` — `develop` @ `3400638` / PR #30 동기화: **14개 프로덕션 독립 JAR · 31+31 SQL · 29종 Mixin · `60/60 INV-* VERIFIED`**, `ADR-010 ~ ADR-023` 반영) | 상태: **Stage 0~3 · Phase 3M · M1~M5-3 · PR #26~#30 `[구현 완료]` · Stage 4 리소스팩/HUD 및 Phase 4 4모듈 `[향후 계획]`**
> 선행 문서: [decisions.md](../memory/decisions.md) (`ADR-010 ~ ADR-023`), [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md), [masterplan_v3.md](../specs/masterplan_v3.md)

---

## 1. 목적 및 배경

`Phase 3A-1.5` 및 글리치 감사 `CRITICAL(C-1, C-3~C-9)` / `HIGH(H-1~H-10)` 하드닝을 거치며 다음 구조적 요구가 명확해졌다.

1. 모선 안전구역(`C-2`, `H-10` 일부)은 단발성 반경 검사가 아니라 **모선·길드 함선·임대 객실·개인정·행성 길드 거점(`ADR-015`)을 모두 아우르는 통합 보호구역 엔진**으로 설계해야 한다.
2. 슈트 포구 무장·독립 보병 SF 무장·포탑·함선 무장은 각자 레이캐스트를 중복 구현하지 않고 **TaCZ 탄도 물리·상태 머신 이론에서 영감을 얻은 단일 서버사이드 SF 전투·탄도 서비스(`:suit-combat`, EULA 준수 비현실적 SF 무장 전용 — `ADR-020`)**로 통합해야 한다.
3. 보호구역 출입/임대 권한과 전투 오사(IFF) 판정 모두 **친구·파티·길드·외교를 관장하는 단일 사회적 관계(Social Graph) 서비스**를 SSOT로 참조해야 한다.
4. 초기 `core-design` 구상은 `:suit-core` `SuitGuiApi`/`SuitTelemetryApi`로 통합되었고, 실제 3D 리소스팩·HUD 아트는 전역 후 1단계 CBT 시점에 착수한다(`ADR-017`, `ADR-020`).

---

## 2. 아키텍처 및 3계층 독립 JAR 멀티모듈 경계 (Stage 0 → 14 프로덕션 JAR — `[구현 완료]`)

단일 저장소 내에서 **3계층 독립 Fabric JAR (Core 1 + Service 11 + Feature 2 = 14개 프로덕션 JAR + 테스트 전용 `:suit-integration-tests`, Phase 4 예정 4종 포함 시 최종 18 JAR)**로 컴파일·패키징 타임 의존성 경계를 강제한다(`verifyModuleJars`, `0 split packages`). *(초기 Stage 0의 5모듈명 `core-design`/`social`/`zone-protection`/`combat-ballistics`/`suit-game`은 `Phase 3M`(`ADR-017`) 이후 아래 실제 모듈명으로 분화·승격되었다.)*

```mermaid
flowchart TD
    Core[":suit-core (Core · 7대 API · Zanzibar · JiJ 13 · 1 Mixin)"]

    subgraph Service["Service Tier (11 Standalone JARs)"]
        Social[":suit-social (소셜 · 길드 RBAC · 외교 · IFF)"]
        Zone[":suit-zone (3D 구역 · 플라즈마 실드 · 임대 ACL · 20 Mixins)"]
        Combat[":suit-combat (SF 가상 탄도 v2 · 경사장갑/ERA · 2 Mixins)"]
        Economy[":suit-economy (바자 · 지연 보관료 · 마켓메이커)"]
        Storage[":suit-storage (DB Cargo · NBT Storage · 1 Mixin)"]
        Vessel[":suit-vessel-core (공통 함선 · 연료 · 워프 파동)"]
        Mothership[":suit-mothership (모선 허브 · 의회 · 국고 · 조선소)"]
        Research[":suit-research (전역 연구 · ResearchGate SPI)"]
        NewsQuest[":suit-news-quest (선에스크로 퀘스트 · 3대 캠페인)"]
        Ops[":suit-ops (운영 제어면 · 서킷브레이커 · 이벤트 스케줄러)"]
        Discord[":suit-discord (무의존 Outbox · OTP · Zookie)"]
    end

    subgraph Feature["Feature Tier (2 Standalone JARs)"]
        Exosuit[":suit-exosuit (외골격 슈트 · 영구 무기고 · 나노 · 5 Mixins)"]
        GuildShips[":suit-guild-ships (길드 함선 · 상호 결투 · ZoneDuelVerifier)"]
    end

    Social --> Core
    Zone --> Social
    Zone --> Core
    Combat --> Social
    Combat --> Zone
    Combat --> Core
    Economy --> Core
    Storage --> Core
    NewsQuest --> Core
    Ops --> Core
    Discord --> Core
    Vessel --> Zone
    Vessel --> Core
    Mothership --> Vessel
    Mothership --> Zone
    Mothership --> Core
    Research --> Mothership
    Research --> Core
    Exosuit --> Combat
    Exosuit --> Zone
    Exosuit --> Social
    Exosuit --> Core
    GuildShips --> Vessel
    GuildShips --> Zone
    GuildShips --> Social
    GuildShips --> Core
```

*(Phase 4 `[향후 계획]` 4모듈: `:suit-industry`, `:suit-construction`, `:suit-robotics`, `:suit-planets` → 최종 18 프로덕션 JAR)*

### 모듈 경계 원칙
- **단방향 DAG 엄수**: `:suit-social`은 `:suit-zone`이나 `:suit-combat`을 모른다. `:suit-zone`은 `:suit-social`의 IFF/멤버십 인터페이스만 조회한다. `:suit-combat`은 `:suit-social`(IFF)과 `:suit-zone`(PvP/경계/엄폐물 파괴 정책)을 조회하되, `:suit-exosuit`의 구체 구현(슈트 NBT)에 역의존하지 않고 포트 인터페이스로 결합한다. `:suit-economy`·`:suit-storage`·`:suit-news-quest`·`:suit-ops`·`:suit-discord`는 `:suit-exosuit`과 컴파일·런타임 의존성 0건을 유지한다(`INV-MOD-001`).
- **DB/스레드 불변조건 계승**: 모든 모듈은 `INV-THR-001 ~ 003` (서버 스레드 DB I/O 금지, 게임 상태는 서버 스레드에서만 변경, 세션 재검증)과 PostgreSQL SSOT + 모듈별 독립 Flyway 마이그레이션(14도메인 31 마이그레이션 + 31 롤백 SQL)을 동일하게 준수한다.
- **Hot-path O(1) 메모리 캐시**: 틱당 수십~수백 회 호출되는 IFF 판정과 구역 조회는 PostgreSQL을 직접 치지 않고, DB 트랜잭션 커밋 후 원자적 스냅샷/인덱스로 동기화되는 무잠금 메모리 캐시에서 O(1)로 응답한다.

---

## 3. Stage 1 — `:suit-social` (구 `social`): 통합 사회적 관계 및 IFF 서비스 (`[구현 완료]` — `social V1~V3`, PR #2/#3 + PR #10 하드닝, `INV-SOC-001 ~ 002 VERIFIED`)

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

### 3.3. DB 마이그레이션 및 불변조건
- `social_friends`, `social_blocks`, `guilds`, `guild_roles`, `guild_members`, `guild_diplomacy`, `guild_mercenary_contracts`, `guild_diplomacy_proposals`(`V7_1`), `guild_invitations`(`V8_2`) — 독립 Flyway `social V1~V3` + 롤백 SQL.
- **`INV-SOC-001`**: 1인 1길드 소속, 길드장 위임/해산 시 `FOR UPDATE` 원자성 보장(고아 길드 방지).
- **`INV-SOC-002`**: IFF 조회는 서버 스레드에서 DB I/O 없이 O(1) 스냅샷 캐시로 결정론적 반환.

---

## 4. Stage 2 — `:suit-zone` (구 `zone-protection`): 통합 계층형 3D 보호구역 및 함선 보호 엔진 (`[구현 완료]` — `zone V1~V2`, PR #4 + PR #10 하드닝)

> 이 단계 구현 완료 시 글리치 감사의 보류 항목 **`C-2` (모선 안전구역 전면 보호)** 및 **`H-10` 안전구역 경계 캠핑·NPC 보호**를 완전히 종결하고 기존 `MothershipSafezone`을 이 엔진으로 대체한다.
>
> **구현 결과 (`ADR-016` + PR #10 하드닝 + `develop` @ `3400638`)**: 아래 4.1~4.4는 최초 설계 기록이며, 실제 구현은 이를 확장했다 — 형상 `CYLINDER_Y` 추가(4종), 구역 타입 6종(`DIMENSION`/`MOTHERSHIP`/`ADMIN_PUBLIC`/`GUILD_SHIP`/`GUILD_OUTPOST`/`GUILD_SUBZONE`), 상태 머신에 **`SHIELD_ENGAGED`(프로토스 플라즈마 방어막)** 추가(5상태), `shield_epoch` CAS·자원 소모형 실드 배터리(`users FOR NO KEY UPDATE`)·30초 과부하 락아웃·25% 재가동, `ZoneDuelVerifier`/`GuildDisbandGuard` SPI, 선체 보존형 약탈, 검문소, `ACTIVE`/`EVICTION_GRACE` 배타 임대 최우선 보호 및 정밀 `WITHDRAW_ONLY` 임대(`INV-ZONE-005`), **20종 구역 경계 방어 Mixin**(전체 29종 Mixin: `core` 1 · `zone` 20 · `combat` 2 · `storage` 1 · `exosuit` 5). `MothershipSafezone`은 DB `MOTHERSHIP` 구역 부재 시 가상 `CYLINDER_Y` 구역으로 투영되는 하위 호환 브릿지로 유지된다. 상세 구현 계획·추적표는 [phase3p_stage2_zone_protection_plan.md](../history/plans/phase3p_stage2_zone_protection_plan.md) 및 [audit_hardening_52_plan.md](../history/plans/audit_hardening_52_plan.md), 검증 이력은 [phases.md](../history/phases.md)를 따른다.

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
- **행성 길드 거점 (`GUILD_OUTPOST` — `ADR-015`, `ADR-024` Phase 4 정합)**:
  - 행성 위 길드 소유 거점만 보호 구역으로 등록할 수 있으며, 아래 함선 동적 상태 머신을 **길드 함선과 동일하게** 적용한다(평시 `SAFE_HARBOR`, 판돈 결투 또는 외교 `WAR` 유예 종료 + Shield Timer 실드 붕괴 시 `BREACHED`).
  - CBT ~ 시즌 1 단일 개척 행성에서는 등록되지 않은 야생 기지·창고·시설이 `DIMENSION` 기본 규칙(무보호 약탈)을 따른다. **Phase 4 (`ADR-024` `[향후 계획]`)** 다중 행성 도입 시에는 행성 `DIMENSION`에 모선 궤도 기반 동적 보안 등급(`1.0~0.5` 고보안 지상 선제 교전 전면 금지 / `0.4~0.0` 저보안 공식 `WAR`·`DUEL`·`GUILD_OUTPOST` 공성 허용 / `<0.0` 무법지대 완전 약탈; 모선 내부 상시 `1.0`, 행성 궤도 함선전 전 구간 허용)이 추가된다.
  - 보존 문화재는 물리 보호 구역으로 등록하지 않는다(모선 차단·현상금 사후 응징은 별도 시스템).
  - 유지비·거점 수/면적 상한(길드당 루트 8 / 부모당 하위 64)·무소속 개인 거점 보호는 기존 정책을 유지한다(행성 보안 등급 차등은 `ADR-024` Phase 4 도입).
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

## 5. Stage 3 — `:suit-combat` (`M3` + `PR #28` `[구현 완료]`): EULA 준수 통합 서버사이드 SF 탄도 전투 서비스 (`ADR-014`, `ADR-017`, `ADR-020`, `ADR-023`)

> **클라이언트 원칙**: 순수 바닐라 클라이언트 + Polymer + 서버 리소스팩(`ADR-012` 유지).
> **EULA 무장 컴플라이언스 (`ADR-020`)**: 상업적 후원(`suit-research`) 환경에서 Mojang EULA의 현실 총기·화기 제재 리스크를 원천 차단하기 위해, **모든 원거리 무장·탄약·역할군·명칭·모델은 비현실적 SF 에너지·레일·플라즈마·음향·나노 컨셉으로 고정**한다(현실 구경·화기 명칭 사용 금지). 탄도 물리·장전 상태 머신 수학 구조는 TaCZ 탄도 모델에서 영감을 얻되 테마·아이템 정체성은 철저히 SF 전용으로 유지한다.
> **전역 전/후 경계 (`ADR-020`)**: `M3` 순수 탄도 시뮬레이터·상태 머신·`CombatResolutionPipeline`·`combat V1`·SF 무장 데이터와 **`PR #28` 전투 v2(`combat V2`, 3상태 경사장갑·도탄·4방향 ERA·HE/APHE·서브틱 RPM·`CombatWorldRuntime`·`SfCombatItems`·`CombatBallisticIframeMixin`·`CombatWeaponInputMixin` 2종 Mixin)**는 `[구현 완료]` 상태이며, 바닐라 프로토콜 기반 **실네트워크 미세 손맛 튜닝은 `CombatFeelAdapter` 뒤로 분리해 전역 후 CBT에서 확정(`[향후 계획]`)**한다.
> **통합 대상**: 외골격 슈트 포구 무장 · 독립 보병 SF 무장 · 설치형 포탑 · 함선 무장 전부를 단일 탄도·피해 파이프라인으로 통합한다.

### 5.0. 구현 기준선 및 Stage 1/2 연동 계약 (`develop` @ `3400638` 최신화)
- **현재 모듈 상태 `[구현 완료]`**: `:suit-combat`은 독립 Fabric Service JAR(`failClosed = true`, `combat V1~V2` + 롤백 SQL `flyway_history_combat`, 2종 Mixin, `INV-CMB-001 ~ 007 VERIFIED`)로 구현 완료되었다. *(아래 항목은 Stage 3 착수 시 확정된 이관·연동 계약 기록이다.)*
- **이관 대상 기존 코드 (`:suit-exosuit`)**:
  - `SuitWeaponController` — 포구 무장 스윕 AABB 판정, `SocialIffResolver` 아군 오사 차단(`C-10`), `ZoneRuntime` 사격자/대상자 검사, `SHIELD_ENGAGED` 비대칭 벙커 판정, `CORROSIVE_AOE` LoS+샷당 실드 1회 중복 제거(`H-07`) 및 `ZoneShieldDamageKind.SUIT_WEAPON` 실드 흡수 호출.
  - `SuitDefenseMitigation` — `applyBallisticMitigation`/`applyExplosionMitigation`/`computeRecoilVelocityScale`(슈트 장갑 경감·반동 저감). 5.1 `armor_ignore` 단일 공식으로 흡수·통합한다.
  - `ExosuitDamageMitigationMixin` / `CoreCombatTagMixin` — `hurtServer` 피해량 경감 및 전투/PvP 태그 기록. 5.3 탄도체 i-frame 우회는 **안전구역/실드/IFF 차단 피해에 대한 미소비 계약과 PvP/PvE 태그 분리(`recordPvpCombatActivity`) 계약을 보존**한다.
- **`:suit-zone` 연동 (`ADR-016`)**:
  - 사수/피격자 구역 판정은 `ZoneRuntime`·`ZonePolicyEvaluator.evaluateEntityDamage`/`evaluateBoundaryCross`의 O(1) 스냅샷만 사용한다(`INV-ZONE-003`, 서버 스레드 DB I/O 0건).
  - `SHIELD_ENGAGED` 구역 경계에 닿는 적대 탄도는 `ZoneShieldCombatEngine.absorbHostileHit`로 흡수하며, SF 탄약/에너지 코어 → `ZoneShieldDamageKind` 매핑을 데이터로 정의한다: 경량 에너지/나노(`Pulse Cell` / `Nano-Dart`) → `BALLISTIC_LIGHT(1.0x)`, 중량 레일/플라즈마(`Rail Slug` / `Plasma Core`) → `BALLISTIC_HEAVY(2.0x)`, 공성 플라즈마·함포(`Siege Plasma` / `Orbital Charge`) → `SIEGE_EXPLOSION(2.5x)`, 슈트 포구 → `SUIT_WEAPON(2.0x)`.
  - 비대칭 벙커 방어(내부 인가 방어자 → 외부 사격 허용) 및 Lock-in CQB(돔 내부 잔류 적과의 교전 유지)를 파이프라인 2·4단계에서 그대로 재현한다.
  - 엄폐물 관통(5.1)이 블록을 파괴/변형하는 경우 `ZonePolicyEvaluator.evaluateBlockBreak`(선체 보존·브리칭 태그 규칙)를 반드시 경유한다.
- **`:suit-social` 연동**: 오사 판정은 `SocialIffResolver`(O(1), `INV-SOC-002`) 전투 컨텍스트를 사용하며 `FRIEND`는 IFF를 우회하지 않는다.

### 5.1. 가상 탄도 물리 시뮬레이터 (`M3` 순수 엔진 완결)
엔티티 스폰 오버헤드 없이 순수 Kotlin 경량 구조체(`VirtualProjectile`)를 20 TPS로 시뮬레이션한다.

- **이동 & 스웹트 레이캐스트 (Swept Segment Raycast)**:
  - 매 틱 `prevPos -> nextPos` 구간을 `velocity`, `gravityDrop`, `airDrag`로 적분하고 블록/엔티티 교차를 연속 판정(고속 탄체 벽 뚫기 방지).
  - `velocity == INFINITE` 설정 시 레이저·음파·극초음속 레일 랜스용 즉시 히트스캔 모드로 동일 파이프라인 실행.
- **거리별 피해 감쇠 곡선 (`DistanceDamageFalloff`)**:
  - 다중 거리 구간 보간(예: `0~20m: 100%`, `20~50m: 선형 감쇠`, `50m+: 45%`)으로 펄스 카빈/산탄 이미터/플라즈마 카빈/정밀 레일 랜스/음향 투사기/슈트 포구 역할군 차별화.
- **부위별 히트박스 판정 (`HitZone`)**:
  - 피격점의 상대 높이(`(hitY - minY) / height`) 및 스윙 보정으로 `HEAD`(헤드샷 배율), `TORSO`(1.0x), `LIMB`(0.75~0.85x) 구분. (슈트 `scaleModifier` 변경 시 실제 바운딩 박스 비율에 자동 비례)
- **장갑 관통(`armor_ignore`) & 슈트 방호 통합**:
  - 탄체/에너지 모듈별 `armorIgnore` (0.0 ~ 1.0) 및 `headshotArmorIgnore`를 바닐라 방어력 + 슈트 장갑 모듈(`Spaced Hull`, `ERA Cassette`, `STF` — **실제 탄속 `>= 3.0 block/tick` 기반 판정!**)과 단일 공식으로 결합.
- **엄폐물 및 엔티티 관통 (`pierce` & `MaterialPenetration`)**:
  - 유리·나뭇잎·목재 판자·울타리 등 얇은/저밀도 블록은 관통 계수에 따라 피해 감쇠 후 통과, 석재·철·흑요석 등 고밀도 엄폐물은 차단.
  - 고관통 레일 슬러그는 `maxEntityPierce`만큼 엔티티 관통 가능(관통당 피해 감쇠).

### 5.2. SF 무장 조작·장전·탄약·부착물 상태 머신 (`M3` 상태 머신 / 전역 후 손맛 튜닝)
바닐라 클라이언트 조작 제약을 고려한 표준 키 바인딩(전투 모드 `웅크리기+F`와 충돌 없음):

| 조작 | 보병 SF 무장(비전투모드) | 슈트 포구(전투모드) |
|---|---|---|
| **우클릭 (유지/단발)** | 발사 (단발 `SEMI` / 점사 `BURST` / 연사 `AUTO`, 서브틱 RPM 보정) | 슈트 포구 사격 / 전술 슬롯 발동 |
| **좌클릭** | 정밀 조준 모드(ADS) 토글 *(집탄·반동 보정 계산은 `M3`, 바닐라 패킷 줌/체감 튜닝은 전역 후 CBT 어댑터)* | (전투모드 가상 핫바 보호 유지) |
| **`F` (비웅크리기)** | 에너지 셀/카트리지 교체 (**전술 재장전** vs **완전 공탄 재장전** 시간 차등, 예비 약실 `+1` 지원, 단발 충전식 지원) | (전투모드 외 일반 오프핸드) |
| **`웅크리기 + F`** | 슈트 착용 시 전투 모드 토글 (미착용 시 발사 모드 전환 `SEMI/BURST/AUTO`) | 전투 모드 종료 |

- **SF 탄약 경제 연동 (`ADR-020` EULA 준수)**: 비현실적 SF 실물 탄약·에너지 셀(`Pulse Cell`, `Nano-Dart Pod`, `Plasma Core`, `Rail Slug`, `Sonic Resonator`, `Siege Charge` 및 특성 모듈 `Standard`/`Piercing`/`Disruptor`/`Tracer`)을 Polymer 아이템으로 제공하여 바자 경제(`:suit-economy`)와 직접 연결.
- **반동 & 집탄(Spread) 모델**:
  - 무장별 수직/수평 반동 곡선 + 연속 발사 누적 블룸 + 이동/공중 점프 집탄 페널티를 순수 도메인 모델로 구현(`M3`).
  - 클라이언트 상대 회전 패킷 연출 및 조작 손맛 미세 튜닝은 얇은 어댑터 뒤로 분리해 전역 후 CBT에서 확정.
- **부착물 모듈 슬롯 (`WeaponAttachments`)**:
  - `OPTIC`(광학 조준기), `EMITTER`(확산/집속 포구), `STABILIZER`(반동/안정화), `CELL_PACK`(확장/고속 셀), `FRAME`(기동/균형 프레임) 5슬롯 데이터 주도 보정치 합산. (기존 무기고 워크벤치/에스크로 아키텍처 재활용)
- **전개/교체 지연 (`drawTimeMs`)**: 무장 스왑 직후 발사 지연(다중 무장 스왑 글리치 원천 차단 — `H-5` 슈트 3초 워밍업의 일반화).

### 5.3. 연사 무적시간(i-frame) 우회 · 핑 보정 · 피드백 파이프라인
- **탄도체 전용 i-frame 우회**:
  - `CombatDamageSource` 탄도 피해 적용 시 바닐라 10틱 피격 무적시간(`invulnerableTime`)을 탄도체에 한해 우회하여 고속 연사 SF 무장이 전탄 정상 적중하도록 보장(근접/용암/낙하 등 바닐라 무적시간은 100% 보존).
- **경량 핑 보정 (Bounded Lag Compensation — 최대 150ms)**:
  - 온라인 `LivingEntity`의 최근 4틱(200ms) 바운딩 박스 히스토리 링 버퍼와 `0..150ms` 클램핑·현재 월드 블록 차폐 강제 규칙은 `M3` 순수 로직으로 구현하되, 실네트워크 체감 파라미터 튜닝은 전역 후 CBT 어댑터 단계에서 조정한다.
- **통합 전투 파이프라인 (`CombatResolutionPipeline`)**:
  1. 무장 상태/자원/쿨타임/전개 지연 검증
  2. `:suit-zone` 사수 위치 공격 허용 여부 검사
  3. `VirtualProjectile` / `Hitscan` 탄도 시뮬레이션 (+ 핑 보정)
  4. `:suit-social` IFF 판정 + `:suit-zone` 피격자/경계 쌍방향 보호 검사 (+ `SHIELD_ENGAGED` 경계 충돌 시 `ZoneShieldCombatEngine.absorbHostileHit` 흡수 후 탄도체 소멸)
  5. `HitZone` + 거리 감쇠 + `armor_ignore` + 슈트/바닐라 방호 계산
  6. `LivingEntity` 피해 적용 (탄도체 i-frame 우회) + 전투 태그(10초) 갱신
  7. 히트마커/헤드샷/방호파괴/킬피드 사운드·파티클·HUD 피드백 송출

### 5.4. 도메인 불변조건 (`INV-CMB-001 ~ 007 VERIFIED` `[구현 완료]`)
- **`INV-CMB-001`**: 모든 탄도/무장 피해는 `CombatResolutionPipeline`을 경유하여 `:suit-social` IFF와 `:suit-zone` 경계 규칙을 단 1회도 우회할 수 없다.
- **`INV-CMB-002`**: 탄도체 i-frame 우회는 `:suit-combat` 탄도 피해에만 한정되며 바닐라 근접/환경 피해 무적시간을 침해하지 않는다.
- **`INV-CMB-003`**: 핑 보정 리와인드는 최대 `150ms` 상한 및 현재 월드 블록 차폐 검증을 강제한다.
- **`INV-CMB-004`**: 무장 재장전·탄약 차감은 서버 스레드에서 원자적으로 처리되며, 스왑/중단 시 탄약 복제·증발이 발생하지 않는다.
- **`INV-CMB-005`** (`ADR-016` 연동): `SHIELD_ENGAGED` 구역 경계를 통과하려는 적대 탄도는 실드 HP가 0보다 큰 동안 반드시 실드에 흡수되며(탄종별 `ZoneShieldDamageKind` 배율 1회 적용), 내부 피격자에게 피해가 전달되지 않는다. 엄폐물 관통에 의한 블록 변형은 `:suit-zone` 블록 정책을 우회하지 않는다.

> `INV-CMB-001 ~ 005` 및 PR #28(`combat V2`)에서 추가된 `INV-CMB-006 ~ 007`까지 총 7개 전투 불변조건 모두 [invariants.md](../invariants.md)에 `VERIFIED`로 등록 완료되었다(전체 **`60/60 INV-* VERIFIED`**).

---

## 6. Stage 4 (전역 전 데이터 계약만 유지 → 전역 후 1단계 CBT 착수, `ADR-017`/`ADR-020`) — 디자인 언어 및 텔레메트리 UX 시스템 `[향후 계획]`

- 색상 토큰(24비트 RGB 시맨틱 팔레트)과 `SuitGuiApi`/`SuitTelemetryApi` 기본 계약은 `:suit-core`에 통합되었다(`Phase 3M` `[구현 완료]`).
- 실제 Polymer 3D 리소스팩 모델, 커스텀 글리프 폰트 HUD, 사운드 팩은 전역 전 동결 영역으로 지정하며(`ADR-020`), 전역 전에는 `projectionItemId`/모델 키 데이터 계약만 유지하고 전역 후 1단계 CBT 시점에 제작·결합한다.

---

## 7. 전체 구현 로드맵 및 의존성 순서 (`develop` @ `3400638` / PR #30 현행화)

1. ✅ **`[구현 완료]` Stage 0~2 (`:suit-social` · `:suit-zone`) & 2026-12-03 전수 감사 57/57** (PR #2~#10).
2. ✅ **`[구현 완료]` Phase 3M (`ADR-017`) & PR #15 심층 하드닝/최적화 (`BUG-01~10`, `OPT-01~06`)**: 초기 8개 독립 Fabric Mod JAR(`0 split packages`), 모듈별 독립 Flyway, `verifyModuleJars` 3계층 DAG 검증 완료.
3. ✅ **`[구현 완료]` 전역 전 마일스톤 `M1 ~ M5-3` (`ADR-020`, `ADR-021`)**:
   - **`M1`**: 대형 서비스 4종(`ZoneService`, `BazaarService`, `SocialService`, `ZoneEnforcementController`) 도메인 분리.
   - **`M2`**: Headless Server GameTest CI(현재 15 `@GameTest` · **29종 Mixin** 전수 감사 + 순수 엔진 벤치마크) + `:suit-core` SRE 훅 2종.
   - **`M3`**: `:suit-storage`(`storage V1~V3`), `:suit-research`(`research V1`, `ResearchGate` SPI), `:suit-combat`(`combat V1`, EULA SF 무장·탄도·상태 머신).
   - **`M4`**: `Phase 3A-2`(나노입자·4대 전개·유틸), `:suit-vessel-core`(`vessel V1`)/`:suit-mothership`(`mothership V1~V2`)/`:suit-guild-ships`(`guild_ships V1~V2`, `ZoneDuelVerifier`), `:suit-news-quest`(`news_quest V1~V2` 선에스크로 퀘스트). + 전수 감사 `2026-12-05` 69/69 & `2026-12-06` 20/20 해결.
   - **`M5-1 ~ M5-3` (PR #25)**: 프로덕션 Docker/PostgreSQL WAL·PITR 이중 저장소 백업 런북(`ops/`), `ColdStartMarketMaker`(`INV-MM-001`, 주기 스케줄러 `[일부 미배선]`), Zanzibar SSOT(`core V2`) · **`:suit-ops`** · **`:suit-discord`** · `mothership V3`(공공 국고) · `news_quest V3`(3대 캠페인) → **14 프로덕션 JAR** 도달.
4. ✅ **`[구현 완료]` PR #26 ~ #30 (`ADR-022`, `ADR-023` — `develop` @ `3400638`)**:
   - **PR #26**: GUI v2 & 무기고 로드아웃 청사진(`SuitInputGui`, `BazaarMarketGui` v2, 3화면 무기고, `exosuit V5`).
   - **PR #27**: `ADR-023` 차기 4대 통합 스펙 확정.
   - **PR #28**: SF 총기 물리·3상태 경사장갑·4방향 ERA·HE/APHE 전투 v2(`combat V2`, 2종 Mixin).
   - **PR #29**: 영구 무기고 `ArmoryStationBlockEntity` & 설치형 NBT `Storage`(`suit:nbt_storage`, `ShulkerBoxNestingGuardMixin` 1종 Mixin, `SingleBlockEditorLock`).
   - **PR #30**: 3계층 명령어 시스템 v2(`/menu`·`/ops`·`/suitdev`, 8모듈 신규 `*Command.kt` 연결, 레거시 `/bazaar admin`·`/suit admin`·`/suitcore` 제거).
   - *누적 기준선*: **14 프로덕션 JAR · 14도메인 31+31 SQL · 29종 Mixin · `60/60 INV-* VERIFIED`**.
5. ⏳ **`[향후 계획]` MC `27.x` 1회 일괄 포팅 및 전역 후 3단계 점진적 런칭 (`ADR-020`)**: 1단계 CBT(최소 3D 리소스팩·전투 손맛 튜닝·안티치트·`SHIELD_ENGAGED` 전투 중 방어막 충전 밸런싱) → 2단계 시즌 1(`:suit-industry`·길드 전쟁·EULA 후원·SRE 표준화) → 3단계 Phase 4 확장팩(`:suit-robotics`·`:suit-planets`·`:suit-construction` → **최종 18 JAR** · Hermes LLM·멀티서버 스케일아웃).
