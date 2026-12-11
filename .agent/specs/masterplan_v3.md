# [마스터플랜] 우주 SF 판타지 서버 통합 구축 마스터플랜 (v3.6 — `ADR-011 ~ ADR-024` 반영, `develop` @ `3400638` / PR #30 동기화)

> 세부 실행 로드맵은 [roadmap.md](../plans/roadmap.md), 멀티모듈 플랫폼 설계서는 [platform_foundation_plan.md](../plans/platform_foundation_plan.md), 3계층 독립 JAR 아키텍처는 [modular_jar_architecture_spec.md](modular_jar_architecture_spec.md), 신규 확장 시스템 명세는 [expansion_systems_spec.md](expansion_systems_spec.md), 궤도 보안·대격변 공작 명세는 [orbital_security_and_cataclysm_spec.md](orbital_security_and_cataclysm_spec.md), 현재 활성 검증 상태는 [context.md](../memory/context.md)를 기준으로 합니다.

## 1. 프로젝트 비전 및 핵심 철학

본 프로젝트는 바닐라 클라이언트 무결성을 완벽히 유지(Server-side Fabric 중심, Minecraft `26.3` Unobfuscated — 전역 전 버전 동결)하면서, MMORPG의 고질적인 문제인 인플레이션, 후발 주자 진입 장벽, 고인물 경제·정치 독점을 구조적으로 해결하는 **살아있는 SF 가상 사회**(기술 개척·경제 순환 중심) 구축을 목표로 한다.

- **결정론적 안정성 + AI 자율성 분리**: 경제 트랜잭션과 물리 법칙은 철저한 PostgreSQL SSOT·트랜잭션·룰 엔진으로 보장하고, 거시 경제 시장 조성(공장 AI) 및 공개 원장 기반 중립 연대기(크로니클러 AI)에만 LLM(Hermes, `[향후 계획]`)을 배치하여 환각·경제 붕괴·비밀 정보 유출을 원천 차단한다.
- **엄격한 정합성 보장**: 금융권 원장 수준의 도메인 불변조건(`INV-*`, 현재 **`60/60 VERIFIED`**)과 실제 경쟁 요청 기반 P0 동시성 테스트를 기반으로 시스템 신뢰성을 확보한다.
- **대격변 소프트 시즌 · 위험-보상 사다리 & 경쟁/분업 생태계 (`ADR-012`, `ADR-018`, `ADR-024`)**: 시즌 말 대격변 방어전(Phase 4부터 공격측 3단계 사전 공작과 방어측 사수/복구전 결합, `ADR-024`)으로 핵심 유산(기록보관소·공장·박물관·문화재)을 계승하고 일반 경제·장비를 리셋하며, 다중 행성 확장 시 모선 궤도 보안 등급(`1.0~0.5` 고보안 저티어 / `0.4~0.0` 저보안 중티어 / `<0.0` 무법지대 최고티어)과 모선 상시 `1.0` 기반 자생적 밀수 경제로 뉴비·비전투 직군 보호와 하드코어 약탈을 양립한다. 시즌 중 기술 개방은 **모선 전역 연구소(`suit-research`)**(시간+기여+EULA 준수 현금 후원 가속)로 조율하고, 모선 공장 AI(기본 보급·탄력 통화 Faucet)와 길드 함선 Polymer 산업 설비(노-레드스톤 지연 연산, `[향후 계획]`)가 공존하며, 길드(산업·군사·경제)와 의회(개인 1인 1표/명성)를 분리한다.
- **3계층 독립 JAR 아키텍처 (`ADR-017`, `ADR-021` — 현재 14 프로덕션 JAR 완료 / 최종 18 JAR 목표)**: `ADR-017` 표준 16모듈에 `:suit-ops`·`:suit-discord` 2종(`ADR-021`)이 추가되어 현재 **14개 프로덕션 독립 Fabric JAR (Core 1 + Service 11 + Feature 2, 14도메인 31+31 SQL, 29종 Mixin)** + 테스트 전용 `:suit-integration-tests`로 구성되며, Phase 4 예정 4모듈(`:suit-industry`, `:suit-construction`, `:suit-robotics`, `:suit-planets`) 추가 시 **최종 18개 독립 Fabric JAR**에 도달한다. 각 DB 모듈은 독립 Flyway 히스토리(`flyway_history_<domain>`)와 선택적 Capability 조합(예: `suit-robotics` 단독 구동, `+suit-storage` 보급 스파이더, `+suit-exosuit` 하우스 파티 프로토콜)을 따른다.

## 2. 단계별 구현 마일스톤 현황 (Roadmap Alignment — `ADR-020 ~ ADR-024`)

### ■ 완료 기반 (`develop` @ `3400638` / PR #30 — 14 프로덕션 독립 JAR · 31+31 SQL · 29종 Mixin · `60/60 INV-* VERIFIED`) `[구현 완료]`
- **Phase 0 ~ Phase 3A-1.5**: MC `26.3`/Java `25`/Kotlin `2.4.21` + PostgreSQL 16/Flyway, 바자 지정가·즉시 거래·에스크로·3단계 정산함·지연 보관료·Stale 복구, 캐리어 자기완결 `CUSTOM_DATA["suit"]`·`SBP1:` 설계도·동적 변수·물리 암호화 키, 물리 코어·부품·4부위 갑옷 무기고 워크벤치(`armory_deliveries`), `웅크리기+F` 가상 핫바(`INV-COMBAT-HUD-SAFE`), 확정 사망 코어 영구 파괴 + 1회 드롭(`INV-DEATH-LOOT-ONCE`), 글리치 감사 하드닝.
- **Phase 3P Stage 0 ~ 2 & 전수 감사 4회 완료 (`ADR-014 ~ ADR-016`)**: `:suit-social`(4계층 소셜·길드 RBAC·외교·용병·O(1) IFF), `:suit-zone`(4종 3D 형상·O(1) 청크 인덱스·프로토스 플라즈마 방어막 5상태 머신·`shield_epoch` CAS·실드 배터리·정밀 `WITHDRAW_ONLY` 임대·20종 경계 방어 Mixin), 전역 락 DAG·`PROD` fail-closed 부트스트랩(7모듈)/종료 드레인. (`2026-09-06`, `2026-12-03` 57/57, `2026-12-05` 69/69, `2026-12-06` 20/20 전건 해결)
- **Phase 3M (`ADR-017`) & PR #15 (`BUG-01~10`, `OPT-01~06`)**: 초기 8개 독립 Fabric Mod JAR(`0 split packages`), 모듈별 독립 Flyway + 레거시 `V8.4` 브릿지, `verifyModuleJars` 3계층 DAG 일반화, `readOnlyJdbc`/핫패스 최적화 완료.

### ■ 전역 전 마일스톤 (`M1 ~ M5-3` & `PR #26 ~ #30` — MC `26.3` 동결, `ADR-020 ~ ADR-024`)
- **`M1` `[구현 완료]`**: 대형 서비스 4종(`ZoneService`, `BazaarService`, `SocialService`, `ZoneEnforcementController`) 도메인별 분리.
- **`M2` `[구현 완료]`**: Headless Server GameTest CI(현재 15 `@GameTest` · **29종 Mixin** 전수 감사 + 순수 엔진 벤치마크) 및 `:suit-core` 최소 SRE 훅 2종(메트릭 수집 SPI, `StaleDeliveryMonitor` 외부 알림 웹훅 SPI).
- **`M3` `[구현 완료]`**: `:suit-storage`(2계층 Cargo `storage V1~V3`·범죄 제재·`BREACHED` 약탈), `:suit-research`(`ResearchGate` SPI·EULA 후원 가속 `research V1`), `:suit-combat`(EULA 준수 비현실적 SF 무장·탄약 데이터 기반 순수 탄도·상태 머신·`combat V1`, ADS/반동 미세 손맛 튜닝은 전역 후 어댑터 분리).
- **`M4` `[구현 완료]`**: `Phase 3A-2`(나노입자·4대 전개·비전투 유틸 로직, Display 연출 제외), `:suit-vessel-core`/`:suit-mothership`/`:suit-guild-ships` 도메인·DB·`ZoneDuelVerifier`(3D 건축 제외), `:suit-news-quest` 선에스크로·자동 검증 퀘스트 원장(언론·AI 제외).
- **`M5-1 ~ M5-3` (`PR #25`, `ADR-021`) `[구현 완료]`**: 프로덕션 Docker Compose·PostgreSQL WAL/PITR·이중 저장소 백업 런북(`ops/`), 콜드스타트용 룰 기반 `ColdStartMarketMaker`(`INV-MM-001`, 주기 스케줄러는 `[일부 미배선]`), Zanzibar 권한 SSOT(`core V2`)·`:suit-ops`(운영 제어면·서킷브레이커·2트랙 제재·3계층 이벤트 스케줄러)·`:suit-discord`(무의존 Outbox·OTP 1:1·Zookie 이중 검증)·모선 공공 국고(`mothership V3`)·3대 캠페인 퀘스트(`news_quest V3`)로 **14 프로덕션 JAR** 도달. *(최신 안정 MC `27.x` 1회 일괄 포팅은 `[향후 계획]`)*
- **`PR #26 ~ #30` (`ADR-022`, `ADR-023`) `[구현 완료]`**: GUI v2 & 무기고 로드아웃 청사진(`PR #26`, `exosuit V5`), 차기 4대 통합 스펙(`PR #27`, `ADR-023`), SF 탄도·3상태 경사장갑·4방향 ERA·HE/APHE 전투 v2(`PR #28`, `combat V2`, 2종 Mixin), 영구 무기고 `ArmoryStationBlockEntity` & 설치형 NBT `Storage`(`suit:nbt_storage`, `ShulkerBoxNestingGuardMixin`, `PR #29`), 3계층 명령어 v2(`/menu`·`/ops`·`/suitdev`, `PR #30`).

### ■ 전역 후 3단계 점진적 라이브 런칭 (Vertical Slice — `ADR-020`, `ADR-024`) `[향후 계획]`
- **1단계 CBT (30~50명)** `[향후 계획]`: 완료 백엔드 + Stage 4 최소 3D 리소스팩 + 간이 모선·개척 행성 1종 + 기존 단순 규칙(모선 안전구역·야생 약탈·길드 거점 실드) + 전투 손맛 튜닝·안티치트 검증·`SHIELD_ENGAGED` 전투 중 방어막 충전 밸런싱·10~15분 온보딩 검증.
- **2단계 시즌 1** `[향후 계획]`: `:suit-guild-ships`·`:suit-mothership` 허브·`:suit-research` EULA 후원·`:suit-industry`(노-레드스톤 Polymer 산업)·비정형 경매장 + SRE 관측성/백업 표준화(기존 단순 야생·실드 규칙 유지).
- **3단계 Phase 4 확장팩 & 클러스터 스케일아웃** `[향후 계획]`: `:suit-news-quest`(3축 언론·광고)·`:suit-construction`·`:suit-robotics`·`:suit-planets`(최종 18 JAR 완성) 합류와 함께 **`ADR-024` 모선 궤도 보안 등급(`1.0~0.0`/무법지대 3~4권역 압축)·개인 보안 등급(`-20.0~+5.0`)·자생적 밀수 경제·속죄 4트랙·시즌 말 대격변 사전 공작** 정식 투입 + Hermes LLM Factory AI + 동접 임계 시 Velocity/FabricProxy-Lite·`CacheInvalidationBus` 도입.

## 3. 물리 엔진 및 네트워크 최적화 지침

- **러버밴딩 방지 (Impulse 기반 비행 제어)**:
  - 매 틱(20 TPS) 강제 위치/속도 동기화 패킷 전송을 금지하고, 기어 변속 또는 추진체 점화 순간에만 가속도 벡터(Impulse)를 부여한다.
  - 행성별 중력·항력 차이는 Minecraft `26.3` 엔티티 속성(`Attribute`, `generic.scale` 등) 및 상태 효과를 활용해 클라이언트가 자연스럽게 연산하도록 위임한다.
- **서버 스레드 20 TPS 무잠금 핫패스 & DB 인덱스 관리**:
  - IFF(`SocialSnapshotCache`), 구역 공간 인덱스(`ZoneSnapshotCache`), 실드 HP(`ZoneShieldCombatEngine`), 동적 파라미터(`DynamicParameterRegistry`), 부품 레지스트리(`SuitPartRegistry`)는 모두 `AtomicReference` / `AtomicLong` 무잠금 구조로 서버 스레드 DB I/O를 0건으로 유지한다(`INV-THR-001`).
  - `bazaar_orders`, `bazaar_trades`, `bazaar_escrow_ledger`, `bazaar_settlements` 및 크로니클러 AI 집계 테이블은 부분/복합 인덱스를 유지해 풀 테이블 스캔을 방지한다.
