# Suit

우주 SF 컨셉의 **Minecraft 26.3 Fabric 서버 사이드 모듈형 플랫폼**입니다.
PostgreSQL을 단일 진실 원천(SSOT)으로 삼아 **3계층 독립 Fabric JAR 아키텍처(`suit-core` + 8 Service + `suit-exosuit`)** 위에서 **바자(Bazaar) 거래소**, **2계층 저장소(Storage)**, **모선 글로벌 연구(Research)**, **EULA 준수 SF 탄도 전투(Combat)**, **다목적 외골격 슈트(Exosuit)·물리 무기고·암호화 키**, **통합 사회 관계 및 IFF**, **계층형 3D 보호구역 및 프로토스 플라즈마 방어막** 시스템을 제공합니다.

---

## 주요 기능

### 1. 코어 플랫폼 & 7대 API (`:suit-core`, `/balance`, `/suitcore config`)
- **3계층 독립 JAR 부트스트랩 (`ADR-017`, `INV-MOD-001 ~ 003`)**: Fabric `suit:module` Entrypoint + `ServiceLoader` Kahn 위상 정렬(`SuitModuleRegistry`), 선택적 모듈 연동용 `CapabilityRegistry` & `SuitEventBus`, `SuitContentRegistry`, `SuitPermissionApi`/`SuitOwnershipApi`, `SuitEconomyApi`(`users FOR NO KEY UPDATE`), `SuitGuiApi`/`SuitTelemetryApi`, `CoreCombatTagMixin`/`CombatTagTracker`를 제공합니다.
- **모듈별 독립 Flyway & 레거시 업그레이드**: 각 DB 모듈이 전용 `flyway_history_<domain>`과 `db/migration/<domain>/`(+`db/rollback/<domain>/`)을 독립 운영하며, 기존 단일 히스토리(`V8.4`) DB는 `LegacyFlywayMigrationBridge`가 무손실 baseline 전환합니다.
- **동적 시스템 파라미터 (`system_parameters`, `core V1`)**: 무잠금 스냅샷(`AtomicReference`)으로 런타임 세율, 안전구역, 실드 단가, 대기 프로필, stale 임계치를 재시작 없이 변경하고 `parameter_audit_log`에 이력을 남깁니다(`COUNCIL`/`DEV_DEBUG` 권한 등급 분리, `/suitcore config` 및 `/suit config` 겸용).

### 2. 경제 및 바자(Bazaar) 시스템 (`:suit-economy`, `/bazaar`)
- **PostgreSQL SSOT 기반 주문·체결 (`economy V1~V2`)**: `SELECT ... FOR UPDATE` 행 잠금, DB `CHECK` 제약, `bazaar_escrow_ledger`, 멱등키(`bazaar_idempotency_keys`)를 통해 잔고·주문·SELL 에스크로·정산함의 원자성과 경제 보존 법칙(`INV-CONS-001 ~ 006`, `INV-CNC-001 ~ 005`)을 보장합니다. `:suit-exosuit`·`:suit-social`·`:suit-zone` 없이 독립 동작합니다.
- **즉시 거래 & 지정가 주문**: 36칸 메인 인벤토리 수용량 사전 검사 후 즉시 지급하며, 레이스로 미지급된 잔여분은 정산함(`AVAILABLE -> DELIVERING -> DELIVERED`)으로 안전하게 보존합니다.
- **지연 보관료, 거래세 & `sgui`**: 체결 시점 동적 세율(`tradeTaxRate`, 기본 2%, `BigDecimal`/`CEILING`), 지연 보관료, `/bazaar` 마켓·정산함 GUI, `StaleDeliveryAuditor` 주기 감시·관리자 수동 복구(`/bazaar admin stale`)를 제공합니다.

### 3. 다목적 외골격 슈트, 물리 무기고 & 전투 HUD (`:suit-exosuit`, `/suit`, `suit:armory_station`)
- **단일 Polymer 캐리어 (`suit:exosuit_carrier`) & 물리 부품/코어 (`suit:suit_core`, `suit:suit_part`)**: 클라이언트 모드 없이 바닐라 클라이언트에 커스텀 아머/염색/트림·코어·부품·무기고 블록을 투영합니다. `:suit-economy` 없이 독립 동작합니다.
- **완전 데이터 주도 부품 레지스트리 (`exosuit V1~V3`) & 빈티지 불변 스펙**: 코어·장갑·추진·골격·포구·전술·소프트웨어 정의를 PostgreSQL에서 관리하고, 발급 시점 스펙과 출하 스냅샷을 NBT(`CUSTOM_DATA["suit"]`)와 DB(`suits`)에 영구 박제합니다(`INV-SPEC-IMMUTABLE`).
- **Polymer 무기고 설비 & 개인별 트랜잭션 `sgui` 워크벤치**: 월드 `suit:armory_station` 블록 우클릭으로 거래 가능한 물리 코어·부품·4부위 실물 갑옷을 단일 PostgreSQL 트랜잭션과 `armory_deliveries` 기반으로 조립·재튜닝합니다(`INV-CORE-ONCE`, `INV-PART-CONSERVATION`).
- **`웅크리기 + F` 전투 모드 가상 핫바 (`INV-COMBAT-HUD-SAFE`) & 확정 사망 (`INV-DEATH-LOOT-ONCE`)**: 실제 야생 인벤토리를 변경하지 않는 가상 핫바 오버레이, 차원별 대기 밀도 Impulse 비행, 물리 암호화 키(`suit:cipher_key`, `INV-CIPHER-KEY`), 설계도 코덱(`SBP1:`), 확정 사망 시 코어 1회 영구 파괴 + 4부위 갑옷/`RECOVERABLE` 부품 1회 드롭을 제공합니다.

### 4. 통합 사회적 관계 및 O(1) IFF (`:suit-social`, `social V1~V3`, `ADR-014`/`ADR-015`)
- **4계층 소셜 그래프**: 친구·차단, 임시 파티/소대(`PartyManager`, 4~8인), 길드 커스텀 RBAC(8비트 권한 마스크) 및 2단계 길드 초대, 상호 동의 기반 길드 외교(`ALLY`/`NEUTRAL`/`HOSTILE`/`WAR`), 기간제 용병 계약 및 `GuildDisbandGuard` SPI를 제공합니다.
- **결정론적 O(1) IFF (`SocialIffResolver`, `INV-SOC-001 ~ 002`)**: `AtomicReference` 무잠금 스냅샷(`SocialSnapshotCache`, 단일비행 코얼레싱)으로 서버 스레드 DB I/O 0건의 결정론적 아군/적군 판정을 제공하며 야생·구역·슈트 전 경로에 집행됩니다.

### 5. 계층형 3D 보호구역 & 프로토스 플라즈마 방어막 (`:suit-zone`, `/zone`, `zone V1~V2`, `ADR-016`)
- **계층형 3D 공간 엔진 (`INV-ZONE-001 ~ 005`)**: 4종 형상(`DIMENSION`, `AABB_3D`, `CYLINDER_Y`, `POLYGON_2D_WITH_Y`), 6종 구역 타입, O(1) 청크 공간 인덱스(`ZoneSnapshotCache`), `:suit-vessel-core`/`:suit-mothership` 가상 `MothershipSafezone` 브릿지를 제공합니다.
- **프로토스 플라즈마 방어막 5상태 머신 (`SHIELD_ENGAGED`)**: `SAFE_HARBOR`/`RESTRICTED`/`SHIELD_ENGAGED`/`DUEL_COMBAT`/`BREACHED` 상태 머신, 48시간 지연 Shield Timer(`shield_epoch` CAS), 무잠금 20 TPS 실드 HP 엔진(`ZoneShieldCombatEngine`), 자원 소모형 실드 배터리 충전(`/zone shield recharge`, 30초 락아웃·25% 재가동), 선체 보존형 약탈, 실시간 BossBar 및 `/zone view` 3D 파티클 시각화를 지원합니다.
- **자치 Sub-zone·정밀 `WITHDRAW_ONLY` 임대 & 19종 경계 방어 Mixin**: `CABIN_LEASE`/`DOCK_LEASE` 배타 임대 보호 및 24시간 `EVICTION_GRACE` `WITHDRAW_ONLY` 반출 보장, 1회성 `ZoneEvictionHandler` SPI, 19종 구역 경계 방어 Mixin을 제공합니다.

---

## 기술 스택

| 구분 | 구성 요소 |
|---|---|
| **Platform** | Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4` |
| **Language / Runtime** | Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`), Java `25`, Gradle `9.8.2` |
| **Database** | PostgreSQL `16`, Exposed ORM `1.6.1`, Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` 8종 + 롤백 SQL + 레거시 `V8.4` 브릿지), HikariCP `6.2.1` (`:suit-core` JiJ 12개 공유 런타임 JAR 번들 & `verifyCoreJarInJar` 검증) |
| **Server UI & Items** | `polymer-core` `0.18.7+26.3`, `sgui` `2.2.1+26.3` |
| **Testing & Packaging** | JUnit `6.1.3` (57개 스위트 `242/242` 통과, `48/48 INV-* VERIFIED`) · Headless Server GameTest (`11/11`, 26종 Mixin 전수 감사) · `assembleModules` & `verifyModuleJars` (10개 독립 JAR, 800클래스, 0 split packages) |

---

## 프로젝트 구조 (3계층 독립 Fabric JAR 10모듈 + 통합 테스트 — `ADR-017`, `ADR-018`, `ADR-020`)

```text
                       ┌─► :suit-economy
                       ├─► :suit-storage
:suit-core ────────────┼─► :suit-social ──► :suit-zone ──► :suit-combat ──► :suit-exosuit
  (7대 API+ResearchGate│                               └──► :suit-vessel-core ──► :suit-mothership ──► :suit-research
```

```text
suit/
├── suit-core/              # [Core] 7대 공식 API + ResearchGate SPI + 최소 SRE 훅 2종, DB/독립 Flyway(core V1),
│                           #        동적 파라미터, ServerSessionGuard, CoreCombatTagMixin, /balance, JiJ 12 JAR
├── suit-social/            # [Service] 친구·차단·파티·길드 RBAC·외교·용병(social V1~V3), O(1) IFF
├── suit-zone/              # [Service] 계층형 3D 구역(zone V1~V2), 프로토스 실드, ZoneEnforcementController, /zone, 19 Mixin
├── suit-combat/            # [Service] EULA SF 가상 탄도·상태 머신·150ms 핑 보정·CombatResolutionPipeline(combat V1), 1 Mixin
├── suit-economy/           # [Service] 바자 거래소·에스크로·정산함·지연 보관료(economy V1~V2), /bazaar, sgui
├── suit-storage/           # [Service] 2계층 DB Cargo·3단계 인출·모선 제재 감사·Item 중첩 깊이 1 가드(storage V1)
├── suit-vessel-core/       # [Service] 공통 함선 코어·가상 안전구역 브릿지 기반
├── suit-mothership/        # [Service] 모선 안전구역·모선 허브 기반
├── suit-research/          # [Service] 모선 글로벌 연구 트리·Pacing Cap·영구 코스메틱·ResearchGate 구현(research V1)
├── suit-exosuit/           # [Feature] 외골격 슈트·물리 무기고·암호키·전투 핫바·사망 드롭(exosuit V1~V3), /suit, 5 Mixin
├── suit-integration-tests/ # [Test-Only] 크로스모듈 통합·동시성·벤치마크·Headless GameTest 26-Mixin 감사 (JAR 미배포)
├── scripts/                # code_map.py (심볼/아웃라인/불변조건 탐색), setup-cloud-env.sh (클라우드 테스트 DB 부트스트랩)
├── STRUCTURE.md            # 10모듈 독립 JAR DAG·핵심 파일·명령어 1장 구조 지도
└── AGENTS.md               # AI 에이전트 규칙 단일 진실 원천 (SSOT)
```

---

## 빌드 및 테스트

### 사전 요구 사항
- **Java 25** (`JAVA_HOME` 또는 `~/.gradle/gradle.properties`의 `org.gradle.java.home` 설정)
- **PostgreSQL 16** (개발용 `SUIT_DB_*`, 통합 테스트용 `SUIT_TEST_DB_*` 분리)

### 환경 변수

```bash
# 개발 / 운영 DB
export SUIT_ENV=dev # 또는 prod
export SUIT_DB_URL=jdbc:postgresql://localhost:5432/suit_dev
export SUIT_DB_USER=suit
export SUIT_DB_PASSWORD=<password>

# 격리된 통합 테스트 DB (운영/개발 DB와 반드시 분리)
export SUIT_TEST_DB_URL=jdbc:postgresql://localhost:5432/suit_test
export SUIT_TEST_DB_USER=suit_test
export SUIT_TEST_DB_PASSWORD=<password>
```

### 실행 명령어

```bash
# 전체 단위·통합 테스트, 10개 독립 JAR 조립(build/distributions/modules/) 및 무결성 검증
./gradlew test build assembleModules verifyModuleJars --no-daemon

# 코드 탐색 도우미 (10+1모듈 요약 / 아웃라인 / 심볼 / 참조 / 불변조건)
python3 scripts/code_map.py summary

# diff 공백 및 충돌 마커 점검
git diff --check
```

---

## 로드맵 현황 (`ADR-011 ~ ADR-020` 반영 · Minecraft `26.3` 전역 전 버전 동결)

- [x] **Phase 0 ~ Phase 3A-1.5**: MC `26.3`/Kotlin/PostgreSQL·Flyway 기반, 바자 코어, 데이터 주도 슈트·물리 무기고 워크벤치(`armory_deliveries`)·`웅크리기+F` 전투 핫바·암호키·확정 사망 드롭, 글리치 감사 하드닝
- [x] **Phase 3P Stage 0 ~ 2 (`ADR-014 ~ ADR-016`)**: 멀티모듈 DAG(`Stage 0`) · `:suit-social` 소셜/길드 RBAC/외교/용병/O(1) IFF(`Stage 1`) · `:suit-zone` 계층형 3D 보호구역/프로토스 플라즈마 방어막/임대/19종 경계 방어 Mixin(`Stage 2`)
- [x] **2026-12-03 전수 감사 하드닝(57/57) & Phase 3M (`ADR-017` 8모듈 독립 JAR 전환)**: `suit-core`(7대 API · JiJ 12 JAR · 독립 Flyway `flyway_history_<domain>` · 레거시 `V8.4` 브릿지) + Service 6 + Feature 1(`suit-exosuit`) 완결 (0 split packages)
- [x] **M1 완료 — 2026-12-04 심층 감사 하드닝(`BUG-01~10`)·최적화(`OPT-01~06`) & 대형 서비스 4종 분리**: PR #15 `f93c201` + `ZoneService`/`BazaarService`/`SocialService`/`ZoneEnforcementController` 도메인별 분리·공통 JDBC 헬퍼(`SuitJdbcSupport`)·`verifyModuleJars` 3계층 DAG 검증
- [x] **M2 완료 — 테스트 안전망 & 최소 SRE 훅 2종**: Headless Server GameTest CI(`:suit-integration-tests:runGameTest`, 25종 Mixin 전수 감사 + 9/9 통과, `ZoneHopperMixin.java` 기동 크래시 수정) · 순수 엔진 마이크로 벤치마크(`EngineMicroBenchmarkTest`) · `:suit-core` `SuitMetricsRegistry`/`SuitMetricsSink` & `StaleDeliveryAlertSink`
- [x] **M3 완료 — CBT 필수 백엔드 (`:suit-storage`, `:suit-research`, `:suit-combat`)**: 2계층 Cargo 저장소(`storage V1`, `INV-STR-001~003`), 모선 글로벌 연구·`ResearchGate` SPI(`research V1`, `INV-RES-001`), EULA 준수 SF 탄도 전투·150ms 핑 보정·`CombatBallisticIframeMixin`(`combat V1`, `INV-CMB-001~005`) (**JUnit 57개 스위트 `242/242` + GameTest `11/11`, `48/48 INV-* VERIFIED`, 10 JAR / 800클래스 / 0 split packages**)
- [ ] **M4 (최우선 다음 예정 — 확장 토대 & 온보딩)**: `Phase 3A-2`(나노입자·4대 전개·비전투 유틸 로직), `:suit-vessel-core`/`:suit-mothership`/`:suit-guild-ships` 도메인·DB·`ZoneDuelVerifier`, `:suit-news-quest` 선에스크로/자동 검증 퀘스트 원장
- [ ] **M5 → 전역 후 3단계 점진적 런칭 (`ADR-020`)**: 프로덕션 Docker/WAL·PITR 이중 저장소 런북 · 콜드스타트 마켓메이커 · `:suit-zone` Mixin → Fabric API 이벤트 치환 점검 & 최신 안정 MC(`27.x`) 1회 일괄 포팅 → **1단계 CBT**(최소 3D 리소스팩·전투 손맛·안티치트·방어막 전투 중 충전 밸런싱) → **2단계 시즌 1**(`:suit-industry`·길드 전쟁·EULA 후원·SRE 표준화) → **3단계 Phase 4 확장팩**(`:suit-robotics`·`:suit-planets`·`:suit-construction`·언론/광고·Hermes LLM·멀티서버 스케일아웃)

---

## 개발 규칙 및 문서

프로젝트의 구조, 아키텍처, 불변조건(`INV-*`), 로드맵, Git Flow 브랜치 전략은 아래 문서를 기준으로 관리됩니다. (규칙 원본은 `AGENTS.md` SSOT 단일 관리이며, `.agent/`는 설계·불변조건·로드맵 문서를, `.agents/`는 클라우드 환경 부트스트랩 및 에이전트 스킬만 보관합니다.)
- [STRUCTURE.md](STRUCTURE.md): 10모듈 독립 JAR DAG·핵심 파일·탐색/빌드 명령어 1장 요약
- [AGENTS.md](AGENTS.md): 프로젝트 규칙 단일 진실 원천 (SSOT)
- [.agent/memory/context.md](.agent/memory/context.md): 현재 구현·검증 활성 상태
- [.agent/plans/roadmap.md](.agent/plans/roadmap.md): 단계별 로드맵 및 남은 태스크
- [.agent/architecture.md](.agent/architecture.md): 스레드·트랜잭션·DB·모듈 경계
- [.agent/invariants.md](.agent/invariants.md): 48개 도메인 불변조건 및 추적표
- [.agent/git/workflow.md](.agent/git/workflow.md): Git Flow 및 커밋/PR 규칙

---

## 라이선스

`All-Rights-Reserved` (자세한 내용은 [LICENSE](LICENSE) 및 [`fabric.mod.json`](suit-core/src/main/resources/fabric.mod.json)을 참고하세요.)
