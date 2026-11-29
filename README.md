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

### 2. 외골격 슈트 & 우주 비행 (`/suit`)
- **단일 Polymer 캐리어 (`suit:exosuit_carrier`)**: 서버 리소스팩/클라이언트 모드 없이 바닐라 클라이언트에 커스텀 아머/염색/트림을 투영합니다.
- **자기완결 코덱 (`CUSTOM_DATA["suit"]`)**: `identity`, `baked_spec`, `runtime_state`, `cipher`, `destroyed` 상태를 캐리어 아이템에 영속화합니다.
- **Impulse Thruster 물리**: 차원별 대기 밀도(`AtmosphereProfile`)에 따른 추력·고도 페널티, 2스택 충전·지연 냉각, 과열/연료 고갈 제어를 지원합니다.
- **모선 안전구역 (`MothershipSafezone`)**: 제곱거리 기반 안전구역 보호 및 동적 토글을 지원합니다.
- **Permadeath 1회 전이**: `ServerPlayer.die` 확정 사망 시점 믹스인을 통해 슈트 파괴(`DESTROYED`)를 정확히 1회만 기록하고 좀비 슈트 재착용을 차단합니다.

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
├── command/                # /balance, /bazaar, /suit 및 config/blueprint/cipher 서브커맨드
├── config/                 # DynamicParameterRegistry, SystemParameterSnapshot
├── database/               # HikariCP, Flyway, Exposed ORM, 환경별 DB 설정 가드
├── event/                  # 접속/사망 리스너 및 ServerPlayerDeathMixin 연계
├── exosuit/                # 캐리어 코덱, 설계도, 암호화 키, Impulse 물리, 슈트 서비스
├── gui/                    # sgui 기반 바자 마켓 및 정산함 UI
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

## 로드맵 현황

- [x] **Phase 0**: Fabric + Kotlin + PostgreSQL/Flyway 기반 및 스레드/세션 경계 구축
- [x] **Phase 1**: 바자 코어(지정가/즉시 거래, 에스크로, 정산함, 지연 보관료, P0 동시성)
- [x] **Phase 2**: 표준 슈트 Mk.1 MVP, Impulse 비행, 모선 안전구역, Permadeath 루프
- [x] **Pre-Phase 3 Hardening**: 운영 DB 가드, 서버 스레드·세션 재검증 (`23/23 INV-*`)
- [x] **Phase 2.5**: 데이터 주도 설계도·동적 설정·캐리어 모델·암호화 키/Rekey 명령어 및 검증 완료 (`53/53` 테스트 통과)
- [ ] **Phase 3 (예정)**: 복호화 설비/GUI, 코어+무기고 조립 발급, 5파츠·특수 무기, 경매장, AI/길드 확장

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
