# Suit

우주 SF 컨셉의 **Minecraft 26.3 Fabric 서버 사이드 모드**입니다.  
PostgreSQL을 단일 진실 원천(SSOT)으로 삼아 **바자(Bazaar) 거래소**, **외골격 슈트(Exosuit) 및 비행 물리**, **데이터 주도 설계도·동적 설정**, **암호화 키(Cipher Key) 해독/Rekey** 시스템을 제공합니다.

---

## 주요 기능

### 1. 경제 및 바자(Bazaar) 시스템 (`/balance`, `/bazaar`)
- **PostgreSQL SSOT 기반 주문·체결**: `SELECT ... FOR UPDATE` 행 잠금과 DB `CHECK` 제약을 통해 잔고, 주문, SELL 에스크로, 정산함의 원자성과 경제 보존 법칙을 보장합니다.
- **즉시 거래 & 지정가 주문**: 36칸 메인 인벤토리 수용량 사전 검사 후 즉시 지급하며, 레이스로 미지급된 잔여분은 정산함(`AVAILABLE -> DELIVERING -> DELIVERED`)으로 안전하게 보존합니다.
- **지연 보관료 & 거래세**: 체결 시점의 동적 세율(`tradeTaxRate`, 기본 2%)과 경과 시간 기반 지연 보관료를 자동 정산합니다.
- **서버 UI (`sgui`)**: `/bazaar` 명령어로 마켓 및 정산함 GUI를 제공합니다.
- **Stale Delivery 감시/복구**: 장시간 `DELIVERING` 상태에 머문 지급 건을 주기적으로 탐지하고 관리자 명령어로 안전하게 복구합니다.

### 2. 다목적 외골격 슈트, 물리 무기고 & 전투 HUD (`/suit`, `suit:armory_station`)
- **단일 Polymer 캐리어 (`suit:exosuit_carrier`) & 물리 부품/코어 (`suit:suit_core`, `suit:suit_part`)**: 클라이언트 모드 없이 바닐라 클라이언트에 커스텀 아머/염색/트림·코어·부품·무기고 블록을 투영합니다.
- **완전 데이터 주도 부품 레지스트리 (`suit_part_definitions`) & 빈티지 불변 스펙**: 코어·장갑·추진·골격·포구·전술·소프트웨어 정의를 PostgreSQL에서 관리하고, 발급 시점 스펙과 출하 스냅샷을 NBT(`CUSTOM_DATA["suit"]`)와 DB(`suits`)에 영구 박제합니다.
- **Polymer 무기고 설비 & 개인별 트랜잭션 `sgui` 워크벤치**: 월드 `suit:armory_station` 블록 우클릭으로 거래 가능한 물리 코어·부품·4부위 실물 갑옷(코어별 `ArmorConstraint` 적용)을 조립·재튜닝(회수/소각·봉인·튜닝 수수료·보유 부품 프리셋 자동 배치)합니다.
- **`웅크리기 + F` 전투 모드 가상 핫바 (`INV-COMBAT-HUD-SAFE`)**: 실제 야생 인벤토리(0~8슬롯)를 변경하지 않는 서버사이드 가상 핫바 오버레이 우클릭으로 포구·전술·해제를 발동합니다.
- **Impulse Thruster 물리 & 모선 안전구역**: 차원별 대기 밀도(`AtmosphereProfile`) 추력·고도 페널티, 2~3스택 충전·지연 냉각 및 제곱거리 기반 `MothershipSafezone` 보호를 제공합니다.
- **확정 사망 코어 영구 파괴 + 갑옷/부품 1회 드롭 (`INV-DEATH-LOOT-ONCE`)**: `ServerPlayer.die` 확정 사망 믹스인에서 코어(`suits` + `suit_cores`)만 `DESTROYED`로 1회 영구 파괴하고, 4부위 실물 갑옷과 `RECOVERABLE` 기능 부품을 이중 드롭 없이 전리품으로 드롭합니다.

### 3. 데이터 주도 설계도 & 암호화 키 (`config`, `blueprint`, `cipher`)
- **동적 시스템 파라미터 (`system_parameters`)**: 무잠금 스냅샷(`AtomicReference`)으로 런타임 세율, 안전구역, 대기 프로필, stale 임계치를 재시작 없이 변경하고 `parameter_audit_log`에 이력을 남깁니다.
- **설계도 코덱 (`suit_blueprints`)**: CRC32 체크섬이 포함된 `SBP1:<Base64Url>` 형식으로 슈트 설계도를 내보내기/가져오기/단종 처리할 수 있습니다.
- **물리 암호화 키 (`suit:cipher_key`)**: 비소모 키 아이템(`Items.TRIAL_KEY` 투영) 기반 소유권 검증, 1회 해독 완료 차단, Rekey(소유권/진행도 초기화) 및 물리 키 자동 발급을 지원합니다.

---

## 기술 스택

| 구분 | 구성 요소 |
|---|---|
| **Platform** | Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4` |
| **Language / Runtime** | Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`), Java `25`, Gradle `9.8.2` |
| **Database** | PostgreSQL `16`, Exposed ORM `1.6.1`, Flyway `11.20.3`, HikariCP `6.2.1` |
| **Server UI & Items** | `polymer-core` `0.18.7+26.3`, `sgui` `2.2.1+26.3` |
| **Testing** | JUnit `6.1.3` (단위 테스트 + 격리 PostgreSQL 통합/동시성 테스트) |

---

## 프로젝트 구조

```text
src/main/kotlin/prd/minecraft/suit/
├── Suit.kt                 # 모드 엔트리포인트, IoScope, 명령어/리스너 등록
├── bazaar/                 # 바자 주문, 체결, 에스크로, 정산, 지연 보관료, Stale 모니터
├── command/                # /balance, /bazaar, /suit 및 config/blueprint/cipher/armory 서브커맨드
├── config/                 # DynamicParameterRegistry, SystemParameterSnapshot
├── database/               # HikariCP, Flyway, Exposed ORM, 환경별 DB 설정 가드
├── event/                  # 접속 리스너
├── exosuit/                # 캐리어 코덱, 설계도, 암호화 키, 데이터 주도 부품/무기고, 전투 HUD, Impulse 물리, 슈트 서비스
├── gui/                    # sgui 기반 바자 마켓, 정산함, 개인 트랜잭션 무기고 워크벤치 UI
├── mixin/                  # ServerPlayerDeathMixin, ServerGamePacketListenerCombatMixin
├── thread/                 # ServerSessionGuard (서버 스레드 / IO 경계 및 세션 검증)
└── world/                  # MothershipSafezone 안전구역 보호
```

---

## 빌드 및 테스트

### 사전 요구 사항
- **Java 25** (`JAVA_HOME` 또는 `~/.gradle/gradle.properties`의 `org.gradle.java.home` 설정)
- **PostgreSQL 16** (개발용 `SUIT_DB_*`, 통합 테스트용 `SUIT_TEST_DB_*` 분리)

### 환경 변수

```bash
# 개발 / 운영 DB
export SUIT_ENV=dev # 또는 prod
export SUIT_DB_URL=jdbc:postgresql://localhost:5432/suit_dev
export SUIT_DB_USER=suit
export SUIT_DB_PASSWORD=<password>

# 격리된 통합 테스트 DB (운영/개발 DB와 반드시 분리)
export SUIT_TEST_DB_URL=jdbc:postgresql://localhost:5432/suit_test
export SUIT_TEST_DB_USER=suit
export SUIT_TEST_DB_PASSWORD=<password>
```

### 실행 명령어

```bash
# 전체 단위·통합 테스트 및 빌드
./gradlew test build

# diff 공백 및 충돌 마커 점검
git diff --check
```

---

## 로드맵 현황 (`ADR-011` / `ADR-012` 반영)

- [x] **Phase 0**: Fabric + Kotlin + PostgreSQL/Flyway 기반 및 스레드/세션 경계 구축
- [x] **Phase 1**: 바자 코어(지정가/즉시 거래, 에스크로, 정산함, 지연 보관료, P0 동시성)
- [x] **Phase 2**: 표준 슈트 Mk.1 MVP, Impulse 비행, 모선 안전구역, Permadeath 루프
- [x] **Pre-Phase 3 Hardening**: 운영 DB 가드, 서버 스레드·세션 재검증
- [x] **Phase 2.5**: 데이터 주도 설계도·동적 설정·캐리어 모델·암호화 키/Rekey 명령어
- [x] **Phase 3A-1**: 데이터 주도 부품 레지스트리(`V5`), 거래 가능 물리 코어/부품·4부위 갑옷, Polymer 무기고 워크벤치, `웅크리기+F` 가상 핫바 전투 모드, 확정 사망 코어 영구 파괴 + 갑옷/부품 1회 드롭
- [x] **Phase 3A-1.5**: 무기고 단일 TX 원자성(`armory_deliveries`), `V6` 양방향 복합 FK·`DESTROYED` 무결성, 워크벤치 4분할, Mixin 서버 스레드 경계·암호화 키 재튜닝 차단·`tuning_count` 낙관적 락·방호 권한 통일 (`18개 스위트 81/81 통과`, `28/28 INV-* VERIFIED`)
- [ ] **Phase 3A-2 (다음 예정)**: 나노입자 제3 자원, 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK`, `ARMORY_GANTRY`, `REMOTE_PARTS_SUMMON`), 다목적 비전투 유틸리티 슈트 모듈 기초
- [ ] **Phase 3B (예정)**: 모선 소형 개인 락커, 복호화/Rekey 설비, 무법자 누더기 리그, 비정형 경매장, 길드(산업·군사·경제) & 3계층 함선(길드 함선·소형 개인정), 노-레드스톤 Polymer 산업 설비 기초
- [ ] **Phase 4 (예정)**: 등급별 외부 행성·환경 기믹, 공장 AI 2-Tier & 탄력 통화(중앙은행), 개인 기반 모선 의회, 이원화 언론(크로니클러 AI + 플레이어 언론), 틱 분할 청사진·제한적 구조물 이설, 대격변 방어전 계승형 소프트 시즌

---

## 개발 규칙 및 문서

프로젝트의 아키텍처, 불변조건(`INV-*`), Git Flow 브랜치 전략은 아래 문서를 기준으로 관리됩니다.
- [AGENTS.md](AGENTS.md): 프로젝트 규칙 단일 진실 원천 (SSOT)
- [.agent/architecture.md](.agent/architecture.md): 스레드·트랜잭션·DB 경계
- [.agent/invariants.md](.agent/invariants.md): 도메인 불변조건 및 추적표
- [.agent/git/workflow.md](.agent/git/workflow.md): Git Flow 및 커밋/PR 규칙

---

## 라이선스

`All-Rights-Reserved` (자세한 내용은 [`fabric.mod.json`](src/main/resources/fabric.mod.json)을 참고하세요.)
