# Architecture Spec: 3계층 독립 JAR 모듈 아키텍처 (Core + Service + Feature)

- **상태**: Approved (Design Baseline — `/grill-me` 3라운드 합의, `ADR-017`)
- **작성일**: `2026-12-03`
- **관련 로드맵 Phase**: `Phase 3M` (`Phase 3P Stage 3 :combat-ballistics` 완료 직후 착수)
- **선행 문서**: [decisions.md](../memory/decisions.md) (`ADR-014 ~ ADR-017`), [platform_foundation_plan.md](../plans/platform_foundation_plan.md), [expansion_systems_spec.md](expansion_systems_spec.md)

> **[구현 기준선 동기화 — `develop` @ `3400638` (PR #30)]**: `Phase 3M` 전환 이후 **14개 프로덕션 독립 Fabric JAR**(`Core 1 + Service 11 + Feature 2` + Phase 4 예정 4종 = 최종 **18 JAR**, + 테스트 전용 `:suit-integration-tests`)으로 운영 중입니다. **14 Flyway 도메인 / 31 마이그레이션 + 31 롤백 SQL**, `LegacyFlywayMigrationBridge.REQUIRED_LEGACY_VERSION = "8.4"`, `ModuleLifecycleState` **8단계**(`DISCOVERED→CONTENT_REGISTERED→INITIALIZED→SCHEMA_READY→ACTIVE→DRAINING→STOPPED/FAILED`), **총 29종 Mixin**(`core` 1 · `zone` **20** · `combat` 2 · `storage` 1 · `exosuit` 5), **`:suit-core` JiJ 13개**, **PROD fail-closed 7모듈**(`core`/`social`/`zone`/`combat`/`research`/`ops`/`guild-ships`). Zanzibar는 `social V4`/`zone V3` 물리 백필 대신 `ExternalRelationResolver` 무잠금 위임(`social V1~V3`, `zone V1~V2` 유지)으로 구현되었습니다.

---

## 1. 목적 및 범위 (Scope)

현재 Suit는 `Phase 3P Stage 0 ~ 2` 기준 5개 Gradle 서브모듈(`:core-design ← :social ← :zone-protection ← :combat-ballistics ← :suit-game`)을 단일 `suit.jar`(Fabric Jar-in-Jar)로 패키징해 운용하고 있다. 그러나 `Storage`, `Mothership`, `Research`, `News/Quest`, `Construction`, `Robotics(Turret/Spider/House Party)` 등 대규모 도메인 확장이 예정되면서 다음 구조적 요구가 발생했다.

1. **진짜 독립 JAR 배포 및 선택적 조합(Optional Runtime Composition)**: 서버 운영자 또는 모듈 개발자가 필요한 기능 JAR만 `mods/`에 투입해 조합할 수 있어야 한다. 예를 들어 `suit-robotics.jar`는 `suit-storage.jar`가 없어도 단독으로 로드·구동되며, `suit-storage.jar`가 함께 로드될 때만 스파이더 로봇의 보급용 Storage 포드 기능이 자동 활성화된다.
2. **Core 공용 인프라 일원화**: 모듈 로더/의존성 조정, 이벤트 버스, 엔티티/Polymer 레지스트리, 영속 데이터(DB/NBT), 권한/소유권, 경제 원장, GUI/상호작용 API를 `suit-core` 단일 계약으로 표준화한다.
3. **모듈별 독립 DB 진화**: 선택적 JAR 조합 시 단일 전역 `V1..Vn` Flyway 히스토리 테이블은 버전 갭·순서 충돌(`Validate failed`)을 일으키므로 모듈별 독립 Flyway 히스토리로 분리한다.

- **비범위 (Out of Scope)**:
  - `Phase 3P Stage 3 (:combat-ballistics)` 구현 전 즉시 코드 이동은 수행하지 않는다. 먼저 Stage 3를 현 5모듈 구조에서 완료·검증한 뒤 `Phase 3M`에서 3계층 독립 JAR 전환을 수행한다.
  - JVM 런타임 핫리로드(서버 무중단 JAR 교체) 및 커스텀 ClassLoader 기반 플러그인 로더는 Fabric Mixin 사전 주입 제약과 충돌하므로 채택하지 않는다.

---

## 2. Fabric 네이티브 독립 JAR & Core 7대 API 아키텍처

### 2.1. 런타임 로딩 원칙 (No Custom ClassLoader — Mixin 100% 호환)
- 모든 모듈은 단일 모노레포 Gradle 멀티프로젝트에서 각각 독립된 Fabric Mod JAR(`suit-<module>-<version>.jar`)로 빌드된다.
- **로딩 및 Mixin 주입**: Fabric Loader가 `mods/` 내 각 모듈의 `fabric.mod.json`(`depends` 필수 의존성 / `suggests` 선택 의존성 / `mixins` 선언)을 표준 부트스트랩 단계에서 해석한다.
- **모듈 등록 (`suit:module` Entrypoint)**: 각 모듈은 `fabric.mod.json`에 `suit:module` 커스텀 엔트리포인트(`SuitModuleBootstrap`)를 선언하고, `suit-core`가 `SERVER_STARTING` 이전에 위상 정렬(Topological Sort) 순서대로 모듈을 초기화한다.
- **선택적 Capability 바인딩 (`CapabilityRegistry`)**:
  - 모듈 간 직접 클래스 참조는 필수 의존성(`depends`)에만 허용한다.
  - 선택 연동(`suggests`)은 `suit-core`의 `CapabilityRegistry` 또는 `FabricLoader.getInstance().isModLoaded("<modid>")`로 보호된 어댑터(Bridge) 클래스를 통해서만 바인딩한다. 미설치 모듈의 클래스는 절대 eager-load 하지 않아 `NoClassDefFoundError`를 원천 방지한다.

### 2.2. `suit-core` 7대 공식 API 계약

| # | Core API | 핵심 인터페이스 / 책임 | 기존 코드 매핑 및 불변조건 계승 |
|---|---|---|---|
| 1 | **Module Loader / Dependency Manager** | `SuitModuleRegistry`, `CapabilityRegistry`, `ModuleLifecycleState` **8단계**(`DISCOVERED → CONTENT_REGISTERED → INITIALIZED → SCHEMA_READY → ACTIVE → DRAINING → STOPPED / FAILED`), 필수/선택 의존성 검증 및 위상 정렬 부트스트랩 | `Suit.kt` fail-closed `SERVER_STARTING` 부트스트랩·`SERVER_STOPPING` `managedBlock` 드레인 계승 |
| 2 | **Event Bus** | `SuitEventBus`: 스레드 경계가 타입으로 명시된 2종 채널 — `ServerSyncEvent`(서버 스레드 동기·취소 가능, 20 TPS 핫패스) / `DomainAsyncEvent`(DB 커밋 후 `ioScope` 비동기 브로드캐스트, 뉴스·통계·감사 연동) | `INV-THR-001 ~ 002` 스레드 경계 컴파일/런타임 검증 |
| 3 | **Entity / Polymer Registry** | `SuitEntityRegistry`, `SuitContentRegistry`: Polymer 블록·아이템·가상 Display Entity 팩토리, 모듈 네임스페이스(`suit:<module>_<id>`) 중복 등록 fail-fast, 서버사이드 패킷 프로젝션 헬퍼 | `SuitItems`, `ArmoryStationBlock` 등 Polymer 등록 표준화 |
| 4 | **Persistent Data API** | `SuitPersistenceApi`: 공유 HikariCP/PostgreSQL 풀, **모듈별 독립 Flyway 실행기(`flyway_history_<module>`)**, `dbQuery`(`SuitTransaction`, 순수 JDBC — `ADR-025`) 서버 스레드 차단 가드, 버전 태깅된 Item `CUSTOM_DATA` 코덱(`SuitDataCodec`) | `DatabaseManager`, `DatabaseConfig`, `ServerSessionGuard`, `PROD` fail-closed 가드 (`ADR-005/007/009`) |
| 5 | **Permission / Ownership API (`ADR-021` 개정)** | `SuitAuthzApi`(`SuitPermissionApi` 통합), `SuitOwnershipApi`: `CommandSourceStack.getPlayerOrException()` 신원 추출(`INV-IDN-001`), **`:suit-core` 내장 Zanzibar ReBAC 엔진**(`authz_relation_tuples` · `union`/`intersection`/`exclusion`/`tupleToUserset` · `expires_at` · `Zookie` 일관성 토큰 · `fabric-permissions-api-v0` 브릿지로 LuckPerms 대체; 길드 RBAC·구역 ACL은 `ExternalRelationResolver` 무잠금 위임) | `GuildDisbandGuard`, `ZoneDuelVerifier`, `SocialIffResolver` SPI 및 전 모듈 권한 일원화 |
| 6 | **Economy API** | `SuitEconomyApi`: `users` 원장(`balance >= 0`, `FOR NO KEY UPDATE` 전역 락 DAG 최상위), 원자적 입출금·에스크로 예약·동적 세율/파라미터 조회 포트 (`ShieldBatteryCostProvider` 등 통합) | `UsersTable`, `UserRepository`, `DynamicParameterRegistry`, `INV-CNC-002`, `INV-CONS-001` |
| 7 | **GUI / Interaction API** | `SuitGuiApi`, `SuitTelemetryApi`: `sgui` 트랜잭션 세션 수명주기 래퍼(`refreshGeneration`, 2차 홉 세션 재검증 `INV-THR-003`), 디자인 컬러 토큰·ActionBar/BossBar 채널 중재(`Stage 4 core-design` 통합), 3D 파티클/단말기 상호작용 표준 | `ServerSessionGuard`, `sgui` 공통 가드, 구 `:core-design` 디자인 언어 흡수 |

---

## 3. 표준 18모듈 카탈로그 및 단방향 의존성 DAG (`ADR-017` + `ADR-021` 확장)

`Core 1 + Service 12 + Feature 5 = 최종 18모듈` 구성으로, 모든 선택 로딩 및 조합 축을 독립 JAR로 분리한다. *(현재 `develop` @ `3400638` 구현: **Core 1 + Service 11 + Feature 2 = 14개 프로덕션 JAR**, Phase 4 예정 4종 미구현.)*

### 3.1. 계층별 모듈 카탈로그

| 계층 | 모듈 ID (`Gradle` / JAR) | 핵심 책임 | 필수 의존 (`depends`) | 주요 선택 연동 (`suggests`) |
|---|---|---|---|---|
| **Core (1)** | `suit-core` | 7대 Core API, **Zanzibar ReBAC 엔진(`core V2`, `fabric-permissions-api-v0` 공급)**, DB 풀/모듈별 Flyway, `users` 원장, `system_parameters`, 스레드/세션 가드, 디자인 토큰 | Fabric API, Kotlin, Polymer, sgui | — |
| **Service (1)** | `suit-social` | 친구·차단·파티·길드 직책(`V1~V3` 유지 · `ExternalRelationResolver("guild")` 위임)·2단계 초대·외교·용병·O(1) IFF | `suit-core` | — |
| **Service (2)** | `suit-zone` | 계층형 3D 보호구역·Zanzibar 위임 ACL/임대(`V1~V2` 유지 · `ExternalRelationResolver("zone")`)·프로토스 플라즈마 방어막·실드 배터리·`WITHDRAW_ONLY` 임대·20종 경계 Mixin | `suit-core`, `suit-social` | `suit-storage` (만료 임대 퇴거 이관) |
| **Service (3)** | `suit-combat` | EULA 준수 서버사이드 SF 가상 탄도체·히트박스·`armor_ignore`·엄폐 관통·SF 탄약/장전/5부착물·i-frame/핑보정(`ADR-020` 체감 어댑터 분리) | `suit-core`, `suit-social`, `suit-zone` | `suit-economy` (SF 탄약 바자 상장) |
| **Service (4)** | `suit-storage` | 2계층 저장소: DB 가상 Cargo/선반(3단계 `DELIVERING`·모선 작위/범죄 제재·길드 `BREACHED` 약탈) + Item 내부 컴포넌트 저장소(중첩 깊이 1) | `suit-core` | `suit-social`, `suit-zone` (함선/거점 접근·`BREACHED` 약탈 판정) |
| **Service (5)** | `suit-economy` | 바자(지정가/즉시·에스크로·정산함·지연 보관료), 중앙은행(부분지급준비), 비정형 경매장, 공장 AI 2-Tier | `suit-core` | `suit-storage` (몰수 자산 공공 경매 연동), `suit-research`, `suit-mothership` (거래세 국고 적립) |
| **Service (6)** | `suit-vessel-core` | 공통 함선 기반: 함선 코어·함교·차원추진기(워프/잔류 파동)·방어막 브릿지·가상 격납고 포트 | `suit-core`, `suit-social`, `suit-zone` | `suit-storage` (함선 Cargo), `suit-combat` (함선 무장) |
| **Service (7)** | `suit-mothership` | 모선 허브: 공통 함선 기반 + 의회(개인 1인 1표/직책 임명/`ADR-024` `-10.0` 미만 외교 사면 거래)·**모선 공공 국고(`V3`)**·조선소(신규 함선 건조)·공공 서비스 마운트(상시 `1.0` 보안 구역) | `suit-core`, `suit-zone`, `suit-vessel-core` | `suit-economy`, `suit-storage`, `suit-research`, `suit-news-quest` |
| **Service (8)** | `suit-research` | 모선 시즌 전역 기술 해금(Global Tech Tree), `ResearchGate` SPI, 시간+기여 진행, EULA 준수 현금 후원 가속(Pacing Cap·영구 코스메틱) | `suit-core`, `suit-mothership` | `suit-economy`, `suit-news-quest` (연구 퀘스트/해금 속보) |
| **Service (9)** | `suit-news-quest` | 계약형 퀘스트(유저/길드/공장 선에스크로 + NPC 고정 + **3대 이벤트 캠페인 아키타입 `V3`**), 크로니클러 AI/전속 기자/플레이어 언론, 광고비 스폰서 퀘스트 | `suit-core` | `suit-mothership`, `suit-social`, `suit-storage`, `suit-research` |
| **Service (10)** | `suit-ops` | **2트랙 사법 제재 원장(`SYSTEM_*` vs `CIVIC_*`)**, **4대 `DELIVERING` 통합 복구기**, **도메인 서킷 브레이커**, **스태프 Vanish/읽기전용 감찰**, **Prometheus 익스포터**, **3계층 거버넌스 이벤트 스케줄러** | `suit-core` | `suit-economy`, `suit-mothership`, `suit-news-quest`, `suit-storage`, `suit-zone`, `suit-research`, `suit-exosuit`, `suit-vessel-core` |
| **Service (11)** | `suit-discord` | **무의존 Java 25 `HttpClient` Discord REST v10**(Gateway WebSocket 유예), **PostgreSQL `discord_outbox`**, **OTP 1:1 계정 연동**, **Zanzibar 역할 동기화**, **예약 이벤트/뉴스 피드**, **`MC UUID + Zookie` 이중검증 운영 봇** | `suit-core` | `suit-ops`, `suit-news-quest`, `suit-mothership`, `suit-research`, `suit-social` |
| **Service (12)** | `suit-construction` *(Phase 4 예정)* | 오픈 건축 청사진 틱 분할 자동 시공, 제한적 구조물 텔레포트 이설(바닐라 상자 제외·DB Cargo Unbind·교전 차단) | `suit-core`, `suit-zone` | `suit-economy` (바자 즉시 자재 조달), `suit-storage` (단말기 Unbind), `suit-research` |
| **Feature (1)** | `suit-exosuit` | 다목적 외골격 슈트 캐리어·물리 무기고 워크벤치·암호키·나노입자·4대 전개 모드·전투/유틸 가상 핫바·Permadeath | `suit-core`, `suit-social`, `suit-zone`, `suit-combat` | `suit-storage` (슈트 내부 저장소), `suit-research`, `suit-economy` |
| **Feature (2)** | `suit-guild-ships` | 길드 함선(마인팜)·소형 개인정·승선권/객실 임대·선체 영속/모듈 파손 결투·조선소 건조 연동 | `suit-core`, `suit-social`, `suit-zone`, `suit-vessel-core` | `suit-mothership` (조선소), `suit-storage`, `suit-research` |
| **Feature (3)** | `suit-robotics` *(Phase 4 예정)* | 고정형 터렛·Cymaera 프로시저럴 IK 스파이더 로봇(AA/자폭/로켓추진)·가상 궤도 격납고/순차 투하·3단계 LOD·`ADR-024` 고보안 응징 AI 슈트 강하 | `suit-core`, `suit-social`, `suit-zone`, `suit-combat` | **`suit-storage` (보급 스파이더)**, **`suit-exosuit` (하우스 파티 프로토콜)**, `suit-vessel-core` (궤도 투하), `suit-research` |
| **Feature (4)** | `suit-industry` *(Phase 4 예정)* | 노-레드스톤 Polymer 산업 설비 블록(수경 농장·정련기·조립기·촉매 배양기) 시간차 지연 연산 | `suit-core`, `suit-zone` | `suit-guild-ships`, `suit-storage`, `suit-economy`, `suit-research` |
| **Feature (5)** | `suit-planets` *(Phase 4 예정)* | 저/중/고위험 외부 행성 차원·`ADR-024` 모선 궤도 보안 등급(`1.0~0.0`/무법 3~4권역 압축)·개인 보안 등급(`-20.0~+5.0`)/속죄 4트랙·환경 기믹·마도공학 촉매·보존 문화재·시즌 말 대격변 사전 공작 & 방어전 계승형 소프트 시즌 | `suit-core`, `suit-zone`, `suit-vessel-core` | `suit-mothership`, `suit-research`, `suit-news-quest`, `suit-construction`, `suit-robotics`, `suit-ops` |

> *동기화 기준*: 구현된 14개 모듈의 `depends` 및 `suit-storage`·`suit-ops`·`suit-discord`의 `suggests`는 각 `fabric.mod.json` 선언과 1:1 일치한다(`BK-007` `suit-vessel-core → suit-social`, `BK-075` `suit-ops` `suggests` `suit-vessel-core` 반영; `suit-discord ↔ suit-ops`는 `suit-discord` 측 단방향 `suggests`). 그 외 행의 `suggests`는 설계 기준선상 선택 연동 대상을 함께 표기한다.

### 3.2. 계층 간 의존성 DAG

```mermaid
flowchart TD
    Core["suit-core (7대 API · 단일 원장 Zanzibar · 모듈별 Flyway · users 원장)"]

    subgraph Services["Service Modules (12)"]
        Social["suit-social"]
        Zone["suit-zone"]
        Combat["suit-combat"]
        Storage["suit-storage"]
        Economy["suit-economy"]
        Vessel["suit-vessel-core"]
        Mothership["suit-mothership"]
        Research["suit-research"]
        NewsQuest["suit-news-quest"]
        Ops["suit-ops"]
        Discord["suit-discord"]
        Construction["suit-construction"]
    end

    subgraph Features["Feature Modules (5)"]
        Exosuit["suit-exosuit"]
        GuildShips["suit-guild-ships"]
        Robotics["suit-robotics"]
        Industry["suit-industry"]
        Planets["suit-planets"]
    end

    Social --> Core
    Zone --> Social
    Combat --> Zone
    Storage --> Core
    Economy --> Core
    Vessel --> Zone
    Vessel --> Social
    Mothership --> Vessel
    Research --> Mothership
    NewsQuest --> Core
    Ops --> Core
    Discord --> Core
    Construction --> Zone

    Exosuit --> Combat
    GuildShips --> Vessel
    GuildShips --> Social
    Robotics --> Combat
    Industry --> Zone
    Planets --> Vessel

    Ops -. "opt: 캠페인 퀘스트/국고" .-> NewsQuest
    Ops -. "opt: 모선 국고/의회" .-> Mothership
    Discord -. "opt: 운영/일정/피드" .-> Ops
    Robotics -. "opt: 보급 포드" .-> Storage
    Robotics -. "opt: 하우스 파티" .-> Exosuit
    Exosuit -. "opt: 슈트 내부 창고" .-> Storage
    Construction -. "opt: Cargo Unbind" .-> Storage
    Robotics -. "opt: 기술 게이트" .-> Research
```

> 실선은 필수(`depends`), 점선은 선택적 Capability 연동(`suggests`)의 대표 예시를 나타낸다. 모든 Service/Feature 모듈은 암묵적으로 `suit-core`에 의존하며, 하위 계층에서 상위 계층으로의 역의존은 금지된다.

---

## 4. 모듈별 독립 Flyway 마이그레이션 & 전역 락 DAG

### 4.1. 모듈별 독립 Flyway 히스토리 테이블
선택적 JAR 조합을 지원하려면 전역 `flyway_schema_history` 단일 테이블 대신 **모듈별 독립 히스토리 테이블**을 사용해야 한다.

- **규칙**:
  - 각 모듈 `<id>`는 `classpath:db/migration/<id>` 경로에 자체 `V1__*.sql`, `V2__*.sql` 마이그레이션과 `db/rollback/<id>/V*__rollback.sql`을 소유한다.
  - `suit-core`의 `SuitPersistenceApi`는 위상 정렬된 모듈 순서대로 Flyway를 실행하며, 각 모듈에 전용 히스토리 테이블 `flyway_history_<module_id>`를 할당한다(예: `flyway_history_core`, `flyway_history_storage`, `flyway_history_robotics`).
  - 테이블 접두사 네임스페이스를 강제한다(`core_`/`users`/`authz_*`, `social_*`, `zone_*`, `combat_*`, `storage_*`, `bazaar_*`/`bank_*`, `vessel_*`, `mothership_*`, `research_*`, `quest_*`/`news_*`, `ops_*`, `discord_*`, `construction_*`, `suit_*`, `robotics_*`, `industry_*`, `planet_*`).
  - **크로스 모듈 외래키 제한**:
    - 필수 의존성 대상(`users.uuid`, `guilds.id`, `zones.id` 등)에 대해서만 DB FK를 허용한다.
    - 선택 의존성(`suggests`) 대상에는 물리 DB FK를 두지 않고 논리 참조 키(`external_ref_type`, `external_ref_id`)와 애플리케이션 수준 정합성 검증을 사용한다.
- **기존 `V1 ~ V8.4` 레거시 스키마에서 `Phase 3M` 전환 절차** *(현재 구현: **14 Flyway 도메인 / 31 마이그레이션 + 31 롤백 SQL**)*:
  - 신규 DB: 모듈별 `V1`부터 위상 정렬 순서대로 즉시 생성.
  - 기존 운영/스테이징 DB(`flyway_schema_history`에 `V8.4`까지 적용 상태): `LegacyFlywayMigrationBridge`(`REQUIRED_LEGACY_VERSION = "8.4"`, 미완료 레거시는 fail-closed 차단)가 기존 테이블 존재를 검증한 뒤 기존 모듈의 각 `flyway_history_<module>`을 baseline으로 기록하는 1회성 idempotent 전환을 수행하고, 이후 신규 마이그레이션부터 모듈별 독립 버전으로 진화한다.

### 4.2. 전역 데드락 방지 락 DAG 확장
기존 5모듈 전역 락 순서(`ADR-016` + 감사 `H-01/H-02`)를 18모듈(`ADR-021`)로 확장한다:
```text
users (FOR NO KEY UPDATE)
  → mothership_treasury (FOR NO KEY UPDATE / FOR UPDATE)
    → guilds (canonical FOR UPDATE)
      → vessels / zones (parent→child / canonical FOR UPDATE)
        → authz_relation_tuples (canonical key FOR UPDATE)
          → domain roots (ops_scheduled_events / ops_sanctions / bazaar_orders / storage_containers / quest_contracts / research_nodes / robotics_hangars)
            → child ledgers / deliveries / discord_outbox (FOR UPDATE)
```
모든 잔고 차감 서비스(`economy`, `zone`, `exosuit`, `storage`, `research`, `news-quest`, `ops`, `construction`, `guild-ships`)는 반드시 `SuitEconomyApi`의 `users FOR NO KEY UPDATE`를 최상위에서 획득한다.

---

## 5. `Phase 3M` 점진 전환 계획 (기존 5모듈 → 현재 14 JAR / 최종 18 JAR)

`Phase 3P Stage 3 (:combat-ballistics)` 완료·검증 직후 수행하는 `Phase 3M`의 리팩토링 매핑 *(역사적 전환 기록 — 현재 `develop` @ `3400638` 기준 14개 프로덕션 JAR 완료)*:

| 기존 5모듈 | `Phase 3M` 전환 대상 | 비고 |
|---|---|---|
| `:core-design` | `suit-core` | 7대 Core API 확장 (`ModuleRegistry`, `EventBus`, `EntityRegistry`, `PersistenceApi`, `PermissionApi`, `EconomyApi`, `GuiApi`) + `system_parameters` 이관 |
| `:social` | `suit-social` | 독립 Fabric JAR화 + `SuitPermissionApi` 구현체 등록 + `flyway_history_social` |
| `:zone-protection` | `suit-zone` | 독립 Fabric JAR화 + 구역 방어 **20종 Mixin** 모듈 내부 이관(전체 **29종 Mixin**: `core` 1·`zone` 20·`combat` 2·`storage` 1·`exosuit` 5) + `flyway_history_zone` |
| `:combat-ballistics` | `suit-combat` | 독립 Fabric JAR화 + `CombatResolutionPipeline` 노출 + `flyway_history_combat` |
| `:suit-game` (바자) | `suit-economy` | 바자 원장·정산함·`sgui` 분리 + `flyway_history_economy` |
| `:suit-game` (슈트/무기고/암호키) | `suit-exosuit` | 슈트 5종 Mixin·무기고·암호키 분리 + `flyway_history_exosuit` |
| `:suit-game` (모선 브릿지) | `suit-vessel-core` + `suit-mothership` | `MothershipSafezone` 브릿지 이관 및 공통 함선/모선 골격 설립 |
| (신규) | 완료: `suit-storage`, `suit-research`, `suit-news-quest`, `suit-ops`, `suit-discord`, `suit-guild-ships` / Phase 4 예정: `suit-construction`, `suit-robotics`, `suit-industry`, `suit-planets` | `Phase 3M` 이후 독립 JAR 모듈로 순차 구현 |

- **패키징 배포 형태**: Gradle 루트 태스크(`assembleModules`, `verifyModuleJars`)가 현재 **14개 프로덕션 독립 JAR**(Phase 4 예정 4종 포함 시 최종 **18 JAR**, PROD fail-closed **7모듈**)을 `build/distributions/modules/`에 산출하며, 공식 서버 배포 편의를 위해 `suit-core`에 **13개 공유 런타임 의존성**을 JiJ 번들링(`verifyCoreJarInJar`)하여 나머지 모듈 JAR을 경량화한다.

---

## 6. 영향받는 불변조건 및 추적표 (`invariants.md` 등록 완료)

| Invariant ID | 규칙 정의 | 구현 / 검증 경계 | 검증 테스트 |
|---|---|---|---|
| **INV-MOD-001** | **선택적 모듈 격리 (Optional Capability Isolation)**: `suggests` 대상 모듈 JAR이 로드되지 않아도 모듈은 `NoClassDefFoundError` 없이 정상 기동하며, 해당 선택 기능만 비활성화된다. | `SuitModuleRegistry`, `CapabilityRegistry`, 어댑터 격리 바인딩 | `suit-robotics` 단독 로드 / `+suit-storage` / `+suit-exosuit` 조합 부트스트랩 테스트 |
| **INV-MOD-002** | **모듈별 독립 Flyway 무결성**: 임의의 유효 모듈 부분집합으로 기동하거나 추후 신규 모듈 JAR을 추가해도 `flyway_history_<module>` 간 버전 충돌이 없으며, 모든 모듈은 롤백 SQL과 위상 정렬 순서를 준수한다. | `SuitPersistenceApi`, `flyway_history_<module>` | 부분집합 조합 마이그레이션 + 후행 모듈 추가 + 롤백 재적용 PostgreSQL 통합 테스트 |
| **INV-MOD-003** | **전역 스레드·락 DAG 보존**: 모든 독립 모듈은 `INV-THR-001 ~ 003`과 확장된 전역 락 DAG(`users FOR NO KEY UPDATE` 최상위)를 위반하지 않으며 `PROD` 부트스트랩 fail-closed 및 종료 드레인을 준수한다. | `SuitEventBus`, `SuitPersistenceApi`, `SuitEconomyApi`, `ModuleLifecycleState` | 크로스 모듈 동시성 데드락 회귀 테스트 + 종료 드레인 통합 테스트 |
