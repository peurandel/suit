# Suit Project Agent Rules (SSOT)

이 문서는 **Suit** (우주 SF 마인크래프트 서버 모드/플러그인) 저장소에서 활동하는 모든 AI 에이전트가 공유하는 **유일한 프로젝트 규칙 원본(Single Source of Truth, SSOT)**입니다.

- 도구별 설정 파일(`.agents/skills/`, `.clinerules` 등)은 이 문서의 프로젝트 규칙을 복제하지 않습니다.
- `.agent/` 디렉토리는 이 규칙을 뒷받침하는 상세 아키텍처, 불변조건, 스펙, 계획, 감사 증거를 담습니다.
- `.agents/` 디렉토리는 클라우드 환경 부트스트랩(`environment.json`)과 절차형 스킬(`skills/`)만 담으며, 프로젝트 상태·수치·규칙을 기록하지 않습니다. 스킬은 수치를 하드코딩하지 않고 이 문서와 `.agent/`를 참조합니다.

---

## 1. 프로젝트 개요 및 기술 스택

- **대상 플랫폼**: Minecraft 26.3 (Unobfuscated, Fabric Loader `0.20.1`, Fabric Loom `1.19.4`, Gradle `9.8.2`, Java `25`)
- **언어 / 런타임**: Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`) + Coroutines (`SupervisorJob + Dispatchers.IO`)
- **데이터베이스**: PostgreSQL 16 + 순수 JDBC(`SuitTransaction`, `ADR-025`) + Flyway `11.20.3` + HikariCP `6.2.1` (`SUIT_DB_URL`, `SUIT_DB_USER`, `SUIT_DB_PASSWORD`)
- **서버 UI**: Polymer & sgui
- **멀티모듈 DAG & 패키지 루트**: 3계층 독립 Fabric JAR 15모듈(Core 1 + Service 11 + Feature 3: `:suit-core` ← `:suit-social` / `:suit-zone` / `:suit-combat` / `:suit-economy` / `:suit-storage` / `:suit-vessel-core` / `:suit-mothership` / `:suit-research` / `:suit-news-quest` / `:suit-ops` / `:suit-discord` ← `:suit-exosuit` / `:suit-guild-ships` / `:suit-planets` + 테스트 전용 `:suit-integration-tests`, 루트 패키지 `prd.minecraft.suit` — 상세 모듈 지도는 [STRUCTURE.md](STRUCTURE.md) 참조)

---

## 2. 작업 시작 전 필수 컨텍스트 로딩

코드를 수정하거나 설계를 제안하기 전에 아래 순서대로 문서를 읽고 현재 상태를 파악합니다.

1. **모든 작업 공통**:
   - `STRUCTURE.md` (15모듈 독립 JAR DAG·핵심 파일·빌드/테스트 명령 1장 요약)
   - `.agent/memory/context.md` (현재 구현 및 검증 상태)
   - `.agent/plans/roadmap.md` (단계별 로드맵 및 남은 태스크)
   - `.agent/architecture.md` (인증·스레드·트랜잭션·스키마·모듈 경계)
2. **경제 / 바자 / 인벤토리 / 정산 / 에스크로 / 보호구역 / 전투 / 모듈 작업**:
   - `.agent/invariants.md` (75개 `INV-*` 불변조건 및 추적표)
   - `.agent/testing.md` (DoD 및 필수 동시성 테스트 트리거)
   - `.agent/audit/2026-09-06-bazaar-rules-vs-code.md` (초기 감사 기준선 및 전 항목 해결 이력)
   - `.agent/audit/2026-12-03-full-codebase-audit.md` (5모듈 전수 감사 57건 — 5인 검증 게이트 + Victory Audit 기준선 및 전 항목 57/57 해결 이력)
   - `.agent/audit/2026-12-05-full-codebase-audit.md` (12모듈 전수 감사 69건 — `AUD-01 ~ AUD-69` 전 항목 69/69 해결 이력)
   - `.agent/audit/2026-12-06-full-codebase-audit.md` (5인 스웜 전수 감사 20건 — `#1 ~ #20` 전 항목 해결 이력)
   - `.agent/audit/2026-12-15-full-codebase-audit.md` (15모듈 전역 감사 46건 + 1건 병합 — `fix/audit-2026-12-15-hardening` 전 항목 해결·검증 이력)
3. **Git 브랜치·커밋·동기화·릴리스 작업**:
   - `.agent/git/workflow.md`

### 2.5 코드 탐색 도구 & 오류 대응 원칙

- 전체 소스를 무작정 훑기 전에 `STRUCTURE.md`와 `python3 scripts/code_map.py` (`summary`, `outline`, `symbol`, `usages`, `invariants`)로 영향 범위를 먼저 좁힙니다.
- 같은 명령이 반복 실패할 때는 접근을 바꾸지 않고 재시도하지 않으며, 원인을 먼저 분류(도구 미설치 / 환경·권한 / 실제 코드 오류)한 뒤 근본 원인을 수정합니다.
- 유한 터미널 명령 실행 시 적절한 타임아웃을 지정해 무한 대기를 방지합니다.

---

## 3. 핵심 아키텍처 및 도메인 불변 규칙

세부 정의와 ID별 추적표는 `.agent/architecture.md`와 `.agent/invariants.md`를 따릅니다.

1. **PostgreSQL 단일 진실 원천 (SSOT)**:
   - 잔고, 주문, 체결, 에스크로, 정산, 슈트 상태의 최종 진실은 PostgreSQL입니다.
   - 인메모리 Mutex는 최적화 수단일 뿐이며, 최종 동시성 경계는 PostgreSQL 행 잠금(`SELECT ... FOR UPDATE`)과 조건부 갱신입니다.
2. **스레드 경계 엄수 (`INV-THR-001 ~ 003`)**:
   - PostgreSQL 및 블로킹 I/O는 절대 Minecraft 서버 스레드에서 실행하지 않고 `SuitCoreRuntime.ioScope`(`Dispatchers.IO`)에서 실행합니다.
   - 인벤토리·플레이어·월드·GUI 상태 조회 및 변경은 반드시 서버 스레드(`server.execute`)에서만 수행하며, 비동기 즉시 지급 시 동일 플레이어 세션을 재검증합니다.
3. **신원 및 오프라인 동등성 (`INV-IDN-001 ~ 004`)**:
   - 행위자 UUID는 서버 측 인증 플레이어(`CommandSourceStack.getPlayerOrException()`)에서만 유도하며, 주문·정산 소유권은 DB 쿼리 조건에서 항상 재검증합니다.
   - maker의 오프라인 여부나 서버 재시작은 활성 주문 체결·유지에 영향을 주지 않습니다.
4. **경제 보존 및 정산 안전성 (`INV-CONS-001 ~ 006`, `INV-CNC-001 ~ 005`)**:
   - 코인과 아이템은 영속화된 주문·체결·정산 사유 없이 생성되거나 소멸하지 않습니다.
   - 바자 아이템 정산과 슈트 지급(`suits.delivery_status`)은 모두 `AVAILABLE -> DELIVERING -> DELIVERED`로 한 번만 전이하며, 결과가 불명확한 오래된 `DELIVERING` 행은 절대 자동 재지급하지 않습니다.
5. **즉시 거래 규칙 (`INV-INST-001 ~ 005`)**:
   - 즉시 구매는 전체 요청량이 메인 인벤토리 36칸에 수용 가능한지 DB 변경 전에 사전 검사하며, 용량 부족을 이유로 자동 부분 구매로 전환하지 않습니다.
   - 체결 후 레이스로 미지급된 잔여분은 드롭하지 않고 `AVAILABLE` 정산으로 보존합니다.
6. **스키마 변경 안전성 (`INV-MOD-002`)**:
   - 스키마 버전 관리는 모듈별 독립 `Flyway` (`<module>/src/main/resources/db/migration/<domain>/V*__*.sql`, 전용 `flyway_history_<domain>`)로 일원화합니다 (`ADR-007`, `ADR-017`). `SchemaUtils.create`는 버전 마이그레이션 도구가 아니므로 사용하지 않으며, 기존 제약 변경이나 비호환 스키마 변경은 반드시 새 버전 마이그레이션과 명시적 롤백 SQL 계획(`db/rollback/<domain>/`)을 먼저 작성합니다.

---

## 4. 검증 및 완료 기준 (Definition of Done)

- **요구사항-구현-테스트 추적성**: 모든 스펙과 계획은 `Requirement / INV ID → 구현 함수·SQL 경계 → 테스트` 추적표를 포함합니다.
- **필수 동시성 테스트 트리거**: 아래 동시성 민감 테이블·상태 전이 중 하나라도 변경하면 변경 크기와 무관하게 실제 경쟁 요청 기반 동시성 테스트를 작성·실행합니다(상세 체크리스트: `.agent/testing.md`): `users.balance`, `authz_relation_tuples`/`authz_changelog`(`Zookie`), `guilds`/`guild_membership_history`/`guild_diplomacy`/`guild_invitations`/`guild_mercenary_contracts`, `zone_shield_schedules.shield_epoch`/`zone_leases`, `bazaar_orders`·`bazaar_settlements`·BUY/SELL Escrow(`bazaar_escrow_ledger`)·`bazaar_idempotency_keys`, `storage_entries`·`storage_deliveries`·`storage_deposit_idempotency`, `vessels`·`vessel_warp_waves`, `mothership_state`·`mothership_treasury`·`mothership_shipyard_orders`·`mothership_council_proposals`/`mothership_council_votes`, `research_nodes`·`research_contributions`, `quest_contracts`·`quest_claims`·`quest_campaign_contributions`, `ops_sanctions`·`ops_circuit_breakers`·`ops_scheduled_events`·`ops_system_faucet_ledger`, `discord_outbox`·`discord_account_links`/`discord_link_challenges`, `suits`·`suit_cores`·`armory_deliveries`·`suit_docked_stands`, `guild_ship_registry`·`guild_ship_duel_contracts`, `planet_registry`·`player_security_standings`·`security_enlistments`·`security_amnesty_deals`·`cataclysm_campaigns`·`cataclysm_sabotage_nodes`.
- **Skip = 미검증**: 전용 테스트 DB(`SUIT_TEST_DB_*`) 부재로 skip된 통합 테스트는 통과로 간주하지 않으며 반드시 미검증 상태로 보고하고 후속 태스크를 남깁니다.
- **테스트 DB 격리**: 통합 테스트는 `SUIT_TEST_DB_*`만 사용하며, 개발/운영 DB 기본값(`SUIT_DB_*`)을 절대 사용하지 않습니다.
- **빌드 및 diff 검사**: 작업 완료 전 `./gradlew test`, `./gradlew build`, `git diff --check`를 확인합니다.

---

## 5. 작업 후 문서 동기화 및 히스토리 보관 의무

기능 추가, 버그 수정, 아키텍처 결정 또는 테스트 보강을 마치면 같은 작업 단위에서 아래 문서를 갱신합니다.
매 작업 시작 시 읽는 활성 문서(`context.md`, `roadmap.md`, `decisions.md`)는 **현재 상태와 예정 작업만 간결하게 유지**하고, 완료된 Phase의 상세 이력·계획서·초기 ADR은 `.agent/history/`로 이관합니다.

- 현재 구현·최근 검증 요약 변경 → `.agent/memory/context.md`
- 진행 중/신규 태스크 반영 → `.agent/plans/roadmap.md`
- 완료된 Phase 상세 이력·검증 내역 누적 → `.agent/history/phases.md` (완료된 단계별 계획서는 `.agent/history/plans/`로 이동)
- 주요 아키텍처 결정 추가 → `.agent/memory/decisions.md` (오래된 ADR 전문은 `.agent/history/decisions_archive.md`로 분리하고 인덱스 표 유지)
- 불변조건 및 테스트 상태 변경 → `.agent/invariants.md`

---

## 6. Git 안전 수칙 요약

상세 절차는 `.agent/git/workflow.md`를 따릅니다.

- `main`, `develop` 브랜치에 직접 커밋하거나 force-push 하지 않습니다.
- 작업 전 `git status`, 현재 브랜치, 원격 최신 상태(`git fetch`)를 먼저 확인합니다.
- `git reset --hard`, `git clean -fd`, `git push --force`, 태그 삭제 등 파괴적 Git 명령은 사용자의 명시적 승인 없이 실행하지 않습니다.

