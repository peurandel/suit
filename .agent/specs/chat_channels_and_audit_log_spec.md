# Feature Spec: 전 채널 인게임 채팅(`/gc`, `/pc`) 및 논블로킹 구조화 JSONL 채팅 감사 로거

- **상태**: Implemented
- **작성일**: 2026-12-13
- **관련 로드맵 Phase**: M5 / `ops-agents` 전 채널 연동 준비

---

## 1. 목적 및 범위 (Scope)
- 운영 보조 에이전트(`peurandel/ops-agents`)가 인게임 **모든 수집 가능 채널**(`mc_public`, `mc_whisper`, `mc_guild`, `mc_party`)을 출처별로 구분해 수집·감사할 수 있도록 Suit 서버에 구조화 JSONL 채팅 감사 로거와 길드/파티 채팅 명령을 추가합니다.
- 바닐라 `/msg`, `/tell`, `/w` 귓속말에도 `CHAT_MUTE`(`server:global#muted`) 제재를 동일하게 적용합니다.
- **비범위 (Out of Scope)**:
  - 채팅 내용의 PostgreSQL 영속 저장 (DB 마이그레이션 `0`건 — 로컬 JSONL 파일 append + `ops-agents` 30일 TTL 관리).
  - `/teammsg` 수정 (바닐라 스코어보드 팀은 Suit 길드/파티 체계가 아님) 및 자동 제재 실행.

---

## 2. 기능 요구사항 (Functional Requirements)
- [x] `REQ-CHT-001`: `:suit-core` `ChatAuditLogService`는 UTF-8 JSONL 포맷(`ts`, `channel_type`, `channel_id`, `sender_id`, `sender_name`, `recipient_id`, `content`)으로 비동기 큐 기반 기록을 수행하며 서버 스레드를 블로킹하지 않습니다.
- [x] `REQ-CHT-002`: `ServerMessageEvents.CHAT_MESSAGE`를 통해 공개 채팅(`mc_public`)을 기록합니다.
- [x] `REQ-CHT-003`: `:suit-core` thin-shell Java Mixin `MsgCommandMixin`이 `MsgCommand.sendMessage`를 가로채어 `CHAT_MUTE` 대상의 귓속말을 차단하고 정상 귓속말을 `mc_whisper` JSONL로 기록합니다.
- [x] `REQ-CHT-004`: `:suit-social`에 `/guild chat <message>` (`/gc <message>`) 및 `/party chat <message>` (`/pc <message>`) 명령을 추가하여 O(1) 스냅샷 기반 전달, `CHAT_MUTE` 차단, `mc_guild`/`mc_party` JSONL 기록을 수행합니다.

---

## 3. 아키텍처·동시성·스레드 경계
- **스레드 경계 (`INV-THR-001 ~ 003`)**:
  - `ChatAuditLogService.enqueue`는 서버 스레드에서 유계 `ArrayBlockingQueue.offer()`로 즉시 반환(논블로킹)하고, 실제 파일 open/append/flush I/O는 전용 데몬 스레드 `suit-chat-audit-writer`에서만 수행합니다.
  - 배치마다 파일을 reopen(`CREATE`, `APPEND`)해 외부 logrotate/truncate 이후에도 유실 없이 이어 쓰고, `SERVER_STOPPING` 시 `stop()`으로 잔여 큐를 flush합니다.
- **무잠금 20 TPS 라우팅 (`INV-SOC-002`)**:
  - 길드/파티 채팅 수신자 목록은 `SocialSnapshot.membersOfGuild(guildId)` 및 `PartyManager.snapshot().partyOf(uuid)`(`AtomicReference`)에서 DB I/O 없이 O(1) 조회합니다.
- **모듈 경계 (`INV-MOD-001`)**:
  - `:suit-core`는 `prd.minecraft.suit.core.chat`·`prd.minecraft.suit.core.mixin`을 소유하고, `:suit-social`은 기존 dependency `:suit-core` API(`ChatAuditRuntime`, `SuitCommandRegistry`)만 사용합니다.
- **신원 및 제재 정합성 (`INV-IDN-001`, `INV-AUTHZ-001`)**:
  - 모든 발신자는 `CommandSourceStack.playerOrException`(또는 `source.player`)에서 유도하며, `CHAT_MUTE` 판정은 Zanzibar SSOT(`server:global#muted`) 단일 함수를 공유합니다.

---

## 4. 영향받는 불변조건 및 추적표 (Traceability)

| Requirement / INV ID | 구현 함수 / 컴포넌트 | 경계 / 스냅샷 | 검증 테스트 |
|---|---|---|---|
| `REQ-CHT-001` / `INV-THR-001` | `ChatAuditLogService.enqueue`, `ChatAuditRuntime` | `ArrayBlockingQueue` + 데몬 writer 스레드 | `ChatAuditLogServiceTest` |
| `REQ-CHT-002` / `INV-IDN-001` | `CorePlayerJoinListener` (`ALLOW_CHAT_MESSAGE`, `CHAT_MESSAGE`) | 서버 스레드 이벤트 + `ChatAuditRuntime.record` | `ChatAuditLogServiceTest` + GameTest |
| `REQ-CHT-003` / `INV-AUTHZ-001` | `MsgCommandMixin.java` → `ChatAuditRuntime.onVanillaWhisper` | `@Mixin(MsgCommand.class)` + `server:global#muted` | `SuitMixinRegressionGameTest` |
| `REQ-CHT-004` / `INV-SOC-002`, `INV-MOD-001` | `SocialSnapshotCache`, `SocialChatRouter`, `SocialCommand` (`/gc`, `/pc`) | `AtomicReference` `SocialSnapshot` / `PartySnapshot` | `SocialChatRouterTest` + GameTest |

---

## 5. 명령어 & 로그 포맷
- `/guild chat <message>` / `/gc <message>`: 소속 길드 온라인 멤버에게 `[길드][TAG] <닉네임>: <메시지>` 전달 (`500ms` 쿨다운, 최대 `256`자, 제어문자/BiDi 제거)
- `/party chat <message>` / `/pc <message>`: 소속 파티 온라인 멤버에게 `[파티] <닉네임>: <메시지>` 전달
- JSONL 경로 환경변수 `SUIT_CHAT_AUDIT_LOG_PATH` (미설정 시 `<serverDir>/logs/suit-chat-events.jsonl`, `off`/`false`/`disabled` 시 비활성)

---

## 6. PR #46 감사 후속 하드닝 (`2026-12-13`, `feature/adr028-governance-and-day1-ux`)

1. **공개 채팅·`/me`·`/say` JSONL 감사 통합 (`CorePlayerJoinListener`)**:
   - `ServerMessageEvents.CHAT_MESSAGE` 리스너가 `ChatType.CHAT`뿐 아니라 `ChatType.EMOTE_COMMAND`(`mc_public` `/me` 온디맨드 활성화 시) 및 `ChatType.SAY_COMMAND`(`/say`)까지 구조화 JSONL 감사 원장에 기록한다.
2. **`ChatAuditLogService` 동시 쓰기 직렬화·드롭 계측·경로 복구 (`ChatAuditLogServiceTest`)**:
   - `writeLock`으로 `writeLines(lines)`(백그라운드 flush + `stop()` 최종 드레인) 직렬화를 보장하고, `IOException` 발생 시 `droppedCounter`를 정확히 증가시키며, `resolveLogPath`의 잘못된 커스텀 경로 입력 시 `Path.of` 예외 없이 기본 로그 경로로 안전 폴백한다.
3. **길드/파티 채팅 포매팅 코드(`§`) 제거 & `/friend block` 수신 필터 (`SocialChatRouter`)**:
   - `sanitizeChatMessage`에서 제어·BiDi 문자 외 레거시 섹션 문자(`\u00A7`)를 제거하고, `resolveGuildChat`·`resolvePartyChat`가 수신자별 `isBlockedByRecipient`(`snapshot.isBlocked(recipient, senderUuid)`) 대상을 제외하며, 플레이어 대면 `(CHAT_MUTE)`·`[Guild]`·`[Party]` 라벨을 한국어/로컬 규격으로 정렬했다(`SocialChatRouterTest`).
4. **길드/파티 채팅 bare 명령 힌트 (`SocialCommand`)**:
   - 인자 없이 `/guild chat`, `/gc`, `/party chat`, `/pc` 실행 시 사용법 안내를 출력한다.
