# Suit Project Structure Map

> 새 대화/에이전트 세션이 전체 트리를 헤매지 않고 5모듈 구조·진입점·빌드/테스트 명령을 즉시 파악하기 위한 1장 요약 지도입니다.
> 프로젝트 규칙 원본은 [AGENTS.md](AGENTS.md), 현재 활성 상태는 [.agent/memory/context.md](.agent/memory/context.md)를 참조합니다.

---

## 1. Gradle 5모듈 단방향 DAG (`ADR-014` / `ADR-016`)

```text
:core-design  ←  :social  ←  :zone-protection  ←  :combat-ballistics  ←  :suit-game
```

하위 모듈은 절대 `:suit-game`에 의존하지 않으며, 통합은 포트/SPI(`GuildDisbandGuard`, `ZoneEvictionHandler`, `ShieldBatteryCostProvider`, `ZoneDuelVerifier` 등)로 수행합니다.

| 모듈 | 상태 | Flyway 마이그레이션 | 핵심 파일 & 책임 |
|---|---|---|---|
| **`:core-design`** | 완료 | `V1` (`users`) | `DatabaseConfig`, `DatabaseManager`, `UsersTable`, `UserRepository`, `ServerSessionGuard`, `CoreDesignModule` |
| **`:social`** | 완료 (Stage 1 + 감사 하드닝) | `V7`, `V7_1`, `V8_2` (+rollback) | `SocialModels`(친구·차단·파티·길드 RBAC·초대·외교·용병), `PartyManager`, `SocialSnapshotCache`, `SocialIffResolver`, `SocialService`(`GuildDisbandGuard` SPI), `SocialRuntime` |
| **`:zone-protection`** | 완료 (Stage 2 + 감사 하드닝) | `V8`, `V8_3` (+rollback) | `ZoneModels`(5상태 머신·`ZoneShieldDamageKind`·`shield_epoch`), `ZoneGeometry`(4종 형상), `ZoneShieldEvaluator`, `ZoneShieldCombatEngine`(무잠금 20 TPS 실드), `ZoneSnapshotCache`(O(1) 청크 인덱스), `ZonePolicyEvaluator`, `ZoneService`, `ZoneRuntime` |
| **`:combat-ballistics`** | 스캐폴딩 (Stage 3 대기) | 예정 `V9` | `CombatBallisticsModule` (TaCZ 기반 서버사이드 탄도 물리·재장전·ADS·부착물 예정) |
| **`:suit-game`** | 활성 통합 모듈 | `V2`~`V6`, `V8_1`, `V8_4` (+rollback `V4`~`V6`, `V8_1`, `V8_4`) | Fabric 진입점 `Suit`(JiJ 16 JAR), 경제/바자, 슈트/무기고/암호키, 구역 집행·24종 Mixin, 명령어, `sgui` |

---

## 2. `:suit-game` 주요 패키지 (`suit-game/src/main/kotlin/prd/minecraft/suit/`)

| 패키지 | 핵심 파일 | 역할 |
|---|---|---|
| 루트 | `Suit.kt` | Fabric `ModInitializer`, `Suit.ioScope`, 서버 수명주기/레지스트리 부트스트랩 |
| `bazaar/` | `BazaarService.kt`, `BazaarCoordinator.kt`, `BazaarReadGuard.kt`, `InventoryDelivery.kt`, `StaleDeliveryMonitor.kt`, `LazyStorageFeeCalculator.kt` | 바자 지정가/즉시 체결, 에스크로, 3단계 정산(`AVAILABLE→DELIVERING→DELIVERED`), 지연 보관료 |
| `exosuit/` | `SuitService.kt`, `SuitArmoryService.kt`, `ArmoryCommitCoordinator.kt`, `ArmoryWorkbenchSession.kt`, `SuitFlightController.kt`, `SuitCombatModeController.kt`, `SuitWeaponController.kt`, `SuitDefenseMitigation.kt`, `SuitDeathListener.kt`, `SuitCarrierCodec.kt`, `SuitCipherOperations.kt` | 슈트 캐리어 NBT, 물리 코어/부품/무기고 워크벤치, Impulse 비행, 가상 전투 핫바(`웅크리기+F`), 암호화 키, 사망 드롭 |
| `world/` | `ZoneEnforcementController.kt`, `MothershipSafezone.kt` | 구역 정책 집행, 실시간 실드 `ServerBossEvent`, 가상 모선 안전구역 브릿지 |
| `mixin/` | 기존 5종(`ArmorSlotCipher`, `EquippableSwap`, `LivingEntityHurt`, `ServerGamePacketListenerCombat`, `ServerPlayerDeath`) + 구역 방어 19종(`Zone*Mixin`) | 암호키 착용 차단, 전투 핫바/피격/사망 후킹, 폭발·피스톤·액체·호퍼·드로퍼·크래프터·텔레포트·아이템 줍기/드롭·위더/낙하블록/스펀지·`WITHDRAW_ONLY` 경계 방어 |
| `command/` | `BalanceCommand`, `BazaarCommand`, `SuitCommand`(+`Armory`/`Blueprint`/`Cipher`/`Config` 서브커맨드), `ZoneCommand` | 서버 측 명령어 (`ServerCommandSource.playerOrThrow` 기반 신원 유도) |
| `gui/` | `BazaarMarketGui`, `BazaarSettlementGui`, `SuitArmoryGui` | Polymer / `sgui` 서버사이드 UI |
| `config/` / `event/` | `DynamicParameterRegistry`, `PlayerJoinListener` | DB 기반 동적 파라미터(`AtomicReference` 무잠금 스냅샷), 접속 시 유저 행 보장 |

---

## 3. 자주 쓰는 명령어

### 코드 탐색 (`scripts/code_map.py`)
```bash
python3 scripts/code_map.py summary                  # 5모듈 파일·라인·심볼 요약
python3 scripts/code_map.py outline <파일경로>        # 단일 파일의 class/object/fun 아웃라인
python3 scripts/code_map.py symbol <심볼명>           # 선언 위치 검색 (부분 일치 지원)
python3 scripts/code_map.py usages <심볼명>           # 모듈 전체 참조 위치 검색
python3 scripts/code_map.py invariants [필터]         # .agent/invariants.md 추적표 조회
```

### 빌드 & 테스트
```bash
# 단위 테스트 + 전체 빌드 (통합 테스트는 SUIT_TEST_DB_* 미설정 시 skip → 미검증 처리)
./gradlew test build --no-daemon

# 격리 테스트 DB 포함 전체 검증 (개발/운영 SUIT_DB_* 사용 금지)
SUIT_TEST_DB_URL="jdbc:postgresql://localhost:5432/suit_test" \
SUIT_TEST_DB_USER="suit_test" \
SUIT_TEST_DB_PASSWORD="..." \
./gradlew test build --no-daemon --rerun-tasks

# 커밋 전 공백·충돌 마커 검사
git diff --check
```

---

## 4. `.agent/` 핵심 문서 인덱스

- **항상 먼저 읽기**: `.agent/memory/context.md` · `.agent/plans/roadmap.md` · `.agent/architecture.md`
- **불변조건·검증**: `.agent/invariants.md` (36개 `INV-*` 추적표) · `.agent/testing.md`
- **활성 계획서**: `.agent/plans/platform_foundation_plan.md` · `.agent/plans/phase3a_redesign_plan.md`
- **차기 확장 아키텍처·기능 스펙 (`ADR-017 ~ ADR-019`)**: `.agent/specs/modular_jar_architecture_spec.md` (`Phase 3M` Core 1 + Service 10 + Feature 5 = 표준 16모듈 독립 JAR 전환) · `.agent/specs/expansion_systems_spec.md` (Storage · Mothership/Research · News/Quest · Construction · Robotics)
- **Git 규칙**: `.agent/git/workflow.md` (`main`/`develop` 직접 커밋 금지)
- **아카이브 (필요 시만)**: `.agent/history/phases.md` · `.agent/history/decisions_archive.md` · `.agent/history/plans/`
