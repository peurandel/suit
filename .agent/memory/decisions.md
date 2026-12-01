# Architecture Decision Records (ADR)

Suit 프로젝트의 주요 아키텍처 및 운영 결정을 시간순으로 기록합니다. 새로운 중요 결정이 내려지면 번호를 증가시켜 추가합니다.

---

## ADR-001: PostgreSQL을 단일 진실 원천(SSOT) 및 최종 동시성 경계로 채택

- **상태**: 채택 (Accepted)
- **배경**: 마인크래프트 바자 거래소는 동시 주문, 즉시 매매, 취소, 정산 수령이 경쟁하는 환경이며, 인메모리 락만으로는 재시작·다중 경로·예외 상황에서 경제 보존(`INV-CONS-*`)을 보장하기 어렵다.
- **결정**:
  - 잔고(`Users.balance`), 주문(`BazaarOrders`), 체결(`BazaarTrades`), 정산(`BazaarSettlements`)의 단일 진실 원천을 PostgreSQL로 둔다.
  - 최종 동시성 제어는 PostgreSQL 행 잠금(`SELECT ... FOR UPDATE`)과 조건부 갱신으로 보장한다.
  - 애플리케이션 레벨 품목 Mutex는 경합 완화용 최적화로만 사용하며 정합성 보장으로 간주하지 않는다.
- **이행 상태**: `V2__create_bazaar_tables.sql` 및 `V3__create_suits_table.sql`에서 PostgreSQL `CHECK` 제약과 명시적 `bazaar_escrow_ledger` 도입 완료 (감사 A-02, A-03 해결).

---

## ADR-002: 서버 스레드와 DB I/O 스레드 경계 분리

- **상태**: 채택 (Accepted)
- **배경**: Minecraft 서버 틱 스레드에서 DB 쿼리를 실행하면 TPS 저하와 서버 프리즈가 발생하고, 반대로 비동기 I/O 스레드에서 인벤토리/GUI를 조작하면 동시성 버그와 크래시가 발생한다.
- **결정**:
  - 모든 PostgreSQL 작업 및 블로킹 I/O는 `Suit.ioScope`(`SupervisorJob + Dispatchers.IO`)에서 실행한다 (`INV-THR-001`).
  - 인벤토리, 플레이어, 월드, sgui 상태 조회/변경은 반드시 `server.execute`를 통해 서버 스레드에서 실행한다 (`INV-THR-002`).
  - 비동기 지급 시 대상 플레이어의 동일 세션 접속 여부를 재검증한다 (`INV-THR-003`).

---

## ADR-003: 저장소 루트 `AGENTS.md`를 프로젝트 규칙 SSOT로 일원화

- **상태**: 채택 (Accepted)
- **배경**: 여러 AI 코딩 도구(`.clinerules`, `.agents/`, IDE 설정 등)에 프로젝트 규칙을 중복 작성하면 규칙 드리프트가 발생한다.
- **결정**:
  - 저장소 루트 `AGENTS.md`를 모든 에이전트가 공유하는 유일한 프로젝트 규칙 원본(SSOT)으로 유지한다.
  - `.agent/`는 세부 아키텍처, 불변조건, 스펙, 계획, 감사 기록을 담고, 도구별 파일(`.agents/skills/`, `.clinerules` 등)은 `AGENTS.md`와 `.agent/` 문서를 참조하는 얇은 라우터/워크플로 역할만 수행한다.

---

## ADR-004: 아이템 정산 3단계 상태 전이 및 오래된 `DELIVERING` 자동 재지급 금지

- **상태**: 채택 (Accepted)
- **배경**: 인벤토리 삽입 직후 DB 확정 전에 서버가 크래시하면 아이템이 이미 지급되었는지 불명확해진다. 이때 자동 재지급하면 아이템 복사가 발생할 수 있다.
- **결정**:
  - 아이템 정산은 `AVAILABLE -> DELIVERING -> DELIVERED` 단일 토큰 기반으로 전이한다 (`INV-CNC-003`).
  - 0개 지급 실패만 동일 토큰을 해제해 `AVAILABLE`로 되돌릴 수 있다.
  - 결과가 불명확한 오래된 `DELIVERING` 행은 절대 자동 재지급하지 않고 감사 로그/관리자 수동 처리로 해결한다 (`INV-CNC-005`).
- **이행 상태**: `StaleDeliveryMonitor` 주기 탐지 및 `/bazaar admin stale`, `/suit admin stale` 수동 복구 명령어·통합 테스트 구현 완료 (감사 A-01 해결).

---

## ADR-005: 통합 테스트 전용 DB 자격 증명(`SUIT_TEST_DB_*`) 격리

- **상태**: 채택 (Accepted)
- **배경**: 동시성 통합 테스트가 개발/운영 DB에 접속해 테이블을 초기화하면 데이터 손실 위험이 크다.
- **결정**:
  - 통합 테스트는 `SUIT_TEST_DB_*` 환경 변수만 허용하며, `SUIT_DB_*` 기본값으로 폴백하지 않는다.
  - 파괴적 setup/cleanup은 테스트 전용 격리 schema/database 내부에서만 실행한다.
  - `SUIT_TEST_DB_*` 부재로 skip된 테스트는 통과가 아닌 **미검증**으로 보고한다.

---

## ADR-006: Minecraft 26.3 (비난독화) · Fabric Loom 1.19 · Java 25 · Kotlin DSL 채택

- **상태**: 채택 (Accepted)
- **배경**: Mojang이 연도 기반 버저닝(`26.x`)과 비난독화(Unobfuscated) 코드베이스로 전환하면서, 기존 1.21.x + Yarn + Java 21 기반 툴체인은 26.3을 지원하지 않는다.
- **결정**:
  - Minecraft `26.3` + Fabric Loader `0.20.1` + Fabric API `0.167.0+26.3` + Fabric Loom `1.19.4`를 사용한다.
  - 비난독화 전환에 따라 Yarn 매핑 의존성을 제거하고, `implementation` 기반 의존성과 `loom.serverOnlyMinecraftJar()`를 적용한다.
  - Gradle `9.8.2` (Kotlin DSL), Java `25`, Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`)로 초기 개발 환경을 표준화한다.

---

## ADR-007: Flyway 버전 관리형 SQL 마이그레이션 및 HikariCP 커넥션 풀 채택

- **상태**: 채택 (Accepted)
- **배경**: `SchemaUtils.create`는 누락 테이블 생성용일 뿐 `CHECK` 제약 추가나 스키마 진화·롤백을 관리할 수 없다. 또한 서버 종료 및 격리 테스트 스키마 수명주기를 안전하게 관리할 커넥션 풀이 필요하다.
- **결정**:
  - 스키마 관리는 `Flyway` (`11.20.3`, `classpath:db/migration`) 기반 버전 관리형 SQL 마이그레이션으로 일원화한다.
  - DB 커넥션 풀은 `HikariCP` (`6.2.1`)를 사용하고 `DatabaseHandle` 단위로 수명주기를 관리해 런타임(`DatabaseManager`)과 격리 스키마 통합 테스트(`SUIT_TEST_DB_*`)를 분리한다.
  - 서버 사이드 UI/커스텀 아이템용 `eu.pb4:polymer-core` (`0.18.7+26.3`) 및 `eu.pb4:sgui` (`2.2.1+26.3`)의 Minecraft 26.3 호환 빌드가 `https://maven.nucleoid.xyz`에 존재함을 사전 확인했다.

---

## ADR-008: Polymer 기반 슈트 UUID 영속화, 3단계 지급 보존 및 착용 사망 Permadeath 파이프라인

- **상태**: 채택 (Accepted)
- **배경**: Phase 2 최소 플레이 루프에서 바닐라 클라이언트 호환성을 유지하면서 슈트 아이템을 지급하고, 구매 직후 세션 이탈·인벤토리 경합으로 슈트가 소실되지 않으며, 사망 시 드롭 없이 영구 파괴되어야 한다. 또한 바자 거래세(2%)는 기존 지연 보관료(`storage_fee`)와 분리해 독립 감사 가능해야 한다.
- **결정**:
  - `StandardSuitMk1Item`은 `SimplePolymerItem`으로 구현해 바닐라 `Items.NETHERITE_CHESTPLATE`로 투영하고 `DataComponents.CUSTOM_DATA`에 PostgreSQL `suits.suit_uuid`를 바인딩한다.
  - 슈트 지급도 바자 정산(`ADR-004`)과 동일하게 `suits.delivery_status`(`AVAILABLE -> DELIVERING -> DELIVERED`) + `delivery_token` 3단계 전이를 적용하여 세션 이탈·인벤토리 부족 시 `AVAILABLE`로 안전 복귀(`/suit claim`)하고, 오래된 `DELIVERING`은 자동 재지급 없이 `StaleDeliveryMonitor` 및 `/suit admin stale`로 수동 처리한다.
  - 런타임 비행 상태(`SuitFlightController`)는 플레이어 UUID가 아닌 `suit_uuid` 단위로 격리하고, `SuitDeathListener`가 `ALLOW_DEATH` 단계에서 흉갑 슬롯을 비운 뒤 즉시 런타임 캐시를 무효화하고 PostgreSQL에서 `ACTIVE -> DESTROYED`를 1회 전이한다.
  - `V3__create_suits_table.sql`에서 `bazaar_trades.trade_tax` 컬럼을 추가해 `storage_fee`와 거래세를 분리 기록하고 `(storage_fee + trade_tax) <= total_price` DB `CHECK` 제약을 강제한다.

---

## ADR-009: 운영 환경 DB 명시 설정 강제(A-05) 및 ServerSessionGuard 기반 스레드·세션 불변조건 런타임 검증

- **상태**: 채택 (Accepted)
- **배경**: 초기 감사 `A-05`에서 지적된 `DatabaseConfig.fromEnv`의 개발용 URL/User 기본값 폴백은 운영 배포 오설정 위험이 있었으며, `INV-THR-002`/`INV-THR-003`는 정적 감사만 존재하고 자동화 검증이 부재했다.
- **결정**:
  - `SuitEnvironmentMode` (`DEV` / `PROD`, `SUIT_ENV` 또는 `SUIT_PROFILE`)를 도입해 `PROD` 모드에서는 `SUIT_DB_URL`, `SUIT_DB_USER`, `SUIT_DB_PASSWORD` 모두 명시하지 않으면 즉시 예외로 차단하고 미지원 프로필 문자열도 거부한다. 또한 `DatabaseConfig.redactJdbcUrl`로 시작 로그 내 URI/쿼리 비밀정보를 마스킹한다.
  - `prd.minecraft.suit.thread.ServerSessionGuard`를 도입해 `SERVER_STARTED`에 서버 스레드를 바인딩하고 `DatabaseHandle.dbQuery` 진입 전 서버 스레드 동기 호출을 즉시 차단(`INV-THR-001`)하며, `BazaarCoordinator`·`PlayerJoinListener`·`SuitCommand`의 비동기 후속 처리를 `runOnValidatedSession`/`runWithSessionCheck`로 통합해 서버 스레드 실행(`INV-THR-002`) 및 동일 세션 참조 동일성(`INV-THR-003`)을 단위·PostgreSQL 통합 테스트로 검증한다.

---

## ADR-010: 캐리어 `CUSTOM_DATA["suit"]` 자기완결 모델, 설계도 저장소(`SBP1:`), 무잠금 동적 변수 엔진 및 물리 암호화 키 기반 (Phase 2.5)

- **상태**: 채택 (Accepted)
- **배경**: Phase 2 MVP에서는 `SuitMk1Spec.DEFAULT`, 바자 거래세율(2%)/보관료율(0%), 차원 대기 상수, 모선 안전구역, 모니터 주기가 코드에 고정되어 있었고, 슈트 비행 상태가 미착용 슈트까지 전역 힙 맵(`suitStates`)에 상주하여 장기 운영·길드 커스텀 슈트·거버넌스 세율 조정을 서버 재시작 없이 처리하기 어려웠다.
- **결정**:
  - **캐리어 자기완결 `CUSTOM_DATA["suit"]`, 무복사 참조 캐시 및 중복·사망·크래시 방어**: 단일 범용 Polymer 캐리어 아이템(`suit:exosuit_carrier`, 기존 `StandardSuitMk1Item`을 `command/` 호환 파사드 `object`로 유지)이 발급 시점의 불변 스펙(`baked_spec`), 이산 상태 전이(추진·`refuelStack`·로그아웃/종료 플러시) 시 갱신되는 가동 상태(`runtime_state`), 암호화 슬롯(`cipher` — 누락/손상 시 `UNENCRYPTED` 자가 복구), 파괴 플래그(`destroyed`)를 직접 휴대한다(`INV-SPEC-IMMUTABLE`). `SuitFlightController`는 온라인 착용자에 한해 `CustomData` 참조 동일성(`===`) 기반 경량 캐시로 매 틱 `copyTag()` 부하를 없애고, `ActiveSuitOwnershipTracker`로 동일 `suit_uuid` 중복 동시 가동을 차단(UUID 재발급 금지)하며, 최초 착용 시 비동기 PostgreSQL `DESTROYED` 대조로 크래시 롤백 좀비 슈트를 소거한다. 사망 영구 파괴는 취소 가능한 `ALLOW_DEATH` 대신 `ServerPlayerDeathMixin` (`ServerPlayer.die` `HEAD`)으로 이동해 사망이 취소된 경우 슈트 소실을 방지한다.
  - **영구 설계도 도서관 (`suit_blueprints` + `SBP1:`)**: `V4__create_blueprints_and_system_parameters.sql`에서 `suit_blueprints`와 `suits.blueprint_revision`을 도입하고, 4바이트 CRC32 체크섬 포함 휴대용 `SBP1:<Base64Url>` 코덱(`SuitBlueprintCodec`)으로 설계도 등록·개정·단종·이식을 지원한다.
  - **무잠금 동적 시스템 변수 엔진 (`system_parameters` + `parameter_audit_log`)**: 거시경제(`bazaar.*`), 안전구역(`mothership.safezone.*`), 차원 대기(`atmosphere.*`, 미등록 차원은 진공 `rho0 = 0.0` 기본값), 비행·모니터 상수를 PostgreSQL에서 범위 검증 + 감사 로그와 함께 갱신하고 `AtomicReference<SystemParameterSnapshot>`으로 20 TPS 서버 스레드에 무부하 노출한다(`INV-THR-001`).
  - **물리 암호화 키 (`CipherKeyItem`)**: 바닐라 `Items.TRIAL_KEY`로 투영되는 비소모성 `suit:cipher_key`를 도입해 메인 36칸 또는 오프핸드 소지 시 동일 `encryption_uuid` 슈트 기동을 허용하고, Rekey 시 활성 키 소지를 강제한다(`INV-CIPHER-KEY`).

---

## ADR-011: 물리 코어·부품·4부위 갑옷 무기고 워크벤치, 4대 전개 모드, 나노입자, 전투 모드 핫바 및 사망 부품 드롭 체계 (Phase 3A 재설계)

- **상태**: 채택 (Accepted — `2026-11-29`, 코드 구현 전 스펙·계획 확정)
- **배경**: 미커밋 Phase 3A v1 초안은 DB 장부 코어 1개만 소비하면 GUI 버튼 순환으로 모든 기능 부품·전술 모듈을 무료 선택해 1회성 봉인 슈트를 출하하고, 카탈로그와 무기 수치를 다시 코드에 하드코딩하며, `/suit fire` 명령어로 사격하는 구조였다. 원형 프로젝트(`Customizable-IronMan-DataPack`)와의 철학 검증 및 설계 정렬 인터뷰 결과, 물리 자산 기반 조립·재튜닝·외형 자유도·바자 부품 경제 순환·핫바 조작 손맛을 회복하도록 Phase 3A를 `3A-1`과 `3A-2` 2단계로 전면 재설계하기로 결정했다.
- **결정**:
  - **물리 코어·부품·4부위 갑옷 투입 및 탈부착·봉인 유연성**: 코어와 모든 기능 부품(`SuitPartItem`)은 제작·바자·유저 간 거래가 가능한 실물 아이템으로 발급하며, 무료 버튼 생성과 무료 프리셋을 폐지한다(프리셋은 보유 부품 가이드+자동 배치로 전환). 기본 정책은 무기고에서 튜닝 수수료 지불 시 기존 부품·갑옷을 100% 물리 회수하며 교체 가능(`MUTABLE_AT_ARMORY` / `RECOVERABLE`)하되, 코어·부품 데이터 플래그로 영구 봉인(`SEALED_ON_SHIP`)이나 탈착 시 소각(`DESTROY_ON_REMOVE`)을 유연하게 지정한다.
  - **4부위 실물 갑옷 + 장갑 기능 모듈 분리 & 코어별 갑옷 제약**: 유저가 직접 꾸민 4부위 실물 갑옷 슬롯(외형·기본 방어·인챈트 + 코어별 `ArmorConstraint` 허용 규칙)과 장갑 기능 모듈 슬롯(공간장갑 `Scale 1.35`·ERA·STF 등 물리 트레이드오프)을 분리 장착한다. v1.1 5대 파츠 골격 위에 코어별 전술 슬롯 수(기본 2개, 가변)와 소프트웨어/패시브 칩 슬롯을 데이터로 확장한다.
  - **완전 데이터 주도 부품 레지스트리 & 부품 단위 빈티지**: `SuitPartCatalog` / `SuitWeaponController`의 하드코딩을 제거해 PostgreSQL `suit_part_definitions` + `behavior_key` 실행기 구조로 전환한다. 물리 부품·코어 발급 시점 스펙을 각 아이템 NBT에 박제하고 출하/튜닝 시 DB 스냅샷(`baked_spec_json`, `loadout_json`, `armor_snapshot_json`)에 완전 영속화해 지연 수령(`/suit claim`) 시 재계산 변질을 차단한다.
  - **Polymer 무기고 설비 블록 & `웅크리기+F` 전투 모드 가상 핫바**: 일반 유저는 월드 Polymer 무기고 설비 블록을 우클릭해 개인별 트랜잭션 `sgui` 워크벤치(종료 시 미적용 투입 재료 자동 반환)를 이용하며 `/suit armory`는 OP 테스트 전용으로 전환한다. 슈트 착용 중 `웅크리기+F`로 야생 모드 ↔ 전투 모드를 토글하며, 실제 인벤토리를 건드리지 않는 서버사이드 가상 핫바 오버레이(`1=포구, 2..N=전술, 9=해제/도킹`) 우클릭으로 발동한다(`INV-COMBAT-HUD-SAFE`).
  - **4대 전개 모드 & 나노입자 제3 자원 (`Phase 3A-2`)**: 코어 속성 `SuitDeploymentMode`(`ARMORY_GANTRY`, `ARMOR_STAND_DOCK`, `REMOTE_PARTS_SUMMON`, `NANO_DEPLOY`)를 데이터 주도로 지원하고, 나노 코어 계열에 한해 제3 자원 **나노입자**(부위별 내구도↔나노 다이얼, 해제 시 잔여 내구도 환수, 현장 수복·형태 전환, 바자 카트리지 보급)를 도입한다. `ARMOR_STAND_DOCK` 거치 슈트는 암호키 연동 접근 제어를 적용하며, 안전구역 밖에서 타인이 파괴 시 암호 잠긴 캐리어 아이템으로 드롭해 길드 복호화 컨텐츠와 연결한다.
  - **확정 사망 처리 정책 (코어 Permadeath + 갑옷/부품 1회 드롭)**: 착용 중 확정 사망(`ServerPlayer.die` `HEAD`) 시 **코어(`suit_uuid`)만 영구 파괴(`ACTIVE -> DESTROYED`)**하고, 장착 중이던 4부위 실물 갑옷과 `RECOVERABLE` 기능 부품은 이중 드롭 없이 사망 지점에 정확히 1회 전리품으로 드롭한다(`INV-DEATH-LOOT-ONCE`).

---

## ADR-012: 마스터 비전 정렬 — 대격변 소프트 시즌, 3계층 함선, 노-레드스톤 Polymer 산업, 정치 분리 및 이원화 언론 체계

- **상태**: 채택 (Accepted — `2026-12-01`, `/grill-me` 7대 설계 축 정렬 완료)
- **배경**: `Phase 3A-1` 완료 후 `Phase 3A-2` 진입 전 전체 장기 계획을 재점검한 결과, 기존 기획 문서 사이에 ① `'길드 함선 = 마인팜'`과 `'가내수공업 전면 배제'` 간 충돌, ② 화폐 최초 발행(Faucet) 및 월드 수명주기(영속 vs 시즌) 미정의, ③ 솔로/라이트 유저의 우주 참여·개인 함선 허용선·함선 파괴 수위 미정의, ④ 구조물 텔레포트·설계도 복제 정책·비전투 전문 직군·길드 정치 권한·크로니클러 AI 언론 범위 미정의 문제가 존재했다.
- **결정**:
  1. **최상위 정체성 · 운영 전제 · 대격변 방어전 계승형 소프트 시즌**:
     - 서버 정체성은 **기술 개척과 경제 순환을 중심으로 생존·약탈·산업·건축·언론·정치가 공존하는 살아있는 SF 가상 사회**로 확정한다.
     - 초기에는 **1인 개발(AI 보조) + 무인 자동화**로 구축하되, 오픈 후 빌더·운영진·개발 기여자를 점진적으로 합류시킬 수 있는 모듈형 구조로 설계한다.
     - 월드 수명주기는 **대격변 방어전 계승형 소프트 시즌**을 채택한다. 시즌 말 대격변 이벤트에서 방어 측이 선택한 핵심 시설(기록보관소, 공장, 박물관, 보존 문화재 등)을 지정 시간 동안 지켜내면 다음 시즌으로 살아남아 계승되며, 청사진·명성·역사 기록은 영구 계승하고 일반 경제·장비는 초기화한다.
  2. **계층형 약탈 경계 · 수평 중심 기술 발전 · 다목적 슈트 플랫폼**:
     - 야생/외부 행성의 모든 기지·창고·시설은 **100% 무보호 약탈 대상**으로 유지한다. 절대 보호 예외는 **모선 안전구역 내 중앙은행 계좌·바자 정산함·소형 개인 락커**로 한정하며, 길드 함선은 평시 보호 후 **판돈 결투 유예 종료 시 약탈 허용**, 보존 문화재는 물리 보호 없이 **모선 차단·현상금 사후 응징**을 적용한다.
     - 시즌 내 기술 발전은 **수평적 기능·상성 확장 중심 + 완만한 수직 상한** 원칙(유리 대포·코어 영구 파괴·누더기 리그·모선 복구 퀘스트)으로 신규-기존 격차를 관리한다.
     - 슈트는 비행·환경 생존·전투를 넘어 무기고 부품(`behavior_key`) 조합에 따라 **채굴(레이저·스캐너)·건축(호버·도달 보조)·공병(수리·보급)·탐사**까지 분화하는 **다목적 외골격 플랫폼**으로 확장한다(단, 슈트 단독 우주 항해/차원 도약 금지 원칙 유지).
  3. **3계층 우주 함선 구조 · 선체 영속/모듈 파손 · 등급별 외부 행성**:
     - 우주 활동은 **모선**(공용 허브·현재 정박 행성 관문) + **길드 함선**(길드 공동 마인팜·대형 설비·승선권/객실 임대·용병 계약으로 라이트 유저 합류) + **소형 개인정**(솔로용 워프·소형 작업실만 허용, 대형 산업 설비 불가)의 **3계층**으로 구성한다.
     - 함선 결투 패배 시 판돈·창고 약탈 및 차원추진체·설비 파손이 발생하되 **함선 선체와 차원은 영속**되어 자재로 수리·재건할 수 있으며, 유지비·연료 체납 시에도 선체 삭제 없이 설비·방어막·워프만 정지한다.
     - 외부 행성은 **저위험 개척 행성(기초 환경·약한 PvE) → 중위험 특수 행성(돌연변이 환경 기믹·소수 정예 몹/드론) → 고위험 분쟁 행성(극한 환경·희소 촉매 집중·치열한 PvP 약탈)**의 등급별 복합 위험 구조를 따른다.
  4. **노-레드스톤 Polymer 산업 설비 & 공장 AI 경쟁/분업형 (문서 충돌 해소)**:
     - 20 TPS 보호를 위해 대규모 레드스톤·호퍼 자동화 회로를 배제하고, **서버사이드 Polymer 산업 설비 블록**(수경 농장·정련기·조립기 등, 연료/전력 기반 시간차 지연 연산)으로 함선 자동화를 구현한다.
     - 기존 `'가내수공업 전면 배제'` 문구를 폐기하고 **경쟁/분업형 산업 구조**로 재정의한다: 모선 공장 AI는 기본 보급품·표준 연료·시장 조성(유동성)을 담당하고, 길드 함선 산업 설비는 특화 중간재·고급 부품을 직접 생산해 바자에 공급한다.
  5. **건축 자동 시공 · 제한적 구조물 이설 · 오픈 설계도 · 5대 비전투 전문직**:
     - 청사진 **틱 분할 자동 시공**(전투/결투 중 차단)에 더해, 비전투·결투 유예 외·고비용 에너지 소모·**창고 내용물 제외**(빈 구조/설비 프레임 중심) 조건 하에 공장·문화재·거점 이설 용도의 **제한적 구조물 텔레포트**를 허용한다.
     - 물리 건축물 소유권과 설계도 소유권은 분리하되, 한번 유통된 설계도는 **자유 복제·재배포 가능한 오픈형**으로 두고 건축가는 맞춤 커미션 의뢰로 수익을 창출한다(`SBP1:` 휴대용 설계도 코덱 철학과 통일).
     - 건축 외 비전투 장기 직군으로 **① 순수 상인·중개/투자자(직접 생산 없이 거래만으로 생계 가능), ② 슈트 엔지니어·튜너·복호화(해커) 전문가, ③ 함선 산업·물류·운항 오퍼레이터, ④ 언론인·역사가·큐레이터, ⑤ 정치인·외교관·용병 중개인** 5대 영역을 시스템적으로 지원한다.
  6. **탄력 통화(Faucet/Sink) · 길드와 의회 정치 분리**:
     - 신규 화폐(Faucet)는 오직 **공장 AI의 바자 원자재 매수(하드 지출 가드레일 적용)**와 **모선 공공 퀘스트·복구 이벤트·정착금**으로만 발행하고, 과열 시 중앙은행 정기예금 금리 및 `system_parameters` 동적 바자 세율·보관료(Sink)로 환수한다.
     - **길드**는 공동 금고·RBAC·함선/공장·슈트 암호화·결투·외교 조약을 담당하는 **산업·군사·경제 조직**으로 한정하고, **모선 의회(Council) 정책 투표**는 거대 길드 정치 독점을 막기 위해 **개인 단위(1인 1표 또는 개인 명성)**로 분리한다.
  7. **이원화 언론 생태계 · 사회적 명성 계승과 시즌 보상 분리**:
     - **크로니클러 AI**는 공개 DB 원장(시세 급변·결투·슈트 파괴·항로·문화재·대격변)만 수집하는 중립 공식 연대기로 제한하며 **비공개 채팅·비밀 기지 좌표 수집을 영구 금지**한다. 이와 별개로 **독립 플레이어 기자/언론사**는 자유롭게 취재·논평·여론전을 발행해 시장과 의회 정치에 영향력을 행사한다.
     - 시즌을 넘어 계승되는 **명성·업적**은 칭호·외형·박물관/기록보관소 전시·신뢰/의회 발의 지표 등 **사회적·역사적 가치**로만 유지해 새 시즌 경제 공정성을 지키고, 직접 코인 보상은 시즌 내 대회 상금·모선 복구 공로·대격변 방어 성과 등 일회성 사건에만 한정한다.
- **이행 순서**: 본 문서 동기화 완료 후 `Phase 3A-2`(나노입자·4대 전개 모드 + 비전투 슈트 유틸 모듈 기초)로 슈트 축을 완결하고, `Phase 3B`(길드·3계층 함선·Polymer 산업 설비 기초·개인 락커·복호화·경매장) 및 `Phase 4`(등급별 행성·공장 AI·개인 의회·이원화 언론·청사진/이설·대격변 소프트 시즌)로 순차 전개한다.

