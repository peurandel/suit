# Suit Mod Roadmap & Tasks

> 기준: Minecraft `26.3` (Unobfuscated) + Java `25` + Kotlin `2.4.21` + PostgreSQL 16 + Flyway (`ADR-006 ~ ADR-019`)
> 완료된 Phase의 상세 체크리스트와 검증 기록은 [phases.md](../history/phases.md)에 보관합니다.

## 완료된 단계 요약 (Archived in `.agent/history/phases.md`)

| 단계 | 핵심 결과 | 스키마 / 검증 | 상세 이력 |
|---|---|---|---|
| **Phase 0** | MC `26.3`·Java `25`·Kotlin·PostgreSQL/Flyway·Polymer/sgui 기반 구축 | `V1` | [phases.md](../history/phases.md#phase-0-개발-기반-완성) |
| **Phase 1** | 바자 체결·에스크로·3단계 정산함·지연 보관료·stale 감시·`sgui` | `V2` / 감사 `A-01~04` 해결 | [phases.md](../history/phases.md#phase-1-경제-원장--바자-코어) |
| **Phase 2 & 하드닝** | 표준 슈트 Mk.1 MVP·Impulse 비행·안전구역·`PROD` DB 가드(`A-05`)·`ServerSessionGuard` | `V3` / `41/41` (`23/23 INV`) | [phases.md](../history/phases.md#phase-2-최소-플레이-루프-mvp--pre-phase-3-하드닝) |
| **Phase 2.5** | 캐리어 `CUSTOM_DATA["suit"]` 자기완결, `SBP1:` 설계도, 동적 변수 엔진, 물리 암호화 키 & 명령어 | `V4` / `48/48` | [phases.md](../history/phases.md#phase-25-데이터-주도-기반-개편--암호화-키-adr-010) |
| **Phase 3A-1** | 데이터 주도 부품 레지스트리, 물리 코어·부품·4부위 갑옷 무기고 설비, `웅크리기+F` 전투 핫바, 사망 드롭 | `V5` / `64/64` (`29/29 INV`) | [phases.md](../history/phases.md#phase-3a-1-물리-무기고데이터-주도-부품전투-모드사망-드롭-adr-011) |
| **비전 정렬** | `ADR-012` 마스터 비전 정렬 & `.agent/history/` 아카이브 체계 도입 | `4091919`, `db06aab` | [phases.md](../history/phases.md#adr-012-마스터-비전로드맵-문서-동기화-2026-12-01) |
| **Phase 3A-1.5** | 무기고 DB↔GUI 원자성(`armory_deliveries`), `V6` 양방향 FK·`DESTROYED` CHECK, 워크벤치 4분할, `ADR-011/012` 정합화 및 Mixin/암호키/CAS 하드닝 | `V6` / `81/81` (`29/29 INV`) | [phases.md](../history/phases.md#phase-3a-15-무기고-원자성-하드닝--책임-분리--v6-db-무결성--adr-011012-기획-정합화-adr-013-2026-12-01) |
| **글리치 감사 하드닝** | `CRITICAL` (`C-1`, `C-3~9`) · `HIGH` (`H-1~10`) · `MEDIUM` (`M-1~9`) · `LOW` (`L-3`/`L-4`) 수정 | PR #1 `736284c` / `116/116` (`29/29 INV`) | [phases.md](../history/phases.md#글리치-감사-보안-하드닝-critical--high--medium--low-일부-2026-12-01--02-pr-1) |
| **기획 최신화** | `Phase 3P` 착수 전 `ADR-015`(행성 길드 거점 보호·길드 RBAC/외교 이관·핫바 표기 통일) 및 기준선 `116/116` 반영 | `825ad31` / 문서 전용 | [phases.md](../history/phases.md#adr-015-phase-3p-착수-전-기획-최신화-2026-12-02) |
| **기획 최신화 (Stage 3 착수 전)** | Stage 0~2 완료 반영, Stage 3 착수 기준선·Stage 1/2 연동 계약·`INV-CMB-005` 추가, Stage 2 계획서 아카이브 | PR #6 `6203656` / 문서 전용 | [phases.md](../history/phases.md#stage-3-착수-전-기획-최신화-2026-12-02) |
| **개발 인프라·문서·전수 감사 기준선** | `STRUCTURE.md`/`code_map.py`, `setup-cloud-env.sh`, README·스펙·36 `INV-*` 정합화 및 5인 검증 57건 전수 감사 보고서 | PR #7 `e58fd56` · PR #8 `80fae16` · PR #9 `997af1b` | [phases.md](../history/phases.md#개발-인프라문서-정합화--2026-12-03-전수-감사-기준선-수립-pr-7--9) |
| **2026-12-03 전수 감사 하드닝 (57/57)** | 5모듈 전수 감사 57/57 전 항목 하드닝·최적화(Batch 1~5), `V8_1 ~ V8_4`(+롤백), JiJ 16 JAR, 구역 방어 Mixin 19종(총 24종) | PR #10 `6ac7db7` / `V8_1~V8_4` / `185/185` (`36/36 INV`) | [phases.md](../history/phases.md#2026-12-03-5모듈-전수-감사-하드닝최적화-완결-5757--batch-15-pr-10) |
| **Phase 3M (독립 JAR 8모듈 전환)** | 기존 5모듈 → 3계층 독립 Fabric JAR 8모듈(`suit-core` 7대 API·JiJ 12 JAR + Service 6 + `suit-exosuit`) + `:suit-integration-tests`, 독립 Flyway `flyway_history_<domain>` + 레거시 `V8.4` 무손실 브릿지, 0 split packages | 독립 `core`/`social`/`zone`/`economy`/`exosuit` / `198/198` (`39/39 INV`) | [phases.md](../history/phases.md#phase-3m-기존-코드-3계층-독립-fabric-jar-8모듈-전환-adr-017-2026-12-04) |

---

## 진행 중 / 예정 단계

### Phase 3P (Platform Foundation): 멀티모듈 · 통합 사회 · 보호구역 · TaCZ 전투 플랫폼 (최우선 다음 구현 대상 — `ADR-014`)
> 상세 계획서: [platform_foundation_plan.md](platform_foundation_plan.md)
- [x] **Stage 0 — Gradle 멀티모듈 전환**: `core-design` / `social` / `zone-protection` / `combat-ballistics` / `suit-game` 단방향 DAG 분리 완료 (`77f900b`, `4f930c9` → 이후 `Phase 3M`에서 3계층 독립 Fabric JAR 8모듈로 승격)
- [x] **Stage 1 — `suit-social` (통합 사회적 관계 & IFF)**: 친구·차단·파티/소대(4~8인)·길드 RBAC(8비트)·2단계 초대·상호 외교(`ALLY`/`NEUTRAL`/`HOSTILE`/`WAR`)·용병 수락 계약(`ADR-015`), O(1) 결정론적 IFF 우선순위 리졸버 (`INV-SOC-001 ~ 002 VERIFIED`, 독립 `social V1~V3` 이관 완료)
- [x] **Stage 2 — `suit-zone` (계층형 3D 보호구역 & 함선·행성 길드 거점 보호, `ADR-016`)**: 4종 형상·O(1) 청크 공간 인덱스·가상 모선 브릿지·프로토스 플라즈마 방어막(`SHIELD_ENGAGED`·`shield_epoch` CAS·실드 배터리·30초 락아웃·25% 재가동)·Shield Timer 공성·선체 보존형 약탈·유저 자치 Sub-zone & 정밀 `WITHDRAW_ONLY` 임대 유예·19종 경계 방어 Mixin·`/zone` 명령어 (`INV-ZONE-001 ~ 005 VERIFIED`, 독립 `zone V1~V2` 이관 완료)
- [ ] **Stage 3 — `suit-combat` (TaCZ 기반 통합 서버사이드 전투 — 최우선 다음 구현 대상)**: 순수 바닐라+Polymer 가상 탄도체(탄속·낙차·거리 감쇠·부위별 히트박스·`armor_ignore`·엄폐물 관통·히트스캔), 실물 탄약·약실(+1)·전술/완전 재장전(`F`)·ADS(좌클릭)·패킷 반동·5부착물, 탄환 전용 i-frame 우회 및 150ms 핑 보정, 슈트 포구/보병 총기/포탑/함선 무장 통합 (`combat V1`, `flyway_history_combat`) — 착수 기준선·Stage 1/2 연동 계약(탄종→실드 배율 흡수)·예정 `INV-CMB-001 ~ 005`는 [platform_foundation_plan.md §5.0/5.4](platform_foundation_plan.md) 참조
- [ ] **Stage 4 (후속 보류 → `suit-core` `SuitGuiApi`/`SuitTelemetryApi` 확장) — 디자인 언어 & 텔레메트리 UX**: 시각 톤·컬러 토큰·HUD 채널 규격·리소스팩 글리프

### Phase 3M (Modular JAR Architecture Refactor): 기존 코드 3계층 독립 JAR 전환 완료 (`Stage 3` 직전 선행 완료 — `ADR-017`)
> 상세 스펙: [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md) · 완료 계획서: [phase3m_existing_code_modular_refactor_plan.md](../history/plans/phase3m_existing_code_modular_refactor_plan.md)
- [x] **`suit-core` 7대 API 확립**: Module Loader/Dependency Manager(`suit:module` Entrypoint + `ServiceLoader` + `CapabilityRegistry`) · Event Bus(`ServerSyncEvent`/`DomainAsyncEvent`) · Content Registry · Persistent Data API(모듈별 독립 Flyway `flyway_history_<domain>` + `LegacyFlywayMigrationBridge` + `StaleDeliveryAuditor` SPI) · Permission/Ownership SPI · Economy API(`users FOR NO KEY UPDATE`) · GUI/Telemetry API (`SuitCoreApiUnitTest` 검증)
- [x] **기존 5모듈 → 8개 독립 Fabric Mod JAR 분리 & 레거시 `V1~V8_4` Flyway 이관**: `:suit-core`(JiJ 12 JAR), `:suit-social`, `:suit-zone`(19 Mixin), `:suit-combat`, `:suit-economy`(바자 분리), `:suit-vessel-core`, `:suit-mothership`, `:suit-exosuit`(슈트·무기고 5 Mixin 분리) + `:suit-integration-tests` 완결, `assembleModules`/`verifyModuleJars`(0 split packages) 및 `INV-MOD-001 ~ 003 VERIFIED` (47개 스위트 `198/198`, 0 skipped, Kotlin 경고 0건)

### Phase 3A-2: 나노입자, 4대 전개 모드 & 비전투 유틸 모듈 기초 (`suit-exosuit` 축 완결)
> 상세 스펙: [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) / 계획: [phase3a_redesign_plan.md](phase3a_redesign_plan.md)
- [ ] 나노 코어 전용 제3 자원 **나노입자**(부위별 내구도↔나노 다이얼, 해제 시 잔여 내구도 환수, 현장 수복·형태 전환, 바자 카트리지)
- [ ] 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK` 거치·암호키 노획, `ARMORY_GANTRY` 무기고 전용 착탈, `REMOTE_PARTS_SUMMON` Mk.42 파츠 호출)
- [ ] 다목적 비전투 슈트 유틸 모듈 기초(`ADR-012`: 채굴 레이저·광맥 스캐너·건축 호버/도달 보조·공병 수리 빔 `behavior_key` 및 가상 핫바 연동)

### Phase 3B: Storage · 공통 함선/모선 허브 · 시즌 연구 · 노-레드스톤 산업 기반 (`ADR-012`, `ADR-018`)
> 상세 스펙: [expansion_systems_spec.md](../specs/expansion_systems_spec.md)
- [ ] **`suit-storage` (2계층 저장소)**: DB 가상 Cargo/선반(3단계 `DELIVERING`·모선 개인 Cargo 작위 확장/범죄 제재[`WITHDRAW_ONLY` 축소·동결·몰수]·길드 함선 `BREACHED` 약탈) + Item 내부 컴포넌트 저장소(가방/슈트 내부 창고, 중첩 깊이 1 제한, 예정 `INV-STR-001 ~ 003`)
- [ ] **`suit-vessel-core` & `suit-mothership`**: 공통 함선 코어·함교·차원추진기·방어막 브릿지 + 모선 허브(은행·바자·의회·**조선소[신규 길드 함선 건조]**·Cargo 허브 마운트) 및 복호화/Rekey 설비
- [ ] **`suit-research` (모선 시즌 전역 기술 해금)**: `ResearchGate` SPI, 시간+인게임 기여 진행, EULA 준수 현금 후원 가속(단축 상한 Pacing Cap·멱등 영수증·칭호/전속 스킨 계정 영구 계승, 예정 `INV-RES-001`)
- [ ] **`suit-guild-ships` & `suit-economy` 확장**: 길드 공동 금고, 3계층 함선 인스턴스(길드 함선·승선권/객실 임대·소형 개인정), 선체 영속·모듈 파손형 결투, 무법자 누더기 리그 4슬롯 비트마스크, 비정형 경매장(몰수 Cargo 경매 연동)
- [ ] **`suit-industry`**: 노-레드스톤 Polymer 산업 설비 블록 기초(수경 농장·정련기·조립기 시간차 지연 연산)

### Phase 4: 뉴스/퀘스트 · 건축 청사진/이설 · 자동화 로봇(터렛/스파이더/하우스 파티) · 행성/AI/의회/대격변 (`ADR-012`, `ADR-019`)
> 상세 스펙: [expansion_systems_spec.md](../specs/expansion_systems_spec.md)
- [ ] **`suit-news-quest`**: 계약형 퀘스트(유저·길드·공장 전액 선에스크로 + NPC 고정, 자동 검증 우선 + 수동 승인 분쟁 규칙) · 이원화 언론 확장(크로니클러 AI + 모선 전속 기자 + 플레이어 언론) · 광고비 기반 스폰서 퀘스트 게재(예정 `INV-QST-001`)
- [ ] **`suit-construction`**: 오픈 건축 청사진 틱 분할 자동 시공(바자 즉시 자재 조달) 및 제한적 구조물 텔레포트 이설(비전투·바닐라 상자 제외·DB Cargo 단말기 `Unbind`·교전 구역 차단, 예정 `INV-CST-001`)
- [ ] **`suit-robotics` (통합 터렛 · 스파이더 로봇 · 하우스 파티 프로토콜)**: 고정형 터렛 + Cymaera식 바닐라 Display 프로시저럴 IK 스파이더 로봇(AA·자폭·로켓 추진·`[opt: suit-storage]` 보급 포드) + 가상 궤도 격납고(0 엔티티)·순차 궤도 투하·3단계 IK LOD + `[opt: suit-exosuit]` 하우스 파티 프로토콜 자율 전투 슈트(동시 출격 상한·`INV-DEATH-LOOT-ONCE` 동일 적용, 예정 `INV-ROB-001 ~ 003`)
- [ ] **`suit-planets` · AI 경제 · 의회**: 등급별 외부 행성 차원 & 환경 기믹(저/중/고위험), 공장 AI 2-Tier(하위 룰 엔진 + 하드 가드레일 → Hermes LLM) & 탄력 통화(중앙은행), 개인 기반 모선 의회(Council, 1인 1표/명성), 대격변 방어전 계승형 소프트 시즌 파이프라인

### 별도 백로그 (보안 하드닝 · 기술 부채 · 개발 인프라)
- [x] 글리치 감사 `CRITICAL` 8건 수정 및 검증 (`C-1`, `C-3 ~ C-9` — PR #1 `b996d6c`, `20개 스위트 91/91 통과`)
- [x] 글리치 감사 `HIGH` 10건 수정 및 검증 (`H-1 ~ H-10`, 모선 안전구역 제외 — PR #1 `cc0af0a`, `22개 스위트 100/100 통과`)
- [x] 글리치 감사 `MEDIUM` (`M-1 ~ M-9`) 및 `LOW` (`L-3`/`L-4`) 수정 및 검증 (PR #1 `80bdc27` → `736284c`, `24개 스위트 116/116 통과, 0 skipped, Kotlin 경고 0건`)
- [x] **함선·모선 보호 체계 (`C-2`, `H-10` 안전구역 항목)** → `Phase 3P Stage 2 (:zone-protection, ADR-016)` 통합 보호구역 엔진 및 경계 방어 Mixin(초기 11종 → PR #10 19종)으로 완전 종결 (`34개 스위트 152/152` → PR #10 `185/185`)
- [x] 코드 탐색 도구 `scripts/code_map.py` · 5모듈 구조 지도 `STRUCTURE.md` · `AGENTS.md §2.5` (PR #7 `e58fd56`), 클라우드 개발환경 부트스트랩 `scripts/setup-cloud-env.sh` (PR #8 `80fae16`), README·스펙·36 `INV-*` 정합화 및 2026-12-03 전수 감사 기준선 (PR #9 `997af1b`) 완료
- [x] **[2026-12-03 전수 감사 하드닝 — CRITICAL 1차 배치 (`C-01` ~ `C-05`)](../audit/2026-12-03-full-codebase-audit.md)** (`f4f05b6`, **36개 스위트 160/160 통과, 0 skipped, Kotlin 경고 0건**): 종료 `managedBlock` 태스크 펌핑 드레인 및 종료 IO 단락(`C-01`) · `PROD` fail-closed 부트스트랩/접속 차단(`C-02`) · Fabric JiJ PostgreSQL 스택 16종 번들링 및 `verifyJarInJar`(`C-03`) · `V8_1` 바자 매도 멱등키/원자적 `DELIVERING` 반환 정산/예외 3분기 조정(`C-04`) · `DUEL`/`DUEL_COMBAT` 검증 SPI·동일 상태 단축 차단·`WAR` 선점(`C-05`) 완료
- [x] **[2026-12-03 전수 감사 하드닝 — 잔여 52건 전수 완료 (Batch 2~5, 누적 57/57)](../history/plans/audit_hardening_52_plan.md)** (PR #10 `6ac7db7` `develop` 병합 완료 — `aeb1211` · `b08dcac` · `4302597` · `99d7bf3`, **45개 스위트 185/185 통과, 0 skipped, Kotlin 경고 0건, `verifyJarInJar` 16 JAR 통과**):
  - **Batch 2 (`aeb1211`, `C-06~11`, `H-07`, `H-18`)**: `V8_3` `shield_epoch` CAS·활성/유예 배타 임대 보호·`BYPASSES_INVULNERABILITY`·`deleteZone` 공성/전쟁 차단·`SocialIffResolver` 실전 연동·`CORROSIVE_AOE` LoS+중복제거·`!sameDome` 폭발/실드 보호
  - **Batch 3 (`b08dcac`, `H-01..05`, `H-14`, `H-17`, `M-01..02`, `M-04..05`, `M-12..13`, `M-16..17`, `O-03..04`)**: 전 서비스 `users FOR NO KEY UPDATE` 및 전역 락 DAG·`V8_2`/`V8_4`(+롤백)·`GuildDisbandGuard` SPI·길드 2단계 초대·단조 keyset 커서·스냅샷 dirty 재동기화
  - **Batch 4 (`4302597`, `H-06`, `H-08..13`, `H-15..16`, `M-03`, `M-06..11`, `M-14..15`, `L-01`)**: 구역 방어 Mixin 8종 추가(총 24종)·도형 `±30M`/오목변/반개구간·`BigDecimal`/`CEILING` 보관료·캐리어 `authorized_wearer_uuid` 영속화·`WorkbenchEscrow` 동기화·`BazaarReadGuard`/정산함 정렬·`SuitPartRegistry` 직렬화
  - **Batch 5 (`99d7bf3`, `O-01..02`, `O-05..10`)**: IFF 무할당 패스트패스·스냅샷 단일비행 코얼레싱·바자 JDBC batch/`UNNEST` 체결·슈트 경량 NBT/`timesChanged` 키 캐시·구역 야생 호퍼/2틱 캐시/실드 배치 체크포인트·시각화 패킷 상한
- [x] `SocialSnapshotCache`·`ZoneSnapshotCache` 버전 기반 상태 경계 통합, `SocialIffResolver` 상수 바운드 O(1)(플레이어당 활성 용병 상한 5건·`mercenaryExpiresByUser`·`WAR` 조기 탈출), `BazaarCoordinator` 4분할(`BazaarTradeFlow`/`BazaarOrderFlow`/`BazaarSettlementDelivery`), `ArmoryCommitCoordinator` 반환값 검증·멱등 재시도·부분 stale 복구(`split`), GitHub Actions CI(`.github/workflows/ci.yml`) 구축
- [x] **2026-12-04 심층 감사 하드닝(`BUG-01 ~ BUG-10`) & CPU/Heap/DB 핫패스 최적화(`OPT-01 ~ OPT-06`) 완결** (`fix/audit-hardening-and-perf-opt`, **49개 스위트 218/218 통과, 0 skipped, Kotlin 경고 0건, `verifyModuleJars` 8 JAR / 668클래스 / 0 split packages / 전 모듈 DAG 검증**): 무기고 슬롯 회수 overflow DB/드롭 보존(`BUG-01`) · `ZoneShieldCombatEngine` `ShieldLiveTuple` 단일 CAS·에포크 멱등·`restoreDirty`(`BUG-02`) · `CoreModuleBootstrap` PROD fail-closed·유계 종료 펌프·`nanoTime`·타임아웃 취소(`BUG-03`) · 확정 사망 지수 백오프 DB 재시도 및 언로드 청크/종료 DB 보존(`BUG-04`) · 바자 구조적 suspend/배치 수령·`finally` 락 해제(`BUG-05`) · 전 모듈 단조 시계·`BazaarReadGuard` 버킷 분리·전역 단일비행·버전 가드(`BUG-06`) · 세금 `Long` 포화(`BUG-07`) · 구역 순환 부모 가드·실드 내부/동맹용병 오폭 차단(`BUG-08`) · `SuitFlightController` 정렬된 종료 훅/`CancellationException` 재전파(`BUG-09`) · `armory_deliveries.delivery_token=NULL`·`StaleDeliveryMonitor` 하한·`SuitEventBus` `Error`/`ignoreCancelled`·`DynamicParameterRegistry` 락 순서/단일 상태·정밀 다각형 겹침(`BUG-10`) · `OPT-01 ~ OPT-06`(`CustomData` 참조 캐시·전투 핫바 캐시·Fastutil 청크 인덱스·레이캐스트 브로드페이즈·`readOnlyJdbc`/단일 JOIN 마켓 쿼리/배치 정산·비트마스크 인벤토리)
- [ ] 대형 Service 도메인별 순차 분리 (별도 PR로 진행): `ZoneService.kt`(2,703줄) · `BazaarService.kt`(1,856줄) · `SocialService.kt`(1,834줄) · `ZoneEnforcementController.kt`(1,816줄)
