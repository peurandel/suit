# Suit Mod Roadmap & Tasks

## Phase 1: 기반 인프라 구축 (완료)
- [x] Gradle 및 Fabric 환경 설정 (Fabric Loom, Kotlin, Yarn)
- [x] PostgreSQL & Exposed ORM 연동
- [x] 유저 테이블(`Users`) 스키마 및 첫 접속/재접속 로직 (`PlayerJoinListener`)
- [x] 바이브 코딩용 에이전트 지침 및 `.agent/` 폴더 구조 구축
- [x] Git Flow 기반 브랜치·동기화·커밋·릴리스 및 에이전트 안전 지침 구축

## Phase 2: 바자 거래소 (Bazaar System) (진행 중)
- [x] 바자 스펙 작성 (`.agent/specs/feature_bazaar.md`) 및 태스크 플랜 수립
- [x] DB 스키마 설계 (`Users.balance`, `BazaarItems`, `BazaarOrders`, `BazaarClaims`, `BazaarDailyLimits`)
- [x] 오더북 체결 엔진 및 동시성 제어 (`BazaarService`: Mutex + 비관적 처리)
- [x] 어드민 일일 거래량 제한 및 에스크로 클레임 보관함 로직
- [x] 기본 명령어 연동 (`/balance`, `/bazaar buy/sell/claim`)
- [x] BazaarService 함수 경계 및 Exposed v1 일일 거래량 업데이트 빌드 오류 복구
- [x] 메인 런타임 비동기 DB 초기화, 준비 상태, 종료 훅 및 오류 격리
- [x] Minecraft 1.21.11 호환 Fabric Brigadier 명령 등록 및 판매 아이템 반환 안전장치
- [x] 전체 빌드 및 Fabric Loader 기동 검증 (Termux JNA/OSHI 네이티브 제한 확인)
- [x] PostgreSQL 행 잠금 기반 주문/잔고/정산 동시성 강화 및 오프라인 maker 체결 보장
- [x] 즉시 구매 인벤토리 전체 수용량 사전 검사와 미지급/미반환 정산 보존
- [x] sgui 기반 거래 기록 및 개별/일괄 수령함 연동
- [x] `AGENTS.md` 규칙 SSOT 정립 및 `INV-* → 구현 → 테스트` Bazaar 감사
- [ ] 감사 P0: 동시 overfill, match-vs-cancel, item claim/ownership/partial-cancel 테스트 구현
- [ ] 오래된 `DELIVERING` 탐지·감사·수동 처리 runbook 및 관리자 도구 구현
- [ ] DB CHECK 제약과 명시적 SELL escrow ledger의 migration/rollback 설계
- [ ] Polymer & sgui 기반 전체 카테고리/품목 탐색 GUI 메뉴 연동
- [ ] 격리된 PostgreSQL 테스트 DB에서 필수 동시성 통합 테스트 실행

## Phase 3: 기능 고도화 & 슈트/경매장 시스템 (예정)
- [ ] 비정형 개별 아이템 경매장(Auction House) 시스템
- [ ] 커스텀 아이템 및 슈트(Suit) 시스템 메카닉 구현

