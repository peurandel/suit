# Minecraft `26.3` Fabric 서버 스택 · 최적화 · 운영 가드레일 명세 (`ADR-024`)

## 1. 개요

본 문서는 **Minecraft `26.3` (Unobfuscated) + Fabric Loader `0.20.1` + Java `25`** 기반의 Suit 전용 서버(`14`개 독립 Fabric JAR, 바닐라 클라이언트 100% 무모드 접속)를 안정적 20 TPS와 무복제·무우회 보안 경계 위에서 운영하기 위한 **외부 모드 스택(`ADR-024` CBT 15종 린 프로파일)**, **제거/유예/격리 기준**, **JVM 튜닝**, 및 **Suit 네이티브 스레드·성능·호환성 하드닝**을 정의한다.

- **핵심 원칙**:
  1. **바닐라 클라이언트 무결성**: 모든 라이브 모드는 순수 서버 사이드(또는 바닐라 접속을 막지 않는 선택적 프로토콜)만 허용한다.
  2. **단일 권한 원장 (`INV-AUTHZ-001`)**: 외부 모드의 모든 특권 명령은 `:suit-core` Zanzibar (`core V2~V3`) + `FabricPermissionsBridge` (`PRIVILEGED_ROOTS` `TriState.FALSE` OP 폴백 차단)가 일원 통제한다.
  3. **청크 엔진 업스트림 무포크 (`ADR-024`)**: 바닐라 청크 + `ScalableLux` 업스트림을 유지하며, 향후 `:suit-vessel-core` 함선/개인정 동적 공허 차원은 `NucleoidMC/fantasy` 런타임 차원으로 구성한다.

---

## 2. 라이브 CBT 15종 린(Lean) 외부 모드 스택 (`ADR-024`)

선행 기반 모드 2종(`fabric-api`, `fabric-language-kotlin`)과 라이브 운영·최적화·보안·UX 모드 13종(총 **15종**, + 선택 `simple-voice-chat` 1종)으로 구성한다. 배포 매니페스트 및 상세 운영 SOP는 [ops/docker-compose.prod.yml](../../ops/docker-compose.prod.yml) 및 [ops/DR_RUNBOOK.md](../../ops/DR_RUNBOOK.md)를 따른다.

| 분류 | 모드명 (`Modrinth ID`) | 핵심 역할 | CBT 설정 · 보안 가드레일 |
|---|---|---|---|
| **필수 기반 (2)** | `fabric-api`, `fabric-language-kotlin` | Fabric API `0.167.0+26.3` 및 Kotlin `2.4.21` 런타임 | `docker-compose.prod.yml` 기본 베이스 |
| **엔진·네트워크·조명 (5)** | `lithium` | 틱·AI·블록·호퍼 일반 서버 최적화 | Suit 호퍼 Mixin `priority = 500`으로 `HEAD` 선점 충돌 방지 |
| | `ferrite-core` | `BlockState` 및 이웃 캐시 중복 제거로 JVM 힙 점유율 대폭 절감 | 필수 채택 (무부작용) |
| | `krypton` | Netty 네이티브 전송·패킷 압축/버퍼 최적화 | 패킷 부하 완화 (Polymer/전투 트레이서와 호환) |
| | `scalablelux` | 블록/하늘빛 조명 전파 가속 | 단독 조명 모드로만 사용 (`Starlight`/`Moonrise` 배타) |
| | `servercore` | 동적 시뮬레이션/뷰 거리 조절로 20 TPS 방어 | `config/servercore/config.toml`: `dynamic.enabled = true`, **`activation_range.enabled = false`** (자동화/엔티티 왜곡 방지) |
| **프로파일링·지형 경계 (3)** | `spark` | CPU/GC/틱 프로파일링 및 힙 덤프 진단 | `spark.*` 권한은 `core V3` `staff_admin` 전용 (`PRIVILEGED_ROOTS`) |
| | `chunky` | 스폰/행성 반경 사전 생성(Pre-generation) | `chunky.*` 권한은 `staff_admin` 전용 |
| | `chunkyborder` | 행성·모선 원형/사각형 하드 월드 경계 | **`wrap` 모드 절대 금지** (`ZoneBoundaryGuard`/`LagCompensationBuffer` 16m 가드·`GrimAC`·고속 비행 `syncLoad` 보호). `chunkyborder.bypass.*`는 `staff_admin` 자동 부여 제외 |
| **로깅·안티치트·안티엑스레이 (3)** | `ledger` | SQLite 블록·컨테이너·엔티티 감사 및 롤백 | `backup-dual-store.sh` `--exclude='world/ledger.sqlite*'` 필수; `config/ledger.toml`에 **`suit:armory_station`, `suit:nbt_storage`, `minecraft:armor_stand` 블랙리스트** 의무화; `staff_moderator`는 `inspect\|search\|preview\|page`만 허용, `rollback`/`restore`/`purge`는 `staff_admin` + `preview` SOP 필수 (`ledger-databases` PG 연동 금지) |
| | `anti-xray` | 광물 패킷 난독화 | 전역 `enabled = false`, **행성 차원만 `enabled = true` + `engineMode = 1`** (모선/함선 공허 차원 OFF) |
| | `grimac` | 이동·전투 패킷 안티치트 | CBT 기간 **`alert-only` 고정** (`setback`/`kick`/`ban` 제거 — Exosuit Impulse 비행/SF 전투 오탐 조율). `grim.alerts`는 `staff_moderator+`, `grim.exempt*`/`grim.nosetback`/`grim.nomodifypacket`은 `staff_owner`만 변경 가능 |
| **채팅·TAB UI (2)** | `styled-chat`, `styledplayerlist` | 서버 사이드 채팅 서식 및 TAB 요약 헤더/푸터 | `<rainbow>`/`<gradient>` 플레이어 사용 차단 (`PRIVILEGED_ROOTS`: `styledchat`, `styledplayerlist` OP 폴백 차단) 및 `OpsStaffTools.isVanished` 숨김 연동 |
| **선택 Opt-in (+1)** | `simple-voice-chat` *(선택)* | 근접 음성 채팅 (미설치 바닐라 유저 정상 접속) | 기본 OFF; 활성화 시에만 `docker-compose.prod.yml`의 `24454/udp` 포트 주석 해제. `PRIVILEGED_ROOTS`는 `voicechat.admin`만 잠금(`voicechat.speak\|listen\|groups` 플레이어 기본 허용 유지) |

---

## 3. 명시적 제거(CUT) · 시즌 1 유예(DEFER) · 오프라인/스테이징 격리 모드

### 3.1 영구 제거 / Suit 자체 대체 (CUT)

| 모드명 | 판정 | 근거 및 대체 수단 |
|---|---|---|
| **LuckPerms** | **CUT (자체 대체)** | `:suit-core` Zanzibar ReBAC 단일 원장(`core V2~V3`) + `FabricPermissionsBridge` (`fabric-permissions-api-v0` `0.7.2`, `PRIVILEGED_ROOTS` `TriState.FALSE`)로 100% 대체 (`ADR-021`, `ADR-024`) |
| **Discord Integration** | **CUT (자체 대체)** | `:suit-discord` 무의존 Java 25 `HttpClient` + PostgreSQL `discord_outbox` (`FOR UPDATE SKIP LOCKED`) + OTP 1:1 연동 + `MC UUID + Zookie` 이중 검증으로 대체 (`ADR-021`) |
| **FTB Essentials / Essential Commands** | **CUT (자체 대체)** | `/hub`, `/menu`, `/settings`, `/ops`, `/ship` 등 `:suit-core`·`:suit-ops`·`:suit-mothership` 네이티브 3계층 명령어로 대체 (`ADR-023`, `ADR-024`) |
| **TabTPS** | **CUT** | `design_language_spec.md` 평시 비움 HUD·단일 ActionBar·단일 BossBar 규율과 충돌하며 `spark`·`/ops status`·Prometheus 메트릭과 중복 (`ADR-024`) |
| **Axiom** | **CUT** | 상업 운영 서버 라이선스 이슈로 배제 — 스테이징 건축은 GPL-3.0 **`WorldEdit` 단독** 표준화 (`ADR-024`) |
| **ModernFix / ModernFix-mVUS** | **CUT** | Minecraft `26.3` 환경 미지원 및 불필요 (`FerriteCore` + `Lithium` + Java 25 Compact Object Headers로 충분) |
| **Footprint / LazyAI** | **CUT** | 단기 방문 청크 폐기로 인한 월드젠 재연산 틱 랙·엔티티 중복(`Footprint`) 및 바닐라 몹 생태계 왜곡(`LazyAI`) |
| **Moonrise / Async / MCMT / TickThread** | **CUT** | Polymer 청크 패킷 킥 이슈(`#226`), `ScalableLux`/`Fantasy` 비호환(`Moonrise`), 서버 스레드 단일 소유권 `INV-THR-002` 정면 침해(멀티스레드 틱 모드) |

### 3.2 시즌 1+ 유예 (DEFER)

- **`Polydex`**: CBT 제거 → 시즌 1 `:suit-industry` 투입 시 WAILA BossBar/사이드바 OFF 조건으로만 도입 검토.
- **`BlueMap`**: CBT 간이 허브 기준 불필요 → 시즌 1 투입 시 모선 정적 뷰 전용, 실시간 플레이어 마커 OFF, 행성/함선 차원 자동 렌더링 OFF 조건 강제 (`bluemap.*`는 `core V3` `staff_admin` 전용).
- **`Alternate Current`**: `factory_logic_spec.md`의 소형 생활 레드스톤 허용 기조를 존중해 유예 — `spark` 실측에서 레드스톤 틱 병목이 확인될 때만 도입.

### 3.3 오프라인·스테이징 전용 격리 프로파일 (라이브 투입 금지)

- **오프라인 사전생성 전용 (라이브 절대 금지)**: `fabric-api,lithium,ferrite-core,scalablelux,c2me-fabric,zfastnoise,structure-layout-optimizer,chunky,spark`
  - **`C2ME` 라이브 금지 근거 (`ADR-024`)**: `NbtStorageBlock`·`ArmoryStationBlockEntity` 등 청크 NBT에 실물 자산을 보관하는 블록이 `save-all flush` 시점에 비동기 청크 직렬화 경합에 노출되는 위험을 원천 차단한다. 행성 `region` 사전 생성 완료 후 `C2ME`를 제거하고 라이브 프로파일로 기동한다.
- **스테이징 건축 전용 (라이브 금지)**: `fabric-api,fabric-language-kotlin,worldedit,carpet,spark` (`WorldEdit` GPL-3.0 단독).

---

## 4. Suit 네이티브 스레드 경계 · 성능 · 호환성 하드닝 (`ADR-024`)

외부 모드 최적화에 의존하지 않고 Suit 코드베이스 자체에서 20 TPS, `INV-THR-001 ~ 003`, 외부 모드 Mixin 공존성을 보장하기 위해 아래 하드닝이 전 모듈에 구현·검증되었다([2026-12-07-stack-hardening-redteam-audit.md](../audit/2026-12-07-stack-hardening-redteam-audit.md)):

1. **미로드 청크 동기 로드(`syncLoad`) 차단 & 고고도 안전성**:
   - `LoadedChunkRaycast.clipLoaded` 및 `CombatWorldRuntime.isExplosionOccludedAlongSegment`가 `level.isOutsideBuildHeight(pos) || level.isLoaded(pos)`를 판정하여 수평 미로드 청크 경계에서는 `syncLoad`를 차단(fail-closed)하면서도 고고도(`y > maxY`) Exosuit 광선·비행·HE 폭발을 정상 처리한다.
   - `ZoneEnforcementController` `UseItemCallback`은 수평 미로드 `hitPos`에서 `InteractionResult.FAIL`을 반환해 바닐라 `BucketItem`/`BoatItem`의 `level.clip` 동기 로드를 차단한다.
2. **지연 폭발 DDA & 핫패스 할당 제거**:
   - 폭발 엄폐 검증을 기존 729~2,197블록 3D 큐브 스캔에서 대상별 1D 지연 DDA(`isExplosionOccludedAlongSegment`, `traverseDda` `step == 0` 클램핑)로 전환해 반경 내 대상이 없을 때 블록 스캔 0건을 달성했다.
   - `CombatDamageContext`는 nullable `ThreadLocal` + `activeFrames` `AtomicInteger` 고속 탈출로 일반 바닐라 몹 피격 시 `ThreadLocal`/`ArrayDeque` 할당을 제거했다.
   - `DimensionKeyCache`는 `MapMaker().weakKeys().makeMap()`으로 MC `26.3` `ResourceKey.VALUES` 약한 인터닝을 보존해 임시 함선/탐사 차원 누수를 차단한다.
   - `NbtStorageCodec`은 128-슬롯 `WeakReference<CustomData>` 참조 동일성(`===`) 캐시로 패킷 동기화당 `copyTag()` 복제를 제거했다(`CUSTOM_NAME` 베이크 미사용).
3. **Mixin 외부 호환성 & MC `26.3` 프로토콜 정합화 (29/29 Mixins)**:
   - 전체 29종 Mixin에서 `@Redirect` **0건** 달성 — 구역 Mixin 4종(`ZoneExplosionMixin`, `ZoneFallingBlockMixin`, `ZoneLavaMixin`, `ZoneWitherGriefMixin`)을 `@WrapOperation`으로 전환.
   - `ZoneHopperMixin.java`·`ZoneMinecartHopperMixin.java`에 `priority = 500`을 부여해 `Lithium` 등 최적화 모드의 `HEAD` 조기 반환보다 먼저 구역 경계 검사를 실행.
   - `ShulkerBoxNestingGuardMixin.java`는 bare `@Override canPlaceItem` 없이 `@Inject(method = "canPlaceItemThroughFace")`만 사용해 타 모드 호환성과 빈 바닐라 컨테이너 셜커 투입을 보장.
   - `ServerGamePacketListenerCombatMixin`의 `ackBlockChangesUpTo(packet.sequence)`와 `SuitWeaponController`/`ZoneEnforcementTicker`의 `player.syncVelocity = true`로 MC `26.3` 클라이언트 예측 정지·속도 미동기화를 해소.
4. **비동기 I/O 및 DB 풀 규율**:
   - `DiscordRestClient`는 `HttpClient.sendAsync` 논블로킹·취소 전파 + 종료 시 동기 `shutdownNow()` + 데몬 스레드 `close()`로 서버 스레드 정지 위험을 제거했다.
   - `DatabaseHandle`은 `Dispatchers.IO` 직접 실행을 유지해 HikariCP `connectionTimeout = 10s` 부하 차단과 `suit_db_pool_waiting_threads` Prometheus 관측성을 보존한다.

---

## 5. Java 25 JVM 프리셋 및 운영 체크리스트

- **기본 힙 & 객체 헤더 (`ops/docker-compose.prod.yml`)**: `MC_MEMORY=8G`, `JVM_XX_OPTS=-XX:+UseCompactObjectHeaders` (Java 25 정식 기능, 힙 오버헤드 절감).
- **GC 프리셋**:
  - **CBT 8~12G (G1GC)**: `-XX:+UseCompactObjectHeaders -XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=100 -XX:+UnlockExperimentalVMOptions -XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40 -XX:G1HeapRegionSize=8M`
  - **스케일 16G+ (Generational ZGC)**: `-XX:+UseCompactObjectHeaders -XX:+UseZGC -XX:-ZUncommit -XX:+AlwaysPreTouch -XX:+DisableExplicitGC`
- **백업·DR 및 사전 배포 절차**:
  1. 오프라인 사전생성 프로파일(`C2ME` + `Chunky`)로 행성 반경 사전 생성 후 `C2ME` 제거.
  2. 라이브 CBT 15종 프로파일 + `14`개 Suit JAR(`verifyModuleJars` 통과) 배포, `config/ledger.toml`·`servercore`·`antixray`·`GrimAC`·`Chunky Border` 가드레일 검증.
  3. [ops/scripts/backup-dual-store.sh](../../ops/scripts/backup-dual-store.sh)(`world/ledger.sqlite*` 제외) + PostgreSQL WAL/PITR 아카이빙 활성화 ([ops/DR_RUNBOOK.md](../../ops/DR_RUNBOOK.md)).
