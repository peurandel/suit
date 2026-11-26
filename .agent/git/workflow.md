# Suit Git Workflow & Agent Safety Rules

이 문서는 Suit 저장소의 Git Flow 브랜치 전략, 동기화 절차, 커밋·PR·릴리스 규칙 및 AI 에이전트 금지 작업을 정의합니다.

---

## 1. 브랜치 체계 (Git Flow)

| 브랜치 | 용도 | 분기 기준 | 병합 대상 | 직접 커밋 |
|---|---|---|---|---|
| `main` | 배포 가능한 안정 릴리스 | — | — | 금지 |
| `develop` | 다음 릴리스 통합 브랜치 | `main` | `main` (release 경유) | 금지 |
| `feature/<topic>` | 신규 기능·테스트·문서 작업 | `develop` | `develop` (PR) | 허용 |
| `fix/<topic>` | 개발 중 버그 수정 | `develop` | `develop` (PR) | 허용 |
| `release/vX.Y.Z` | 릴리스 안정화·버전 태깅 | `develop` | `main` & `develop` | 릴리스 준비만 |
| `hotfix/vX.Y.Z` | 운영 긴급 수정 | `main` | `main` & `develop` | 긴급 수정만 |

- 브랜치 이름은 소문자 kebab-case를 사용합니다. 예: `feature/bazaar-p0-concurrency-tests`, `fix/stale-delivering-audit`.

---

## 2. 작업 전 필수 체크 (Pre-flight)

Git 변경이나 코드 작업을 시작하기 전 반드시 다음 상태를 확인합니다.

1. 현재 브랜치와 작업 트리 확인:
   ```bash
   git status -sb
   git branch --show-current
   ```
2. 원격 저장소가 연결된 경우 최신 메타데이터 동기화:
   ```bash
   git fetch --prune origin
   ```
3. 작업 브랜치가 `main` 또는 `develop`이라면, 새 `feature/*` 또는 `fix/*` 브랜치를 생성한 뒤 작업을 시작합니다.
4. 작업 트리에 의도하지 않은 변경이 남아 있다면 임의로 버리지 말고 사용자에게 확인합니다.

---

## 3. 안전한 동기화 규칙

- 작업 브랜치를 최신 `develop`과 맞출 때는 **merge**를 기본으로 사용합니다 (`git merge origin/develop`).
- 원격에 이미 push한 공유 브랜치에서는 `git rebase` 후 force-push 하지 않습니다.
- 충돌(conflict)이 발생하면 임의로 한쪽을 덮어쓰지 않고 경제 불변조건(`INV-*`)과 스레드 경계를 기준으로 병합한 뒤 테스트를 재실행합니다.

---

## 4. 커밋 및 PR 규칙

### 커밋 메시지 (Conventional Commits)
```text
<type>(<scope>): <간결한 요약>

[선택] 변경 배경 및 주요 결정
[선택] Invariants: INV-CNC-001, INV-CONS-004
```

- `type`: `feat`, `fix`, `test`, `refactor`, `docs`, `chore`, `build`
- `scope`: `bazaar`, `db`, `suit`, `gui`, `agent`, `infra` 등
- 경제·주문·정산·에스크로 변경 커밋에는 영향받는 `INV-*` ID를 본문에 기록합니다.
- 커밋 전 반드시 `git diff --check`로 공백/충돌 마커 오류를 확인합니다.

### PR 체크리스트
- [ ] 관련 스펙/계획과 `INV-*` 추적표가 최신 상태인가
- [ ] `./gradlew test`, `./gradlew build`, `git diff --check` 통과
- [ ] 동시성 트리거 대상이면 실제 경쟁 테스트 실행 결과(또는 미검증 사유) 명시
- [ ] `.agent/memory/context.md` 및 `.agent/plans/roadmap.md` 갱신 완료

---

## 5. 태그 및 릴리스 규칙

- Semantic Versioning(`vMAJOR.MINOR.PATCH`)을 사용합니다.
- 태그는 `main` 브랜치의 검증 완료 커밋에만 annotated tag(`git tag -a vX.Y.Z -m "..."`)로 생성합니다.
- 릴리스 생성 및 원격 push는 사용자의 명시적 승인 후 수행합니다.

---

## 6. 에이전트 금지 Git 작업

AI 에이전트는 사용자의 명시적 요청과 확인 없이 아래 명령을 절대 실행하지 않습니다.

- `git push --force`, `git push --force-with-lease` (특히 `main`, `develop`)
- `git reset --hard`, `git checkout -- .`, `git restore --staged --worktree .` (미커밋 작업 소실 위험)
- `git clean -fd` / `git clean -fdx`
- `git commit --no-verify` (pre-commit 훅 우회)
- `main` 또는 `develop` 브랜치 직접 커밋 및 원격 태그/브랜치 삭제
- 비밀 정보(`.env`, DB 비밀번호, 키 파일) 스테이징 또는 커밋

