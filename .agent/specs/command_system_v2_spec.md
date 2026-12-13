# Suit 명령어 체제 개편 설계서 (ADR-023 v1.0)

> **상태**: Approved (`ADR-023` Design Baseline — `2026-12-06`, 기준 커밋 `develop` PR #26 `ADR-022` 머지 완료)
> **적용 원칙**: `/ponytail` (`full`) · [design_language_spec.md](design_language_spec.md) (*"익숙함 · 단순함 · 영문 내부 코드 노출 금지"*) · `INV-MOD-001` · `INV-IDN-001` · `INV-AUTHZ-001~002` · `INV-OPS-001`
> **다음 대기 주제** *(미착수)*: 신규 유저 오리진(출신 선택) & 첫 5분 온보딩 · 공장 로직
>
> **[구현 완료 — PR #30 @ `3400638` (리뷰 수정 `147c2a0`, 반동 킥 배선 `90ce51e`)]** 3계층 루트·`SuitCommandRegistry`·`SuitCommandAuthz`·`OpsConfirmRegistry`·신규 8모듈 명령어 등록 및 레거시(`/suitcore`·`/bazaar admin`·`/suit admin`) 제거 완료. 주요 설계-구현 차이:
> - `SuitCommandAuthz.canAccessOpsRoot`는 `council`/`judiciary`에게 `/ops` 루트 접근 허용(`/ops config` `COUNCIL` 등급 · `/ops sanction` `CIVIC` 트랙).
> - `/ops config set`(`SuitConfigCommand.setParameter`)은 사유만 검사하고 15초 확인 없이 즉시 실행.
> - `/ops perm`(`SuitCorePermCommand`)은 별도 `staff_owner` 가드 없이 `hasPermAdmin`(`isAdmin || suit.ops.perm`)으로 검사.
> - 미등록 항목: `/ops event` · `/hub event` · 콘솔 `--force`(콘솔도 `CONSOLE_ACTOR_UUID=UUID(0,0)`로 15초 토큰 후 `/ops confirm`) · 인자 없는 `/discord` 루트 실행.
> - `PlayerUiSettings`는 현재 `recoilKick`만 유지(`recoilKick`만 실전투 연동; 미연동 `shaderStrength`/`miniSidebar` 플레이스홀더 2종 및 GUI 슬롯/서브커맨드는 PR 2에서 어댑터 연동 시점까지 제거됨).
> - `SocialCommand`는 부분집합만 등록(`list`/`kick`/`role`/`ally|war|neutral`/`merc`/`ff`/`block` 미등록), `/guild accept <guildUuid>`·`/party accept <partyUuid>`는 UUID 인자 수용(`/friend accept`는 닉네임 또는 UUID, 채팅 `[수락]` 버튼 동반).
> - `/ops combat`은 `list|info|reload`로 구현(`give`/`ammo` 미등록), `/zone subzone|delete`는 길드 임원용으로 `/zone` 아래에도 유지.
> - *(선행 구현)* `§2`의 영구 `ArmoryStationBlockEntity` 및 설치형 NBT `Storage`(`suit:nbt_storage`)는 PR #29(`10049c3`)로 완료.

---

## 1. 현황 감사 & 확정 결정 요약

### 1.1 기존 코드베이스 스캔 결과 (14개 프로덕션 모듈)
- **명령어 보유 6개 모듈 (루트 7개)**: `:suit-core`(`/balance`, `/suitcore`), `:suit-economy`(`/bazaar`), `:suit-exosuit`(`/suit`), `:suit-zone`(`/zone`), `:suit-ops`(`/ops`), `:suit-discord`(`/discord`).
- **명령어 미등록 8개 모듈**: `:suit-social`, `:suit-storage`, `:suit-mothership`, `:suit-vessel-core`, `:suit-guild-ships`, `:suit-research`, `:suit-news-quest`, `:suit-combat`.
- **핵심 문제**:
  1. 관리 명령이 `/suitcore`, `/ops`, `/bazaar admin`, `/suit admin`, `/zone` **5곳에 분산** (`stale` 복구 **3중 중복**).
  2. 개발 테스트용(`/suit fire`, `/suit tactical`, `/suit impulse`)이 유저 루트 `/suit`에 혼재.
  3. [`OpsCommand`](../../suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsCommand.kt#L142-L148)만 `FabricPermissions`(Zanzibar)를 쓰고, 나머지 관리 명령은 바닐라 OP 레벨(`COMMANDS_GAMEMASTER`/`COMMANDS_ADMIN`)을 하드코딩.
  4. 단축 별칭(`/bz`, `/bal`), 통합 허브(`/menu`), 유저 설정(`/settings`), 권한 필터 `/help` 부재; UUID·권한 비트마스크(`/zone acl ... permissions`) 직접 입력 노출.

### 1.2 인터뷰 확정 요약표

| # | 항목 | 확정 결정 |
|---|---|---|
| 1 | 언어 & 별칭 | **영문 표준 + 익숙한 영문 단축 별칭** (`/bz`, `/bal`, `/g`, `/p`, `/f`, `/q`, `/hub`), GUI·채팅 출력은 한국어 |
| 2 | 계층 분리 | **3계층**: 유저 루트 / 단일 운영 **`/ops`** *(별칭 `/admin`)* / 개발·디버그 **`/suitdev`** *(PROD 기본 잠금)* |
| 3 | GUI vs CLI | **GUI 우선 + 전체 CLI 병행** (인자 없이 실행 시 `sgui` 오픈, 파워유저용 텍스트 서브커맨드 전건 유지) |
| 4 | 유저 루트 구조 | **핵심 평탄 + 모선 공공 묶음** (`/hub` 아래 `warp·council·research·shipyard` 통합) |
| 5 | 운영자 권한 | **기존 Zanzibar 3단계 통일** (`staff_moderator` / `staff_admin` / `staff_owner` + `command:<node>#execute`, OP 하드코딩 제거) |
| 6 | 안전장치 & 정리 | **사유 필수 + 15초 2단계 확인(클릭/`confirm`) + 감사 로그 + `/ops` 운영 GUI + 레거시 중복 즉시 제거** |
| 7 | 도움말 & 인자 UX | **표준 완성형**: 유저 명령 UUID·비트마스크 전면 금지(닉네임·이름·키워드+TAB 자동완성) + 권한별 `/help` 클릭 입력 카드 + 오류 시 한국어 사용법·`[GUI 열기]` 버튼 |

---

## 2. 필수 구조 수정 기록: `Cargo`(모선 DB) vs `Storage`(설치형 NBT) & `Armory` 귀속

> `[3/7]` 및 **공장 로직 논의([factory_logic_spec.md](factory_logic_spec.md) §2)**에서 확정된 명칭·저장 백엔드 분리 원칙입니다.

- **핵심 원칙**:
  - **`Cargo` (카고)**: **모선 전용** PostgreSQL SSOT 화물고 (`MOTHERSHIP_PERSONAL` 개인 금고 + 모선 공장·바자 화물고, 비약탈·3단계 정산).
  - **`Storage` (스토리지)**: 유저/길드가 **월드 어디든 설치**하는 Polymer 보관 장치(**월드 NBT** BlockEntity/개체, `INV-STR-003` 중첩 깊이 1 & 64 KiB 가드, 야생/`BREACHED` 약탈 가능, **파괴 시 셜커식 회수** — `CUSTOM_DATA["suit_storage"]` 내장 아이템화).
  - **`Armory` (무기고)**: 월드 어디든 설치 가능하며, 설치된 개체마다 고유 영구 `workspace` 존재 (**동시 편집 1인 락 · 파괴 시 보관 부품 드롭**).
- **현재 코드 갭**:
  1. [`ArmoryStationBlock`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryStationBlock.kt#L32): 어디든 설치 가능하나 현재는 **"플레이어별 임시 에스크로 세션"**이라 블록별 영구 워크스페이스가 없습니다 → 설치 개체당 고유 `workspace` 바인딩(및 동시 편집 락·파괴 시 반환/보호 규칙) 추가 필요.
  2. [`storage V1`](../../suit-storage/src/main/resources/db/migration/storage/V1__storage_core.sql#L7): 기존 `GUILD_CARGO`·`SHELF` 명칭을 모선 전용 `Cargo`(DB)와 설치형 `Storage`(월드 NBT)로 분리 정렬 필요.
- **명령어 경계**:
  - 물리 `Armory` / `Storage` 블록 우클릭 = **그 개체 고유의 `workspace` / NBT `storage`** 열기.
  - 유저 `/cargo` = **모선 전용 Cargo** 조회·단말 연동 *(운영자 원격 진단은 `/ops storage inspect` / `/ops suit armory`)*.

---

## 3. 3계층 등록 아키텍처 (`INV-MOD-001` 독립 JAR 보존)

```mermaid
flowchart TD
    CORE[":suit-core SuitCommandRegistry (코어 훅 · 순환 의존 0)"]
    CORE --> T_USER["1계층: 유저 루트 (/menu, /bz, /hub, /g, ...) — 선택 모듈 로드 시 자동 등록"]
    CORE --> T_OPS["2계층: 단일 운영 루트 /ops (별칭 /admin) — requires(suit.ops.*)"]
    CORE --> T_DEV["3계층: 개발·디버그 /suitdev — PROD 기본 잠금 + staff_owner"]

    M_OPS[":suit-ops"] -->|"/ops sanction · circuit · stale · vanish · inspect · event"| T_OPS
    M_ECO[":suit-economy"] -->|"/ops bazaar ..."| T_OPS
    M_EXO[":suit-exosuit"] -->|"/ops suit ..."| T_OPS
    M_ZON[":suit-zone"] -->|"/ops zone ..."| T_OPS
    M_CMB[":suit-combat"] -->|"/ops combat ..."| T_OPS
    M_STR[":suit-storage"] -->|"/ops storage ..."| T_OPS
    M_CORE[":suit-core"] -->|"/ops config · perm · status"| T_OPS

    M_EXO -. "fire · tactical · impulse · cipher test" .-> T_DEV
    M_CMB -. "ballistic test · reload" .-> T_DEV
```

- `:suit-core`가 `ops`·`suitdev` 루트 빌더 확장 훅(`registerOpsBranch`, `registerDevBranch`)을 제공하므로, `:suit-economy`가 `:suit-ops`에 의존하지 않고도 `/ops bazaar`를 안전하게 마운트합니다(`0 split packages`, `INV-MOD-001`).
- 권한이 없는 유저에게는 Brigadier `requires(...)` 단계에서 `/ops`, `/suitdev`가 **TAB 자동완성에서 완전히 숨겨집니다**.
- 모든 단축 별칭은 로직 복제 없이 얇은 Brigadier 위임 헬퍼로 등록합니다.

---

## 4. 1계층: 유저 명령어 전체 맵 (GUI-First + 전체 CLI 병행)

> **규칙**: 인자 없이 실행하면 기본 `sgui`가 열립니다(단순 수치 조회 `/bal` 제외). 모든 루트는 `<root> help`를 공통 지원합니다.

| 정식 루트 | 별칭 | 소유 모듈 | 인자 없음(기본) | 핵심 CLI 서브커맨드 (파워유저 병행) |
|---|---|---|---|---|
| `/menu` | `/m` | `:suit-core` | 통합 허브 `sgui` *(로드된 모듈 버튼만 표시)* | — |
| `/help` | — | `:suit-core` | 권한 필터링 클릭 도움말 카드 | `/help [topic]` |
| `/settings` | `/opt` | `:suit-core` | 유저 설정 `sgui` *(현재 `recoilKick` 토글만 제공 — `shader`/`sidebar` 미연동 플레이스홀더는 어댑터 연동 전까지 PR 2에서 제거됨)* | `/settings recoil <on\|off>` *(계획/보류: `shader <full\|low\|off>`, `sidebar <on\|off>`)* |
| `/balance` | `/bal` | `:suit-core` | 보유 코인 채팅 요약 | *(추후 송금 추가 시 `/bal pay <player> <amount>`)* |
| `/bazaar` | `/bz` | `:suit-economy` | `BazaarMarketGui` | `buy\|sell <item> <qty>`, `order buy\|sell <item> <qty> <price>`, `orders`, `cancel <id>`, `history`, `claim [all\|id]` |
| `/hub` | `/warp` | `:suit-mothership` | 모선 빠른 이동 `sgui` *(파일런 워프 연동)* | `warp [district]`, `council [list\|info\|propose\|vote\|treasury]`, `research [list\|info\|contribute]`, `shipyard [list\|order]`, `event [list\|create\|cancel]` *(구현: `event` 미등록)* |
| `/guild` | `/g` | `:suit-social` | 길드 관리 `sgui` | `create <name>`, `info [guild]`, `list`, `invite\|kick <player>`, `accept <guild>`, `leave`, `role <player> <role>`, `ally\|war\|neutral <guild>`, `merc ...`, `disband` *(구현: `info\|create\|invite\|accept <guildUuid>\|leave\|disband` 부분집합)* |
| `/party` | `/p` | `:suit-social` | 파티 관리 `sgui` | `invite\|kick <player>`, `accept <player>`, `leave`, `info`, `ff <on\|off>` *(구현: `info\|create\|invite\|accept <partyUuid>\|leave\|disband` 부분집합)* |
| `/friend` | `/f` | `:suit-social` | 친구·차단 `sgui` | `add\|remove <player>`, `accept <player>`, `list`, `block\|unblock <player>` *(구현: `add\|accept <target>\|remove` 부분집합, 닉네임 또는 UUID)* |
| `/quest` | `/q` | `:suit-news-quest` | 퀘스트·계약 게시판 `sgui` | `list`, `info <id>`, `accept\|abandon\|claim <id>`, `create ...`, `cancel <id>`, `campaign [list\|info]` |
| `/zone` | — | `:suit-zone` | 내 구역/현재 구역 `sgui` | `info [zone]`, `list`, `view` *(경계 파티클)*, `acl <zone> <player\|guild> <permKeyword>`, `flag <zone> <flag> <value>`, `shield status\|recharge <zone> <hp>`, `lease grant\|revoke ...`, `ban\|unban <zone> <player>` *(구현: 길드 임원용 `subzone\|delete` 유지)* |
| `/suit` | — | `:suit-exosuit` | 슈트 현황/도움 `sgui` | `info`, `buy`, `claim`, `core list\|buy`, `part list`, `blueprint list\|info <id\|uuid>\|import <uuid\|SLB1:...>\|export` *(PR #26 `ADR-022`: `SBP1:`은 `/ops suit` 전용)*, `cipher info`, `dock list` |
| `/ship` | — | `:suit-vessel-core` / `:suit-guild-ships` | 함선 상태·워프 `sgui` | `info [ship]`, `list`, `fuel`, `warp <dest>`, `duel request\|accept\|cancel <guild>` |
| `/cargo` | — | `:suit-storage` | **모선 전용 `Cargo`** 조회·단말 `sgui` *(설치형 `Storage`는 월드 NBT 블록 우클릭)* | `list`, `info`, `history` |
| `/discord` | — | `:suit-discord` | 연동 상태·안내 출력 *(구현: 인자 없는 루트 `.executes` 미등록)* | `link`, `status`, `unlink` |

> **시민 거버넌스 분리 (`SuitAuthzEngine`)**: `mothership#council_member`, `mothership#judiciary`, `server#event_host`는 운영자(`/ops`)가 아닌 **`/hub council ...` · `/hub event ...`** 아래에서 권한 검증 후 노출됩니다. *(⚠️ PR #30 구현 차이: `SuitCommandAuthz.canAccessOpsRoot`는 `council`/`judiciary`에게 `/ops` 루트 접근을 허용하여 `/ops config` `COUNCIL` 등급과 `/ops sanction` `CIVIC` 트랙을 노출함.)*

---

## 5. 2계층: 단일 운영 콘솔 `/ops` (별칭 `/admin`) & Discord 정합

- **인자 없이 `/ops` 실행**: 운영자 전용 `sgui` 대시보드 오픈 *(6대 서킷브레이커 토글 · 미해결 `DELIVERING` Stale 건수 · 최근 제재/티켓 · Vanish 토글 · 빠른 서버 상태)*.
- **권한 매핑 (기존 [`SuitAuthzApi.kt`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/authz/SuitAuthzApi.kt#L96-L122) 3단계 + `command:<node>#execute`)**:
  - 모든 관리 명령은 바닐라 OP 레벨 하드코딩을 제거하고 `FabricPermissions` → Zanzibar로 검사합니다 *(서버 콘솔은 비상 접근 허용)*.

| `/ops` 서브커맨드 | 최소 Zanzibar 역할 | 사유 필수 | 15초 2단계 확인 | 감사 로그 | Discord `/suitops` 대응 |
|---|---|:---:|:---:|:---:|---|
| `/ops status` | `staff_moderator` | — | — | — | `/suitops status` |
| `/ops vanish [on\|off]` | `staff_moderator` | — | — | O | — |
| `/ops inspect <player>` | `staff_moderator` | — | — | O | — |
| `/ops sanction <issue\|revoke\|list> ...` *(구현: 발급 단일 경로, `revoke\|list` 미노출)* | `staff_moderator` *(`CIVIC` 트랙은 `judiciary` 허용)* | **O** | **O** *(발급)* | **O** | `/suitops sanction` |
| `/ops circuit <list\|trip\|reset> <gate>` | `staff_admin` | **O** *(trip/reset)* | **O** *(trip)* | **O** | `/suitops circuit` |
| `/ops stale <list\|resolve> <domain> <id> <action>` | `staff_admin` | **O** *(resolve)* | **O** *(resolve)* | **O** | `/suitops stale` |
| `/ops config <list\|get\|set\|audit\|reload>` | `staff_admin` *(`COUNCIL` 등급은 `council` 허용)* | **O** *(set)* | **O** *(구현: 즉시 실행, 15초 확인 미적용)* | **O** | — |
| `/ops perm <check\|grant\|revoke>` | `staff_admin` *(구현: `hasPermAdmin` 단일 검사, `staff_owner` 분리 미적용)* | **O** *(grant/revoke)* | **O** *(grant/revoke)* | **O** | — |
| `/ops bazaar <register\|toggle\|info>` | `staff_admin` | O | — | O | — |
| `/ops suit <mint\|core mint\|part give\|armory give\|cipher ...\|blueprint ...>` | `staff_admin` | **O** *(mint/give)* | **O** *(mint)* | **O** | — |
| `/ops combat <give\|ammo\|reload>` *(구현: `list\|info\|reload`)* | `staff_admin` | **O** *(give)* | — | O | — |
| `/ops zone <create\|subzone\|delete\|state\|shield config>` *(구현: `subzone\|delete`는 `/zone`에도 유지)* | `staff_admin` | **O** *(delete/state)* | **O** *(delete)* | **O** | — |
| `/ops storage <inspect\|quota\|freeze\|unfreeze\|confiscate>` | `staff_admin` | **O** *(제재/몰수)* | **O** *(confiscate)* | **O** | — |
| `/ops event <list\|create\|cancel>` *(구현: 미등록)* | `staff_admin` | O | O *(cancel)* | O | *(추후 확장)* |
| `/ops confirm <token>` | *(요청자 본인)* | — | 실행 확정 | O | — |

### 5.1 15초 2단계 확인 흐름
1. 운영자가 고위험 명령 실행 → DB/상태를 즉시 변경하지 않고 서버 메모리에 **행위자 UUID 귀속 15초 만료 토큰** 발급.
2. 채팅에 영향 대상·변경 요약·사유 + **`[실행 확인]`** 클릭 버튼(`ClickEvent.RunCommand("/ops confirm <token>")`) 및 **`[취소]`** 출력.
3. 15초 경과 또는 타인 실행 시 거부. 콘솔 배치 스크립트 용도로는 서버 콘솔에 한해 `--force` 또는 즉시 확인 허용. *(구현: 콘솔 `--force` 미등록 — 콘솔도 `CONSOLE_ACTOR_UUID=UUID(0,0)`로 15초 토큰 발급 후 `/ops confirm` 실행)*

---

## 6. 3계층: 개발 · 디버그 `/suitdev`

- **접근 조건**: `PROD` 모드에서 **기본 등록/실행 잠금** (`SUIT_DEV_COMMANDS=true` + `server:global#staff_owner` 동시 충족 시에만 허용).
- **이관 항목**:
  - `/suitdev suit fire`, `/suitdev suit tactical`, `/suitdev suit impulse` *(기존 `/suit`에서 분리)*
  - `/suitdev suit cipher decrypt|rekey|unlock` *(디버그 테스트)*
  - `/suitdev suit blueprint|part reload|export|import` *(개발 핫리로드)*
  - `/suitdev combat test-shot|reload` *(탄도·관통·도탄 디버그 오버레이)*
  - `/suitdev hud test-actionbar|posteffect` *(UI/셰이더 미리보기)*

---

## 7. 기존 → 신규 즉시 교체 매핑표 (오픈 전 중복 제거)

| 기존 명령 (제거 대상) | 신규 정식 경로 | 변경 사유 |
|---|---|---|
| `/suitcore config ...` | `/ops config ...` | 운영 콘솔 단일화 |
| `/suitcore perm ...` | `/ops perm ...` | 운영 콘솔 단일화 |
| `/bazaar admin register ...` | `/ops bazaar register ...` | 유저 루트에서 admin 제거 |
| `/bazaar admin stale ...` | `/ops stale bazaar ...` | **3중 중복 제거** |
| `/suit admin stale ...` | `/ops stale suit ...` | **3중 중복 제거** |
| `/suit admin mint\|core\|part\|armory\|cipher ...` | `/ops suit ...` | 유저 루트에서 admin 제거 |
| `/suit fire`, `/suit tactical`, `/suit impulse` | `/suitdev suit ...` | 개발 테스트 명령 격리 |
| `/suit armory` *(OP 원격)* | 물리 `ArmoryStationBlock` 우클릭 / `/ops suit armory` | 물리 설비 귀속 원칙 |
| `/zone create\|subzone\|delete\|state\|shield config` *(관리)* | `/ops zone ...` | 유저/운영 경계 분리 |

---

## 8. 표준 동사 · 인자 · `/help` · 오류 출력 UX 규칙

### 8.1 표준 동사 사전 (동의어 금지)
- **조회**: `list` (목록) · `info` (단건 상세) · `history` (이력) · `status` (실시간 상태)
- **생성/삭제**: `create` · `delete` · `cancel`
- **소셜/소속**: `invite` · `accept` · `leave` · `kick` · `ban` · `unban`
- **경제/보상**: `buy` · `sell` · `order` · `claim`
- **관리/설정**: `set` · `give` · `mint` · `reload` · `inspect`

### 8.2 인자 & TAB 자동완성 규칙
- **유저 명령에서 원시 UUID · 비트마스크 수동 입력 금지** *(예외: PR #26 `ADR-022` `Shift+Click` 클립보드 복사 기반 외부 공유 키 `/suit blueprint info|import <uuid|SLB1:...>`, 타이핑이 아닌 붙여넣기 전용)*:
  - 플레이어: 닉네임 자동완성 *(운영 `/ops`만 동명이인·오프라인 비상용 UUID 폴백 허용)*.
  - 구역/길드/아이템/탄약: 캐시된 스냅샷에서 `SuggestionProvider`로 이름·키 자동완성(서버 스레드 DB I/O 0건 — `INV-THR-001`).
  - `/zone acl` 권한: 비트마스크 숫자 대신 읽기 쉬운 키워드(`build`, `break`, `container`, `interact`, `all`, `none`).

### 8.3 `/help` 클릭 카드 & 오류 피드백 ([design_language_spec.md](design_language_spec.md) 연동)
- `/help [topic]` 및 `/<root> help`: 호출자 **Zanzibar 권한에 맞는 명령만 5~7줄** 시맨틱 색 카드로 출력. 각 줄 클릭 시 `ClickEvent.SuggestCommand`로 채팅 입력란에 자동 채움.
- **오류 출력**: 영문 내부 코드/스택 금지 → **한국어 1줄 원인 + 올바른 사용법 + `[GUI 열기]` 클릭 버튼**.
- **공통 쿨다운**: [`CommandCooldownThrottle`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/command/CommandCooldownThrottle.kt)을 모든 DB 연동 명령에 일괄 적용(기본 조회 `500ms` · 쓰기 `1000ms`, `staff_admin` 면제).

---

## 9. 불변조건 · 테스트 추적표 & 리스크

| ID | 핵심 보장 | 구현 경계 | 검증 테스트 |
|---|---|---|---|
| `INV-IDN-001` | 행위자 UUID는 `CommandSourceStack.getPlayerOrException()`에서만 유도 | 전 명령 핸들러 | 타인 대상 사칭/위조 불가 단위·통합 테스트 |
| `INV-AUTHZ-001~002` | OP 하드코딩 제거, `FabricPermissions`→Zanzibar 단일 SSOT | `SuitCommandRegistry`, `/ops` 전 브랜치 | 역할별(`user`/`mod`/`admin`/`owner`/`council`) TAB 가시성·실행 차단 테스트 |
| `INV-MOD-001` | 선택 모듈 미로드 시 해당 루트·`/ops` 브랜치만 생략, 무오류 기동 | `SuitCommandRegistry` 확장 훅 | `ModularJarArchitectureIntegrationTest` + 부분 모듈 부팅 테스트 |
| `INV-OPS-001` | 고위험 `/ops` 사유 필수·15초 본인 확인 토큰·감사 로그 | `OpsConfirmRegistry`, `OpsCommand` | 만료 토큰·타인 토큰·빈 사유 거부 테스트 |
| `INV-THR-001~002` | 자동완성 `SuggestionProvider` DB I/O 0건, GUI/인벤 서버 스레드 실행 | 스냅샷 기반 `SuggestionProvider`, `SuitGuiApi` | 스냅샷 캐시 조회 및 세션 가드 검증 |

- **핵심 리스크**:
  1. **물리 `Armory`/`Cargo` 개체 귀속 미구현**: 명령어만 먼저 정리하고 블록별 고유 `workspace`/`storage` 바인딩을 미루면, 추후 공장 로직·거점 약탈과 충돌합니다. 명령어 개편 또는 공장 착수 전에 `storage V4`(좌표/개체 바인딩)와 `Armory` 영구 워크스페이스 계약을 먼저 확정해야 합니다.
  2. **기존 통합 테스트·문서 참조**: `/suitcore`, `/bazaar admin`, `/suit admin`을 즉시 삭제할 때 `suit-integration-tests`와 Suit Studio 프리뷰 명령어를 같은 PR에서 함께 갱신해야 합니다.
  3. **GUI + 전체 CLI 병행 유지비**: 유저 편의를 위해 CLI를 전부 유지하기로 했으므로, **GUI와 CLI가 반드시 동일한 Coordinator/Service 메서드를 호출**하게 해 검증·에스크로 로직 중복을 0으로 막아야 합니다.
