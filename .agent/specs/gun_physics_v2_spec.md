# Suit SF 총기 물리 · 장갑 관통 · 상태 머신 설계서 (ADR-023 v1.0)

> **상태**: **`[구현 완료 — PR #28 @ 5632888 / develop @ 3400638]`** *(설계 기준선: `ADR-023` `2026-12-06`)*
> **적용 원칙**: `/ponytail` (`full` — 기존 `:suit-combat` 최대 재사용, 최소 직교 필드로 요청 기능 전건 수용) · `ADR-014` · `ADR-017` · `ADR-020` (EULA 비현실 SF 무장 & 순수 바닐라 + Polymer)
> **동기화 메모 (`develop` @ `3400638`)**: PR #28(`5632888`)에서 `combat V2` 마이그레이션(`V1~V2`, 탄약 11·무기 7·부착물 5 시드)·`CombatWorldRuntime`·`SfCombatItems`·`CombatWeaponInputMixin`·3상태 경사장갑·4방향 ERA·HE/APHE 신관·`fireExosuitBallisticMuzzle`이 구현·머지되었고, PR #30(`3400638`)에서 `CombatCommand`(`/ops combat list|info|reload`, `/suitdev combat info`) 및 `PlayerSettingsStore.isRecoilKickEnabled` → `CombatRuntime.playerPreferencePort` 배선이 추가되었습니다. *(아래 본문의 `§1.1`은 구현 착수 전 기준선 기록이며, 세부 구현 차이·후속 갭은 각 절에 `[현황]`으로 병기)*
> **남은 `ADR-023` 대기 주제**: 신규 유저 오리진(출신 선택) & 첫 5분 온보딩 *(4대 스펙 확정 완료, PR #28~#30 머지 완료)*

---

## 1. 현황 기준선 & 확정된 14개 핵심 결정

### 1.1 참고 모드 및 코드베이스 기준선
- **TaCG vs TaCZ**: 저장소([decisions.md](../memory/decisions.md), [platform_foundation_plan.md](../plans/platform_foundation_plan.md#L138-L214))는 *Timeless and Classics Guns*(TaCG)의 후속 리라이트인 **TaCZ(*Timeless and Classics Zero*)**의 탄도 수학·데이터 주도 상태 머신을 참고하며, Mojang EULA 리스크 차단을 위해 **비현실 SF 무장(에너지·레일·플라즈마·음향·나노)**으로 테마를 고정합니다.
- **기존 `:suit-combat` 구현 자산 (`M3` 완료)**:
  - [`CombatModels.kt`](../../suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatModels.kt) · [`VirtualProjectileEngine.kt`](../../suit-combat/src/main/kotlin/prd/minecraft/suit/combat/VirtualProjectileEngine.kt) · [`WeaponStateMachine.kt`](../../suit-combat/src/main/kotlin/prd/minecraft/suit/combat/WeaponStateMachine.kt) · [`LagCompensationBuffer.kt`](../../suit-combat/src/main/kotlin/prd/minecraft/suit/combat/LagCompensationBuffer.kt) · [`CombatResolutionPipeline.kt`](../../suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatResolutionPipeline.kt) · [`CombatBallisticIframeMixin.java`](../../suit-combat/src/main/java/prd/minecraft/suit/combat/mixin/CombatBallisticIframeMixin.java) · [`V1__combat_sf_definitions.sql`](../../suit-combat/src/main/resources/db/migration/combat/V1__combat_sf_definitions.sql)
- **조사 중 확인된 기존 코드 갭**:
  1. **실월드 미배선**: `:suit-combat`은 순수 엔진과 DB 시드만 있으며, 20 TPS 틱 루프·Polymer 아이템·입력 리스너·`LagCompensationBuffer.recordSample()` 훅이 아직 없습니다.
  2. **이중화된 슈트 사격**: [`SuitWeaponController.kt`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L470-L539)는 `CombatDamageContext.withBallisticDamage`만 호출하고 자체 히트스캔 `traceRay`를 사용합니다.
  3. **아군 몸빵 정지 결함**: [`VirtualProjectileEngine.kt`](../../suit-combat/src/main/kotlin/prd/minecraft/suit/combat/VirtualProjectileEngine.kt#L221-L225)에서 `maxEntityPierce == 0`인 탄환이 `SocialIffResolver` 검사 전에 아군 AABB에 부딪혀 즉시 정지(`stillActive = false; break`)합니다.
  4. **시드-엔진 불일치**: `V1` 시드에 `nano_scatter_mk1`(산탄)과 `siege_charge_orbital`(공성 폭발)이 등록돼 있으나 펠릿 수(`pelletCount`)와 폭발 AoE 필드가 아직 없습니다.

### 1.2 인터뷰 확정 요약표

| # | 영역 | 확정 결정 |
|---|---|---|
| 1 | 클라이언트 & 기준선 | **순수 바닐라 + Polymer**, TaCZ 물리·상태머신 참고, **EULA 준수 SF 무장** (`ADR-014`/`020` 유지) |
| 2 | 파이프라인 통합 범위 | **하이브리드 통합**: 보병 총기 + 슈트 탄도 포구(`RAYCAST_RAIL`/`RAYCAST_ROTARY`) → `:suit-combat` 통합; 특수 빔·음파·전술 모듈 → [`SuitWeaponController`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt) 유지 |
| 3 | 외부 탄도 물리 | 기존(스웹트·히트스캔·중력·항력·관통) + **산탄 펠릿 · 서브틱 RPM · 폭발 AoE · 수중 급감속 · 대기 밀도 `rho(y)` · 소이/DoT · 도탄 · 비행 속도 상속** + **모드 고유 개체(슈트·터렛·Polymer) 장갑 관통·도탄** |
| 4 | 장갑 관통·도탄 기하 | **경량 3상태 각도 모델**: 블록/고정체 = AABB 진입면 법선, 슈트·터렛 = `yaw` 기준 4면 법선 → $T/\cos\theta$로 `RICOCHET`/`BLUNT`/`PENETRATE` 분기 + 4방향 ERA 자동 연동 + `maxRicochets` 상한 |
| 5 | 거리·탄속 감쇠 | **피해** = 기존 2점 선형 `DistanceDamageFalloff` 유지, **장갑 관통력** = 탄속 비율($v / v_{\text{init}}$) 연동 (진공=관통 유지, 수중=급감) |
| 6 | 비관통·도탄·HE 신관 | **`BLUNT`** = 10% 둔기 피해 + 슈트 소폭 발열 / **`RICOCHET`** = 0 피해 + 감쇠 반사탄 1회 추적 / **폭발탄(HE)** = 비관통 시에도 **표면 기폭** (`detonateOnBlunt` / `detonateOnRicochet`) |
| 7 | 헤드샷 & `HitZone` | **스케일 보정 `eyeHeight`**: $\|y_{\text{hit}} - y_{\text{eye}}\| \le 0.25 \cdot \text{scale}$ → `HEAD`, 하단 35% → `LIMB`, 나머지 `TORSO` (수평 비행 `Pose.FALL_FLYING`·터렛 기본·폭발 AoE는 `TORSO 1.0x`) |
| 8 | 상태 머신 & 급탄 | `FeedType` 3종(**`MAGAZINE` / `ROUND_BY_ROUND` / `BELT_FED_DIRECT`** — 슈트 포구 링크탄 무재장전!) + 호환 탄종 교체 + 차징·예열 + 무기 과열(지연 냉각) + 점사 세부 RPM/간격 + 수동 볼트액션 + `feed/cooldown` 2단계 재장전(스왑 캔슬 방지 가드) |
| 9 | 바닐라 반동 전략 | **하이브리드**: 서버 스프레이/블룸 + 자세별 집탄 + 물리 넉백(`recoil push`) 기본; 카메라 상대 회전 킥은 틱 합산 스로틀링·복귀 패킷 미전송·유저별 토글(OFF 시에도 서버 스프레이 동일) |
| 10 | 우클릭 연사·차징 | **5틱(250ms) 홀드 타임아웃 통일** (일반 아이템 유지 → 바닐라 이동 둔화 없음) |
| 11 | 키바인딩 | **Q 계열 통일**: 우클릭=발사/차징 · 좌클릭=항상 ADS · `F`=재장전 · `웅크리기+F`=슈트 전투모드 · `Q`=발사모드 · `웅크리기+Q`=탄종 순환(자동 재장전) · 버리기는 인벤토리 창 전용 |
| 12 | 월드 & 핑 보정 | **아군 탄환 통과(IFF Passthrough)** · 유리 파괴 + 울타리/철창/나뭇잎 무파괴 통과(`evaluateBlockBreak`) · 폭발 블록 파괴(야생/`BREACHED` 경도 상한·전역 토글) · **핑 보정=플레이어 한정(`0..150ms`)** *(엔더맨 회피 무시·총성 어그로 제외)* |
| 13 | 수명·인챈트·탄약 | **TaCZ 표준**: 내구도 없음 · 바닐라 인챈트 금지 · 사망 시 드롭 · 스택형 탄약 아이템(바자 직결) · DB 행 미발급(`CUSTOM_DATA["suit_gun"]` → 레지스트리 실시간 참조) |
| 14 | 무게 & 부착물 교체 | **무게 이동속도 둔화**(슈트 착용 시 경감/면제) + 5슬롯 부착물은 **무기고 워크벤치·안전구역 전용 교체** |

---

## 2. 아키텍처 & 전체 파이프라인

```mermaid
flowchart TD
    IN["입력 어댑터 (서버 스레드 20 TPS)"] --> WSM["WeaponStateMachine (FeedType · Charge · Heat · Sub-tick RPM)"]
    WSM --> SPAWN["VirtualProjectile 생성 (pelletCount · 속도 상속 · 자세 집탄/스프레이)"]
    SPAWN --> STEP["VirtualProjectileEngine.simulateStep (스웹트 선분 · rho(y) 항력 · 수중 감속)"]
    STEP --> IFF_PRE["사전 IFF 필터 (아군 탄환 통과 · 관통 횟수 미소모)"]
    IFF_PRE --> SHIELD{"SHIELD_ENGAGED 경계 교차?"}
    SHIELD -- "예 (shieldCutoffT)" --> SH_ABS["ZoneShieldCombatEngine 1회 흡수 후 소멸 (INV-CMB-005)"]
    SHIELD -- "아니오" --> OCC{"핑 보정 0..150ms 현재 월드 벽 차폐?"}
    OCC -- "차폐됨" --> BLK_OCC["BlockedByWallOcclusion"]
    OCC -- "통과" --> ERA{"4방향 ERA 카세트 활성?"}
    ERA -- "예 (임계치 이상)" --> ERA_HIT["카세트 소모 · 피해 0 · 소폭 역넉백 · 소멸"]
    ERA -- "아니오" --> PEN_CHK["3상태 각도 관통 판정 (T_eff = T_base / max(cosθ, 0.25))"]
    PEN_CHK -- "RICOCHET (θ>=임계, 오버매치 미만)" --> R_FUZE{"폭발탄 & detonateOnRicochet?"}
    R_FUZE -- "예" --> DET["폭발 AoE 기폭 (explosionMitigation · 구역 파괴 검사)"]
    R_FUZE -- "아니오" --> BOUNCE["피해 0 · 반사탄 감쇠 (maxRicochets 상한 내 재추적)"]
    PEN_CHK -- "BLUNT (P_eff < T_eff)" --> B_FUZE{"폭발탄 & detonateOnBlunt?"}
    B_FUZE -- "예 (HE 기본)" --> DET
    B_FUZE -- "아니오" --> BLUNT_DMG["둔기 피해 10% + 슈트 소폭 발열 · 소멸"]
    PEN_CHK -- "PENETRATE (P_eff >= T_eff)" --> DMG["computeMitigatedDamage (거리 감쇠 · eyeHeight HitZone · armor_ignore · STF)"]
    DMG --> P_FUZE{"폭발탄?"}
    P_FUZE -- "예" --> DET
    P_FUZE -- "아니오" --> PIERCE["DoT 적용 + maxEntityPierce 잔여 시 감쇠 후 계속 비행"]
```

### 2.1 모듈 책임 경계 (`INV-MOD-001` 유지)
- **`:suit-combat`** (`Service JAR`, `fail-closed`):
  - 순수 물리 엔진, 3상태 장갑 관통/도탄, 폭발 AoE 해석, `WeaponStateMachine`, 20 TPS **`CombatWorldRuntime`** *(구 설계명 `CombatProjectileTicker`)* + `ServerLevel` 어댑터, 보병 Polymer 총기·탄약 아이템(`SfCombatItems`), `CombatFeelAdapter` SPI, `CombatBallisticIframeMixin`, `CombatWeaponInputMixin`, `CombatCommand`(`/ops combat list|info|reload`, `/suitdev combat info`).
  - **비플레이어 발사자 호환**: `shooterUuid` 외 선택적 `ownerUuid`/`factionGuildId`를 허용해 추후 포탑·함포 재사용 시 시그니처 변경을 최소화합니다.
- **`:suit-exosuit`** (`Feature JAR`):
  - **탄도 포구(`RAYCAST_RAIL`, `RAYCAST_ROTARY`)**: 연료·열 검증 후 `:suit-combat`의 `BELT_FED_DIRECT` 경로(`fireExosuitBallisticMuzzle`)로 `VirtualProjectile`을 발사하고 `CombatResolutionPipeline`을 경유합니다. *(PR #26 `ADR-022` 정합: 통합 핫바 `activeSlots[0..7]`의 0~8개 무장·슬롯별 빈티지 스냅샷 `activeSlotBakedParts` 및 동일 `partId` 중복 포구의 **공유 쿨다운 `lastMuzzleFireByPartId`** 계약을 그대로 승계해 중복 장착 스왑 연사 악용을 차단합니다.)*
  - **특수 빔·음파·전술 모듈(`NANO_CORROSIVE_BEAM`, `ACOUSTIC_PULSE`, `MINING_LASER`, `CORROSIVE_AOE`, `PHASE_BLINK`, `NANO_COATING`, `THERMAL_FEEDBACK`)**: [`SuitWeaponController`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt)에 유지합니다.
  - **장갑 프로파일 공급 (`ExosuitArmorProvider`)**: 착용 중인 슈트의 `SuitArmorProfile`과 `yaw`를 `TargetEntity`로 주입합니다. *(`[현황 — ExosuitModule.kt:168-214]` `baseThickness = ballistic * 1.4`·`ricochetAngle`(`70.0°`/`90.0°`)·`ballisticMitigation`·`explosionMitigation`은 배선 완료; `eraCassettesMask` 기본 `0`, `stfVelocityMitigation` 기본 `0.0`, `consumeEraCassette` 기본 `false`는 실착용 슈트 런타임 배선 대기)*

---

## 3. 외부 탄도 물리 (External Ballistics)

### 3.1 초기 발사 벡터 & 속도 상속
1발 발사(산탄은 `pelletCount`개 반복) 시 `charge_up` 배율($m_v, m_d, m_p$)을 먼저 반영해 이중 적용을 방지합니다.

$$v_{\text{init}} = v_{\text{ammo}} \cdot \text{stats.velocityMultiplier} \cdot m_v$$

$$\vec{v}_0 = \hat{d}_{\text{spread}} \cdot v_{\text{init}} + k_{\text{inherit}} \cdot \vec{v}_{\text{shooter}}$$

- `pelletCount` (`bullet_amount`, 기본 `1`): 1발 소모 시 `pelletCount`개 `VirtualProjectile` 스폰. 펠릿당 기본 피해 = $\text{baseDamage} / \text{pelletCount}$ (시드 `nano_scatter_mk1`은 총합 피해로 정규화).
- `k_inherit` (`velocityInheritance`, 기본 `0.0 ~ 0.35` 무기별 데이터; 보병 기본 `0.15`, 슈트 포구 기본 `0.25`): `1.0` 전체 상속 시 20 TPS 바닐라에서 리드 에임 체감이 급격히 악화되므로 소폭 기본값 후 CBT 튜닝.
- `referenceSpeedBpt` = $v_{\text{init}}$ (관통력 속도 비율 분모로 고정 저장).

### 3.2 대기 밀도 `rho(y)` · 수중 급감속 · 적분 (`20 TPS`)
`:suit-core` [`DynamicParameterRegistry`](../../suit-core/src/main/kotlin/prd/minecraft/suit/config/DynamicParameterRegistry.kt#L80-L95)의 `AtmosphereProfile(yBase, rho0, atmosphereHeight)`을 그대로 재사용합니다. *(행성 중력 배율은 추후 `:suit-planets` 도입 시 `gravityDropPerTickSq * gravityScale`로 확장)*

$$\rho(y) = \rho_0 \cdot \max\!\left(0,\, 1 - \frac{\max(0,\, y - Y_{\text{base}})}{H}\right)$$

- **공기 중 항력**: $c_{\text{drag}} = \operatorname{clamp}(\text{airDrag} \cdot \rho(y),\, 0,\, 0.99)$ → 우주/진공($\rho_0 = 0$)에서 **무항력 직진/자유낙하** (`maxTicks` 수명으로 무한 비행 방지).
- **수중 급감속 (`waterDrag`)**: 세그먼트 시작점 또는 통과 구간이 물(`WATER`)이면 $c_{\text{drag}} = \operatorname{clamp}(\text{waterDrag},\, 0,\, 0.99)$ (기본 `0.50/tick` — 수중 저격 차단, 속도가 `0.25 bpt` 미만으로 떨어지면 탄 소멸).
- **틱 적분**:
  $$\vec{p}_{n+1} = \vec{p}_n + \vec{v}_n, \qquad \vec{v}_{n+1} = (1 - c_{\text{drag}})\vec{v}_n - (0,\, g,\, 0)$$
- **히트스캔 (`hitscan = true`)**: 단일 틱 즉시 선분(엔진 기본 `hitscanMaxRangeMeters = 160.0`; *`[현황]` `CombatWorldRuntime.kt:77`의 실월드 런타임 상한은 `HITSCAN_VISUAL_MAX_RANGE = 128.0`*), `v / v_init = 1.0`, `STF` 임계치 통과(`POSITIVE_INFINITY`), 도탄 불가(`maxRicochets = 0`).

### 3.3 서브틱 RPM 누적기 (20 TPS 양자화 보정)
- 틱 간격 `50ms`에서 `650 RPM`(`92.3ms`)이나 `1200+ RPM`(`<=50ms`, 로터리)의 발사 오차를 제거하기 위해 플레이어/무기별 `fireAccumulatorMs`를 유지합니다.
- `triggerHeld` 동안 `fireAccumulatorMs = min(fireAccumulatorMs + deltaMs, shotIntervalMs * MAX_SHOTS_PER_TICK)` (`MAX_SHOTS_PER_TICK = 4` — TPS 스파이크 폭주 방지).
- `fireAccumulatorMs >= shotIntervalMs`마다 1발 발사하며, 틱 내 잔여 시간 비율 $\alpha \in [0, 1)$만큼 시작 위치를 $\vec{p}_{\text{eye}} + \alpha \vec{v}_0$로 오프셋합니다 *(단, `eye -> offsetPos` 구간에 벽/실드가 있으면 `eye`에서 시뮬레이션해 벽 뚫기 발사를 원천 차단)*.

---

## 4. 종말 탄도 · 3상태 장갑 관통 · 도탄 · 폭발 신관

### 4.1 통합 표적 장갑 모델 (`ArmorProfile` — 블록 · 슈트 · 터렛 · Polymer 개체)
일반 바닐라 몹·비착용 플레이어는 `baseThickness = 0.0`, `ricochetAngleDeg = 90.0`을 사용해 **자동으로 기존 `PENETRATE` 경로**를 탑니다(하위 호환 100%).

| 필드 | 대상 | 설명 |
|---|---|---|
| `baseThickness: Double` | 블록·슈트·터렛·Polymer | 기준 장갑 두께 (비장갑=`0.0`, 관통력 `penetrationPower`와 동일 무차원 스케일) |
| `ricochetAngleDeg: Double` | 블록·슈트·터렛·Polymer | 입사각 임계값 (`0°`=수직, `90°`=평행; 예: 고경도 블록/중장갑 `68°~72°`, 비도탄 `90°`) |
| `overmatchRatio: Double` | 블록·슈트·터렛·Polymer | `P_eff >= baseThickness * overmatchRatio`면 얕은 각도여도 도탄 무시 (기본 `2.5`) |
| `normalMode` | `AABB_FACE` / `YAW_4_FACE` | 블록·고정 Polymer = AABB 진입면(`±X/±Y/±Z`), 슈트·회전 터렛 = 수평 `yaw` 4면(`FRONT/BACK/LEFT/RIGHT`, 상·하 진입은 `±Y`) |
| `eraCassettes: Int` (4-bit) | 슈트·터렛 | `FRONT(1) \| RIGHT(2) \| BACK(4) \| LEFT(8)` 잔여 카세트 상태 |
| `explosionMitigation: Double` | 슈트·터렛 | 폭발 AoE 피해 경감 (Spaced Hull `0.60`, 상한 `0.85`) |

> **무할당 법선 추출**: [`AabbBox.intersectAabbIntervalRaw`](../../suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatModels.kt#L116-L168)가 `tMin`을 마지막으로 갱신한 축(`±X/±Y/±Z`) 코드(`0..5`)만 `outAxis`로 추가 반환하면 추가 객체 할당이 **0**입니다.

### 4.2 관통력 속도 연동 & 유효 두께 수식
$$P_{\text{eff}} = P_{\text{rem}} \cdot \operatorname{clamp}\!\left(\frac{\|\vec{v}\|}{v_{\text{init}}},\, 0,\, 1.5\right)$$

$$\cos\theta = \operatorname{clamp}(|\hat{d} \cdot \hat{n}|,\, 0,\, 1), \qquad T_{\text{eff}} = \frac{T_{\text{base}}}{\max(\cos\theta,\, 0.25)}$$

- **ERA 우선 판정**: `YAW_4_FACE`로 맞은 면에 ERA 카세트가 활성이고, 탄이 최소 기폭 임계치(`P_eff >= minEraPen` 또는 `explosionRadius > 0`)를 넘으면 해당 면 카세트를 `1 -> 0` 소모하고 **직격·폭발 피해를 100% 무력화**(피해 `0`, 소폭 역넉백, 탄 소멸). *(소구경 저관통 펠릿에 고가 ERA가 낭비되는 것을 방지)*
- **3상태 분기**:
  1. **`RICOCHET` (도탄)**: $\theta \ge \text{ricochetAngleDeg}$ **AND** $P_{\text{eff}} < T_{\text{base}} \cdot \text{overmatchRatio}$ **AND** `ricochetsUsed < maxRicochets` (기본 상한 `1`, 하드 캡 `2`)
     - 폭발탄 & `detonateOnRicochet == true` → **즉시 표면 기폭** 후 소멸.
     - 그 외 → 피해 `0` (스파크·금속 도탄음), 반사 방향 $\vec{r} = \hat{d} - 2(\hat{d}\cdot\hat{n})\hat{n}$ (+ 소폭 랜덤 편차 `±2°`), 감쇠(`speed *= 0.65`, `damageScale *= 0.45`, `remainingPen *= 0.55`), `ricochetsUsed += 1`. 시작점을 $\vec{p}_{\text{hit}} + 0.02\hat{n}$로 밀어내고 방금 맞은 개체/블록을 `ignoredOnce`에 넣어 자기 재충돌을 방지합니다.
  2. **`BLUNT` (비관통)**: $P_{\text{eff}} < T_{\text{eff}}$ (또는 `maxRicochets` 소진)
     - 폭발탄 & `detonateOnBlunt == true` (**고폭탄 HE 기본**) → **표면 기폭**(AoE 폭발 피해, 직격 관통 보너스 없음) 후 소멸.
     - 그 외 → **단일 경량 규칙**: `finalDamage = raw * bluntDamageRatio` (기본 `0.10`, 10% 둔기 피해) + 슈트 착용 시 소폭 발열 누적, 탄 소멸. *(DoT/`ignite` 미부여)*
  3. **`PENETRATE` (관통)**: $P_{\text{eff}} \ge T_{\text{eff}}$
     - 기존 [`VirtualProjectileEngine.computeMitigatedDamage`](../../suit-combat/src/main/kotlin/prd/minecraft/suit/combat/VirtualProjectileEngine.kt#L251-L291) 적용 (`DistanceDamageFalloff` × `HitZone` × `damageScale`, `armor_ignore` 분할, 바닐라 방어력, 슈트 `ballisticMitigation` + `STF(>= 3.0 bpt)`). 바닐라 `Protection` 인챈트는 `hurtServer` 기본 경로를 유지합니다.
     - 폭발탄(`explosionRadius > 0`) → 직격 적용 후 즉시 기폭하고 소멸(TaCZ 규칙: 폭발탄은 관통 비행 불가).
     - `ignite`/DoT 보유 시 짧은 화상·부식 상태 부여(예: `2.0s`).
     - 잔여 관통력 차감 후 `entitiesPierced < maxEntityPierce`이면 `damageScale *= 0.80`으로 계속 비행.

### 4.3 폭발탄 신관 조합표 (`explosionRadius > 0`)

| 탄종 예시 | `detonateOnBlunt` | `detonateOnRicochet` | 동작 요약 |
|---|---|---|---|
| **고폭탄 (HE)** | `true` | `false` | 장갑 관통 실패(`BLUNT`) 시 **즉시 표면 폭발**; 극단적 얕은 각도는 도탄 후 다음 착탄에서 기폭 |
| **민감 플라즈마/공성탄** (`siege_charge_orbital`) | `true` | `true` | 접촉 즉시 각도·관통 무관 표면 폭발 |
| **철갑고폭탄 (APHE)** | `false` | `false` | 관통(`PENETRATE`)해야만 기폭; `BLUNT` 시 10% 둔기만, `RICOCHET` 시 반사 |

- **폭발 AoE 규칙**: 거리 선형 감쇠($1 - 0.7 \cdot d/R$), 부위 배율 `1.0x` 고정, LoS 블록 차폐 검사, `SocialIffResolver` 적용(자해는 허용/감쇠 설정 가능), `SHIELD_ENGAGED` 경계 충돌 시 `ZoneShieldCombatEngine` **1회 흡수** 후 AoE 미전파(`INV-CMB-005`).

### 4.4 부위별 히트박스 (`HitZone`)
- **생물 엔티티**:
  - `Pose.FALL_FLYING`(수평 고속 비행, 높이 `~0.6m`) → `TORSO` (`1.0x`) 고정.
  - 그 외: $|y_{\text{hit}} - y_{\text{eye}}| \le 0.25 \cdot \text{entityScale}$ → **`HEAD`** (`ammo.headshotMultiplier`), 아니면 $(y_{\text{hit}} - y_{\min}) / \text{height} < 0.35$ → **`LIMB`** (`0.80x`), 그 외 **`TORSO`** (`1.0x`).
- **터렛 / Polymer 구조물**: 기본 **`TORSO`** (`1.0x`).

---

## 5. 내부 탄도 · 상태 머신 · 급탄 (`FeedType`)

```mermaid
stateDiagram-v2
    [*] --> DRAWING : "장착/스왑 (drawTimeMs)"
    DRAWING --> READY : "nowMs >= max(drawEnd, remainingReloadCooldown)"
    READY --> CHARGING : "charge_up 무기 우클릭 홀드"
    CHARGING --> READY : "최대 차징 또는 250ms 릴리즈 -> 발사"
    READY --> BOLT_CYCLING : "manual_action 발사 후 (boltTimeMs)"
    BOLT_CYCLING --> READY : "차탄 장전 완료"
    READY --> RELOAD_FEED : "F / 탄종교체 (MAGAZINE, ROUND_BY_ROUND)"
    RELOAD_FEED --> RELOAD_COOLDOWN : "feedMs 도달 -> 탄약 원자 투입 (INV-CMB-004)"
    RELOAD_FEED --> READY : "스왑/사격(ROUND_BY_ROUND) 취소 (탄약 미차감)"
    RELOAD_COOLDOWN --> READY : "cooldownMs 완료"
    READY --> OVERHEATED : "heat >= maxHeat (과열 강제 냉각)"
    OVERHEATED --> READY : "heat <= coolResumeThreshold (지연 냉각)"
```

### 5.1 3종 급탄 모델 (`FeedType`)
1. **`MAGAZINE` (보병 탄창식)**:
   - 전술(`rounds > 0`, 약실 `+1` 가능) vs 공탄(`rounds == 0`) 시간 차등.
   - **2단계 분리(`feedMs` → `cooldownMs`) + 스왑 캔슬 방지**: `feedMs` 시점에 `InventoryAmmoPort`에서 필요 탄약을 **원자 차감**해 장탄 반영(`INV-CMB-004`). 이후 `[feedMs, cooldownMs]` 구간에 스왑해도 탄약은 유지되되, 재장착 시 `readyAtMs = max(nowMs + drawTimeMs, savedCooldownEndMs)`를 강제해 스왑 캔슬 연사 가속을 차단합니다.
2. **`ROUND_BY_ROUND` (보병 단발 삽탄식 — 산탄·레일건)**:
   - 1발마다 `perRoundFeedMs` 도달 시 **1발씩 원자 차감**(`INV-CMB-004`).
   - 장전 도중 우클릭(사격) 입력 시 즉시 장전을 중단하고 현재 장탄으로 발사 가능.
3. **`BELT_FED_DIRECT` (링크탄 직결 급탄 — 슈트 장착 포구 · 포탑 · 백팩 화기)**:
   - **재장전·탄창 개념 없음** (`F` 재장전 무동작).
   - 발사 틱마다 슈트 연료/전력 + (선택적) 호환 링크탄 아이템을 인벤토리/탄통에서 **직접 1발 원자 차감**.
   - 지속 사격 상한은 **과열(`heat`)**이 담당 (슈트 포구는 슈트 본체 열량 공유). 동일 `partId` 포구를 `activeSlots[0..7]`에 중복 장착해도 **쿨다운·RPM 누적기를 `partId` 단위로 공유**(PR #26 `ADR-022` `lastMuzzleFireByPartId` 정합).

### 5.2 호환 탄종 교체 · 차징 · 과열 · 점사 · 볼트액션
- **호환 탄종 교체 (`compatibleAmmoKeys`)**: `웅크리기 + Q`로 인벤토리에 보유 중인 다음 호환 탄종 선택.
  - `MAGAZINE` / `ROUND_BY_ROUND`: 교체 장전 완료(`feedMs`) 시 기존 잔탄을 인벤토리로 **원자 반환**(빈 슬롯 부족 시 교체 거부 — 드롭/증발 방지!) 후 새 탄종 투입.
  - `BELT_FED_DIRECT`: 슈트 전투모드 내 `웅크리기 + Q`로 다음 발사부터 참조할 링크탄 `ammoKey` 전환(짧은 전환 지연 `beltSwitchMs`, 예: `350ms`).
- **차징/예열 (`charge_up`)**:
  - 레일건(ETC): 홀드 시간에 비례해 1→2→3단계 보간(`damageMult`, `velocityMult`, `penetrationMult`, `heatGain`).
  - 로터리: `spinUpMs` 누적 후 발사 시작, 릴리즈 후 `spinDecayRate`로 감쇠. *(`[현황]` `combat V2` / `WeaponStateMachine`에는 `charge_time_ms` 기반 차징만 구현되어 있으며, 별도 `spinUpMs`/`spinDecayRate` 예열·감쇠는 미구현)*
- **무기 과열 (`heat`, 지연 냉각)**:
  - 매 틱 순회 없이 `lastHeatUpdatedMs` 타임스탬프 차이로 냉각 계산(인벤토리 보관 중 냉각 여부는 무기별 `coolInInventory: Boolean`, 기본 `true`).
  - 과열 임계 도달 시 `OVERHEATED` 잠금, `coolResumeRatio`(기본 `0.35`) 이하로 식으면 해제. 고열 구간(`>=70%`)에서 집탄 분산 소폭 증가.
- **점사(`BURST`)**: `burstCount`, `burstRpm`(그룹 내 연사속도), `burstIntervalMs`(다음 점사 대기시간), `burstContinuousHold`(유지 시 연속 점사 여부) 분리.
- **수동 볼트액션(`manual_action`)**: 발사 후 `boltTimeMs` 잠금 + `unscopeOnBolt: Boolean` 옵션(사격 시 자동 ADS 해제 + 장전 사운드).

---

## 6. 순수 바닐라 조작 · 반동 · 키바인딩

### 6.1 입력 프로토콜 (`20 TPS` 바닐라 제약)
- **우클릭 유지 감지**: 모든 총기를 **일반 아이템**으로 유지하고 **5틱(`250ms`) 홀드 타임아웃**으로 통일합니다(바닐라 지속 사용 아이템의 0.2x 이동 둔화 회피).
  - *알려진 한계*: 버튼을 뗀 뒤 최대 `150~200ms`의 잔여 연사/차징 릴리즈 오차가 발생할 수 있음(CBT에서 `200~250ms` 임계치 실측 조정).

### 6.2 키바인딩 매트릭스 ([`ServerGamePacketListenerCombatMixin`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/mixin/ServerGamePacketListenerCombatMixin.kt) 정합)

| 입력 | 보병 SF 총기 (비전투모드) | 슈트 포구 (전투모드) |
|---|---|---|
| **우클릭 (단발/유지)** | 발사 / 차징 (`250ms` 타임아웃) | 슈트 포구 발사 / 전술 슬롯 발동 |
| **좌클릭** | **항상 ADS 토글** (앉은 상태 포함 오작동 0) | 가상 핫바 보호 유지 |
| **`F` (비웅크리기)** | 재장전 (`MAGAZINE` / `ROUND_BY_ROUND`) | 가상 핫바 보호 유지 |
| **`웅크리기 + F`** | 슈트 착용 시 전투모드 진입 | 전투모드 종료 |
| **`Q` (`DROP_ITEM`)** | **발사모드 순환** (`SEMI/BURST/AUTO`) · 오입력 드롭 차단 | (선택) 포구 발사모드 순환 |
| **`웅크리기 + Q`** | **호환 탄종 순환 + 자동 교체 장전** | (선택) 링크탄 `ammoKey` 전환 |
| **인벤토리 창 드래그/버리기** | 실제 총기 버리기 (유일한 드롭 경로) | 전투모드 종료 후 가능 |

### 6.3 반동 & 자세별 집탄
- **자세별 집탄 (`InaccuracyProfile`)**: `stand` · `move` · `sneak` · `prone`(수영/포복 1블록 높이) · `airborne` · `ads` 배율 + 연속 발사 `bloomDeg` + 과열 분산.
- **물리 넉백 (`recoil push`)**: 지상 / 웅크림 / 포복 / 공중·진공별 배율로 `player.deltaMovement` 역추진 적용(슈트 골격 `recoilReduction` 반영).
- **카메라 킥 패킷 (`CombatFeelAdapter`)**:
  - **`ClientboundPlayerRotationPacket(yawDeg, true, -pitchUpDeg, true)`** (`CombatWorldRuntime.kt:597`, MC `26.3` 상대 회전 — 구 설계안 `ClientboundPlayerPositionPacket` 대체)를 **틱 합산 스로틀링**(예: `100ms` 간격 묶음)으로만 전송하고 **자동 복귀 패킷은 미전송**(멀미·마우스 입력 충돌 방지).
  - 유저별 **카메라 킥 ON/OFF 토글** 제공 *(`[현황 — PR #30]` `PlayerSettingsStore.isRecoilKickEnabled` → `CombatRuntime.playerPreferencePort` 배선 완료)*. **공정성 가드**: OFF 시에도 서버 측 상향 스프레이 오프셋과 `bloomDeg`는 **100% 동일 적용**해 무반동 악용 차단.

---

## 7. 월드 상호작용 · 핑 보정 · 아이템/경제

### 7.1 월드 & 멀티플레이어 규칙
- **아군 탄환 통과 (IFF Passthrough)**: `CombatResolutionPipeline.resolveStep`에서 `SocialIffResolver`가 오사 차단(`friendlyFireBlocked == true`)한 플레이어(및 아군 소유 펫)는 `VirtualProjectileEngine.simulateStep`의 충돌 대상에서 제외해 **탄환 정지·관통 횟수 소모를 방지**합니다 *(기존 코드 갭 해소)*.
- **블록 재질 규칙**:
  - `PASS_NO_BREAK`: 울타리, 울타리 문, 철창, 나뭇잎 → 무파괴 통과(소폭 피해 감쇠).
  - `GLASS_SHATTER`: 유리·유리판 → `ZonePolicyEvaluator.evaluateBlockBreak` 허용 시 파괴 + 통과(`INV-CMB-005`).
  - `PENETRABLE`: 목재·연질 금속 등 → 3상태 각도 관통 판정 적용.
  - `ARMORED_SOLID`: 석재·철·흑요석 등 → 고두께/도탄 판정.
- **폭발 블록 파괴**: 야생 및 `BREACHED` 구역에서 **경도 상한(`maxExplosiveBlockHardness`) 이하** 블록만 `evaluateBlockBreak` 경유 후 파괴; `DynamicParameterRegistry` 전역 플래그(`combat.explosive_block_break`)로 즉시 ON/OFF 가능.
- **핑 보정 (`LagCompensationBuffer`)**: **온라인 `ServerPlayer` 한정** 기록(4틱/200ms 링 버퍼, `0..150ms` 클램핑, `16.0m` 텔레포트 가드, 현재 월드 벽 차폐 검증). 일반 몹은 현재 AABB 사용.
- *명시적 제외*: 엔더맨 화살 회피 무시, 총성 몹 어그로.

### 7.2 아이템 영속성 · 무게 · 부착물
- **수명/인챈트**: 내구도 **없음**, 바닐라 인챈트 **금지**, 사망 시 **드롭**, **스택형 탄약 아이템**(`InventoryAmmoPort` ↔ 바자 `:suit-economy` 직결).
- **NBT 데이터 계약 (`CUSTOM_DATA["suit_gun"]`, DB 개별 행 미발급 — `snake_case`, `SfCombatItems.kt`)**:
  - **`weapon_key`**, **`ammo_key`**, **`rounds`**, **`fire_mode`**, **`heat`**, **`heat_at_ms`**, **`overheated`**, **`instance_id`**, **`attachments`** (5슬롯 키 맵). *(구 설계안의 camelCase `weaponKey`/`roundsInMagazine`/`lastHeatUpdatedMs` 대신 `snake_case` 채택)*
  - 기본 스탯은 `CombatDefinitionRegistry`에서 실시간 조회 → 밸런스 패치 즉시 반영, DB 쓰기 0.
- **무게 이동속도 페널티**: `totalWeightKg = weapon.weightKg + sum(attachment.weightKg)`. 보병 기본 `-1.5% / kg` (`DynamicParameter` 조정, 상한 캡 예: `-35%`). **정규 슈트 착용 중**에는 골격 서보 보정으로 경감/면제(`suitWeightPenaltyScale`, 기본 `0.0` 또는 코어/프레임별 `0.0~0.3`).
- **5슬롯 부착물 (`OPTIC / EMITTER / STABILIZER / CELL_PACK / FRAME`)**: 기존 **무기고 워크벤치(`sgui` 에스크로)** 및 **안전구역**에서만 장착·탈착 허용(전투 중 즉석 스왑 차단). *(`[현황]` `SfWeaponItem` `attachments` NBT 및 `ComposedWeaponStats` 합성은 구현 완료; 전용 5슬롯 부착물 교체 GUI는 미구현)*

---

## 8. 스키마 변경 (`combat V1` → `combat V2`, PR #28 구현 완료)

> *PR #28(`5632888`)에서 `suit-combat/src/main/resources/db/migration/combat/V2__combat_ballistics_v2.sql` + `rollback/combat/V2__rollback.sql`로 반영 완료 (`flyway_history_combat` `V1~V2`, 시드 합계 탄약 11·무기 7·부착물 5, `INV-MOD-002`).*

| 테이블 | 추가 제안 컬럼 (전부 안전 기본값 `DEFAULT` 부여) |
|---|---|
| `combat_ammo_definitions` | `pellet_count INT DEFAULT 1`, `water_drag DOUBLE DEFAULT 0.50`, `max_ricochets INT DEFAULT 1`, `blunt_damage_ratio DOUBLE DEFAULT 0.10`, `explosion_radius DOUBLE DEFAULT 0.0`, `explosion_damage DOUBLE DEFAULT 0.0`, `detonate_on_blunt BOOLEAN DEFAULT TRUE`, `detonate_on_ricochet BOOLEAN DEFAULT FALSE`, `dot_kind VARCHAR(24)`, `dot_duration_ms INT DEFAULT 0`, `dot_damage_per_sec DOUBLE DEFAULT 0.0` |
| `combat_weapon_definitions` | `feed_type VARCHAR(24) DEFAULT 'MAGAZINE'`, `compatible_ammo_keys TEXT`, `velocity_inheritance DOUBLE DEFAULT 0.15`, `tactical_feed_ms INT`, `empty_feed_ms INT`, `per_round_feed_ms INT DEFAULT 450`, `burst_rpm INT`, `burst_interval_ms INT DEFAULT 200`, `burst_continuous_hold BOOLEAN DEFAULT FALSE`, `bolt_time_ms INT DEFAULT 0`, `unscope_on_bolt BOOLEAN DEFAULT FALSE`, `charge_time_ms INT DEFAULT 0`, `charge_max_damage_mult DOUBLE DEFAULT 1.0`, `charge_max_velocity_mult DOUBLE DEFAULT 1.0`, `charge_max_pen_mult DOUBLE DEFAULT 1.0`, `max_heat DOUBLE DEFAULT 0.0`, `heat_per_shot DOUBLE DEFAULT 0.0`, `cool_per_sec DOUBLE DEFAULT 0.0`, `cool_in_inventory BOOLEAN DEFAULT TRUE`, `weight_kg DOUBLE DEFAULT 3.0`, `inaccuracy_json TEXT` *(stand/move/sneak/prone/airborne/ads)*, `recoil_push_json TEXT` *(지상/웅크림/포복/공중)* |
| `combat_attachment_definitions` | `weight_kg DOUBLE DEFAULT 0.0`, `armor_pen_multiplier DOUBLE DEFAULT 1.0`, `heat_multiplier DOUBLE DEFAULT 1.0` |

---

## 9. 요구사항 · 불변조건 · 테스트 추적표

| ID | 핵심 요구사항 / 불변조건 | 구현 경계 (모듈 · 클래스) | 필수 검증 테스트 |
|---|---|---|---|
| `INV-CMB-001` | 모든 탄도·폭발 피해는 IFF·구역 정책 우회 불가 + 아군 탄환 통과 | `:suit-combat` `CombatResolutionPipeline`, `VirtualProjectileEngine` | 아군 뒤 적군 적중(관통 0 소모) · 길드/파티/동맹 오사 차단 |
| `INV-CMB-002` | 탄도체 전용 i-frame 우회 (바닐라 무적시간 보존) | `CombatDamageContext`, `CombatBallisticIframeMixin` | 산탄 다펠릿·1200+ RPM 1틱 다발 전탄 적중 + 근접 i-frame 보존 |
| `INV-CMB-003` | `0..150ms` 플레이어 한정 핑 보정 + 현재 월드 벽 차폐 | `LagCompensationBuffer`, `CombatResolutionPipeline` | 150ms 캡·텔레포트(`>16m`)·벽 뒤 리와인드 차단·몹 미기록 확인 |
| `INV-CMB-004` | 재장전(`feedMs`)/단발 삽탄/링크탄/탄종 교체 탄약 보존 | `WeaponStateMachine`, `InventoryAmmoPort` | `feedMs` 전/후 스왑·인벤토리 만석 탄종 교체 거부·스왑 캔슬 쿨다운 보존 |
| `INV-CMB-005` | `SHIELD_ENGAGED` 1회 흡수(폭발 포함) + 블록 파괴 구역 정책 | `CombatResolutionPipeline`, `ZonePolicyEvaluator` | 폭발탄·도탄·유리 파괴의 실드 1회 흡수 및 보호구역 파괴 차단 |
| `INV-CMB-006` *(신규)* | 3상태 각도 관통·도탄 결정성 & 무한 반사 차단 | `AabbBox`, `VirtualProjectileEngine` | `cosθ` 0 근접 캡 · `RICOCHET`/`BLUNT`/`PENETRATE` 경계 · `maxRicochets` 상한 · `HE` 비관통 기폭 · `APHE` 비관통 미기폭 · 4방향 ERA 매핑 |
| `INV-CMB-007` *(신규)* | 공정성 & 20 TPS 유계 실행 | **`CombatWorldRuntime`**, `CombatFeelAdapter` | 500+ 활성 탄환/도탄/펠릿 벤치마크 · 카메라 킥 OFF 시 스프레이 동일성 · `MAX_SHOTS_PER_TICK` 상한 |

---

## 10. 잠정 튜닝 상수 & 주의 리스크 (CBT 검증 대상)

- **잠정 기본값 (`DynamicParameterRegistry` 노출 권장)**:
  - `bluntDamageRatio = 0.10` · `overmatchRatio = 2.5` · `maxRicochets = 1` · `ricochetSpeedRetain = 0.65` · `ricochetDamageRetain = 0.45` · `waterDrag = 0.50` · `holdTimeoutMs = 250` · `weightSlowdownPerKg = 0.015` · `recoilPacketThrottleMs = 100`.
- **핵심 리스크**:
  1. **20 TPS 부하**: 고연사 로터리 + 산탄 펠릿 + 도탄 + 폭발 AoE가 대규모 길드전에서 겹치면 틱당 레이 수가 급증합니다. **전역 활성 투사체 상한(예: `1,000~2,000`) + 펠릿/히트스캔 `maxRicochets = 0` 기본값 + 청크 AABB 사전 컬링**이 필수입니다.
  2. **바닐라 홀드 지연**: `250ms` 타임아웃은 이동 자유도가 큰 대신, 연사·차징 릴리즈 시 체감 1~3틱 잔여 발사가 생깁니다(CBT 체감에 따라 차징 무기만 지속 사용 투영 전환 가능).
  3. **안티치트(GrimAC 등) 호환**: 상대 회전 킥 패킷과 물리 넉백(`recoil push`)은 실서버 안티치트와 오탐 조율이 필요합니다.
  4. **기능 밀도**: 외부 탄도 8종 + 상태 머신 7종 + 3상태 장갑 관통을 모두 채택했으므로, 실제 구현 단계에서는 **1차(실월드 배선 + 펠릿/서브틱/IFF통과/링크탄) → 2차(3상태 각도 관통·도탄·HE 신관·ERA) → 3차(차징·과열·볼트액션·탄종교체·무게)**로 슬라이스해 검증하는 것이 안전합니다.
