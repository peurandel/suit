# [마스터플랜] 우주 SF 판타지 서버 통합 구축 마스터플랜 (v3.3 — `ADR-011 ~ ADR-019` 반영)

> 세부 실행 로드맵은 [roadmap.md](../plans/roadmap.md), 멀티모듈 플랫폼 설계서는 [platform_foundation_plan.md](../plans/platform_foundation_plan.md), 3계층 독립 JAR 아키텍처는 [modular_jar_architecture_spec.md](modular_jar_architecture_spec.md), 신규 확장 시스템 명세는 [expansion_systems_spec.md](expansion_systems_spec.md), 현재 활성 검증 상태는 [context.md](../memory/context.md)를 기준으로 합니다.

## 1. 프로젝트 비전 및 핵심 철학

본 프로젝트는 바닐라 클라이언트 무결성을 완벽히 유지(Server-side Fabric 중심, Minecraft `26.3` Unobfuscated)하면서, MMORPG의 고질적인 문제인 인플레이션, 후발 주자 진입 장벽, 고인물 경제·정치 독점을 구조적으로 해결하는 **살아있는 SF 가상 사회**(기술 개척·경제 순환 중심) 구축을 목표로 한다.

- **결정론적 안정성 + AI 자율성 분리**: 경제 트랜잭션과 물리 법칙은 철저한 PostgreSQL SSOT·트랜잭션·룰 엔진으로 보장하고, 거시 경제 시장 조성(공장 AI) 및 공개 원장 기반 중립 연대기(크로니클러 AI)에만 LLM(Hermes)을 배치하여 환각·경제 붕괴·비밀 정보 유출을 원천 차단한다.
- **엄격한 정합성 보장**: 금융권 원장 수준의 도메인 불변조건(`INV-*`, 현재 36개 `VERIFIED`)과 실제 경쟁 요청 기반 P0 동시성 테스트를 기반으로 시스템 신뢰성을 확보한다.
- **대격변 소프트 시즌 & 경쟁/분업 생태계 (`ADR-012`, `ADR-018`)**: 시즌 말 대격변 방어전으로 핵심 유산(기록보관소·공장·박물관·문화재)을 계승하고 일반 경제·장비를 리셋하며, 시즌 중 기술 개방은 **모선 전역 연구소(`suit-research`)**(시간+기여+EULA 준수 현금 후원 가속)로 조율한다. 모선 공장 AI(기본 보급·탄력 통화 Faucet)와 길드 함선 Polymer 산업 설비(노-레드스톤 지연 연산)가 공존하고, 길드(산업·군사·경제)와 의회(개인 1인 1표/명성)를 분리한다.
- **5모듈 플랫폼 → 3계층 독립 JAR 16모듈 진화 (`ADR-014 ~ ADR-017`)**: 현재 `:core-design ← :social ← :zone-protection ← :combat-ballistics ← :suit-game` 5모듈 DAG 위에서 `Stage 3`를 완결한 뒤, `Phase 3M`에서 **Core 1(`suit-core` 7대 API) + Service 10 + Feature 5 = 표준 16개 독립 Fabric JAR** + 모듈별 독립 Flyway 히스토리(`flyway_history_<module>`) 및 선택적 Capability 조합(예: `suit-robotics` 단독 구동, `+suit-storage` 보급 스파이더, `+suit-exosuit` 하우스 파티 프로토콜) 아키텍처로 전환한다.

## 2. 단계별 구현 마일스톤 현황 (Roadmap Alignment)

### ■ Phase 0 ~ Phase 2.5: 기반 인프라·바자 경제·데이터 주도 슈트 (완료)
- **완료 내용**: MC `26.3`/Java `25`/Kotlin `2.4.21` + PostgreSQL 16/Flyway(`V1 ~ V4`), 바자 지정가·즉시 거래·SELL 에스크로(`bazaar_escrow_ledger`)·3단계 정산함·지연 보관료·Stale 복구, `PROD` DB 가드(`A-05`), `ServerSessionGuard`, 캐리어 자기완결 `CUSTOM_DATA["suit"]`, `SBP1:` 설계도, 무잠금 동적 변수(`system_parameters`), 물리 암호화 키(`suit:cipher_key`).

### ■ Phase 3A-1 & 3A-1.5: 물리 무기고·전투 HUD·사망 드롭 & 보안 하드닝 (완료 — `ADR-011`, `ADR-013`)
- **완료 내용**: PostgreSQL 부품 레지스트리(`V5`), 거래 가능 물리 코어·부품·4부위 실물 갑옷, Polymer 무기고 설비(`suit:armory_station`) 단일 TX 원자성(`armory_deliveries`, `V6`), `웅크리기+F` 가상 핫바 전투 모드(`INV-COMBAT-HUD-SAFE`), 확정 사망 코어 영구 파괴 + 갑옷/부품 1회 드롭(`INV-DEATH-LOOT-ONCE`), 글리치 감사 `CRITICAL`/`HIGH`/`MEDIUM` 하드닝.

### ■ Phase 3P: 5모듈 플랫폼 기반 — 사회 · 보호구역 · TaCZ 전투 (진행 중 — `ADR-014 ~ ADR-016`)
- **Stage 0 (완료)**: Gradle 5모듈 단방향 DAG 전환 및 Fabric JiJ 통합(PostgreSQL 스택 포함 16개 중첩 JAR 번들링·`verifyJarInJar` 검증).
- **Stage 1 — `:social` (완료, `V7`/`V7_1`/`V8_2`)**: 친구·차단·파티·길드 8비트 RBAC·2단계 초대·상호 동의 외교(`ALLY`/`NEUTRAL`/`HOSTILE`/`WAR`)·용병 계약·`GuildDisbandGuard` SPI·O(1) 무잠금 `SocialIffResolver` (`INV-SOC-001 ~ 002`).
- **Stage 2 — `:zone-protection` (완료, `V8`/`V8_3`, `ADR-016`)**: 4종 3D 형상·O(1) 청크 인덱스·프로토스 플라즈마 방어막 5상태 머신(`SHIELD_ENGAGED`·`shield_epoch` CAS·실드 배터리·48h Shield Timer·30s 락아웃·25% 재가동)·비대칭 벙커 방어/Lock-in CQB·선체 보존형 약탈·자치 Sub-zone & 배타/정밀 `WITHDRAW_ONLY` 임대·19종 구역 경계 방어 Mixin (`INV-ZONE-001 ~ 005`).
- **전수 감사 하드닝·최적화 (완료, PR #10 `6ac7db7`, `V8_1 ~ V8_4`)**: 5모듈 전수 감사 57/57 전 항목 해결·전역 락 DAG(`users FOR NO KEY UPDATE`)·`PROD` fail-closed 부트스트랩/종료 드레인·핫패스 최적화 (`45개 스위트 185/185`, `36/36 INV-* VERIFIED`).
- **Stage 3 — `:combat-ballistics` (다음 최우선 예정, `V9`)**: TaCZ 이론 기반 서버사이드 가상 탄도체·히트박스·`armor_ignore`·엄폐물 관통·실물 탄약/약실(+1)/재장전(`F`)/ADS/5부착물·탄환 전용 i-frame 우회·150ms 핑 보정으로 슈트 포구·보병 총기·포탑·함선 무장 통합.

### ■ Phase 3M: 3계층 독립 JAR 전환 (`Stage 3` 직후 — `ADR-017`)
- **계획 내용**: `suit-core` 7대 공식 API(Module/Capability Registry·Event Bus·Entity Registry·Persistent Data/모듈별 Flyway·Permission/Ownership SPI·Economy SPI·GUI/디자인 토큰) 확립 및 기존 5모듈을 표준 16모듈 독립 Fabric JAR 구조로 분리(`INV-MOD-001 ~ 003`).

### ■ Phase 3A-2 · Phase 3B · Phase 4: 슈트 완결 · Storage/모선/연구/함선/산업 · 뉴스/퀘스트/이설/로봇/대격변 (`ADR-018 ~ ADR-019`)
- **Phase 3A-2 (`suit-exosuit`)**: 나노 코어 전용 제3 자원 나노입자, 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK`, `ARMORY_GANTRY`, `REMOTE_PARTS_SUMMON`), 다목적 비전투 슈트 유틸 모듈 기초(채굴·건축·공병).
- **Phase 3B (`suit-storage`, `suit-vessel-core`, `suit-mothership`, `suit-research`, `suit-guild-ships`, `suit-industry`)**: 2계층 저장소(DB 가상 Cargo·모선 개인 Cargo 작위 확장/범죄 제재·길드 `BREACHED` 약탈 + Item 내부 저장소 중첩 깊이 1), 공통 함선 기반 + 모선 공공 허브(은행·바자·의회·조선소·연구소), EULA 준수 모선 시즌 전역 연구(Pacing Cap·영구 코스메틱), 길드 함선/개인정, 비정형 경매장, 노-레드스톤 Polymer 산업 설비.
- **Phase 4 (`suit-news-quest`, `suit-construction`, `suit-robotics`, `suit-planets`)**: 계약형 퀘스트(선-에스크로) + 뉴스/스폰서 광고, 틱 분할 청사진·제한적 구조물 이설(DB Cargo 단말기 `Unbind`), 통합 터렛·Cymaera 프로시저럴 IK 스파이더 로봇(AA/자폭/로켓 추진/`[opt: storage]` 보급 포드/가상 궤도 격납고 순차 투하/3단계 LOD)·`[opt: exosuit]` 하우스 파티 프로토콜 자율 슈트, 등급별 외부 행성·공장 AI 2-Tier·개인 기반 의회·대격변 소프트 시즌.

## 3. 물리 엔진 및 네트워크 최적화 지침

- **러버밴딩 방지 (Impulse 기반 비행 제어)**:
  - 매 틱(20 TPS) 강제 위치/속도 동기화 패킷 전송을 금지하고, 기어 변속 또는 추진체 점화 순간에만 가속도 벡터(Impulse)를 부여한다.
  - 행성별 중력·항력 차이는 Minecraft `26.3` 엔티티 속성(`Attribute`, `generic.scale` 등) 및 상태 효과를 활용해 클라이언트가 자연스럽게 연산하도록 위임한다.
- **서버 스레드 20 TPS 무잠금 핫패스 & DB 인덱스 관리**:
  - IFF(`SocialSnapshotCache`), 구역 공간 인덱스(`ZoneSnapshotCache`), 실드 HP(`ZoneShieldCombatEngine`), 동적 파라미터(`DynamicParameterRegistry`), 부품 레지스트리(`SuitPartRegistry`)는 모두 `AtomicReference` / `AtomicLong` 무잠금 구조로 서버 스레드 DB I/O를 0건으로 유지한다(`INV-THR-001`).
  - `bazaar_orders`, `bazaar_trades`, `bazaar_escrow_ledger`, `bazaar_settlements` 및 크로니클러 AI 집계 테이블은 부분/복합 인덱스를 유지해 풀 테이블 스캔을 방지한다.
