# Suit Verification Standard

## Definition of Done

- 요구사항과 관련 `INV-*` ID가 구현 및 테스트에 추적된다.
- 정상, 경계, 실패, 소유권, 재시작, 동시성 동작이 검토되었다.
- 경제 변경은 `.agent/invariants.md`의 모든 영향 항목을 보존한다.
- 필수 테스트가 구현되고 실제 실행되었다. 테스트 DB 부재로 skip된 필수 테스트는 통과가 아니라 **미검증**이다.
- `./gradlew test`, `./gradlew build`, `git diff --check`가 성공한다.

## 추적성 규칙

- 스펙/계획은 `Requirement 또는 INV ID → 구현 함수/SQL 경계 → 테스트` 표를 포함한다.
- 테스트 이름은 가능한 한 ID로 시작한다. 예: ``fun `INV-CONS-004 concurrent fills cannot overfill an order`()``.
- 한 테스트가 여러 불변조건을 검증하면 이름에는 주 ID를, 주석이나 추적표에는 나머지 ID를 기록한다.
- 불변조건을 추가·변경·삭제하면 `.agent/invariants.md`의 추적표와 관련 테스트를 같은 작업에서 갱신한다.

## Mandatory Concurrency Trigger

다음 중 하나라도 생성·수정·삭제하는 작업은 **실제 경쟁 요청을 사용하는 동시성 테스트가 의무**다.

- **코어 잔고·권한 (`:suit-core`)**: `users.balance` 모든 증감 경로, `authz_relation_tuples`·`authz_changelog`(`Zookie`) 원자 갱신·일관성 검증 경로
- **소셜·보호구역 (`:suit-social`, `:suit-zone`)**: `guilds` 해산·`guild_members`·`guild_membership_history`·`guild_diplomacy`·`guild_invitations`·`guild_mercenary_contracts`, `zone_shield_schedules.shield_epoch` CAS·방어막 상태 전이, `zone_leases` 만료·접근 경계
- **바자 경제 (`:suit-economy`)**: `bazaar_orders` 수량·상태 전이, `bazaar_settlements` 생성·예약·완료·복구, BUY 코인·SELL 아이템 Escrow(`bazaar_escrow_ledger`) 예약·소비·환불, `bazaar_idempotency_keys`
- **저장소 (`:suit-storage`)**: DB Cargo `storage_entries` 입출고, `storage_deliveries` 3단계 인출(`AVAILABLE`/`DELIVERING`/`DELIVERED`), `storage_deposit_idempotency` 행위자별 멱등키
- **함선·모선·길드 결투 (`:suit-vessel-core`, `:suit-mothership`, `:suit-guild-ships`)**: `vessels` 연료·워프·쿨다운 및 `vessel_warp_waves`, `mothership_state` 이동·`mothership_treasury`/`mothership_treasury_ledger` 국고 입출금·`mothership_shipyard_orders` 건조(구매자별 멱등키)·`mothership_council_proposals`/`mothership_council_votes` 의회 투표·임명, `guild_ship_registry`·`guild_ship_duel_contracts` 결투·해산 가드
- **연구·퀘스트 (`:suit-research`, `:suit-news-quest`)**: `research_nodes`·`research_contributions` 기여·해금·Pacing Cap(영수증 멱등키), `quest_contracts`·`quest_claims`·`quest_campaign_contributions` 선에스크로·정산·취소/만료 환불
- **운영·Discord (`:suit-ops`, `:suit-discord`)**: `ops_sanctions` 제재(+Zanzibar 연동)·`ops_circuit_breakers` 게이트·`ops_scheduled_events` 3계층 이벤트 에스크로/정산·`ops_system_faucet_ledger` 일일/건별 Faucet 캡, `discord_outbox`(`FOR UPDATE SKIP LOCKED`)·`discord_account_links`/`discord_link_challenges` 1:1 OTP 연동
- **외골격 슈트·무기고 (`:suit-exosuit`)**: `suits` 구매·3단계 지급 예약·확정·복귀(`AVAILABLE`/`DELIVERING`/`DELIVERED`)·착용 사망 영구 파괴(`DESTROYED`), `suit_cores`, `armory_deliveries` 3단계 지급, `suit_docked_stands` 도킹
- **행성 궤도 보안 (`:suit-planets`)**: `planet_registry` 보안 등급·`player_security_standings` 개인 보안 등급 증감·금전 복구, `security_enlistments` 입대/탈영, `security_amnesty_deals` 사면 계약, `cataclysm_campaigns`·`cataclysm_sabotage_nodes` 대격변 전이·기여

변경량이 작음, 단일 함수임, 로컬 Mutex가 있음, 기존 테스트가 비슷함을 이유로 생략할 수 없다. 해당 작업은 최소한 성공 건수, 최종 상태, 보존 총량을 동시에 검증해야 한다. 테스트를 실행할 격리 DB가 없으면 작업을 완료로 표시하지 않고 명시적 후속 태스크를 남긴다.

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

- 통합 테스트는 테스트 전용임이 명시된 `SUIT_TEST_DB_*` 자격 증명만 사용한다.
- 테스트는 프로덕션/개발 DB 자격 증명을 기본값으로 사용하지 않는다.
- 파괴적 setup/cleanup은 무작위 격리 테스트 schema/database 내부에서만 허용한다.

