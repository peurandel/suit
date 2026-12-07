# Suit Verification Standard

## Definition of Done

- 요구사항과 관련 `INV-*` ID가 구현 및 테스트에 추적된다 (현재 **60/60 `INV-* VERIFIED`**).
- 정상, 경계, 실패, 소유권, 재시작, 동시성, 스레드 경계(`INV-THR-001 ~ 003`) 동작이 검토되었다.
- 경제·저장소·슈트·권한 변경은 `.agent/invariants.md`의 모든 영향 항목을 보존한다.
- 필수 테스트가 구현되고 실제 실행되었다. 테스트 DB(`SUIT_TEST_DB_*`) 부재로 skip된 필수 테스트는 통과가 아니라 **미검증**이다 (`skipped == 0` 필수).
- 전체 클린 DoD 게이트가 성공한다 (컴파일러 deprecation 경고 `0`건 유지):
  - `./gradlew clean test build assembleModules verifyModuleJars runGameTest --no-daemon --warning-mode=summary`
  - 스키마 마이그레이션/롤백 변경 시 격리 DB에서 전 **14도메인 · 32 마이그레이션 + 32 롤백 `UP -> DOWN -> RE-UP`** 드라이런 통과
  - 운영 스크립트·문서 정적 검증: `bash -n ops/scripts/backup-dual-store.sh` 및 `git diff --check`
- 최신 기준선 (`2026-12-07`, [2026-12-07-stack-hardening-redteam-audit.md](audit/2026-12-07-stack-hardening-redteam-audit.md)): **79개 스위트 · 371/371 JUnit 통과 (`0 skipped`, `0 deprecation warnings`) · 20/20 Headless Server GameTest 통과 · 29/29 Mixins 전수 감사 · 14개 독립 JAR (`1,289` 클래스 / `40` 패키지 / `0 split packages`) · 32/32 Flyway UP/DOWN/RE-UP (`68 tables, 172 indexes -> 0 -> 68 tables, 172 indexes`)**.

## 추적성 규칙

- 스펙/계획/감사는 `Requirement 또는 INV ID → 구현 함수/SQL/Mixin 경계 → 테스트` 표를 포함한다.
- 테스트 이름은 가능한 한 ID로 시작한다. 예: ``fun `INV-CONS-004 concurrent fills cannot overfill an order`()``.
- 한 테스트가 여러 불변조건을 검증하면 이름에는 주 ID를, 주석이나 추적표에는 나머지 ID를 기록한다.
- 불변조건을 추가·변경·삭제하면 `.agent/invariants.md`의 추적표와 관련 테스트를 같은 작업에서 갱신한다.

## Mandatory Concurrency & Verification Triggers

다음 중 하나라도 생성·수정·삭제하는 작업은 **실제 경쟁 요청을 사용하는 동시성 테스트가 의무**다.

- `Users.balance` 또는 모든 Balance 증감 경로 (`users FOR NO KEY UPDATE` 전역 락 DAG 포함)
- `BazaarOrders`의 수량·상태 또는 모든 Order 상태 전이
- `BazaarSettlements` 생성·예약·완료·복구 경로
- BUY 코인 또는 SELL 아이템 Escrow 예약·소비·환불 경로
- `Suits` / `ArmoryDeliveries` / `StorageDeliveries`의 3단계 지급 예약·확정·복귀(`AVAILABLE`/`DELIVERING`/`DELIVERED`), 착용 사망 영구 파괴(`DESTROYED`), `Storage` `BREACHED` 약탈, `Research`/`Quest`/`Treasury` 선에스크로·정산 경로
- Zanzibar 권한 원장(`authz_relation_tuples`/`authz_changelog.zookie_seq`), `OpsSanctionService`, `DiscordOutboxWorker`(`FOR UPDATE SKIP LOCKED`)

변경량이 작음, 단일 함수임, 로컬 Mutex가 있음, 기존 테스트가 비슷함을 이유로 생략할 수 없다. 해당 작업은 최소한 성공 건수, 최종 상태, 보존 총량을 동시에 검증해야 한다. 테스트를 실행할 격리 DB가 없으면 작업을 완료로 표시하지 않고 명시적 후속 태스크를 남긴다.

### Mixin · `sgui` · 월드/청크 경계 검증 의무
- `*.mixins.json` 또는 29종 Mixin 구현을 수정하면 반드시 `:suit-integration-tests:runGameTest`로 `MixinEnvironment.audit()` 전수 감사 및 라이브 동작 회귀를 검증한다.
- `sgui` 컨테이너(`NbtStorageGui`, `SuitArmoryGui`, `ArmorySoftwareGui`, `ArmoryBlueprintGui`)의 클릭/접근 제어를 수정하면 no-op 테스트가 아닌 실제 클릭/패킷 경로(`THROW`/`SWAP`/`WITHDRAW_ONLY`/post-`DENY` 콜백 차단)를 GameTest로 검증한다.
- 레이캐스트·폭발·청크 경계 코드를 수정하면 수평 미로드 청크 `syncLoad` 차단과 빌드 높이 초과(`y > maxY`) 정상 동작을 함께 검증한다.

## Mandatory Bazaar scenarios

- `[INV-IDN-002]` 오프라인 BUY/SELL maker가 UUID로 계속 체결되고 정산을 받는다.
- `[INV-IDN-003]` 재시작 후 활성 주문과 에스크로가 유지된다.
- `[INV-CONS-004, INV-CNC-001]` 동시 taker가 한 주문을 초과 체결하지 못한다.
- `[INV-CONS-002, INV-CONS-003, INV-CNC-001]` match 대 cancel 경쟁에서 각 에스크로 단위가 정확히 한 번만 체결 또는 환불된다.
- `[INV-CONS-004, INV-CNC-002]` 서로 다른 품목의 동시 BUY 주문이 한 사용자의 잔고를 초과 지출하지 못한다.
- `[INV-CNC-003, INV-CNC-004, INV-CNC-005]` 반복·동시·타인 명의 정산 claim이 정확히 한 번, 소유자에게만 지급된다.
- `[INV-CONS-002, INV-CONS-003]` 부분 체결 뒤 취소하면 미체결분만 환불된다.
- `[INV-INST-001, INV-INST-002]` 인벤토리 부족 즉시 구매가 DB 변경 없이 거부된다.
- `[INV-INST-003]` 부분 스택, 빈 슬롯, max-count-one, 컴포넌트 차이 수용량을 검증한다.
- `[INV-INST-004]` 비동기 체결 중 수용량 변화 시 미지급분만 AVAILABLE 정산으로 남는다.
- `[INV-INST-005]` 즉시 판매는 실제 체결량만 소비하고 그 대금만 즉시 지급한다.
- `[INV-CNC-003, INV-CNC-005]` 오래된 DELIVERING을 자동 재지급하지 않는다.

## 테스트 데이터베이스 안전

- 통합 테스트는 테스트 전용임이 명시된 `SUIT_TEST_DB_*` 자격 증명만 사용한다 (`~/.config/suit/test-db.env` 등).
- 테스트는 프로덕션/개발 DB 자격 증명(`SUIT_DB_*`)을 기본값으로 사용하지 않는다 (`SUIT_DB_URL` 미설정 상태에서도 테스트 통과).
- 파괴적 setup/cleanup은 무작위 격리 테스트 schema(`IsolatedPostgresSchema`) 또는 전용 임시 데이터베이스(예: `suit_dryrun_32`, 완료 후 즉시 `DROP DATABASE`) 내부에서만 허용한다.
