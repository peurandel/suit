# Suit Mod Roadmap & Tasks

> 기준: Minecraft `26.3` (Unobfuscated) + Java `25` + Kotlin `2.4.21` + PostgreSQL 16 + Flyway (`ADR-006 ~ ADR-013`)
> 완료된 Phase의 상세 체크리스트와 검증 기록은 [phases.md](../history/phases.md)에 보관합니다.

## 완료된 단계 요약 (Archived in `.agent/history/phases.md`)

| 단계 | 핵심 결과 | 스키마 / 검증 | 상세 이력 |
|---|---|---|---|
| **Phase 0** | MC `26.3`·Java `25`·Kotlin·PostgreSQL/Flyway·Polymer/sgui 기반 구축 | `V1` | [phases.md](../history/phases.md#phase-0-개발-기반-완성) |
| **Phase 1** | 바자 체결·에스크로·3단계 정산함·지연 보관료·stale 감시·`sgui` | `V2` / 감사 `A-01~04` 해결 | [phases.md](../history/phases.md#phase-1-경제-원장--바자-코어) |
| **Phase 2 & 하드닝** | 표준 슈트 Mk.1 MVP·Impulse 비행·안전구역·`PROD` DB 가드(`A-05`)·`ServerSessionGuard` | `V3` / `41/41` (`23/23 INV`) | [phases.md](../history/phases.md#phase-2-최소-플레이-루프-mvp--pre-phase-3-하드닝) |
| **Phase 2.5** | 캐리어 `CUSTOM_DATA["suit"]` 자기완결, `SBP1:` 설계도, 동적 변수 엔진, 물리 암호화 키 & 명령어 | `V4` / `48/48` | [phases.md](../history/phases.md#phase-25-데이터-주도-기반-개편--암호화-키-adr-010) |
| **Phase 3A-1** | 데이터 주도 부품 레지스트리, 물리 코어·부품·4부위 갑옷 무기고 설비, `웅크리기+F` 전투 핫바, 사망 드롭 | `V5` / `64/64` (`28/28 INV`) | [phases.md](../history/phases.md#phase-3a-1-물리-무기고데이터-주도-부품전투-모드사망-드롭-adr-011) |
| **비전 정렬** | `ADR-012` 마스터 비전 정렬 & `.agent/history/` 아카이브 체계 도입 | `4091919`, `db06aab` | [phases.md](../history/phases.md#adr-012-마스터-비전로드맵-문서-동기화-2026-12-01) |
| **Phase 3A-1.5** | 무기고 DB↔GUI 원자성(`armory_deliveries`), `V6` 양방향 FK·`DESTROYED` CHECK, 워크벤치 4분할, `ADR-011/012` 정합화 및 Mixin/암호키/CAS 하드닝 | `V6` / `81/81` (`28/28 INV`) | [phases.md](../history/phases.md#phase-3a-15-무기고-원자성-하드닝--책임-분리--v6-db-무결성--adr-011012-기획-정합화-adr-013-2026-12-01) |

---

## 진행 중 / 예정 단계

### Phase 3A-2: 나노입자, 4대 전개 모드 & 비전투 유틸 모듈 기초 (다음 구현 대상 — 슈트 축 완결)
> 상세 스펙: [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) / 계획: [phase3a_redesign_plan.md](phase3a_redesign_plan.md)
- [ ] 나노 코어 전용 제3 자원 **나노입자**(부위별 내구도↔나노 다이얼, 해제 시 잔여 내구도 환수, 현장 수복·형태 전환, 바자 카트리지)
- [ ] 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK` 거치·암호키 노획, `ARMORY_GANTRY` 무기고 전용 착탈, `REMOTE_PARTS_SUMMON` Mk.42 파츠 호출)
- [ ] 다목적 비전투 슈트 유틸 모듈 기초(`ADR-012`: 채굴 레이저·광맥 스캐너·건축 호버/도달 보조·공병 수리 빔 `behavior_key` 및 가상 핫바 연동)

### Phase 3B: 사회·3계층 함선·노-레드스톤 산업 기반 (`ADR-012`)
- [ ] 모선 소형 개인 락커 및 길드 슈트 복호화/Rekey 전용 GUI·월드 설비 블록
- [ ] 무법자 누더기 리그 4슬롯 비트마스크 및 비정형 경매장(Auction House)
- [ ] 길드 조직(공동 금고·RBAC·외교/용병 계약 — 의회 정치 분리) 및 3계층 함선 인스턴스(길드 함선·승선권/객실 임대·소형 개인정) + 선체 영속·모듈 파손형 결투
- [ ] 노-레드스톤 Polymer 산업 설비 블록 기초(수경 농장·정련기·조립기 시간차 지연 연산)

### Phase 4: 등급별 행성·AI 경제·의회·언론·건축 이설 & 대격변 소프트 시즌 (`ADR-012`)
- [ ] 등급별 외부 행성 차원 & 환경 기믹(저/중/고위험)
- [ ] 공장 AI 2-Tier(하위 룰 엔진 + 하드 가드레일 → Hermes LLM) & 탄력 통화(중앙은행)
- [ ] 개인 기반 모선 의회(Council) 거버넌스(1인 1표/명성)
- [ ] 이원화 언론 생태계(크로니클러 AI 공개 원장 한정 + 플레이어 언론) & 사회적 명성 전시
- [ ] 건축 청사진 틱 분할 자동 시공 & 제한적 구조물 이설 텔레포트(비전투·고비용·창고 제외)
- [ ] 대격변 방어전 계승형 소프트 시즌 파이프라인

### 별도 백로그 (보안 하드닝 · 기술 부채)
- [x] 글리치 감사 `CRITICAL` 8건 수정 및 검증 (`C-1`, `C-3 ~ C-9` — `fix/critical-glitch-hardening`, `20개 스위트 91/91 통과`)
- [x] 글리치 감사 `HIGH` 10건 수정 및 검증 (`H-1 ~ H-10`, 모선 안전구역 제외 — `fix/critical-glitch-hardening`, `22개 스위트 100/100 통과`)
- [ ] **함선·모선 보호 체계 (별도 사이드 프로젝트 보류 — `C-2`, `H-10` 안전구역 항목)**: 모선 역시 함선의 일종이므로 안전구역 피해/블록/폭발/피스톤/경계·NPC 보호는 전용 함선 보호 모듈로 별도 설계·구현
- [ ] 글리치 감사 잔여 `MEDIUM` (11건) / `LOW` (6건) 사실 검증 및 순차 패치
- [ ] 대형 파일 책임 분리 검토: `BazaarService.kt`(42K), `BazaarCoordinator.kt`(33K), `SuitCommand.kt`(28K) (바자 동시성 회귀 방지를 위해 별도 PR로 분리 수행)
