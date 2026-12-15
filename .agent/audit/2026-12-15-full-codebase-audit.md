# Suit 전수 코드·아키텍처 감사 보고서 (`2026-12-15`)

> **기준선**: `develop` @ `9e0c973` (PR #47 `ADR-028` 머지 직후) · **상태**: 읽기 전용 전수 감사 (`git status` clean, 추적 파일 수정 0건)  
> **대상 규모**: 프로덕션 `15` 독립 Fabric JAR + `:suit-integration-tests` · 메인 `270` 파일 (`90,179` LOC) · 테스트 `101` 파일 · SQL `82` 파일 (`41` 마이그레이션 + `41` 롤백) · Mixin `33`종 (`18 Java + 15 legacy Kotlin`, `48` 타깃) · `INV-*` `75`개

---

## 1. 개요 및 검증 범위

2026-12-06 전수 감사(`c856468`, PR #21) 이후 **PR #25 ~ #47**에 걸쳐 `:suit-ops`, `:suit-discord`, `:suit-planets`, 전투 v2, 영구 무기고/NBT 저장소, 명령어 v2, 비대체 경매장·슈트 전시장(`ADR-027`), 채팅 채널/JSONL 감사 로거, 모선 3-모드 거버넌스·Day-1 보급·바자 14일 TTL·바닐라 커맨드 메모리 언로드(`ADR-028`)까지 대규모 확장과 리팩토링이 누적되었습니다.

### 감사 방법론 (Wave 1 × 6 + Wave 2 × 2 적대적 교차 검증)
1. **Wave 1 (6개 비충돌 읽기 전용 슬라이스)**:
   - `audit-core-ops`: `:suit-core`, `:suit-ops`, `:suit-discord` (`8`건 제안)
   - `audit-econ-str-qst`: `:suit-economy`, `:suit-storage`, `:suit-news-quest` (`3`건 제안)
   - `audit-soc-zon-cmb`: `:suit-social`, `:suit-zone`, `:suit-combat` (`10`건 제안)
   - `audit-msh-pln-vsl`: `:suit-mothership`, `:suit-planets`, `:suit-vessel-core`, `:suit-guild-ships`, `:suit-research` (`10`건 제안)
   - `audit-exosuit`: `:suit-exosuit` (`6`건 제안)
   - `audit-arch-infra`: 빌드/DAG/SPI, 전역 락 DAG, `82`개 SQL, 테스트/CI/DR/Studio, 문서 드리프트, 읽기 전용 실명령 검증 (`10`건 제안)
2. **Wave 2 (2개 독립 적대적 반증 검증자 — Ponytail 기준)**:
   - `verifier-backend` (`#10`·`#9`·`#8` + DB/SQL/락 DAG) 및 `verifier-runtime` (`#7`·`#12` + 런타임/Mixin/아키텍처/CI/문서 드리프트)가 실제 코드·호출자·SQL·MC `26.3` `javap` 바이트코드를 대조하여 반증을 시도했습니다.

### 최종 판정 요약 (`47`개 원시 항목 → `46`개 고유 검증 항목 + `1`건 병합)

| 분류 | 확정 건수 | 비고 |
|---|---:|---|
| **CRITICAL** | **0** | 프로덕션 치명적 즉시 장애 유발(서버 크래시·무한 코인 민팅) 없음 |
| **HIGH** | **12** | 권한 상승·경매 소유권 미이관·실드/안전구역/전투 우회·AB-BA 교착·궤도 보안 회피·설정 레이스·테스트 누락 |
| **MEDIUM** | **20** | Zookie 역전·캠페인/아웃박스/퀘스트 환불 복구·전투/구역/무기고/의회 경계 결함·문서 드리프트 등 (`2`건 하향 포함) |
| **LOW** | **10** | 크리에이티브/1틱 잔존/중복 UI/하드캡 등 (`7`건 하향 + `S4-07` 일부 바이트코드 반증 기각) |
| **ARCH** | **2** | `:suit-core` 다도메인 SPI 집중 + 대형 파일 기준선, `assembleSuitCoreInternal` `ensureUserRow` 순서 |
| **LEAN** | **2** | 미도달 전시장 바자 시세 SPI / 미호출 `onVanillaWhisper` / 은퇴 Mixin 메타데이터, 미사용 `IN_DUEL` / import |
| **MERGED** | **1** | `[S5-01]` → `[S2-01]` 동일 결함 병합 |

### 읽기 전용 라이브 검증 결과 (`develop @ 9e0c973`)

| 검증 명령 | 결과 | 상세 수치 |
|---|---|---|
| `PYTHONDONTWRITEBYTECODE=1 python3 scripts/mixin_manifest.py --check` | **PASS** (exit 0) | `javap` 검증 완료: `18 Java + 15 legacy Kotlin = 33 Mixins`, `48` 타깃 메서드 |
| `bash -n scripts/setup-cloud-env.sh scripts/dev-headless-server.sh ops/scripts/backup-dual-store.sh` | **PASS** (exit 0) | 셸 문법 오류 0건 |
| `python3 -m unittest discover -s tools/suit-studio -v` | **PASS** (exit 0) | `13 / 13` 통과 (`3.455s`) |
| `git diff --check` | **PASS** (exit 0) | 공백/충돌 마커 0건 |
| `./gradlew verifyMixinConventions fastUnitTest --no-daemon` | **PASS** (exit 0) | `50` 스위트 `231 / 231` 통과 (`0 skipped`, 단 `UnifiedClaimIntegrationTest` 오포함 적발 `[S6-02]`) |

> [!NOTE]
> 실행 시점에 로컬 PostgreSQL 16 서비스가 기동되어 있지 않았고(`pg_isready` 무응답), 본 감사는 `develop` 브랜치 기준 읽기 전용으로 진행되었으므로 **전체 PG16 통합 테스트(`test`)와 Headless `runGameTest`는 재실행하지 않았습니다**.

---

## 2. Must-Fix (`HIGH` `12`건)

| ID | 모듈 | 핵심 요약 | 관련 `INV-*` / `ADR-*` |
|---|---|---|---|
| `C1-01` | `:suit-core` | `/ops perm` `user:*`/유저셋 `targetRank=0` 우회로 `staff_admin`의 `staff_owner` 차단·권한 상승 | `INV-AUTHZ-001`, `ADR-023` |
| `C1-02` | `:suit-ops` | `OpsSanctionService.revokeSanction` 자기 제재 셀프 해제 허용 & stale `snapshotCache` 검사 | `INV-OPS-001`, `INV-AUTHZ-002` |
| `S2-01` | `:suit-exosuit`·`:suit-economy` | `ExosuitAuctionInspector` `"suitUuid"` 누락으로 경매 낙찰 슈트 DB 소유권 미이관 (`S5-01` 병합) | `ADR-027`, `INV-AUC-003` |
| `S3-01` | `:suit-zone` | `collapseShieldToBreached`에 `expectedEpoch` 가드 누락 → 유료 충전 후 `BREACHED`/`0 HP` 덮어쓰기 | `INV-ZONE-004`, `INV-CNC-002` |
| `S3-02` | `:suit-zone` | `SAFE_HARBOR` 무적 공격자의 인접 실드 소모 우회 4개 경로 잔존 | `INV-ZONE-001`, `INV-ZONE-004` |
| `S3-03` | `:suit-zone` | `WindCharge` (`TRIGGER_BLOCK`) 야생 경계 폭발로 실드 HP 대량 차감 (발당 `36 HP`) | `INV-ZONE-004`, `INV-ZONE-001` |
| `S3-04` | `:suit-combat` | `classifyBlockMaterial` 침수(waterlogged) 고체 블록을 `WATER`로 오판해 벽 관통 사격 허용 | `INV-CMB-003`, `INV-CMB-006` |
| `S4-01` | `:suit-planets` | 2단계 궤도 응징 틱 회피(미실행 고착) 및 활성 행성 세션의 모선 워프 시 36초 면역 | `INV-SEC-004`, `ADR-024` |
| `S4-02` | `:suit-mothership` | `bindMothershipVessel` 역순 락 DAG(`40P01` AB-BA 교착) & `readOnlyJdbc` 선박 스왑 레이스 | `INV-CNC-002`, `INV-MOD-003` |
| `S4-03` | `:suit-planets` | `openStatutoryAmnestyDeal` 멱등키 미조회/`23505` 크래시 & `material_quota_json` 시드 사문화 | `INV-CNC-001`, `INV-SEC-003` |
| `S6-01` | `:suit-core` | `PlayerSettingsStore` IO 로드 레이스로 `/settings` 토글 롤백 & 퇴장 시 활성 `Mutex` 제거 | `INV-THR-001`, `INV-THR-002` |
| `S6-02` | `:suit-mothership`·`:suit-news-quest`·빌드 | 신규 3단계/국고 테이블 동시성 테스트 부재, `UnifiedClaimIntegrationTest` 5도메인 누락 & `fastUnitTest` 오포함 | `INV-CONS-001`, `INV-CNC-003`, `INV-CLM-001` |

### 상세 내역

- **`[C1-01]` [HIGH] `/ops perm` 와일드카드(`user:*`)·유저셋 권한 상승 및 임의 네임스페이스 변이**
  - **위치**: [SuitCorePermCommand.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitCorePermCommand.kt#L26-L283), [ZanzibarSnapshotCache.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/ZanzibarSnapshotCache.kt#L115-L127), [CorePlayerJoinListener.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/event/CorePlayerJoinListener.kt#L40-L44)
  - **원인/시나리오**: (1) `executeGrant`/`executeRevoke`는 `subject.namespace == "user"`이고 UUID 파싱이 성공할 때만 `targetRank`를 조회하며 `user:*`나 유저셋(`server:global#staff_owner`)은 `targetRank = 0`으로 취급합니다. `staff_admin`(`actorRank=2`)이 `/ops perm grant server:global banned user:* 0 ...` 또는 `.../staff_owner`를 실행해 `staff_owner` 포함 전원을 차단할 수 있고(`CorePlayerJoinListener`에 `staff_owner` 면제 없음), `user:*`에 스태프/의회 역할을 부여할 수 있습니다. (2) `command:suit.ops.perm#execute`만 가진 저랭크(`0/1`) 보유자도 `canMutateTuple`이 비-`suit.ops` 커맨드 및 임의 네임스페이스에서 `return true`로 떨어져 권한을 자의 부여할 수 있습니다.
  - **Ponytail 최소 수정**: `server:global`·`mothership:main` 변이는 `subject.namespace == "user" && subject.relation == null` 단일 UUID만 허용(`user:*`·유저셋 거부)하고, `canMutateTuple`을 명시적 allowlist(비-`suit.ops` 커맨드는 `actorRank >= 2`, 미등록 네임스페이스 거부)로 전환하며 `CorePlayerJoinListener`에도 `staff_owner` 면제를 추가합니다.

- **`[C1-02]` [HIGH] `OpsSanctionService.revokeSanction` 자기 제재 셀프 해제 & stale Zookie 검사**
  - **위치**: [OpsSanctionService.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsSanctionService.kt#L98-L263), [OpsModule.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsModule.kt#L59-L61), [SuitAuthzApi.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/SuitAuthzApi.kt#L23-L30)
  - **원인/시나리오**: `issueSanction`과 달리 `revokeSanction`에 `actorUuid == pre.targetUuid` 차단이 없고, `mothership:main#exiled`도 `judiciary`/`council_member`를 배제(`exclusion`)하지 않습니다. `CIVIC_SANCTIONS=COUNCIL`일 때 비운영자 `judiciary`/`council_member`가 운영자(`staff_admin`/`staff_owner`)가 부과한 `CIVIC` 제재(본인 포함)를 스스로 해제할 수 있으며, `canOperateTrack`·`rawStaffRank`도 DB 최신 Zookie 대신 20틱 지연 `snapshotCache`를 읽습니다.
  - **Ponytail 최소 수정**: `revokeSanction`에서 `actorUuid == pre.targetUuid` 거부(콘솔 제외), 원 발급자/스태프 랭크보다 낮은 비운영자 사법부의 해제 차단, 실행 전 `checkFresh` 기반 재인가를 수행합니다.

- **`[S2-01]` [HIGH] *(병합 `S5-01`)* 경매 낙찰된 `suit:exosuit_carrier`의 DB 소유권(`suits.owner_uuid`) 미이관**
  - **위치**: [`ExosuitAuctionInspector.inspect`](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitAuctionInspector.kt#L33-L44), [`ExosuitCrossModuleBridges`](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitCrossModuleBridges.kt#L43-L65), [AuctionService.kt](file:///home/antigravity/peurandel/suit/suit-economy/src/main/kotlin/prd/minecraft/suit/auction/AuctionService.kt#L502-L512), [SuitDockService.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitDockService.kt#L90)
  - **원인/시나리오**: `ExosuitAuctionInspector.inspect`가 `SUIT_CORE`에는 `"coreUuid"`를 기록하면서 `SUIT`(`suit:exosuit_carrier`) `specObj`에는 `"suitUuid"`를 누락했습니다(`AuctionHouseGui.kt:605`는 `"suitUuid"` 스킵 로직까지 구현됨). 낙찰 시 `AuctionOwnershipTransferPort.onItemSoldInConnection`이 `specObj.get("suitUuid") ?: return`으로 조기 종료되어 `suits.owner_uuid` 갱신과 `suit_events` 기록이 모두 누락되고, 구매자는 `/suit dock`(`SuitDockService.dockSuit`)을 거부당하며 `/suit info`·`/ops audit`도 계속 판매자 소유로 남습니다.
  - **Ponytail 최소 수정**: `ExosuitAuctionInspector.kt:34` `specObj`에 `addProperty("suitUuid", carrier.identity.suitUuid.toString())` 한 줄을 추가합니다.

- **`[S3-01]` [HIGH] `collapseShieldToBreached`의 `expectedEpoch` 검증 누락으로 유료 충전 덮어쓰기**
  - **위치**: [`ZoneShieldService.collapseShieldToBreached`](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZoneShieldService.kt#L419-L493), [ZoneShieldCombatEngine.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZoneShieldCombatEngine.kt#L436), [ZoneEnforcementController.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/world/ZoneEnforcementController.kt#L338)
  - **원인/시나리오**: 실드가 에폭 `E`에서 `0 HP`로 붕괴되어 비동기 `collapseShieldToBreached`가 IO 큐에 들어간 직후, 방어자가 DB 락 선점 전에 `rechargeShieldBattery`로 코인을 지불해 `shield_hp = 5000, shield_epoch = E+1`로 복구해도 `collapseShieldToBreached`는 `shield_epoch`를 비교하지 않고 `BREACHED`·`0 HP`·30초 락아웃으로 덮어씁니다.
  - **Ponytail 최소 수정**: `ShieldImpactResult`에 `shieldEpoch: Long`을 포함해 `collapseShieldToBreached(..., expectedEpoch: Long? = null)`로 전달하고 락 내부에서 `expectedEpoch != null && schedule.shieldEpoch != expectedEpoch` 시 즉시 중단합니다.

- **`[S3-02]` [HIGH] 안전구역(`SAFE_HARBOR`) 무적 공격자의 인접 실드 소모 우회 경로 4종 잔존**
  - **위치**: [`ZonePolicyEvaluator`](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L302-L315), [ZonePolicyEvaluator.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L547-L568), [ZonePolicyEvaluator.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L863-L884), [ZoneBoundaryGuard.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/world/ZoneBoundaryGuard.kt#L576-L667), [ZoneEnforcementController.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/world/ZoneEnforcementController.kt#L759-L782)
  - **원인/시나리오**: `#11` 패치 이후에도 (1) `PROJECTILE_ENTRY`가 `fromPrimary` 외부 사격 금지보다 `toPrimary` `"shield_absorbed"`를 먼저 반환하고, (2) `maybeApplyProjectileShieldImpact`가 `isOriginInProtectedSafezone`을 검사하지 않으며(차원 다를 때 `target.x + 1_000_000.0` 전달), (3) `evaluateEntityDamage`의 `isVictimNonHostile` 분기와 (4) `evaluateBlockBreak`/`evaluateExplosionBoundary`/`ALLOW_DAMAGE` 폭발 분기가 발원지 안전구역 검사를 누락해 안전구역 내부 무적 상태에서 외부 실드를 고갈시킬 수 있습니다.
  - **Ponytail 최소 수정**: `PROJECTILE_ENTRY`는 `fromPrimary` 거부를 먼저 평가하고, 나머지 실드 차감 경로(`maybeApplyProjectileShieldImpact`는 정확한 `fromDim` 전달) 모두 `!isOriginInProtectedSafezone(...)`로 게이트합니다.

- **`[S3-03]` [HIGH] `WindCharge`(`TRIGGER_BLOCK`) 야생 경계 폭발을 통한 실드 HP 대량 차감**
  - **위치**: [`ZoneBoundaryGuard`](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/world/ZoneBoundaryGuard.kt#L214-L354), [ZoneExplosionMixin.java](file:///home/antigravity/peurandel/suit/suit-zone/src/main/java/prd/minecraft/suit/zone/mixin/ZoneExplosionMixin.java)
  - **원인/시나리오**: MC `26.3` `javap` 검증 결과 `WindCharge.explode()`는 블록을 부수지 않고 엔티티 피해도 주지 않는 `BlockInteraction.TRIGGER_BLOCK`(`radius = 1.2f`) 폭발을 생성하지만 `ServerExplosion.explode()`는 여전히 `hurtEntities()`와 `interactWithBlocks()`를 호출합니다. 실드 경계 `<= 1.2m` 밖 야생 블록에 던지면 `ZoneProjectileMixin`을 통과한 뒤 `allowExplosionBlock`이 `1.2 * 12.0 * 2.5 = 36` 실드 HP를 매발 차감해 `AUD-17` 가드를 우회합니다.
  - **Ponytail 최소 수정**: `filterExplosionEntities`/`filterExplosionBlocks`에서 `explosion.blockInteraction != Explosion.BlockInteraction.TRIGGER_BLOCK` 플래그를 전달해 트리거 넉백 필터링만 수행하고 `handleShieldImpact`는 건너뜁니다.

- **`[S3-04]` [HIGH] `CombatWorldRuntime.classifyBlockMaterial` 침수(waterlogged) 고체 블록 관통**
  - **위치**: [`CombatWorldRuntime.classifyBlockMaterial`](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatWorldRuntime.kt#L957-L975)
  - **원인/시나리오**: `state.fluidState.is(FluidTags.WATER)`를 `state.getCollisionShape(level, pos).isEmpty`보다 먼저 검사해, 침수된 석재 계단·담장·철 다락문·반블록·구리 격자 등 모든 고체 엄폐물이 `MaterialClass.WATER`(`penetrationCost = 0.0`, `damageRetention = 1.0`)로 판정되어 실탄·히트스캔·랙 보상 차폐·HE 폭풍이 벽을 그대로 투과합니다.
  - **Ponytail 최소 수정**: `if (state.getCollisionShape(level, pos).isEmpty)` 분기를 최상단으로 올려 빈 충돌 박스일 때만 `WATER`/`AIR`를 반환합니다.

- **`[S4-01]` [HIGH] `OrbitalEnforcementRuntime` 2단계 궤도 응징 틱 회피 및 모선 워프 면역**
  - **위치**: [`OrbitalEnforcementRuntime`](file:///home/antigravity/peurandel/suit/suit-planets/src/main/kotlin/prd/minecraft/suit/planets/OrbitalEnforcementRuntime.kt#L52-L178), [ZoneEnforcementTicker.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/world/ZoneEnforcementTicker.kt#L177)
  - **원인/시나리오**: (1) `STAGE2_ORBITAL_WEAPON` 타격이 상태가 전이된 그 단일 1초 틱의 `transitioned` 목록에만 실행되므로, 그 1초 틱에만 잠깐 로그아웃하거나 차원을 이동하면 세션이 `STAGE2_ORBITAL_WEAPON`으로 남은 채 만료 시점까지 타격이 영구 스킵됩니다. (2) `dispatchHighSecInterception`이 `sessions.containsKey(targetUuid)`만으로 `true`를 반환해, 외부 행성 세션(18s) 중 모선(`minecraft:overworld`)으로 워프하면 `ZoneEnforcementTicker`는 스킵하고 `tickServerPulse`는 `overworld`를 무시해 최대 ~36초 무적 면역이 발생합니다.
  - **Ponytail 최소 수정**: `s.stage == STAGE2_ORBITAL_WEAPON`이고 대상이 해당 `dimensionId`에 접속해 있으면 즉시 집행 후 세션을 제거하고, `dispatchHighSecInterception`은 `dimensionId` 변경이나 더 빠른 개시 시 새 세션으로 교체합니다.

- **`[S4-02]` [HIGH] `MothershipService.bindMothershipVessel` 역순 락 DAG (`40P01` AB-BA 교착) & 스왑 레이스**
  - **위치**: [`MothershipService`](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipService.kt#L371-L1056)
  - **원인/시나리오**: (1) `bindMothershipVessel`은 `vessels`를 `FOR UPDATE` 없이 읽고 `mothership_state FOR UPDATE`를 먼저 잡은 뒤 `UPDATE mothership_state SET mothership_vessel_uuid = ?`의 FK 검사로 `vessels`에 `FOR KEY SHARE`를 획득합니다. 반면 이동/집행 경로는 `vessels FOR UPDATE` → `mothership_state FOR UPDATE` 순서라 AB-BA `40P01` 데드락이 발생하며 `DECOMMISSIONED` 함선 바인딩도 차단하지 않습니다. (2) 이동/집행 경로가 `readOnlyJdbc`로 선박 UUID를 사전 조회하므로 동시 바인딩 교체 시 구 선박 락 후 `executeWarpInConnection` 내부에서 새 선박을 역순 잠금합니다.
  - **Ponytail 최소 수정**: `bindMothershipVessel`은 먼저 `vessels FOR UPDATE`(및 `!DECOMMISSIONED` 검증) 후 `mothership_state`를 갱신하고, 이동/집행 경로는 락 직후 `state.mothershipVesselUuid != vid` 불일치 시 롤백 후 현재 UUID로 1회 재시도합니다.

- **`[S4-03]` [HIGH] `openStatutoryAmnestyDeal` 멱등키 `23505` 크래시 & `material_quota_json` 시드 사문화**
  - **위치**: [`SecurityStandingService.openStatutoryAmnestyDeal`](file:///home/antigravity/peurandel/suit/suit-planets/src/main/kotlin/prd/minecraft/suit/planets/SecurityStandingService.kt#L849-L1076), [V1__create_planets_security_and_cataclysm_tables.sql](file:///home/antigravity/peurandel/suit/suit-planets/src/main/resources/db/migration/planets/V1__create_planets_security_and_cataclysm_tables.sql#L45-L144)
  - **원인/시나리오**: `uq_security_amnesty_idempotency` 유니크 인덱스가 존재함에도 `openStatutoryAmnestyDeal`은 `(user_uuid, idempotency_key)` 사전 조회나 `23505` 재조회 없이 `INSERT`하여 중복/재시도 요청 시 SQL 예외로 크래시합니다. 또한 `V1` 시드가 `{"repair_kits": 32/256}` `material_quota_json`을 채우지만 `payAmnestyIndemnity`·`completeAmnestyProbation` 어디에서도 검사/수납하지 않습니다.
  - **Ponytail 최소 수정**: `payFineRecovery`와 동일하게 멱등키 선조회 + `isPostgresUniqueViolation` 리플레이 처리를 추가하고, 물자 공납 미구현 시 시드 `material_quota_json`을 `'{}'`로 정리하거나 실물 납품 검증을 연결합니다.

- **`[S6-01]` [HIGH] `PlayerSettingsStore` 로드 레이스로 `/settings` 토글 롤백 & 퇴장 시 활성 `Mutex` 제거**
  - **위치**: [`PlayerSettingsStore`](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitCommandSystem.kt#L46-L162), [CorePlayerJoinListener.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/event/CorePlayerJoinListener.kt#L46-L76)
  - **원인/시나리오**: `loadFromDatabase`가 서버 스레드가 아닌 `Dispatchers.IO`에서 `versionBefore`를 읽기 때문에, 접속 직후 `/settings recoil off`가 먼저 `versions`를 `1`로 올린 뒤 IO 로드가 `versionBefore = 1 == 1`로 통과해 메모리 `byPlayer[uuid]`를 `true`로 되돌리고, `saveToDatabaseAsync`가 `byPlayer[uuid]`를 다시 읽어 DB까지 원상 복구할 수 있습니다. 또한 `onPlayerQuit`의 `saveLocks.remove(playerUuid)`가 저장 중인 `Mutex`를 제거해 재접속 시 상호배제가 깨집니다.
  - **Ponytail 최소 수정**: `onPlayerJoin` 시점에 `expectedVersion`을 캡처(또는 `sameEpoch` 시 `putIfAbsent`)하고 `saveToDatabaseAsync`는 스냅샷 인자/버전을 직접 기록하며 `onPlayerQuit`에서 비행 중 `saveLocks` 제거를 중단합니다.

- **`[S6-02]` [HIGH] `.agent/testing.md` 의무 동시성 테스트·5도메인 수령 검증·`fastUnitTest` 제외 누락**
  - **위치**: [StarterSupplyAndOnboardingTest.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/test/kotlin/prd/minecraft/suit/mothership/StarterSupplyAndOnboardingTest.kt#L149-L235), [QuestContractPostgresConcurrencyIntegrationTest.kt](file:///home/antigravity/peurandel/suit/suit-news-quest/src/test/kotlin/prd/minecraft/suit/newsquest/QuestContractPostgresConcurrencyIntegrationTest.kt#L715-L770), [UnifiedClaimIntegrationTest.kt](file:///home/antigravity/peurandel/suit/suit-integration-tests/src/test/kotlin/prd/minecraft/suit/UnifiedClaimIntegrationTest.kt#L64-L248), [AuctionCoordinatorAndGuiTest.kt](file:///home/antigravity/peurandel/suit/suit-economy/src/test/kotlin/prd/minecraft/suit/auction/AuctionCoordinatorAndGuiTest.kt), [build.gradle.kts](file:///home/antigravity/peurandel/suit/build.gradle.kts#L119-L133)
  - **원인/시나리오**: `mothership_starter_deliveries`(`users.balance`·`mothership_treasury`)와 `quest_delivery_refunds`(3단계 인출)가 순차 코루틴 테스트만 보유해 `.agent/testing.md` 의무 동시성 트리거를 충족하지 못합니다. 또한 `UnifiedClaimIntegrationTest`는 5번째 포트(`"quest-refund"`)와 `triggerClaim`/`triggerSequentially`가 빠진 채 `build.gradle.kts` `fastUnitTest` 제외 목록에서 누락(`AuctionCoordinatorAndGuiTest` 포함)되어 실제로 DB 통합 테스트가 `fastUnitTest` 안에서 실행되었습니다.
  - **Ponytail 최소 수정**: 두 스위트에 N-way 배리어 동시성 테스트를 추가하고, `UnifiedClaimIntegrationTest`에 `NewsQuestModuleBootstrap` 및 실제 claim 호출을 추가하며, `build.gradle.kts` `fastUnitTest` excludes에 두 클래스를 등록합니다.

---

## 3. Should-Fix (`MEDIUM` `20`건 · `LOW` `10`건)

### 3.1 MEDIUM (`20`건)

| ID | 모듈 / 파일 | 문제 및 트리거 | `INV-*` | Ponytail 최소 수정 |
|---|---|---|---|---|
| `C1-03` | `:suit-core` [SuitAuthzApi.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/SuitAuthzApi.kt#L145-L245) · [ZanzibarSnapshotCache.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/ZanzibarSnapshotCache.kt#L236-L313) | 미커밋 `READ COMMITTED` TX가 `zookie=N` 할당 후 `N+1`보다 늦게 커밋되면 `checkFresh(N)`이 `cur.zookie=N+1`·`!isDirty()`를 보고 `N` 누락 스냅샷 반환 | `INV-AUTHZ-002` | `writeTuplesInConnection`에 트랜잭션 직렬화 권고 락(`pg_advisory_xact_lock`) 또는 `xmin` 상한 적용 |
| `C1-04` | `:suit-ops` [OpsEventSchedulerService.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsEventSchedulerService.kt#L395-L490) | `ACTIVE` 전이 직후 `activateEventCampaigns`가 TX 밖에서 예외 로그만 남기고 실패 시 `SETTLING`과 달리 재시도 스윕 부재 | `INV-EVT-001` | `ACTIVE` 이벤트 중 미활성 Phase-1 계약 재시도 스윕 추가 |
| `C1-05` | `:suit-discord` [DiscordOutboxWorker.kt](file:///home/antigravity/peurandel/suit/suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordOutboxWorker.kt#L68-L174) | `drainBatch`가 최대 10건 순차 블로킹 HTTP(건당 최대 25s) 전에 `now`를 1회 고정해 `429 Retry-After` 및 백오프가 과거로 왜곡 | `INV-DSC-001` | 루프 내부 각 행 처리 후 `nowProvider()`(`Instant::now`) 재샘플링 |
| `C1-06` | `:suit-ops` [OpsModels.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsModels.kt#L21-L24) · [OpsSanctionService.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsSanctionService.kt#L41-L173) | `CARGO_FREEZE`, `CARGO_QUOTA_REDUCE`, `CARGO_CONFISCATE`, `CIVIC_FINE`이 DB 저장만 되고 전 모듈에서 미집행(Silent No-Op) | `INV-OPS-001` | 집행 포트 연결 전까지 발급 경로에서 fail-closed 거부 |
| `S2-02` | `:suit-news-quest` [QuestCommand.kt](file:///home/antigravity/peurandel/suit/suit-news-quest/src/main/kotlin/prd/minecraft/suit/newsquest/QuestCommand.kt#L559-L750) · [QuestContractService.kt](file:///home/antigravity/peurandel/suit/suit-news-quest/src/main/kotlin/prd/minecraft/suit/newsquest/QuestContractService.kt#L204-L322) | `/quest deliver` 아이템 선차감 후 비멱등 `recordProgressAndSettle` 호출 + `CancellationException`/미탐침 예외 시 무조건 환불(복사 위험·종료 시 `ioScope` 무효) | `INV-CONS-001`, `INV-QST-001` | TX 멱등키 + 커밋/롤백/미확인 3분기(`C-04`) 도입, 종료 취소 시 자동 환불 보류 |
| `S3-05` | `:suit-combat` [CombatResolutionPipeline.kt](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatResolutionPipeline.kt#L613-L700) | *(HIGH→하향)* `findFineZoneEntryT` 16-스텝 샘플링이 `CylinderY`/`Polygon2D` 얇은 현(장거리 `8~10m`)을 놓침 (내부 표적은 Step 3/4가 막으나 후방 관통·HE 신관 영향) | `INV-CMB-005` | 해석적 레이-원통 / 레이-다각형 교점 `t` 계산으로 교체 |
| `S3-06` | `:suit-combat` [CombatWorldRuntime.kt](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatWorldRuntime.kt#L563-L586) · [WeaponStateMachine.kt](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/WeaponStateMachine.kt#L530-L637) | 차징 무기 실패(`attemptPlayerShot == false`) 후 `cancelCharge()` 미호출로 구 타임스탬프가 남아 0ms 100% 풀차지 뱅킹 가능 | `INV-CMB-004` | 실패 반환 시 `sm.cancelCharge()` 및 `chargeFiredInPull = true` 강제 |
| `S3-07` | `:suit-combat` [CombatWorldRuntime.kt](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatWorldRuntime.kt#L587-L600) · [WeaponStateMachine.kt](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/WeaponStateMachine.kt#L78-L115) | 재장전/과열/안전구역 중 우클릭 유지 시 `refundSubTickOffsets`로 최대 `4*intervalMs` 누적 → 해제 순간 틱당 4발 일제 발사 | `INV-CMB-007` | 실패 시 `resetAccumulator(key)` 호출 및 잠금 상태 동안 `consumeSubTickOffsets` 스킵 |
| `S3-08` | `:suit-combat` [CombatWorldRuntime.kt](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatWorldRuntime.kt#L977-L1035) · [VirtualProjectileEngine.kt](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/VirtualProjectileEngine.kt#L41-L52) | SF 총기/슈트 레일건 `TargetEntity`에 `trespassZoneId` 미전달로 길드 방어자가 `MARK_TRESPASSER` 침입자 타격 불가 | `INV-ZONE-001`, `INV-CMB-001` | `TargetEntity.trespassZoneId` 추가 및 `evaluateEntityDamage` 전달 |
| `S3-09` | `:suit-zone` [ZoneEnforcementController.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/world/ZoneEnforcementController.kt#L671-L723) | `UseItemCallback` `ClipContext.Fluid.SOURCE_ONLY` 고정으로 채워진 양동이(`Fluid.NONE`)·보트(`Fluid.ANY`)·수련잎 오프셋 경계 우회 | `INV-ZONE-001` | 아이템 타입별 `Fluid.NONE`/`ANY`/`SOURCE_ONLY` 분기 및 양쪽 좌표 검사 |
| `S4-04` | `:suit-mothership` [MothershipService.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipService.kt#L1016-L1094) · [MothershipCommand.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipCommand.kt#L226) | `MOVE_MOTHERSHIP` 안건 `targetPlanetKey` 소문자 정규화 누락(대문자 키 저장으로 불일치) 및 `decreePort != null` 시 미등록 행성 차원 폴백 | `INV-MSH-002`, `INV-SEC-001` | `.lowercase()` 정규화 + `target?.planetKey` 저장 및 `decreePort != null` 시 `target == null` 거부 |
| `S4-06` | `:suit-planets` [PlanetsModule.kt](file:///home/antigravity/peurandel/suit/suit-planets/src/main/kotlin/prd/minecraft/suit/planets/PlanetsModule.kt#L533-L548) · [PlanetsCommand.kt](file:///home/antigravity/peurandel/suit/suit-planets/src/main/kotlin/prd/minecraft/suit/planets/PlanetsCommand.kt#L221-L235) · [CataclysmService.kt](file:///home/antigravity/peurandel/suit/suit-planets/src/main/kotlin/prd/minecraft/suit/planets/CataclysmService.kt#L173-L184) | TAB/`/planet info`가 `isMothershipInterior` 미전달(타차원 정박 시 오표시), 선에스크로-후연구 완료 시 `ELIGIBLE` 미전이 | `INV-SEC-001`, `INV-SEC-004` | `ZoneRuntime.policyEvaluator`로 모선 내부 판별 전달 + 상태 조회/명령/리스너에서 `evaluateAndAdvanceEligibility` 호출 |
| `S4-08` | `:suit-mothership`·`:suit-planets` [MothershipService.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipService.kt#L107-L157) · [MothershipCommand.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipCommand.kt#L858-L869) · [PlanetsModule.kt](file:///home/antigravity/peurandel/suit/suit-planets/src/main/kotlin/prd/minecraft/suit/planets/PlanetsModule.kt#L130-L138) | `proposeCmd` 추방자(`exiled`) 미차단, `planets.law.*` 파라미터 사전 존재/범위 검증 누락, `roleTtlSeconds` 상한 부재(`Duration` 오버플로) | `INV-MSH-001`, `INV-MSH-002` | `proposeCmd` 추방자 차단, `createTypedProposal` 내 `planets.law.*` 키·범위 검증, `roleTtlSeconds` 상한 설정 |
| `S5-02` | `:suit-exosuit` [SuitArmoryGui.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/gui/SuitArmoryGui.kt#L86-L807) · [ArmoryBlueprintGui.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/gui/ArmoryBlueprintGui.kt#L52-L533) · [ArmorySoftwareGui.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/gui/ArmorySoftwareGui.kt#L30-L36) | 타인의 `ArmoryStation`을 연 관리자/약탈자가 소프트웨어/청사진 서브 GUI 진입 후 닫으면 `originalWorkspaceOwnerUuid`가 `null`이 되어 원소유자 영구 잠금 | `INV-IDN-001`, `INV-PART-CONSERVATION` | 두 서브 GUI 및 `reopenMain`/`reopenBlueprintGui` 전반에 `originalWorkspaceOwnerUuid` 전달 |
| `S5-04` | `:suit-exosuit` [SuitCommand.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/command/SuitCommand.kt#L147-L873) · [SuitArmorySubcommand.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/command/SuitArmorySubcommand.kt#L426-L431) · [StarterCoreTerminalBlock.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/StarterCoreTerminalBlock.kt#L326-L333) | `GATE_ARMORY_COMMIT` 트립 시 `/suit claim`이 예외를 삼키고 `"수령 완료: 0기, 0개"` 허위 출력, 구매/터미널 에러 메시지 은폐 | `INV-OPS-001` | `IllegalStateException` 별도 catch로 루프 중단·락 해제·`ex.message` 직접 안내 |
| `S5-05` | `:suit-exosuit`·`:suit-mothership` [ExosuitCrossModuleBridges.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitCrossModuleBridges.kt#L142-L149) · [ExosuitAuctionInspector.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitAuctionInspector.kt#L51-L64) | `SuitLoadoutBlueprintPayload`가 `§`/제어문자를 거부하는데 전시장 `title`/슈트 `displayName` 미정제로 가져오기 실패 및 `suitLoadoutCode=null` 누락 | `ADR-022`, `ADR-027` | 양쪽 모두 `§`/제어문자 제거 후 폴백 이름 사용 |
| `S5-06` | `:suit-exosuit` [SuitWeaponController.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L1105-L1381) | `BEHAVIOR_UTILITY_REPAIR_BEAM`이 관전자 제외(`!isSpectator`) 및 벽 차폐(`ClipContext.Block.COLLIDER`) 미검사로 10m 벽 너머 수리·공범 판정 | `INV-THR-002` | `friendCandidates`에 `!other.isSpectator` 및 블록 `clip` 검사 추가 |
| `S6-03` | `:suit-ops` [OpsSanctionService.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsSanctionService.kt#L149-L269) · [SuitEconomyApi.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/economy/SuitEconomyApi.kt#L52-L71) | *(HIGH→하향)* `ensureUserRow` 삽입 루프가 Java signed `UUID.compareTo()`로 정렬해 동시 신규 유저 INSERT 시 XID 대기 교착 여지 (`lockUsersCanonical`은 SQL unsigned) | `INV-MOD-003`, `INV-CNC-002` | `SuitEconomyApi.ensureUsersCanonical` 공용화 후 `OpsSanctionService`에서 호출 |
| `S6-04` | `:suit-exosuit` [StarterCoreTerminalBlock.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/StarterCoreTerminalBlock.kt#L244-L337) · [ArmoryCommitCoordinator.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L208-L311) | `executeClaim` `finally`가 비동기 서버 스레드 지급 완료 전에 `inFlightClaims`를 제거해 `remainingGrants >= 2` 연타 시 중복 시도 | `INV-THR-002`, `INV-CNC-003` | `onComplete` 콜백 및 미예약/예외 경로에서만 `inFlightClaims.remove` 수행 |
| `S6-10` | 문서·CI·런북·주석 전반 | `README.md`, `.agent/architecture.md`, `AGENTS.md`, `STRUCTURE.md`, `ops/DR_RUNBOOK.md`, `ci.yml` 등 수치·테이블명·도메인 수 드리프트 (4.7절 표 참조) | `SSOT` | 단일 Batch 3 문서 동기화 패치로 일괄 정렬 |

### 3.2 LOW (`10`건)

- **`[C1-07]`**: [SuitConfigCommand.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitConfigCommand.kt#L190-L239)가 `planets.orbital_security_enabled` 안내를 없는 `/ops planets security`로 리디렉션(`/ops security`가 실제 경로) + `:237-239` 도달 불가 데드 분기.
- **`[C1-08]`**: [OpsModule.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsModule.kt#L247-L255) vanish에 `PlayerBlockBreakEvents.BEFORE` 미연결; [OpsCommand.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsCommand.kt#L979-L1224) 포트 미존재 시 침묵 `return 0` 및 콘솔 이벤트 생성 시 `UUID(0,0)` `users` 행 삽입; [DiscordModule.kt](file:///home/antigravity/peurandel/suit/suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordModule.kt#L375-L442) 봇 토큰 미설정 시에도 `discord_outbox` 적체.
- **`[S2-03]`** *(하향)*: [NbtStorageBlock.kt](file:///home/antigravity/peurandel/suit/suit-storage/src/main/kotlin/prd/minecraft/suit/storage/NbtStorageBlock.kt#L606-L625) 크리에이티브 모드 만석 인출 시 `Inventory.add`가 `count=0, true`를 반환해 초과분 증발(서바이벌 무관 → `InventoryDelivery.insertUpTo`로 일원화 권장).
- **`[S3-10]`** *(하향)*: [ZoneEnforcementController.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/world/ZoneEnforcementController.kt#L503-L620) `ENDER_CHEST`/비컨테이너 시 `withdrawOnlySessions` 즉시 미초기화(2틱 `ZoneEnforcementTicker`가 정리해 `0~1틱` 창만 존재).
- **`[S4-05]`** *(하향)*: [PlanetSecuritySnapshotCache.kt](file:///home/antigravity/peurandel/suit/suit-planets/src/main/kotlin/prd/minecraft/suit/planets/PlanetSecuritySnapshotCache.kt#L81-L234) `reset()` 비단조 리셋(현재 종료 시에만 호출) 및 미사용 `'REPAIRED'` 노드 조회 누락.
- **`[S4-07]`** *(하향, 부분 기각)*: [MothershipSuitShowroomRuntime.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipSuitShowroomRuntime.kt#L139-L337) `onServerStopping`이 미로드 청크의 `suit:showroom_booth` 아머스탠드를 남김(`ENTITY_LOAD` 정리 권장; `/kill @e` 네더라이트 드롭 주장은 MC `26.3` 바이트코드로 반증 기각).
- **`[S4-09]`** *(하향)*: [MothershipCommand.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipCommand.kt#L1193-L1199) `/hub` GUI에 `보안 사무소` 항목이 `/security status`와 `(/security)` 2개 힌트로 중복 표시(실운영에서 `treasuryPort`는 항상 바인딩됨).
- **`[S5-03]`** *(하향)*: [ArmorSlotCipherMixin.java](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/java/prd/minecraft/suit/exosuit/mixin/ArmorSlotCipherMixin.java#L52-L59) Shift-Click(`QUICK_MOVE`) 가슴갑옷 탈착 시 복제 스택의 `authorized_wearer_uuid` 메타데이터 미제거(모든 착용/틱 경로가 라이브 키를 검사해 보안 우회는 불가).
- **`[S6-05]`** *(하향)*: [core V3](file:///home/antigravity/peurandel/suit/suit-core/src/main/resources/db/migration/core/V3__governance_modes_and_player_settings.sql#L19-L40)가 타 모듈 `system_parameters` 시드(`V3 rollback`으로 가역 검증됨).
- **`[S6-06]`** *(하향)*: [OpsCommand.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsCommand.kt#L141-L613) 대시보드 7슬롯 캡(현재 정확히 7개 게이트라 누락 없음) 및 `/ops stale resolve <domain>` 탭 완성 부재.

---

## 4. 아키텍처 전역 진단 (`ARCH`)

### 4.1 15모듈 DAG · `implementation` 경계 · `:suit-core` SPI 표면 (`[S6-07]`)
- **패키징 건강도 (우수)**: 프로덕션 `15` JAR, `fabric.mod.json` 내부 버전 고정(`=${version}`), `implementation(project(...))` 격리, `0 split packages`, `:suit-core` JiJ `10`개(`verifyCoreJarInJar`), `build` 태스크의 `verifyModuleJars`·`verifyMixinConventions`·`runGameTest` 배선이 모두 정상입니다.
- **SPI 집중 리스크 (`ARCH`)**: `:suit-core`의 [AuctionAndOpsSpi.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/AuctionAndOpsSpi.kt#L1-L176) 단일 파일이 `6`개 모듈에 걸친 `9`개 포트를 혼합하고 있습니다. 이번에 적발된 `[S2-01]`(`"suitUuid"` 비타입 JSON 계약), `[C1-06]`(미연결 `SanctionType`), `[S6-02]`(`UnifiedClaimPort` 5번째 도메인 테스트 누락), `[S4-06]`(`isMothershipInterior` 누락) 모두 **교차 모듈 SPI의 계약 테스트 부재**에서 비롯되었습니다. 새 포트 추가 시 도메인별 파일 분리 및 SPI 계약 통합 테스트 1건씩 동반을 권장합니다.

### 4.2 전역 락 DAG · `SuitTransaction` · R/W 벌크헤드 (`[S6-08]`)
- **핵심 교정 (`#11` → `#16`)**: `AuctionService`, `GuildShipService`, `QuestCampaignService`, `DynamicParameterRegistry`, `SecurityStandingService`, `BazaarOrderMatchingService`는 `users (FOR NO KEY UPDATE) → mothership_treasury → guilds → zones → 도메인 하위 테이블` DAG를 준수합니다. 단, **`MothershipService.bindMothershipVessel` (`[S4-02]`)** 은 `mothership_state FOR UPDATE` → FK `FOR KEY SHARE (vessels)` 역순 락을 잡아 실제 `40P01` AB-BA 교착이 존재합니다.
- **경미 락 순서 정비**: `[S6-03]`(`OpsSanctionService` signed `UUID.compareTo()` `ensureUserRow` 루프)과 `[S6-08]`([SuitArmoryService.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitArmoryService.kt#L274-L292) `suit_cores FOR UPDATE` 이후 `ensureUserRow` 호출)을 `SuitEconomyApi` 공용 정식 헬퍼로 정규화하면 전역 DAG가 완전 일관화됩니다.
- **C-04 프로브 규율 불균형**: `Bazaar`·`Auction`·`Armory`는 정교한 3분기(`C-04`) 복구를 갖추었으나, 최신 추가된 `/quest deliver`(`[S2-02]`)와 `openStatutoryAmnestyDeal`(`[S4-03]`)에서는 멱등키/커밋 프로브 패턴이 누락되었습니다.

### 4.3 Mixin 33종 & MC `27.x` 업그레이드 표면
- **표면 상태 (양호)**: `18 Java + 15 legacy Kotlin`, `@Redirect 0`, `@Overwrite 0`, 리플렉션(`setAccessible`/`isAccessible`) `0`, `48` 타깃 메서드 바이트코드 해시 추적 완료.
- **패킷/Mixin 상호작용**: `ServerGamePacketListenerCombatMixin`(priority `1000`)이 `CombatWeaponInputMixin`(priority `1100`)을 선점하며 `isInCombatMode` 가드로 충돌 없이 협조합니다. 단, `ServerGamePacketListenerCombatMixin`이 전투 모드 차단 시 `CombatWeaponInputMixin`과 달리 `ackBlockChangesUpTo(sequence)`를 호출하지 않는 경미한 비대칭이 존재합니다. MC `27.x` 포팅 시 주 위험 표면은 `:suit-zone` `20`종(특히 `13` Kotlin Allowlist)과 `ServerGamePacketListenerImpl` 이중 훅입니다.

### 4.4 20 TPS 핫패스 · 스레드 · 세션 · GUI 경계
- **핫패스**: `ZoneSnapshotCache`, `SocialIffResolver`, `CombatDefinitionRegistry`, `PlanetSecuritySnapshotCache` 모두 `AtomicReference` 무잠금 스냅샷을 유지하고 `SuitFlightController`·`AabbBox` 연산도 할당을 잘 억제합니다.
- **반복 패턴 (비동기/화면 전환 수명주기 버그)**: `PlayerSettingsStore`(`[S6-01]`), `StarterCoreTerminalRuntime`(`[S6-04]`), `SuitArmoryGui` 서브 화면(`ArmoryBlueprintGui`·`ArmorySoftwareGui` `[S5-02]`), `OrbitalEnforcementRuntime` 틱 상태 머신(`[S4-01]`)에서 **비동기 콜백 완료 전 락/상태를 해제하거나 멀티스크린 전환 시 세션 소유자 메타데이터를 흘리는 패턴**이 반복되었습니다.

### 4.5 대형 파일(God-File) 평가 (Ponytail 기준)

상위 10개 대형 파일(`1,267 ~ 1,607` LOC) 중 **응집된 단일 엔진은 그대로 유지**하고, 버그를 실제로 유발하는 다도메인/다화면 결합 파일만 수정 시점에 분리하는 것을 권장합니다:

| 구분 | 대상 파일 (LOC) | Ponytail 판단 |
|---|---|---|
| **유지 (건드리지 않음)** | [SuitWeaponController.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt) (`1,600L`), [SuitArmoryService.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitArmoryService.kt) (`1,495L`), [ZonePolicyEvaluator.kt](file:///home/antigravity/peurandel/suit/suit-zone/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt) (`1,402L`), [SecurityStandingService.kt](file:///home/antigravity/peurandel/suit/suit-planets/src/main/kotlin/prd/minecraft/suit/planets/SecurityStandingService.kt) (`1,304L`), [CombatWorldRuntime.kt](file:///home/antigravity/peurandel/suit/suit-combat/src/main/kotlin/prd/minecraft/suit/combat/CombatWorldRuntime.kt) (`1,267L`), 커맨드 디스패치 표 (`MothershipCommand` `1,493L`, `ZoneCommand` `1,373L`, `OpsCommand` `1,348L`) | 단일 도메인 파이프라인 또는 선언형 Brigadier 트리이므로 강제 분할 시 보일러플레이트만 증가 |
| **수정 시 점진 분리 권장** | [MothershipService.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipService.kt) (`1,607L`), [SuitArmoryGui.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/gui/SuitArmoryGui.kt) (`1,393L`), [AuctionAndOpsSpi.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/AuctionAndOpsSpi.kt) (`176L`) | `MothershipService`는 의회·거버넌스·조선소·모선 바인딩(`S4-02`, `S4-04`, `S4-08`)이 혼재하고, `SuitArmoryGui`는 3화면 세션/소유권/렌더링이 얽혀 `[S5-02]`를 유발함 |

### 4.6 SQL 41+41 · 테스트 · Ops/DR · Studio 상태
- **SQL (`82`파일)**: 15개 도메인 `41 마이그레이션 + 41 롤백`이 `1:1` 대칭을 이루며 인덱스·`CHECK` 제약도 양호합니다.
- **테스트 격리**: `[S6-02]`(동시성 테스트 2종 + `fastUnitTest` excludes 누락) 외 `ci.yml`·`ops/docker-compose.prod.yml`·`backup-dual-store.sh`·`tools/suit-studio/server.py`(`13/13`) 모두 정상입니다.

### 4.7 문서-코드 드리프트 대조표 (`[S6-10]`)

| 대상 파일 | 현행 오기재 | 실제 코드 기준 (Verified) |
|---|---|---|
| [README.md](file:///home/antigravity/peurandel/suit/README.md) | `34+34 SQL`, `29 Mixins` (`14J+15K`), `65 INV-*`, `JUnit 401/401`, `fastUnitTest 196/196`, `GameTest 20/20`, `6` 차단기, `4` 정산 복구 도메인 | **`41+41 SQL`**, **`33 Mixins`** (`18J+15K`, `48` 타깃), **`75 INV-*`**, `466/466` (`98` 스위트), `fastUnitTest 231/231` (`50`), `GameTest 24/24`, **`7` 차단기**, **`7` 정산 복구 도메인** (`ADR-027`/`028`/채팅 기능 반영 누락) |
| [.agent/architecture.md](file:///home/antigravity/peurandel/suit/.agent/architecture.md) | `34+34 SQL`(`core V2`, `economy V2`, `mothership V4`, `news_quest V3`, `exosuit V5`), `core 1 Mixin` (`29`종), `6` 차단기, `4` 도메인, 미존재 `planets` 테이블명 기재 | **`41+41 SQL`**(`core V3`, `economy V4`, `mothership V6`, `news_quest V4`, `exosuit V6`), `core 5 Mixins` (`33`종), `7` 차단기, `7` 도메인; 실제 `planets V1` 테이블은 `security_statute_indemnity_tiers`, `security_outlaw_kill_cooldowns`, `security_guild_attack_incidents` |
| [AGENTS.md](file:///home/antigravity/peurandel/suit/AGENTS.md) | `65개 INV-* 불변조건` | **`75`개** (`invariants.md` 기준) |
| [STRUCTURE.md](file:///home/antigravity/peurandel/suit/STRUCTURE.md) | `:88` `16 Java + 15 legacy Kotlin`, `:118` `31종 Mixin` (`:25`/`:46`과 모순) | **`18 Java + 15 legacy Kotlin = 33 Mixins`** (`48` 타깃) |
| [DR_RUNBOOK.md](file:///home/antigravity/peurandel/suit/ops/DR_RUNBOOK.md) | `34+34 SQL`, `4대 도메인` 복구 | **`41+41 SQL`**, **`7`개 도메인**(`+auction_deliveries`, `mothership_starter_deliveries`, `quest_delivery_refunds`) |
| [.github/workflows/ci.yml](file:///home/antigravity/peurandel/suit/.github/workflows/ci.yml) | Step 제목 `(29-Mixin audit)` | 실제 감사는 **`33 Mixins`** |
| [dev-headless-server.sh](file:///home/antigravity/peurandel/suit/scripts/dev-headless-server.sh) · [SuitCommandSystem.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitCommandSystem.kt#L193) | `14 Suit modules` / `14 independent Fabric JAR modules` | **`15` 프로덕션 모듈** |
| [VanillaCommandManager.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/command/VanillaCommandManager.kt#L132) | 주석 `26 Default-Disabled Commands` | 실제 **`27`개** 기본 비활성 (`45` 관리 = `27` + `18`; `48` 보호) |
| [OpsStaleRecoveryService.kt](file:///home/antigravity/peurandel/suit/suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsStaleRecoveryService.kt#L17) · [StaleDeliveryMonitor.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/StaleDeliveryMonitor.kt#L65) · [AuctionAndOpsSpi.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/AuctionAndOpsSpi.kt#L25) | `4-domain` KDoc 표기 | 실제 **`7`개** `StaleDeliveryAuditor` · **`5`개** `UnifiedClaimPort` |

---

## 5. Ponytail Lean / 삭제·단순화 후보 (`LEAN`)

- **`[S6-09]` 미도달 전시장 바자 시세 SPI, 데드 `onVanillaWhisper`, 은퇴 `CoreCombatTagMixin` 메타데이터**:
  - [ExosuitCrossModuleBridges.kt](file:///home/antigravity/peurandel/suit/suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitCrossModuleBridges.kt#L171)의 `resolveReferencedBazaarItems`가 항상 `emptyList()`를 반환해, `AuctionAndOpsSpi.BazaarPartQuotePort`·[EconomyAnomalyAndAuditProviders.kt](file:///home/antigravity/peurandel/suit/suit-economy/src/main/kotlin/prd/minecraft/suit/economy/EconomyAnomalyAndAuditProviders.kt#L210-L239)(약 40줄 SQL)·[MothershipSuitShowroomRuntime.kt](file:///home/antigravity/peurandel/suit/suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipSuitShowroomRuntime.kt#L549-L702) 시세 렌더링이 런타임에 도달 불가합니다.
  - [ChatAuditLogService.kt](file:///home/antigravity/peurandel/suit/suit-core/src/main/kotlin/prd/minecraft/suit/core/chat/ChatAuditLogService.kt#L371-L386)의 `onVanillaWhisper`는 `MsgCommandMixin` `@WrapMethod` 전환 이후 호출자 `0`건입니다.
  - [mixin_manifest.py](file:///home/antigravity/peurandel/suit/scripts/mixin_manifest.py#L64)의 `MIXIN_METADATA["CoreCombatTagMixin"]`은 은퇴한 Mixin의 잔존 항목입니다.
- **`[S4-10]` 미사용 `GuildShipStatus.IN_DUEL` 및 import, 결투 `ACTIVE` 상태 확인**:
  - [GuildShipModels.kt](file:///home/antigravity/peurandel/suit/suit-guild-ships/src/main/kotlin/prd/minecraft/suit/guildships/GuildShipModels.kt#L8)의 `IN_DUEL`은 어디에도 쓰이지 않고, [ResearchModels.kt](file:///home/antigravity/peurandel/suit/suit-research/src/main/kotlin/prd/minecraft/suit/research/ResearchModels.kt#L5)는 미사용 `kotlin.math.floor` import를 포함합니다. (`proposeDuel`/`acceptDuel`은 `guild_ship_registry.status == 'ACTIVE'` 가드를 추가하거나 불필요 상태를 제거하는 편이 간결합니다.)

---

## 6. 반증·하향 및 중복 병합 이력 (Adversarial Verification Log)

Wave 2 적대적 검증에서 소스·바이트코드(`javap`)로 반증되거나 완화 요인이 확인된 항목입니다:

| 원 ID | 원 판정 → 최종 판정 | 반증 / 완화 / 병합 근거 |
|---|---|---|
| `S5-01` | HIGH → **MERGED (`S2-01`)** | `ExosuitAuctionInspector` `"suitUuid"` 누락으로 `[S2-01]`과 100% 동일 결함 |
| `S4-07` (Claim 2) | MEDIUM → **LOW (부분 기각)** | `/kill @e`·공허로 `suit:showroom_booth`가 네더라이트를 드롭한다는 주장은 MC `26.3` `ArmorStand.hurtServer` 바이트코드가 `kill() -> remove(KILLED)`를 직접 호출하고 `dropAllDeathLoot`를 거치지 않음이 확인되어 **기각** |
| `S3-05` | HIGH → **MEDIUM** | `CombatResolutionPipeline` Step 3/4가 `impact.hitPos`로 `evaluateEntityDamage`를 재호출해 실드 내부 방어자 직격은 방어됨(얇은 현 투과 및 HE 신관에만 영향) |
| `S6-03` | HIGH → **MEDIUM** | `SuitEconomyApi.lockUsersCanonical`의 실제 행 잠금은 PostgreSQL `ORDER BY uuid`(unsigned)로 안전; 선행 `ensureUserRow` 신규 행 삽입 루프만 Java signed 순서 |
| `S3-10` | MEDIUM → **LOW** | `ZoneEnforcementTicker`가 2틱(`100ms`)마다 `inventoryMenu` 복귀 시 세션을 정리해 `0~1틱` 경합 창만 존재 |
| `S5-03` | MEDIUM-HIGH → **LOW** | `QUICK_MOVE` 복제 스택에 `authorized_wearer_uuid`가 남으나, 모든 착용·틱 경로(`ArmorSlotCipherMixin`, `EquippableSwapMixin`, `SuitFlightController`)가 라이브 암호키를 직접 검사해 우회 불가 |
| `S2-03` | MEDIUM → **LOW** | `Inventory.add`의 `count=0, true` 증발은 `hasInfiniteMaterials()`(크리에이티브 모드) 전용이며 서바이벌은 정상 반환 |
| `S4-05` | MEDIUM → **LOW** | `PlanetSecuritySnapshotCache.reset()`은 종료 경로·테스트에서만 호출되며 현재 `'REPAIRED'` 상태를 쓰는 프로덕션 코드 없음 |
| `S4-09` | MEDIUM → **LOW** | 실서버에서 `MothershipSafezone`이 `LazyMothershipTreasuryPort`를 항상 바인딩해 `treasuryPort == null` 미발생 (`/hub` 중복 항목만 잔존) |
| `S6-05` | MEDIUM → **LOW** | `core V3 rollback` SQL이 비코어 시드를 깨끗이 제거(`41 UP->DOWN->RE-UP` 검증 완료)하며 미설치 모듈에서도 안전 |
| `S6-06` | MEDIUM → **LOW** | 현재 `OpsCircuitBreakerGate.ALL_GATES`가 정확히 `7`개이므로 당장 대시보드에서 누락되는 게이트 없음 |

---

## 7. 권장 수정 배치 계획 (Ponytail PR Roadmap)

모든 작업은 `develop` 최신 상태에서 별도 `fix/*` 브랜치를 분기하여 아래 3개 최소 PR 배치로 나누어 진행하는 것을 권장합니다:

1. **Batch 1 — `fix/audit-2026-12-15-critical-runtime` (0-마이그레이션 보안·동시성·전투/구역 Must-Fix)**:
   - **포함**: `C1-01`, `C1-02`, `S2-01`, `S3-01 ~ S3-09`, `S4-01`, `S4-02`, `S4-04`, `S4-08`, `S5-02`, `S5-04 ~ S5-06`, `S6-01`, `S6-03`, `S6-04`, `C1-03`, `C1-05`
   - **특징**: DB 스키마 변경 `0`건. 권한 상승·경매 소유권·실드/안전구역/전투 악용·AB-BA 교착·궤도 보안 회피·설정 레이스를 우선 차단하고, `SUIT_TEST_DB_*` PG16 환경에서 필수 동시성 회귀 테스트 및 `runGameTest` 검증.
2. **Batch 2 — `fix/audit-2026-12-15-ledger-and-tests` (멱등 원장·캠페인·동시성 테스트 보강)**:
   - **포함**: `S4-03` (`openStatutoryAmnestyDeal` 멱등 처리 & `material_quota_json` 처리 결정), `S2-02` (`/quest deliver` `C-04` 프로브/멱등키), `C1-04` (`ACTIVE` 캠페인 복구), `C1-06` (미구현 제재 타입 차단/연결), `S4-06` (`isMothershipInterior` & 대격변 재평가), `S6-02` (`StarterSupply`/`QuestRefund` 동시성 테스트 + 5도메인 `UnifiedClaimIntegrationTest` + `build.gradle.kts` `fastUnitTest` excludes 수정).
   - **특징**: 필요 시 최소 Flyway 마이그레이션(+롤백 SQL) 포함.
3. **Batch 3 — `chore/audit-2026-12-15-lean-and-docs` (`LOW` 위생 · `LEAN` 삭제 · 문서/SSOT 동기화)**:
   - **포함**: `LOW` 10건(`C1-07`, `C1-08`, `S2-03`, `S3-10`, `S4-05`, `S4-07`, `S4-09`, `S5-03`, `S6-05`, `S6-06`), `ARCH`(`S6-08` 등), `LEAN`(`S4-10`, `S6-09`), `S6-10` 문서·주석·CI·런북 일괄 동기화 및 본 감사 보고서의 `.agent/audit/2026-12-15-full-codebase-audit.md` 이관.

---

## 8. 전 항목 해결 및 최종 DoD 검증 이력 (`fix/audit-2026-12-15-hardening`)

`develop @ 9e0c973`에서 분기한 `fix/audit-2026-12-15-hardening` 브랜치에서 보고된 **`46`개 고유 검증 항목(`+ 1`건 병합 `[S5-01]→[S2-01]`)** 및 문서/주석/CI 드리프트(`[S6-10]`)를 일괄 수정하고 격리된 PostgreSQL 16(`SUIT_TEST_DB_*`) 및 Headless `runGameTest` 전체 DoD를 검증 완료했습니다.

### 주요 구현 요약
- **권한·보안·제재 (`C1-01`, `C1-02`, `C1-03`, `C1-04`, `C1-05`, `C1-06`, `C1-07`, `C1-08`)**: `/ops perm` 단일 UUID 제한·명시적 allowlist·랭크 가드, `exiled` 의회/사법부 배제, `pg_advisory_xact_lock` 기반 Zookie 커밋 순서 직렬화, `revokeSanction` 셀프/상위 랭크 해제 차단, `OpsEventSchedulerService` `ACTIVE` 계약 재시도 스윕, `DiscordOutboxWorker` 행별 시계 재샘플링, 미구현 제재(`CARGO_*`/`CIVIC_FINE`) fail-closed 거부, Vanish 블록 파괴 가드·토큰 없는 Outbox 적체 차단.
- **코어·저장소·퀘스트 (`S6-01`, `S6-03`, `S2-02`, `S2-03`, `S6-09`)**: `PlayerSettingsStore` epoch/version 가드 및 active `saveLocks` 보존, `SuitEconomyApi.ensureUsersCanonical` 정식화, `news_quest V5`(`V5__quest_delivery_idempotency.sql` + `V5__rollback.sql`) `/quest deliver` 멱등키·3분기 조정, `NbtStorageBlock` `InventoryDelivery.insertUpTo` 통일, 데드 SPI(`BazaarPartQuotePort`/`onVanillaWhisper`/`CoreCombatTagMixin` 메타데이터) 제거.
- **보호구역·전투 (`S3-01` ~ `S3-10`)**: `collapseShieldToBreached` `expectedEpoch` CAS 가드, `SAFE_HARBOR` 발원지 실드 소모 우회 경로 차단 + `CombatResolutionPipeline.findEarliestShieldEntry` `!boundaryDecision.allowed` 정렬, `WindCharge` (`TRIGGER_BLOCK`) 실드 차감 제외, 침수 고체 블록 `isEmpty` 우선 검사, 해석적 `CylinderY`/`Polygon2DWithY` 교차 구간, 차징/서브틱 백트랙/아큐뮬레이터 봉쇄, `TargetEntity.trespassZoneId` 전달, `UseItemCallback` 유체 클립 분기 및 비컨테이너 세션 즉시 초기화.
- **모선·행성·함선·연구 (`S4-01` ~ `S4-10`)**: `OrbitalEnforcementRuntime` 차원 이동/단축 타이머 교체 및 `STAGE2_ORBITAL_WEAPON` 펄스 루프 완결, `bindMothershipVessel` `vessels FOR UPDATE` 정순 잠금·`DECOMMISSIONED` 차단·선박 스왑 2회 재시도, `planets V2`(`V2__clear_unused_amnesty_material_quota.sql` + `V2__rollback.sql`) 및 `openStatutoryAmnestyDeal` 멱등키/리플레이 처리, `MOVE_MOTHERSHIP` 소문자 정규화, `PlanetSecuritySnapshotCache.reset()` 단조 버전 유지, `isMothershipInterior` 및 `ResearchNodeUnlockedEvent` 대격변 재평가 연동, 전시장 부스 `ENTITY_LOAD` 정리, `planets.law.*` DB 제약 검증·`exiled` 안건 제안 차단, `/hub` 보안 힌트 정리, `IN_DUEL`/미사용 import 제거 및 결투 `ACTIVE` 가드.
- **외골격·무기고·경매 연동 (`S2-01`/`S5-01`, `S5-02` ~ `S5-06`, `S6-04`, `S6-08`)**: `ExosuitAuctionInspector` `"suitUuid"` 발행 및 `SuitLoadoutBlueprintPayload.sanitizeName` 정제, `SuitArmoryGui`↔`ArmoryBlueprintGui`↔`ArmorySoftwareGui` 전반 `originalWorkspaceOwnerUuid` 보존, `QUICK_MOVE` 탈착 시 인벤토리/보조손/커서 사본 `authorized_wearer_uuid` 정리, `GATE_ARMORY_COMMIT` `IllegalStateException` 명시 안내, `BEHAVIOR_UTILITY_REPAIR_BEAM` 관전자·벽 차폐 검증, `StarterCoreTerminalBlock.inFlightClaims` 완료 콜백 해제, `SuitArmoryService` `ensureUserRow` 최상위 잠금 정렬.
- **검증 및 문서 (`S6-02`, `S6-10`)**: `StarterSupply`/`QuestRefund`/`openStatutoryAmnestyDeal`/`bindMothershipVessel` 배리어 동시성·회귀 테스트, `UnifiedClaimIntegrationTest` 5도메인(`quest-refund` 포함) 및 `S2-01` 경매 슈트 소유권 이관 PG16 테스트, `ModularJarArchitectureIntegrationTest` `43+43` UP→DOWN→RE-UP 검증, `build.gradle.kts` `fastUnitTest` excludes 보정, 전역 문서 SSOT 동기화.

### 최종 DoD 검증 증적 (`fix/audit-2026-12-15-hardening` 실측)
- `PYTHONDONTWRITEBYTECODE=1 python3 scripts/mixin_manifest.py --check`: **PASS** (`18 Java + 15 legacy Kotlin = 33 Mixins`, `48` target methods)
- `bash -n scripts/setup-cloud-env.sh scripts/dev-headless-server.sh ops/scripts/backup-dual-store.sh`: **PASS**
- `python3 -m unittest discover -s tools/suit-studio -v`: **PASS** (`13/13 OK`, `3.509s`)
- `./gradlew fastUnitTest --no-daemon`: **PASS** (`48` suites, `235/235`, `0 failed`, `0 errors`, `0 skipped`)
- `./gradlew test build assembleModules verifyModuleJars verifyMixinConventions runGameTest --no-daemon --warning-mode=summary` (`SUIT_TEST_DB_*` 격리 PG16):
  - **JUnit `test`**: `98` suites, **`481/481` 통과 (`0 failed`, `0 errors`, `0 skipped`)** (정적 `@Test = 481`)
  - **Headless `runGameTest`**: **`24/24` 통과** (`11.36s`, 정적 `@GameTest = 23` + 바닐라 기본 `1`)
  - **`verifyModuleJars`**: **`15`개 독립 Fabric JAR**, `1,824` 클래스, `45` 고유 패키지, **`0` split packages**
  - **SQL 대칭 검증**: **15도메인 `43` 마이그레이션 + `43` 롤백 (`86` SQL)** 전량 UP → DOWN → RE-UP 통과
  - **`src/main` 컴파일러 경고**: **`0`건**
