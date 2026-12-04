# Suit

우주 SF 컨셉의 **Minecraft 26.3 Fabric 서버 사이드 모드**입니다.  
PostgreSQL을 단일 진실 원천(SSOT)으로 삼아 **바자(Bazaar) 거래소**, **다목적 외골격 슈트(Exosuit)·물리 무기고·암호화 키**, **통합 사회 관계 및 IFF(`:social`)**, **계층형 3D 보호구역 및 프로토스 플라즈마 방어막(`:zone-protection`)** 시스템을 제공합니다.

---

## 주요 기능

### 1. 경제 및 바자(Bazaar) 시스템 (`/balance`, `/bazaar`)
- **PostgreSQL SSOT 기반 주문·체결**: `SELECT ... FOR UPDATE` 행 잠금과 `V2` DB `CHECK` 제약, 명시적 `bazaar_escrow_ledger`를 통해 잔고, 주문, SELL 에스크로, 정산함의 원자성과 경제 보존 법칙(`INV-CONS-001 ~ 006`, `INV-CNC-001 ~ 005`)을 보장합니다.
- **즉시 거래 & 지정가 주문**: 36칸 메인 인벤토리 수용량 사전 검사 후 즉시 지급하며, 레이스로 미지급된 잔여분은 정산함(`AVAILABLE -> DELIVERING -> DELIVERED`)으로 안전하게 보존합니다.
- **지연 보관료 & 거래세**: 체결 시점의 동적 세율(`tradeTaxRate`, 기본 2%, `BigDecimal`/`CEILING`)과 경과 시간 기반 지연 보관료를 자동 정산합니다.
- **서버 UI (`sgui`) & Stale 복구**: `/bazaar` 마켓·정산함 GUI 및 `StaleDeliveryMonitor` 주기 탐지·관리자 수동 복구(`/bazaar admin stale`)를 제공합니다.

### 2. 다목적 외골격 슈트, 물리 무기고 & 전투 HUD (`/suit`, `suit:armory_station`)
- **단일 Polymer 캐리어 (`suit:exosuit_carrier`) & 물리 부품/코어 (`suit:suit_core`, `suit:suit_part`)**: 클라이언트 모드 없이 바닐라 클라이언트에 커스텀 아머/염색/트림·코어·부품·무기고 블록을 투영합니다.
- **완전 데이터 주도 부품 레지스트리 (`suit_part_definitions`, `V5`/`V6`) & 빈티지 불변 스펙**: 코어·장갑·추진·골격·포구·전술·소프트웨어 정의를 PostgreSQL에서 관리하고, 발급 시점 스펙과 출하 스냅샷을 NBT(`CUSTOM_DATA["suit"]`)와 DB(`suits`)에 영구 박제합니다(`INV-SPEC-IMMUTABLE`).
- **Polymer 무기고 설비 & 개인별 트랜잭션 `sgui` 워크벤치**: 월드 `suit:armory_station` 블록 우클릭으로 거래 가능한 물리 코어·부품·4부위 실물 갑옷(코어별 `ArmorConstraint` 적용)을 단일 PostgreSQL 트랜잭션과 `armory_deliveries`(`V6`) 기반으로 조립·재튜닝합니다(`INV-CORE-ONCE`, `INV-PART-CONSERVATION`).
- **`웅크리기 + F` 전투 모드 가상 핫바 (`INV-COMBAT-HUD-SAFE`)**: 실제 야생 인벤토리(0~8슬롯)를 변경하지 않는 서버사이드 가상 핫바 오버레이(`1=주장비, 2..N=전술/유틸, 9=해제`) 우클릭으로 발동합니다.
- **Impulse Thruster 물리 & 확정 사망 코어 파괴 (`INV-DEATH-LOOT-ONCE`)**: 차원별 대기 밀도(`AtmosphereProfile`) 추력·고도 페널티와 2~3스택 충전/지연 냉각을 제공하며, 확정 사망(`ServerPlayer.die` `HEAD`) 시 코어(`suits` + `suit_cores`)만 `DESTROYED`로 1회 영구 파괴하고 4부위 실물 갑옷과 `RECOVERABLE` 기능 부품을 1회 드롭합니다.

### 3. 데이터 주도 설계도, 동적 설정 & 암호화 키 (`config`, `blueprint`, `cipher`)
- **동적 시스템 파라미터 (`system_parameters`, `V4`)**: 무잠금 스냅샷(`AtomicReference`)으로 런타임 세율, 안전구역, 실드 단가, 대기 프로필, stale 임계치를 재시작 없이 변경하고 `parameter_audit_log`에 이력을 남깁니다(`COUNCIL`/`DEV_DEBUG` 권한 등급 분리).
- **설계도 코덱 (`suit_blueprints`)**: CRC32 체크섬이 포함된 `SBP1:<Base64Url>` 형식으로 슈트 설계도를 내보내기/가져오기/단종 처리합니다.
- **물리 암호화 키 (`suit:cipher_key`)**: 비소모 키 아이템(`Items.TRIAL_KEY` 투영) 기반 소유권 검증(`INV-CIPHER-KEY`), 1회 해독 완료 차단, Rekey(소유권/진행도 초기화) 및 물리 키 자동 발급을 지원합니다.

### 4. 통합 사회적 관계 및 O(1) IFF (`:social`, `V7`/`V7_1`/`V8_2`, `ADR-014`/`ADR-015`)
- **4계층 소셜 그래프**: 친구·차단(`social_friends`/`social_blocks`), 임시 파티/소대(`PartyManager`, 4~8인), 길드 커스텀 RBAC(8비트 권한 마스크: `ZONE_BUILD`·`ZONE_CONTAINER`·`ZONE_MANAGE`·`SHIP_PILOT`·`DIPLOMACY`·`TREASURY`·`RECRUIT`·`KICK`) 및 2단계 길드 초대(`guild_invitations`, `V8_2`), 상호 동의 기반 길드 외교(`ALLY`/`NEUTRAL`/`HOSTILE`/`WAR`), 기간제 용병 계약(`guild_mercenary_contracts`, 적대 길드 이중 고용 차단) 및 `GuildDisbandGuard` SPI를 제공합니다.
- **결정론적 O(1) IFF (`SocialIffResolver`, `INV-SOC-001 ~ 002`)**: `AtomicReference` 무잠금 스냅샷(`SocialSnapshotCache`, 단일비행 코얼레싱)으로 서버 스레드 DB I/O 0건의 결정론적 아군/적군 판정을 제공하며 야생·구역·슈트 전 경로에 집행되고 `FRIEND`는 전투·보호구역 IFF를 우회하지 않습니다.

### 5. 계층형 3D 보호구역 & 프로토스 플라즈마 방어막 (`:zone-protection`, `/zone`, `V8`/`V8_3`, `ADR-016`)
- **계층형 3D 공간 엔진 (`INV-ZONE-001 ~ 005`)**: 4종 형상(`DIMENSION`, `AABB_3D`, `CYLINDER_Y`, `POLYGON_2D_WITH_Y`), 6종 구역 타입(`MOTHERSHIP`, `ADMIN_PUBLIC`, `GUILD_SHIP`, `GUILD_OUTPOST`, `GUILD_SUBZONE`, `DIMENSION`), O(1) 청크 공간 인덱스(`ZoneSnapshotCache`), 가상 `MothershipSafezone` 하위 호환 브릿지를 제공합니다.
- **프로토스 플라즈마 방어막 5상태 머신 (`SHIELD_ENGAGED`)**: `SAFE_HARBOR`/`RESTRICTED`/`SHIELD_ENGAGED`/`DUEL_COMBAT`/`BREACHED` 상태 머신, 48시간 지연 Shield Timer(`zone_shield_schedules` + `shield_epoch` CAS, `V8_3`), 무잠금 20 TPS 실드 HP 엔진(`ZoneShieldCombatEngine`), SF 무기군 차등 배율, 자원 소모형 실드 배터리 충전(`/zone shield recharge`, 30초 락아웃·25% 재가동), 비대칭 벙커 방어/Lock-in CQB, 선체 보존형 약탈, 실시간 `ServerBossEvent` BossBar 및 `/zone view` 3D 파티클 시각화를 지원합니다.
- **자치 Sub-zone·정밀 `WITHDRAW_ONLY` 임대 & 19종 경계 방어 Mixin**: `CABIN_LEASE`/`DOCK_LEASE` 활성/조기 해지(24h `EVICTION_GRACE`) 배타 임대 보호 및 `WITHDRAW_ONLY` 반출 보장, 1회성 `ZoneEvictionHandler` SPI, 폭발·피스톤·디스펜서·드로퍼·크래프터·유체·용암·화재·호퍼·투사체·엔더진주·후렴과·무작위 텔레포트·말 인벤토리·아이템 줍기/드롭·위더/낙하블록/스펀지·컨테이너 19종 경계 방어 Mixin을 제공합니다.

---

## 기술 스택

| 구분 | 구성 요소 |
|---|---|
| **Platform** | Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4` |
| **Language / Runtime** | Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`), Java `25`, Gradle `9.8.2` |
| **Database** | PostgreSQL `16`, Exposed ORM `1.6.1`, Flyway `11.20.3` (`V1 ~ V8`, `V7_1`, `V8_1 ~ V8_4` + 롤백 `V4 ~ V8_4`), HikariCP `6.2.1` (Fabric JiJ 16개 중첩 JAR 번들링 & `verifyJarInJar` 검증) |
| **Server UI & Items** | `polymer-core` `0.18.7+26.3`, `sgui` `2.2.1+26.3` |
| **Testing** | JUnit `6.1.3` (단위 테스트 + 격리 PostgreSQL 통합/동시성 테스트 — 45개 스위트 `185/185`) |

---

## 프로젝트 구조 (5모듈 단방향 Gradle DAG — `ADR-014`)

```text
:core-design  ←  :social  ←  :zone-protection  ←  :combat-ballistics  ←  :suit-game
```

```text
suit/
├── core-design/        # 공용 DB(HikariCP/Flyway/Exposed, V1 users), ServerSessionGuard (스레드/세션 경계)
├── social/             # 친구·차단·파티·길드 RBAC·2단계 초대·외교·용병(V7/V7_1/V8_2), O(1) SocialIffResolver
├── zone-protection/    # 계층형 3D 구역(V8/V8_3), 프로토스 실드 엔진, 청크 공간 인덱스, 정책/임대/퇴거 SPI
├── combat-ballistics/  # (Stage 3 대기) TaCZ 기반 서버사이드 통합 탄도·총기·부착물 파이프라인
├── suit-game/          # Fabric 통합 엔트리포인트(Suit.kt, JiJ 16 JAR), 바자, 외골격 슈트·무기고·암호키, 구역 집행,
│                       # 24종 Mixin(슈트 5종 + 구역 방어 19종), /balance·/bazaar·/suit·/zone, sgui, V2~V6·V8_1·V8_4
├── scripts/            # code_map.py (심볼/아웃라인/불변조건 탐색), setup-cloud-env.sh (클라우드 테스트 DB 부트스트랩)
├── STRUCTURE.md        # 5모듈 DAG·핵심 파일·명령어 1장 구조 지도
└── AGENTS.md           # AI 에이전트 규칙 단일 진실 원천 (SSOT)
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
# 전체 단위·통합 테스트 및 빌드 (격리 테스트 DB 설정 시 45개 스위트 전체 실행)
./gradlew test build --no-daemon

# 코드 탐색 도우미 (5모듈 요약 / 아웃라인 / 심볼 / 참조 / 불변조건)
python3 scripts/code_map.py summary

# diff 공백 및 충돌 마커 점검
git diff --check
```

---

## 로드맵 현황 (`ADR-011 ~ ADR-019` 반영)

- [x] **Phase 0**: Fabric + Kotlin + PostgreSQL/Flyway 기반 및 스레드/세션 경계 구축 (`V1`)
- [x] **Phase 1**: 바자 코어(지정가/즉시 거래, 에스크로, 정산함, 지연 보관료, P0 동시성, `V2`)
- [x] **Phase 2 & Pre-Phase 3 Hardening**: 표준 슈트 Mk.1 MVP(`V3`), Impulse 비행, 모선 안전구역, Permadeath 루프, `PROD` DB 가드(`A-05`), `ServerSessionGuard`
- [x] **Phase 2.5**: 데이터 주도 설계도(`SBP1:`)·동적 설정(`V4`)·캐리어 모델·물리 암호화 키/Rekey 명령어
- [x] **Phase 3A-1 & 3A-1.5**: 데이터 주도 부품 레지스트리(`V5`), 물리 코어/부품·4부위 갑옷, Polymer 무기고 워크벤치 단일 TX 원자성(`armory_deliveries`, `V6`), `웅크리기+F` 가상 핫바 전투 모드, 확정 사망 코어 영구 파괴 + 1회 드롭, 글리치 감사 `CRITICAL`/`HIGH`/`MEDIUM` 하드닝
- [x] **Phase 3P Stage 0 ~ 2 (`ADR-014 ~ ADR-016`)**: 5모듈 Gradle DAG 전환(`Stage 0`) · `:social` 4계층 소셜/길드 RBAC/외교/용병/O(1) IFF(`Stage 1`, `V7`/`V7_1`) · `:zone-protection` 계층형 3D 보호구역·프로토스 플라즈마 방어막·실드 배터리·정밀 `WITHDRAW_ONLY` 임대·경계 방어 Mixin(`Stage 2`, `V8`)
- [x] **2026-12-03 5모듈 전수 감사 하드닝·최적화 (57/57 전 항목 완료)**: 전역 락 DAG(`users FOR NO KEY UPDATE`)·`PROD` fail-closed 부트스트랩/종료 드레인·Fabric JiJ 16개 JAR 번들링(`verifyJarInJar`)·`V8_1 ~ V8_4` 마이그레이션(+롤백)·구역 방어 Mixin 19종 확장(총 24종)·핫패스 배치/무할당 최적화 (**45개 스위트 `185/185` 통과, `36/36 INV-* VERIFIED`**)
- [ ] **Phase 3P Stage 3 (다음 최우선 예정 — `:combat-ballistics`)**: TaCZ 총기 이론 기반 서버사이드 가상 탄도체·히트박스·`armor_ignore`·엄폐물 관통·실물 탄약/재장전(`F`)/ADS/5부착물·탄환 전용 i-frame 우회·150ms 핑 보정(`V9`) 및 `SuitWeaponController`/실드 배율 흡수 통합
- [ ] **Phase 3M (예정 — `ADR-017` 3계층 독립 JAR 전환)**: `suit-core`(7대 공식 API · 모듈별 독립 Flyway `flyway_history_<module>`) + Service 10 + Feature 5 = 표준 16개 독립 Fabric JAR 분리 및 선택적 Capability 조합 기반 구축
- [ ] **Phase 3A-2 (예정)**: 나노입자 제3 자원, 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK`, `ARMORY_GANTRY`, `REMOTE_PARTS_SUMMON`), 다목적 비전투 유틸리티 슈트 모듈 기초
- [ ] **Phase 3B (예정 — `ADR-018`)**: `suit-storage`(DB 가상 Cargo·모선 개인 Cargo 작위 확장/범죄 제재·길드 `BREACHED` 약탈 + Item 내부 저장소), `suit-vessel-core`/`suit-mothership`(은행·바자·의회·조선소 허브), `suit-research`(모선 시즌 전역 기술 해금 & EULA 준수 현금 후원 가속), 길드 함선·소형 개인정·비정형 경매장, `suit-industry`(노-레드스톤 Polymer 산업 설비)
- [ ] **Phase 4 (예정 — `ADR-019`)**: `suit-news-quest`(선-에스크로 계약형 퀘스트 + 3축 뉴스/스폰서 광고), `suit-construction`(틱 분할 청사진·제한적 구조물 이설 및 DB Cargo 단말기 `Unbind`), `suit-robotics`(고정 터렛·Cymaera 프로시저럴 스파이더 로봇·가상 궤도 격납고 순차 투하·3단계 LOD·`[opt: suit-storage]` 보급 포드·`[opt: suit-exosuit]` 하우스 파티 프로토콜 자율 슈트), `suit-planets`(등급별 행성·공장 AI 2-Tier·의회·대격변 소프트 시즌)

---

## 개발 규칙 및 문서

프로젝트의 구조, 아키텍처, 불변조건(`INV-*`), 로드맵, Git Flow 브랜치 전략은 아래 문서를 기준으로 관리됩니다.
- [STRUCTURE.md](STRUCTURE.md): 5모듈 DAG·핵심 파일·탐색/빌드 명령어 1장 요약
- [AGENTS.md](AGENTS.md): 프로젝트 규칙 단일 진실 원천 (SSOT)
- [.agent/memory/context.md](.agent/memory/context.md): 현재 구현·검증 활성 상태
- [.agent/plans/roadmap.md](.agent/plans/roadmap.md): 단계별 로드맵 및 남은 태스크
- [.agent/architecture.md](.agent/architecture.md): 스레드·트랜잭션·DB·모듈 경계
- [.agent/invariants.md](.agent/invariants.md): 36개 도메인 불변조건 및 추적표
- [.agent/git/workflow.md](.agent/git/workflow.md): Git Flow 및 커밋/PR 규칙

---

## 라이선스

`All-Rights-Reserved` (자세한 내용은 [`fabric.mod.json`](suit-game/src/main/resources/fabric.mod.json)을 참고하세요.)
