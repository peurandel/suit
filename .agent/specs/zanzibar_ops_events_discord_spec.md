# Feature Spec: 단일 원장 Zanzibar 권한(`:suit-core`) · 라이브 운영 및 이벤트 스케줄러(`:suit-ops`) · 캠페인 퀘스트/모선 국고 · 디스코드 연동(`:suit-discord`)

- **상태**: Approved (Design Baseline — `/grill-me` 11문항 전 분기 합의, `ADR-021`)
- **작성일**: `2026-12-06`
- **관련 로드맵 마일스톤**: **`M5-3` (전역 전 CBT 필수 거버넌스·운영·이벤트·디스코드 백엔드 완결 — MC `26.3` 동결 상태 선구축 후 `M5-4` `27.x` 1회 일괄 포팅)**
- **선행 문서**: [modular_jar_architecture_spec.md](modular_jar_architecture_spec.md) (`ADR-017`), [expansion_systems_spec.md](expansion_systems_spec.md) (`ADR-018 ~ ADR-019`), [decisions.md](../memory/decisions.md) (`ADR-020 ~ ADR-021`), [roadmap.md](../plans/roadmap.md), [invariants.md](../invariants.md)

> **[구현 기준선 동기화 — `develop` @ `3400638` (PR #25 `db02d88` `M5-3` 구현 완료 · PR #30 명령어 v2 반영)]**
> - **Zanzibar 위임**: `social V4`/`zone V3` 물리 백필은 이중 쓰기 방지를 위해 무잠금 `ExternalRelationResolver` 위임으로 대체됨(`social V1~V3`, `zone V1~V2` 유지).
> - **스냅샷 자료구조**: 비트패킹·전치 인덱스 대신 `HashMap<ObjRelKey, ArrayList<AuthzTuple>>` + `ExternalRelationResolver` 사용.
> - **Vanish**: `OpsStaffTools`는 전투/상호작용 차단만 배선(엔티티/탭리스트 패킷 은신은 후속 클라이언트 패킷 계층으로 유예).
> - **Prometheus**: `PrometheusMetricsExporter`는 5종 메트릭 그룹(`suit_io_scope_active_jobs`, `suit_db_pool_*`, `suit_snapshot_refreshes_total`, `suit_stale_deliveries_current`, `suit_circuit_breaker_tripped`) 노출(TPS/틱 시간 미노출).
> - **Discord**: HTTP/2 REST v10(`DiscordRestClient`) 구현 완료; Gateway v10 WebSocket/인바운드 웹훅은 유예, Zanzibar 변경 시 `DiscordRoleSyncService.enqueueRoleSyncForUser` 자동 리스너는 미배선.
> - **CLI**: PR #30에서 `/suitcore perm` → `/ops perm` 이관; `/ops event`·`/ops ticket`·`/ops sanction revoke|list` CLI는 미노출(서비스 레이어 `OpsEventSchedulerService`·`OpsSanctionService.revokeSanction`은 구현됨).

---

## 1. 목적 및 범위 (Scope)

실서버 CBT 및 시즌제 라이브 운영에 진입하기 위해 기존 도메인별 개별 비트마스크 권한과 최소 SRE 훅을 넘어 다음 **4대 플랫폼 역량**을 결정적(Deterministic) 백엔드로 완결한다.

1. **Google Zanzibar 기반 단일 원장 관계형 권한 엔진 (`:suit-core` 내장, `core V2`)**:
   - 서버 운영진·모선 의회·핵심인물·커맨드 노드뿐만 아니라 기존 `:suit-social`(길드 직책 권한)과 `:suit-zone`(구역 ACL·차단·임대 권한)까지 `:suit-core`의 단일 관계 튜플 원장(`authz_relation_tuples`)으로 무손실 통합한다.
   - LuckPerms 외부 의존 없이 `:suit-core`가 `fabric-permissions-api-v0` 및 Brigadier 커맨드 권한을 직접 공급하며, `union`·`intersection`·`exclusion(but-not)`·`tupleToUserset(->)`·즉시 만료(`expires_at`)·`Zookie` 일관성 토큰을 무잠금 인메모리 스냅샷으로 20 TPS 핫패스에서 평가한다.
2. **표준 역할 분담형 라이브 운영관리 툴 (`:suit-ops` 신규 독립 Service JAR, `ops V1`)**:
   - **2트랙 제재·티켓 사법 원장**(스태프 전용 `SYSTEM_*` 제재 vs 의회·사법관 허용 세계관 `CIVIC_*` 공권력 제재, Zanzibar `exclusion` 튜플 원자 연동), **4대 `DELIVERING` 통합 수동 복구 및 읽기 전용 원장 감찰기**, **도메인 서킷 브레이커(긴급 동결)**, **무복사 스태프 현장 툴(Vanish·읽기 전용 인스펙터)**, **Prometheus 메트릭 익스포터(`SuitMetricsSink`)**를 직접 제공한다.
   - JVM 저수준 프로파일링·일반 월드 블록 히스토리/롤백·사전 청크 생성은 검증된 외부 Fabric 모드(`Spark`, `Ledger`, `Chunky` 등)를 표준 운영 스택으로 병행하고 권한만 `:suit-core` Zanzibar로 통일한다.
   - 원격 운영 제어면은 **모듈화된 SPI 포트(`OpsControlPlanePort`, `:suit-ops` 노출)**로 추상화해 향후 웹 대시보드·외부 콘솔 어댑터를 무침투 추가할 수 있는 확장성을 유지하되, **당장은 별도 외부 HTTP 포트 노출 없이 인게임(`/ops` + `sgui`)과 `:suit-discord` 어댑터 구현체에만 한정**한다.
3. **3계층 거버넌스 이벤트 스케줄러 (`:suit-ops`) ↔ 캠페인 퀘스트(`:suit-news-quest` `V3`) & 모선 국고(`:suit-mothership` `V3`)**:
   - **어드민(감사·상한 시스템 Faucet + 대격변/전역 월드 전환)** · **모선 의회(세금·몰수금·광고 Sink가 적립되는 `mothership_treasury` 한도 내 선에스크로 + 공공 조달/연구 가속)** · **핵심인물(100% 본인/길드 자비 선에스크로 화폐발행 0 + 캠페인 퀘스트/공지/관할 구역 집결 마커)**의 3단계 권한·재원 가드레일을 강제한다.
   - `:suit-news-quest`에 **전 서버 협동 공동목표(`GLOBAL_COOP`)**, **경쟁 랭킹형(`COMPETITIVE_RANKED` — 납품·연구기여 등 어뷰징 불가 목표 한정)**, **단계별 연쇄 캠페인(`PHASED_CAMPAIGN`)** 3종 정산 아키타입을 확장해 예약 이벤트와 직결한다.
4. **자체 제작 무의존 디스코드 연동 모드 (`:suit-discord` 신규 독립 Service JAR, `discord V1`)**:
   - JDA 등 무거운 타사 라이브러리 없이 **Java 25 표준 `java.net.http.HttpClient`(WebSocket Gateway v10 + HTTP/2 REST) + `:suit-core` JiJ Jackson**으로 경량 구현하며, **PostgreSQL `discord_outbox` 큐 + 레이트리밋 버킷**으로 전송 유실과 서버 틱 간섭을 원천 차단한다.
   - OTP 1:1 계정 연동, Zanzibar 역할 자동 동기화, 예약 이벤트(Discord Scheduled Events)·뉴스/퀘스트·의회/연구 공식 피드, `MC UUID + Zanzibar` 이중 검증 스태프 Slash 커맨드를 탑재하며, 메타게이밍 방지를 위해 **일반 인게임 채팅·접속 레이더 미러링은 기본 비활성화**한다.

- **비범위 (Out of Scope)**:
  - 당장의 외부 공개 웹 어드민 HTTP/gRPC 어댑터 구현 (`OpsControlPlanePort` SPI 확장 지점만 정의하고, 현 단계 원격 제어 구현체는 `:suit-discord`에만 한정).
  - 일반 월드 블록/컨테이너 파괴 로그 및 블록 단위 롤백 자체 재구현 (`Ledger` 외부 모드 활용).
  - 별도 Docker 컨테이너로 분리된 외부 Discord Bot 데몬 프로세스 (단일 `mods/suit-discord.jar` + PG Outbox로 충족).
  - Minecraft `27.x` 버전 포팅 (`M5-3`를 `26.3` 동결 환경에서 100% CI 완결한 뒤 `M5-4`에서 1회 일괄 포팅).

---

## 2. 기능 요구사항 (Functional Requirements)

### 2.1. `:suit-core` 단일 원장 Zanzibar ReBAC 엔진 (`REQ-AUTHZ-*`)
- [ ] **REQ-AUTHZ-001 (단일 관계 튜플 원장 & 스키마 DSL)**: `:suit-core`(`core V2`)에 `authz_relation_tuples`(`namespace`, `object_id`, `relation`, `subject_namespace`, `subject_id`, `subject_relation`, `expires_at`, `created_by`, `reason`, `zookie_seq`), 단조 일관성 시퀀스 `authz_changelog`(`zookie_seq BIGSERIAL`), 불변 감사 로그 `authz_audit_log`를 신설한다. 각 모듈은 부트스트랩 시 결정론적 Kotlin DSL로 네임스페이스 리라이트 규칙(`this`, `computedUserset`, `tupleToUserset ->`, `union +`, `intersection &`, `exclusion -`)을 등록하며 순환/미정의 참조는 `SERVER_STARTING` 단계에서 fail-closed 거부한다.
- [ ] **REQ-AUTHZ-002 (`:suit-social` · `:suit-zone` 권한 단일 원장 무손실 마이그레이션)** *(⚠️ 구현 변경: `social V4`/`zone V3` 물리 백필 대신 `ExternalRelationResolver` 무잠금 읽기 위임으로 구현 — `social V1~V3`, `zone V1~V2` 유지)*:
  - `social V4`: 기존 `guilds.leader_uuid`, `guild_roles`(`permissions_mask`), `guild_members`의 직책 및 8종 길드 권한을 `guild:<guild_id>#leader@user:<uuid>`, `guild_role:<role_id>#assignee@user:<uuid>`, `guild:<guild_id>#<perm>@guild_role:<role_id>#assignee` 튜플로 무손실 이관하고, 길드 역할 생성·변경·강퇴·해산 트랜잭션이 `authz_relation_tuples`를 직접 갱신한다(`guilds`·`guild_diplomacy`·`guild_mercenary_contracts` 엔티티/외교 메타데이터는 보존).
  - `zone V3`: 기존 `zone_acls`(`ALLOW`/`DENY`), `zone_bans`, `zone_leases`의 권한 판정을 `zone:<zone_id>#allow_<perm>`, `zone:<zone_id>#deny_<perm>`(`exclusion`), `zone:<zone_id>#parent@zone:<parent_id>`(`tupleToUserset`), 시간제 임대 튜플(`expires_at`)로 무손실 이관한다(`zones` 공간 기하학·실드 상태 및 `zone_leases` 물리 퇴거 유예 `grace_ends_at`/`eviction_dispatched_at` 수명주기는 유지).
- [ ] **REQ-AUTHZ-003 (무잠금 핫패스 평가 · `expires_at` 즉시 만료 · `Zookie` 일관성)**: 서버 스레드의 모든 권한 조회(`SuitAuthzApi.check`)는 DB I/O 0건의 무잠금 `AtomicReference<ZanzibarSnapshot>`(핫 관계 비트패킹·전치 인덱스 포함 — *구현: `HashMap<ObjRelKey, ArrayList<AuthzTuple>>` 스냅샷 사용*)으로 평가하며, 쿼리 시각 기준 `expires_at <= now`인 튜플은 백그라운드 정리 전이라도 즉시 무효화한다. 권한 박탈·강퇴·제재 직후 호출되는 민감 연산은 반환된 `Zookie(seq)` 이상의 스냅샷을 요구(`checkAtLeast(minZookie)`)해 New Enemy 오인가를 원천 차단한다.
- [ ] **REQ-AUTHZ-004 (`fabric-permissions-api-v0` & Brigadier 단일 공급)**: LuckPerms 없이 `:suit-core`가 `fabric-permissions-api-v0` 이벤트(`PermissionCheckEvent`, `OfflinePermissionCheckEvent`)와 바닐라 Brigadier 권한 프레디킷을 직접 바인딩하여 `command:<node>#execute` 계층 와일드카드(`command:suit.ops.*` 등)로 Suit 자체 명령어와 외부 운영 모드(`Spark`, `Ledger`, `Chunky`) 명령어 권한을 단일 제어한다.
- [ ] **REQ-AUTHZ-005 (거버넌스 직책 및 핵심인물 위임 모델)**: 어드민 또는 모선 의회 안건 가결(`mothership_council_proposals` `PASSED`)을 통해 기간제(`expires_at`) 또는 영구 `mothership:main#council_member`, `mothership:main#judiciary`, `server:global#key_figure` 튜플을 부여·회수할 수 있으며, 도메인 직책(`press:<id>#chief`, `guild:<id>#leader` 등)을 Zanzibar userset 위임 규칙으로 `key_figure` 또는 `event_host`에 선택 연결할 수 있다.

### 2.2. `:suit-ops` 라이브 운영관리 툴 (`REQ-OPS-*`)
- [ ] **REQ-OPS-001 (2트랙 사법 제재 & 티켓 원장 — Zanzibar 원자 연동)**:
  - **스태프 전용 시스템 제재 (`SYSTEM` 트랙)**: `SYSTEM_BAN`(서버 접속 차단), `CHAT_MUTE`(채팅/언론/커맨드 발화 차단), `TRADE_FREEZE`(바자/퀘스트/송금 동결) — `server:global#staff_moderator` 이상만 집행 가능.
  - **세계관 공권력 제재 (`CIVIC` 트랙)**: `MOTHERSHIP_EXILE`(모선 구역 추방), `CARGO_FREEZE`·`CARGO_QUOTA_REDUCE`·`CARGO_CONFISCATE`(`:suit-storage` 연동), `CIVIC_FINE` — `mothership:main#judiciary` 또는 의회 권한자로 격리 허용(시스템 밴·뮤트·서킷브레이커·`DELIVERING` 복구 접근은 원천 차단).
  - 모든 제재 부과·만료·사면은 **단일 PostgreSQL 트랜잭션**에서 `ops_sanctions` 감사 레코드와 `:suit-core` Zanzibar `exclusion` 튜플(`expires_at` 포함)을 함께 기록·갱신한다. 유저 신고/이의제기 티켓(`ops_tickets`)과 증거 참조 ID를 연결한다.
- [ ] **REQ-OPS-002 (4대 도메인 `DELIVERING` 통합 복구 & 원장 감찰기)**: 바자(`bazaar_settlements`), 슈트(`suits`), 무기고(`armory_deliveries`), Cargo(`storage_deliveries`)의 Stale `DELIVERING` 행을 단일 `/ops stale` 명령 및 `sgui` 감찰 콘솔에서 통합 조회하고, 스태프(`server:global#staff_admin`)가 사유 기록과 함께 `DELIVERED` 확정 또는 `AVAILABLE` 복구를 수동 판정한다(자동 재지급 절대 금지 계승, `INV-CNC-005`).
- [ ] **REQ-OPS-003 (도메인 서킷 브레이커 & 무복사 현장 스태프 툴)**:
  - `ops_circuit_breakers` 테이블 및 무잠금 스냅샷으로 JVM 재시작 없이 개별 하위 기능(`BAZAAR_TRADING`, `VESSEL_WARP`, `ARMORY_COMMIT`, `QUEST_PUBLISH`, `STORAGE_WITHDRAW`, `EVENT_SCHEDULER`)을 사유와 함께 즉시 일시 동결·해제한다.
  - 스태프 은신(`/ops vanish` — 패킷/탭리스트 격리, 전투·상호작용 자동 차단 가드 포함; *구현: `OpsStaffTools` 전투/상호작용 차단만 배선, 엔티티/탭리스트 패킷 은신 유예*)과 대상 플레이어 인벤토리·착용 슈트·에스크로·Cargo **읽기 전용 인스펙터(`sgui`)**를 제공하며, 코인/아이템을 무단 생성하는 치트성 지급 경로는 두지 않는다(`INV-CONS-001`).
- [ ] **REQ-OPS-004 (Prometheus 메트릭 익스포터 & 표준 외부 운영 스택 통합)**: `:suit-core`의 `SuitMetricsSink`를 구현해 TPS/틱 시간·HikariCP 풀·활성 `ioScope` 코루틴·스냅샷 리프레시·Stale 건수·서킷 브레이커 상태를 루프백 바인딩(`127.0.0.1:${SUIT_METRICS_PORT}`, 기본 비활성/내부망 전용) Prometheus 텍스트 포맷으로 노출하고, `ops/docker-compose.prod.yml`의 외부 모드 목록(`Spark`, `Ledger`, `Chunky`)과 권한 체계를 정렬한다. *(구현: `PrometheusMetricsExporter` 5종 메트릭 그룹 노출, TPS/틱 시간 미노출)*

### 2.3. 이벤트 스케줄러 (`:suit-ops`) ↔ 캠페인 퀘스트(`:suit-news-quest`) & 모선 국고(`:suit-mothership`) (`REQ-EVT-*`)
- [ ] **REQ-EVT-001 (3계층 주최 권한·재원 가드레일 & 모선 국고 신설)**:
  - **모선 국고 (`mothership V3` `mothership_treasury` / `mothership_treasury_ledger`)**: 바자 거래세 국고 귀속분·모선 공식지 스폰서 광고비·범죄 몰수 코인이 적립되는 비인플레이션 공공 계좌(`balance >= 0` CHECK)를 신설한다.
  - **주체별 재원·효과 한계**:
    1. **핵심인물 (`KEY_FIGURE`)**: 본인(또는 `TREASURY` 권한 보유 길드) 잔고에서 **보상 총액 100% 선에스크로 예치 필수**(화폐 발행 0). 허용 효과는 캠페인 퀘스트 발행·뉴스/디스코드 예고·본인 관할 구역(`zone#manage` 보유) 집결 비콘 마커로 한정한다.
    2. **모선 의회 (`COUNCIL`)**: 가결된 안건 또는 의회 집행 권한 하에 **`mothership_treasury` 잔고 내 100% 선에스크로 예치**. 공공 물자 조달·모선 복구 캠페인·연구 기여 배율 이벤트 창(`research` 연동)까지 허용한다.
    3. **서버 어드민 (`SYSTEM_ADMIN`)**: 일일/건별 하드캡이 적용된 `ops_system_faucet_ledger` 감사 예산 사용 가능. 대격변 방어전(`MOTHERSHIP` 실드 가변 전환)·전역 동적 파라미터 한시 오버라이드·전체 차원 월드 기믹을 모두 허용한다.
- [ ] **REQ-EVT-002 (결정론적 이벤트 수명주기 스케줄러)**: `ops_scheduled_events` 상태 머신(`DRAFT -> SCHEDULED -> ANNOUNCED -> ACTIVE -> SETTLING -> CONCLUDED / CANCELLED`)을 DB 시각 기준으로 구동한다. 서버 다운타임 중 도래한 `starts_at`/`ends_at` 전이도 재기동 직후 멱등 복구하며, 시작 전 취소 시 선에스크로 원금 100%를 원천 계좌(`users` 또는 `mothership_treasury`)로 즉시 환불한다.
- [ ] **REQ-EVT-003 (`:suit-news-quest` 3대 캠페인 퀘스트 아키타입 확장 — `news_quest V3`)**:
  - `EventQuestCampaignPort` SPI를 통해 이벤트 `ACTIVE` 진입 시 아래 3종 캠페인 계약을 자동 개방하고 `ends_at` 도달 시 원자 정산한다:
    1. **`GLOBAL_COOP` (전 서버 협동 공동목표)**: 전 참가자의 검증된 기여량을 합산하며, 목표 달성(또는 부분 달성 규칙) 시 `floor(escrowed * player_contribution / total_contribution)`으로 배분하고 절사 잔여분(dust) 및 미달 잔액은 원천 계좌로 정확히 환불한다.
    2. **`COMPETITIVE_RANKED` (어뷰징 방지 경쟁 랭킹형)**: 자전거래/어뷰징이 불가능한 실물 소모·기여 목표(`DELIVERY`, `RESEARCH_CONTRIBUTION`)에만 허용하며, 사전 확정된 순위별 상금표(`rank_payouts_json`)에 따라 상위 N명/길드에 정산하고 미충원 순위 상금은 원천 계좌로 환불한다.
    3. **`PHASED_CAMPAIGN` (단계별 연쇄 캠페인)**: `phase_index = 1..K` 순차 체인으로 구성되어 `i`단계 목표가 `COMPLETED`되는 동일 트랜잭션(또는 멱등 전이)에서 `i+1`단계 계약을 `LOCKED_STAGE -> OPEN`으로 개방한다.

### 2.4. `:suit-discord` 무의존 디스코드 연동 모드 (`REQ-DSC-*`)
- [ ] **REQ-DSC-001 (무의존 Java 25 `HttpClient` 엔진 & PostgreSQL `discord_outbox`)**: 외부 JDA/Netty 의존성 0건으로 Java 25 `java.net.http.HttpClient`(Gateway v10 WebSocket 하트비트/재연결/Resume + REST v10 — *구현: HTTP/2 REST v10 `DiscordRestClient`만 구현, Gateway v10 WebSocket/인바운드 웹훅 유예*)와 Jackson만 사용한다. 모든 발신 메시지·역할 변경·일정 생성은 `discord_outbox`(`FOR UPDATE SKIP LOCKED`, 라우트별 Rate-Limit 버킷·`429 Retry-After`·지수 백오프·최대 재시도 후 `DEAD_LETTER`)를 경유해 서버 스레드 블로킹 0(`INV-THR-001`)과 재시작 무손실을 보장한다.
- [ ] **REQ-DSC-002 (OTP 1:1 계정 연동 & Zanzibar 역할 자동 동기화)**: 인게임 `/discord link` 실행 시 5분 만료 CSPRNG 일회용 코드를 발급(`discord_link_challenges`)하고 디스코드 `/link <code>`로 `Minecraft UUID ↔ Discord User ID` 1:1 유니크 바인딩(`discord_account_links`, 해제 후 재연동 쿨다운 포함)을 확정한다. `discord_role_mappings`에 정의된 Zanzibar 관계(의원·핵심인물·후원 영구 칭호·스태프·CBT 참가권·길드 등)가 변동될 때마다 Outbox를 통해 Discord Role을 자동 부여·회수한다. *(구현: `DiscordRoleSyncService.enqueueRoleSyncForUser` 구현 완료, Zanzibar 변경 자동 리스너는 미배선)*
- [ ] **REQ-DSC-003 (공식 피드 · Discord Scheduled Events · 이중 검증 운영 커맨드 · 메타게이밍 차단)**:
  - `:suit-ops` 예약 이벤트 등록/변경 시 Discord Guild Scheduled Event와 예고 공지를 자동 동기화하고, `:suit-news-quest`(기사/스폰서 퀘스트)·`:suit-mothership`(의회 안건)·`:suit-research`(연구 해금) 공식 피드를 발송한다.
  - `StaleDeliveryAlertSink` 및 제재/서킷브레이커 경보를 스태프 보안 채널로 전송한다.
  - 디스코드 Slash 운영 명령(`/suitops stale`, `/suitops circuit`, `/suitops sanction` 등)은 **Discord 역할만 신뢰하지 않고** 반드시 `discord_account_links`로 조회한 `Minecraft UUID`에 대해 최신 `Zookie` 기준 `:suit-core` Zanzibar 권한을 재검증한 뒤 실행하며 양쪽 식별자를 감사 원장에 남긴다(`INV-IDN-001` 확장).
  - 인게임 일반 채팅 및 실시간 접속자/위치 레이더 미러링은 메타게이밍 방지를 위해 `discord.public_chat_bridge.enabled = false`(기본 비활성)로 고정한다.

---

## 3. 아키텍처·동시성·복구 경계

- **3계층 모듈 DAG (`12 -> 14` 구현 모듈 / 표준 `18` 모듈 카탈로그)**:
  - **Core (`:suit-core`)**: 7대 Core API + **단일 원장 Zanzibar 엔진(`SuitAuthzApi` + `fabric-permissions-api-v0`)** (`core V1~V2`, fail-closed).
  - **Service 추가 2종**:
    - **`:suit-ops`** (`depends: suit-core`; `suggests: suit-economy, suit-mothership, suit-news-quest, suit-storage, suit-zone, suit-research, suit-discord`, `ops V1`, 제재·서킷브레이커 스냅샷 fail-closed).
    - **`:suit-discord`** (`depends: suit-core`; `suggests: suit-ops, suit-news-quest, suit-mothership, suit-research, suit-social`, `discord V1`, 토큰 미설정 시 안전 비활성 `Disabled`).
- **스레드 경계 (`INV-THR-001 ~ 003`)**:
  - `SuitAuthzApi.check`·`ZonePolicyEvaluator`·`SocialIffResolver`·`OpsCircuitBreakerRegistry.isOpen`은 100% 무잠금 `AtomicReference` 인메모리 스냅샷만 참조한다(서버 스레드 DB/네트워크 I/O 0건).
  - 모든 PostgreSQL 트랜잭션, 이벤트 스케줄러 폴러, Prometheus 스크레이프 응답, Discord WebSocket/HTTP 통신은 `SuitCoreRuntime.ioScope`(또는 전용 격리 I/O 스레드)에서만 수행하며, 인게임 플레이어 킥·메시지·`sgui` 갱신은 `ServerSessionGuard`를 거쳐 `server.execute`에서 수행한다.
- **전역 데드락 방지 락 DAG 확장 (`INV-MOD-003`, `INV-CNC-002`)**:
  ```text
  users (canonical FOR NO KEY UPDATE)
    → mothership_treasury (FOR NO KEY UPDATE / FOR UPDATE)
      → guilds (canonical FOR UPDATE)
        → vessels / zones (parent→child / canonical FOR UPDATE)
          → authz_relation_tuples (canonical key FOR UPDATE)
            → domain roots (ops_scheduled_events / ops_sanctions / bazaar_orders / storage_containers / quest_contracts / research_nodes)
              → child ledgers / deliveries / discord_outbox (FOR UPDATE)
  ```
- **장애·재시작 복구**:
  - `SERVER_STARTING` 시 위상 정렬 순서(`core V2` → `social V4` → `zone V3` → `mothership V3` → `news_quest V3` → `ops V1` → `discord V1`; *구현: `social V4`/`zone V3` 미생성, `social V1~V3`·`zone V1~V2` 유지*)대로 Flyway가 실행되고, `:suit-core` Zanzibar 스냅샷과 `:suit-ops` 제재/서킷브레이커 스냅샷이 DB 핸들 공개 전에 fail-closed 프리로드된다.
  - 서버 종료/크래시 중 미전송된 `discord_outbox`(`PENDING`/`SENDING` 타임아웃 경과분)와 종료 시각이 지난 `ops_scheduled_events`(`ACTIVE -> SETTLING -> CONCLUDED`)는 재기동 후 워커가 멱등 재개하여 에스크로 동결 고아나 알림 유실을 남기지 않는다.

---

## 4. 영향받는 불변조건 및 추적표 (Traceability)

| Requirement / INV ID | 구현 함수 / 컴포넌트 | PostgreSQL / 잠금 경계 | 예정 검증 테스트 |
|---|---|---|---|
| **REQ-AUTHZ-001 ~ 005 / INV-AUTHZ-001** (단일 원장 동치·차집합·즉시 만료) | `SuitAuthzEngine`, `ZanzibarNamespaceRegistry`, `SocialGuildService`, `ZonePolicyEvaluator`, `FabricPermissionsBridge` | `authz_relation_tuples` UNIQUE + `core V2` (`guild`/`zone`은 `ExternalRelationResolver` 위임, `social V1~V3`/`zone V1~V2` 유지) | `ZanzibarEvaluatorUnitTest`, `ZanzibarSingleLedgerMigrationPostgresTest` |
| **REQ-AUTHZ-003 / INV-AUTHZ-002** (서버 스레드 무잠금 & `Zookie` 단조 일관성) | `ZanzibarSnapshotCache`, `SuitAuthzApi.check` / `checkAtLeast`, `EngineMicroBenchmarkTest` | `authz_changelog.zookie_seq` 단조 증가 + 단일비행 스냅샷 리프레시 | `ZanzibarZookieConcurrencyPostgresTest`, `EngineMicroBenchmarkTest` (`SuitAuthzApi.check` 벤치마크) |
| **REQ-OPS-001 ~ 004 / INV-OPS-001** (2트랙 제재 격리·무복사 감찰·서킷브레이커) | `OpsSanctionService`, `OpsStaleRecoveryService`, `OpsCircuitBreakerRegistry`, `OpsStaffTools`, `PrometheusMetricsHttpServer` | `users` → `authz_relation_tuples` → `ops_sanctions` 단일 TX + `INV-CNC-005` 수동 판정 | `OpsSanctionAndCircuitPostgresIntegrationTest`, `OpsStaleRecoveryIntegrationTest` |
| **REQ-EVT-001 ~ 003 / INV-EVT-001** (3계층 이벤트 재원 보존 & 3종 캠페인 정산 일치) | `OpsEventSchedulerService`, `MothershipTreasuryService`, `QuestCampaignSettlementService` (`GLOBAL_COOP`/`COMPETITIVE_RANKED`/`PHASED_CAMPAIGN`) | `users` / `mothership_treasury` `FOR NO KEY UPDATE` → `ops_scheduled_events` `FOR UPDATE` → `quest_contracts` `FOR UPDATE` (`sum(paid) + refunded == escrowed`) | `EventSchedulerEscrowPostgresConcurrencyTest`, `QuestCampaignArchetypesPostgresConcurrencyTest`, `CrossModuleUserLockDeadlockPostgresIntegrationTest` |
| **REQ-DSC-001 ~ 003 / INV-DSC-001** (PG Outbox 비차단·1:1 OTP·이중 검증 운영 커맨드) | `DiscordOutboxWorker`, `DiscordHttpGatewayClient`, `DiscordAccountLinkService`, `DiscordRoleSyncService`, `DiscordOpsCommandDispatcher` | `discord_outbox FOR UPDATE SKIP LOCKED`, `discord_account_links` 양방향 UNIQUE, `Minecraft UUID + Zookie` 재검증 | `DiscordOutboxAndRateLimitPostgresTest`, `DiscordLinkAndDualAuthOpsIntegrationTest` (로컬 Mock HTTP/WS 서버) |

---

## 5. UX / 명령어 / GUI

- **권한 관리 (`/suitcore perm` — *PR #30에서 `/ops perm`으로 이관됨*, `server:global#staff_admin` 또는 도메인 위임자)**:
  - `/suitcore perm check <subject> <relation> <namespace:object>` — 실시간 허용 여부, 매칭 경로(Explain), 현재 `Zookie` 출력.
  - `/suitcore perm grant|revoke <namespace:object> <relation> <subject> [ttl] [reason]` — 튜플 부여/회수 및 감사 기록.
- **운영관리 및 이벤트 스케줄러 (`/ops`, `/event` + `sgui`)**:
  - `/ops sanction ban|mute|freeze|exile <player> <duration> <reason>` (트랙별 Zanzibar 권한 자동 분기; *구현: 발급 단일 경로, `revoke`/`list` 및 `/ops ticket` CLI 미노출*).
  - `/ops stale` — 4대 도메인 `DELIVERING` 통합 감찰 `sgui` 오픈 (`DELIVERED` 확정 / `AVAILABLE` 복구, 사유 입력 필수).
  - `/ops circuit list|trip|reset <gateKey> <reason>` — 도메인 서킷 브레이커 즉시 제어.
  - `/ops inspect <player>` / `/ops vanish` — 읽기 전용 원장·인벤토리 인스펙터 및 스태프 은신 토글.
  - `/event schedule|list|approve|cancel` — 주체별(어드민·의회·핵심인물) 예약 이벤트 편성 및 캠페인 퀘스트·에스크로 연결 `sgui`/명령어. *(구현: `/ops event`·`/event` CLI 미노출, `OpsEventSchedulerService` 백엔드만 구현)*
- **디스코드 연동 (`/discord` 인게임 & Discord Slash Commands)**:
  - 인게임: `/discord link` (5분 OTP 발급), `/discord status`, `/discord unlink`.
  - 디스코드 유저용: `/link <code>`, `/profile`, `/events` (예정된 모선/핵심인물 이벤트 조회).
  - 디스코드 스태프용(MC UUID + Zanzibar 이중 검증 필수): `/suitops status`, `/suitops circuit`, `/suitops stale list`, `/suitops sanction`.

---

## 6. 스키마 변경 및 롤백 계획 (`INV-MOD-002`)

모든 마이그레이션은 전용 `flyway_history_<domain>`과 1:1 대응하는 롤백 SQL(`db/rollback/<domain>/`)을 동반하며, 통합 테스트에서 전 모듈 **UP → DOWN → RE-UP** 무손실 드라이런을 통과해야 한다.

1. **`suit-core` (`core V2__create_zanzibar_authz_tables.sql` + `V2__rollback.sql`)**:
   - 신설: `authz_changelog`(`zookie_seq BIGSERIAL PK`), `authz_relation_tuples`(복합 유니크 인덱스 + `expires_at` 부분 인덱스), `authz_audit_log`.
   - 시드: `discord.public_chat_bridge.enabled = false`, `discord.presence_feed.enabled = false` 등 코어 거버넌스 파라미터 시드.
2. **`suit-social` (`social V4__migrate_guild_rbac_to_zanzibar.sql` + `V4__rollback.sql`)** *(⚠️ 구현 대체: 미생성 — `ExternalRelationResolver("guild")` 위임으로 `social V1~V3` 유지)*:
   - 기존 `guilds.leader_uuid`, `guild_roles.permissions_mask`, `guild_members` 데이터를 `authz_relation_tuples`로 멱등 백필하고 레거시 `permissions_mask` 동기화 제거(롤백 시 튜플에서 비트마스크로 역복원 후 정리).
3. **`suit-zone` (`zone V3__migrate_zone_acls_to_zanzibar.sql` + `V3__rollback.sql`)** *(⚠️ 구현 대체: 미생성 — `ExternalRelationResolver("zone")` 위임으로 `zone V1~V2` 유지)*:
   - 기존 `zone_acls`, `zone_bans`, `zone_leases` 권한 마스크·부모 상속 관계를 `authz_relation_tuples`로 멱등 백필(롤백 시 `zone_acls`/`zone_bans` 구조로 무손실 역복원).
4. **`suit-mothership` (`mothership V3__create_mothership_treasury_and_appointments.sql` + `V3__rollback.sql`)**:
   - 신설: `mothership_treasury`(`treasury_id`, `balance >= 0` CHECK), `mothership_treasury_ledger`, 의회 안건 유형 확장(`GENERAL` / `APPOINT_ROLE` / `TREASURY_EVENT`).
5. **`suit-news-quest` (`news_quest V3__add_campaign_quest_archetypes.sql` + `V3__rollback.sql`)**:
   - `quest_contracts` 확장(`campaign_mode` [`INDIVIDUAL`/`GLOBAL_COOP`/`COMPETITIVE_RANKED`/`PHASED_CAMPAIGN`], `parent_event_id`, `phase_index`, `rank_payouts_json`) 및 `quest_campaign_contributions` 테이블 신설.
6. **`suit-ops` (`ops V1__create_ops_and_event_scheduler_tables.sql` + `V1__rollback.sql`, `flyway_history_ops`)**:
   - 신설: `ops_sanctions`, `ops_tickets`, `ops_circuit_breakers`, `ops_scheduled_events`, `ops_system_faucet_ledger`.
7. **`suit-discord` (`discord V1__create_discord_integration_tables.sql` + `V1__rollback.sql`, `flyway_history_discord`)**:
   - 신설: `discord_account_links`, `discord_link_challenges`, `discord_role_mappings`, `discord_outbox`.
