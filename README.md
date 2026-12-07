# Suit

우주 SF 컨셉의 **Minecraft `26.3` Fabric 서버 사이드 모듈형 플랫폼**입니다.
PostgreSQL 16을 단일 진실 원천(SSOT)으로 삼아 **3계층 독립 Fabric JAR 14모듈(`:suit-core` + 11 Service + 2 Feature)** 위에서 **Zanzibar ReBAC 권한 & 3계층 명령어 체제**, **2트랙 운영·이벤트 스케줄러(`:suit-ops`)**, **무의존 Discord Outbox(`:suit-discord`)**, **바자(Bazaar) 거래소**, **2계층 `Cargo`(DB)/`Storage`(NBT)**, **모선 글로벌 연구·국고·조선소**, **계약/캠페인 퀘스트**, **EULA 준수 SF 탄도 전투 v2**, **다목적 외골격 슈트·영구 무기고·암호화 키**, **통합 소셜·O(1) IFF**, **계층형 3D 보호구역 및 프로토스 플라즈마 방어막** 시스템을 제공합니다.

---

## 주요 기능

### 1. 코어 플랫폼, Zanzibar ReBAC & 3계층 명령어 (`:suit-core`, `core V1~V3`, `ADR-017`, `ADR-021`, `ADR-023`, `ADR-024`)
- **3계층 독립 JAR 부트스트랩 (`INV-MOD-001 ~ 003`)**: Fabric `suit:module` Entrypoint + `ServiceLoader` Kahn 위상 정렬(`SuitModuleRegistry`), 선택적 모듈 연동용 `CapabilityRegistry` & `SuitEventBus`, 7대 Core API(`SuitGuiApi`/`SuitInputGui`/`ContainerAccessLevel`, `SuitEconomyApi` `users FOR NO KEY UPDATE`, `SuitMetricsRegistry`, `StaleDeliveryMonitor`/`AlertSink`, `ResearchGate` SPI), 미로드 청크 `syncLoad` 방지용 `LoadedChunkRaycast.clipLoaded`(`isOutsideBuildHeight || isLoaded`) & 약한 키 `DimensionKeyCache`, `CoreCombatTagMixin`을 제공합니다.
- **Zanzibar ReBAC 단일 권한 원장 (`INV-AUTHZ-001 ~ 002`)**: `:suit-core`가 `authz_relation_tuples`/`zookie_seq`를 관리하고 `:suit-social`·`:suit-zone`은 `ExternalRelationResolver`로 무잠금 위임합니다. `FabricPermissionsBridge`(`fabric-permissions-api-v0` `0.7.2`, `PRIVILEGED_ROOTS` `TriState.FALSE`)로 바닐라 `ops.json` OP 폴백을 차단하며 `core V3` 외부 모드 권한 시드와 `staff_owner -> staff_admin -> staff_moderator` 격리로 LuckPerms를 완전 대체합니다.
- **3계층 명령어 체제**:
  - **유저 루트**: `/menu`, `/settings`, `/help`, `/balance`(`bal`), `/bazaar`(`bz`), `/suit`, `/zone`, `/cargo`, `/ship`, `/hub`(루트 별칭 `/warp` — **`/hub council`** 시민 의회·사법관 거버넌스·`/hub research`·`/hub shipyard` 포함, `:suit-mothership` 미로드 시에도 `/hub council` 독립 동작), `/quest`(`q`), `/guild`(`g`), `/party`(`p`), `/friend`(`f`), `/discord`
  - **스태프 전용 `/ops` (`/admin`)**: 사유 필수 + 15초 본인 확인 토큰(`/ops confirm|cancel`), `/ops config`, `/ops perm`, `/ops zone`, `/ops combat`, `/ops sanction`, `/ops stale`, `/ops circuit`, `/ops status`
  - **개발 전용 `/suitdev`**: `PROD` 기본 잠금

### 2. 경제, 바자 v2 & 콜드스타트 마켓메이커 (`:suit-economy`, `/bazaar`, `economy V1~V2`)
- **PostgreSQL SSOT 기반 주문·체결 (`INV-CONS-001 ~ 006`, `INV-CNC-001 ~ 005`)**: `SELECT ... FOR UPDATE` 행 잠금, DB `CHECK` 제약, `bazaar_escrow_ledger`, 멱등키(`bazaar_idempotency_keys`)로 잔고·주문·SELL 에스크로·정산함의 원자성을 보장합니다. `:suit-exosuit`·`:suit-social`·`:suit-zone` 없이 독립 동작합니다.
- **하이픽셀형 `BazaarMarketGui` v2 (`ADR-022`) & 지연 보관료**: 5개 카테고리 탭, `SuitInputGui`(표지판) 검색·직접 입력, `x1/x16/x64/x128/x256` 즉시 거래, 2단계 지정가 매수/매도 주문, 체결 시점 동적 거래세(`CEILING`)·지연 보관료, `ColdStartMarketMaker`(`INV-MM-001`) 순일일 예산 하드캡을 제공합니다.

### 3. 다목적 외골격 슈트, 영구 무기고 v2 & 통합 핫바 (`:suit-exosuit`, `/suit`, `exosuit V1~V5`)
- **단일 Polymer 캐리어 (`suit:exosuit_carrier`) & 영구 무기고 (`ArmoryStationBlockEntity`)**: 클라이언트 모드 없이 바닐라 클라이언트에 커스텀 아머·코어·부품·무기고 블록을 투영합니다. 블록별 영구 워크스페이스(동시 1인 락, 8블록 도달/구역 검증, `takeWorkspace()` 1-위치 보존)와 세션 공유 3화면(`SuitArmoryGui`·27칸 `ArmorySoftwareGui`·개인 18칸 `ArmoryBlueprintGui`, `SLB1:`/종이/ID `UUID`)을 제공합니다(`INV-SPEC-IMMUTABLE`, `INV-CORE-ONCE`, `INV-PART-CONSERVATION`).
- **통합 핫바 `1~8` + `9=도킹` (`INV-COMBAT-HUD-SAFE`), Phase 3A-2 & 확정 사망 (`INV-DEATH-LOOT-ONCE`)**: 야생 인벤토리 무변경 가상 핫바(`ackBlockChangesUpTo`, `syncVelocity = true`), 4대 전개 모드·나노입자(`INV-NANO-001`)·비전투 유틸리티 4종, 물리 암호화 키(`INV-CIPHER-KEY`), 확정 사망 시 코어 1회 영구 파괴 + 4부위 갑옷/`RECOVERABLE` 부품 1회 드롭을 지원합니다.

### 4. SF 탄도 전투 v2 (`:suit-combat`, `/ops combat`, `combat V1~V2`, `ADR-020`, `ADR-023`, `ADR-024`)
- **EULA 준수 서버사이드 SF 탄도 파이프라인 (`INV-CMB-001 ~ 007`)**: 비현실적 SF 에너지·레일·플라즈마·음향·나노 무장 전용. 3상태 각도 장갑 관통(`RICOCHET`/`BLUNT`/`PENETRATE`), 4방향 ERA, HE/APHE 비관통 신관, 지연 대상별 1D 폭발 DDA(고고도 `y > maxY` 정상 동작), 링크탄·펠릿·서브틱 상한(`4/tick`)·글로벌 투사체 상한(`1,500`)·수중/`rho(y)`·2단계 재장전·150ms 핑 보정(`LagCompensationBuffer`)·탄도체 전용 i-frame 우회(`CombatBallisticIframeMixin`)·입력 Mixin(`CombatWeaponInputMixin`)을 제공합니다.

### 5. 2계층 저장소 (`:suit-storage`), 소셜·IFF (`:suit-social`) & 계층형 3D 보호구역 (`:suit-zone`)
- **2계층 `Cargo`(DB) vs `Storage`(NBT) (`storage V1~V3`, `INV-STR-001 ~ 003`)**: 모선 개인 `Cargo`(약탈 영구 불가 + 사법 제재 감사)와 길드 `BREACHED` 16-way 직렬 약탈, 월드 설치형 셜커 회수 `NbtStorageBlock`(128-슬롯 `WeakReference<CustomData>` 캐시) 및 `ShulkerBoxNestingGuardMixin`(비공백 중첩 차단·빈 바닐라 상자/호퍼/번들 허용)을 분리 운영합니다.
- **소셜 그래프 & O(1) IFF (`social V1~V3`, `INV-SOC-001 ~ 002`)**: 친구·차단·파티·길드 RBAC·외교·용병과 서버 스레드 DB I/O 0건의 결정론적 O(1) IFF(`SocialIffResolver`)를 제공합니다.
- **계층형 3D 보호구역 & 프로토스 플라즈마 방어막 (`zone V1~V2`, `INV-ZONE-001 ~ 005`)**: 4종 3D 형상, 5상태 방어막 머신(`SHIELD_ENGAGED`·48시간 타이머·배터리 충전·선체 보존 약탈), 정밀 `WITHDRAW_ONLY` 임대(무상태 `SuitGuiApi.evaluateBlockContainerAccess` + `sgui` `click()` 게이팅), **20종 경계 방어 Mixin**(`@Redirect` 0건 · `@WrapOperation` 4종 · 호퍼 `priority = 500`)을 제공합니다.

### 6. 함선·모선·연구·퀘스트·운영·Discord (`:suit-vessel-core`, `:suit-mothership`, `:suit-guild-ships`, `:suit-research`, `:suit-news-quest`, `:suit-ops`, `:suit-discord`)
- **함선·모선·연구·퀘스트**: 연료/워프/잔류 파동(`INV-VSL-001`), 1인 1표 의회·공공 국고(`mothership_treasury`)·조선소(`INV-MSH-001`), 길드 함선 상호 결투 검증(`GuildShipDuelVerifier`), EULA 준수 모선 전역 연구(`ResearchGate` SPI · Pacing Cap · 영구 코스메틱, `INV-RES-001`), 100% 선에스크로 계약·3대 캠페인(`GLOBAL_COOP`/`COMPETITIVE_RANKED`/`PHASED_CAMPAIGN`)·온보딩 NPC 3종(`INV-QST-001`, `INV-EVT-001`)을 제공합니다.
- **운영 제어면 & Discord (`INV-OPS-001`, `INV-DSC-001`)**: `:suit-ops` 2트랙 제재(`SYSTEM_*` vs `CIVIC_*`)·4대 `DELIVERING` 통합 수동 복구(`/ops stale`)·6대 서킷 브레이커·Vanish/인스펙터·3계층 이벤트 스케줄러·루프백 Prometheus 익스포터, `:suit-discord` 무의존 Java 25 `HttpClient.sendAsync` REST·PostgreSQL `discord_outbox`(`SKIP LOCKED`)·5분 OTP 1:1 연동·`MC UUID + Zookie` 이중 검증 운영 Slash 커맨드를 제공합니다.

---

## 기술 스택

| 구분 | 구성 요소 |
|---|---|
| **Platform** | Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4` |
| **Language / Runtime** | Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`), Java `25`, Gradle `9.8.2` |
| **Database** | PostgreSQL `16`, Exposed ORM `1.6.1`, Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` **14도메인 · 32 마이그레이션 + 32 롤백 SQL** + 레거시 `V8.4` 브릿지), HikariCP `6.2.1` |
| **Server UI & Permissions** | `polymer-core` `0.18.7+26.3`, `sgui` `2.2.1+26.3`, `fabric-permissions-api-v0` `0.7.2` (`:suit-core` JiJ **13개** 공유 런타임 JAR 번들 & `verifyCoreJarInJar` 검증) |
| **Verification & Packaging** | JUnit `6.1.3` (**79개 스위트 `371/371` 통과, `0 skipped`, deprecation 경고 `0`건**, **`60/60 INV-* VERIFIED`**) · Headless Server GameTest (**`20/20` 통과**, **29종 Mixin 전수 감사**) · `assembleModules` & `verifyModuleJars` (**14개 독립 JAR, 1,289 클래스, 40 패키지, 0 split packages**) · **32/32 Flyway UP/DOWN/RE-UP 드라이런** |

---

## 프로젝트 구조 (3계층 독립 Fabric JAR 14모듈 + 통합 테스트 — `ADR-017 ~ ADR-024`)

```text
                       ┌─► :suit-economy
                       ├─► :suit-storage
                       ├─► :suit-news-quest
:suit-core ────────────┼─► :suit-social ──► :suit-zone ──► :suit-combat ──► :suit-exosuit
  (7대 API+Zanzibar    │                               ├──► :suit-vessel-core ──► :suit-mothership ──► :suit-research
   JiJ 13 JARs)        │                               └────────────────────────► :suit-guild-ships
                       ├─► :suit-ops (2트랙 제재 · 6대 서킷 브레이커 · 3계층 이벤트 스케줄러 · Prometheus)
                       └─► :suit-discord (무의존 Java 25 Outbox · OTP 1:1 연동 · Zookie 이중 검증)
```

```text
suit/
├── suit-core/              # [Core] 7대 API, Zanzibar ReBAC(core V1~V3), 3계층 명령어(/menu,/ops,/suitdev,/hub council),
│                           #        LoadedChunkRaycast/DimensionKeyCache, CoreCombatTagMixin(1), JiJ 13 JAR
├── suit-social/            # [Service] 친구·차단·파티·길드 RBAC·외교·용병(social V1~V3), O(1) IFF
├── suit-zone/              # [Service] 계층형 3D 구역(zone V1~V2), 프로토스 실드, /zone·/ops zone, 20 Mixin
├── suit-combat/            # [Service] EULA SF 탄도 전투 v2(combat V1~V2), 3상태 경사장갑·ERA·HE 신관·150ms 핑 보정, /ops combat, 2 Mixin
├── suit-economy/           # [Service] 바자 v2·에스크로·정산함·지연 보관료·ColdStartMarketMaker(economy V1~V2), /bazaar
├── suit-storage/           # [Service] 2계층 DB Cargo·설치형 NBT Storage·깊이 1 가드(storage V1~V3), /cargo, 1 Mixin
├── suit-vessel-core/       # [Service] 공통 함선 코어·연료/워프/잔류 파동(vessel V1), /ship
├── suit-mothership/        # [Service] 모선 안전구역·의회·공공 국고·조선소(mothership V1~V3), /hub(별칭 /warp)
├── suit-research/          # [Service] 모선 글로벌 연구 트리·Pacing Cap·영구 코스메틱·ResearchGate(research V1), /hub research
├── suit-news-quest/        # [Service] 계약·3대 캠페인 퀘스트·온보딩 NPC 3종(news_quest V1~V3), /quest
├── suit-ops/               # [Service] 2트랙 제재·Stale 복구·서킷 브레이커·Vanish·이벤트 스케줄러·Prometheus(ops V1), /ops
├── suit-discord/           # [Service] 무의존 Java 25 REST·PG Outbox·OTP 1:1·이중인증 운영(discord V1), /discord
├── suit-exosuit/           # [Feature] 외골격 슈트·영구 무기고 v2·통합 핫바·암호키·나노입자·사망 드롭(exosuit V1~V5), /suit, 5 Mixin
├── suit-guild-ships/       # [Feature] 길드 함선 등록·상호 결투·GuildShipDuelVerifier(guild_ships V1~V2), /ship duel
├── suit-integration-tests/ # [Test-Only] 14모듈 통합·동시성·벤치마크·Headless GameTest 29-Mixin 감사 (JAR 미배포)
├── ops/                    # 프로덕션 Docker Compose(MC 26.3 + PG16 WAL), 이중 저장소 백업 스크립트, DR 런북
├── scripts/                # code_map.py (심볼/아웃라인/불변조건 탐색), setup-cloud-env.sh, dev-headless-server.sh
├── STRUCTURE.md            # 14모듈 독립 JAR DAG·핵심 파일·명령어 1장 구조 지도
└── AGENTS.md               # AI 에이전트 규칙 단일 진실 원천 (SSOT)
```

---

## 빌드 및 테스트

### 사전 요구 사항
- **Java 25** (`JAVA_HOME` 또는 `~/.gradle/gradle.properties`의 `org.gradle.java.home` 설정)
- **PostgreSQL 16** (개발용 `SUIT_DB_*`, 격리 통합 테스트용 `SUIT_TEST_DB_*` 분리)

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
# 전체 클린 단위·통합 테스트, 14개 독립 JAR 조립/검증, Headless Server GameTest (29-Mixin 감사)
./gradlew clean test build assembleModules verifyModuleJars runGameTest --no-daemon --warning-mode=summary

# 코드 탐색 도우미 (14+1모듈 요약 / 아웃라인 / 심볼 / 참조 / 불변조건)
python3 scripts/code_map.py summary

# 백업 스크립트 문법 및 diff 공백/충돌 마커 점검
bash -n ops/scripts/backup-dual-store.sh && git diff --check
```

---

## 로드맵 현황 (`ADR-011 ~ ADR-024` 반영 · Minecraft `26.3` 전역 전 버전 동결)

- [x] **Phase 0 ~ Phase 3M (`ADR-006 ~ ADR-017`)**: MC `26.3`/Kotlin/PostgreSQL·Flyway 기반, 바자, 슈트·무기고·암호키·사망 드롭, `:suit-social`·`:suit-zone`(프로토스 실드), 57/57 전수 감사 하드닝, 3계층 독립 JAR 전환 완료
- [x] **`M1 ~ M4` 완료 (`ADR-018 ~ ADR-020`)**: `BUG-01~10`/`OPT-01~06` 및 대형 서비스 4종 분리(`M1`), Headless GameTest CI·벤치마크·SRE 훅(`M2`), `:suit-storage`·`:suit-research`·`:suit-combat`(`M3`), `Phase 3A-2`·`:suit-vessel-core`·`:suit-mothership`·`:suit-guild-ships`·`:suit-news-quest`(`M4`) 완결
- [x] **`M5-1 ~ M5-3` & `ADR-021 ~ ADR-023` 핵심 백엔드 완료 (PR #19 ~ #30)**: 프로덕션 Docker/WAL·PITR DR 키트(`M5-1`), `ColdStartMarketMaker`(`M5-2`), 69/69 + `#1~#20` 전수 감사 하드닝, Zanzibar SSOT·`:suit-ops`·모선 국고/캠페인·`:suit-discord`(`M5-3`, `ADR-021`), GUI v2 & 무기고 로드아웃 재설계(`ADR-022`), SF 탄도 v2 · 설치형 NBT `Storage` & 영구 `Armory` · 3계층 명령어 체제(`ADR-023`) 완결
- [x] **스택 재검정 · Red-Team 전수 감사 & 하드닝 완료 (`ADR-024`)**: CBT 15종 린 외부 모드 스택·DR 가드레일, Zanzibar 외부 권한(`core V3` + `PRIVILEGED_ROOTS`), `/hub council` 분리, 스레드/미로드 청크/Mixin/sgui/전투 핫패스 Red-Team 15/15 + Ponytail 5/5 시정 (**`79 스위트 · 371/371 JUnit · 0 skipped · 0 deprecation · 20/20 GameTest · 29/29 Mixins · 14 JARs · 32/32 UP/DOWN/RE-UP`**, **`60/60 INV-* VERIFIED`**)
- [ ] **후속 설계 & `M5-4` → 전역 후 3단계 점진적 런칭 (`ADR-020`)**: 디자인 언어 백엔드·`:suit-industry`·신규 유저 오리진 → 최신 안정 MC(`27.x` 출시 후) 1회 일괄 포팅(`M5-4`, 29-Mixin + 외부 최적화 JAR 교차 검증) → **1단계 CBT**(30~50명) → **2단계 시즌 1** → **3단계 Phase 4 확장팩**

---

## 개발 규칙 및 문서

프로젝트의 구조, 아키텍처, 불변조건(`INV-*`), 감사 기준선, 로드맵, 운영 런북, Git Flow 브랜치 전략은 아래 문서를 기준으로 관리됩니다. (규칙 원본은 `AGENTS.md` SSOT 단일 관리이며, `.agent/`는 설계·불변조건·로드맵·감사 문서를, `.agents/`는 클라우드 환경 부트스트랩 및 에이전트 스킬만 보관합니다.)
- [STRUCTURE.md](STRUCTURE.md): 14모듈 독립 JAR DAG·핵심 파일·탐색/빌드 명령어 1장 요약
- [AGENTS.md](AGENTS.md): 프로젝트 규칙 단일 진실 원천 (SSOT)
- [.agent/memory/context.md](.agent/memory/context.md): 현재 구현·검증 활성 상태
- [.agent/memory/decisions.md](.agent/memory/decisions.md): 아키텍처 결정 기록 (`ADR-001 ~ ADR-024`)
- [.agent/plans/roadmap.md](.agent/plans/roadmap.md): 단계별 로드맵 및 남은 태스크
- [.agent/architecture.md](.agent/architecture.md): 인증·Zanzibar·스레드·청크·트랜잭션·14모듈 경계
- [.agent/invariants.md](.agent/invariants.md): 60개 도메인 불변조건(`INV-*`) 및 추적표
- [.agent/specs/infra_fabric_optimization.md](.agent/specs/infra_fabric_optimization.md): MC `26.3` · Java `25` CBT 15종 린 스택 및 Suit 네이티브 하드닝
- [.agent/audit/2026-12-07-stack-hardening-redteam-audit.md](.agent/audit/2026-12-07-stack-hardening-redteam-audit.md): `ADR-024` Red-Team 감사(15/15 + 5 Ponytail) 및 클린 DoD 검증 기록
- [ops/DR_RUNBOOK.md](ops/DR_RUNBOOK.md): 프로덕션 운영·WAL/PITR 재해복구·Ledger 반(反)복제 런북
- [.agent/git/workflow.md](.agent/git/workflow.md): Git Flow 및 커밋/PR 규칙

---

## 라이선스

`All-Rights-Reserved` (자세한 내용은 [LICENSE](LICENSE) 및 [`fabric.mod.json`](suit-core/src/main/resources/fabric.mod.json)을 참고하세요.)
