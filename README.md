# Exchange Core Engine

> 결정적 매칭 엔진, WAL 기반 복구, 잔고 정합성(Ledger), 분산 이벤트 처리, 실시간 시세를 직접 구현하고 **수치로 검증**하는 Kotlin 프로젝트.

- **언어:** Kotlin (JVM 21), Gradle Kotlin DSL 멀티모듈
- **기간:** 6개월 (26주)
- **상태:** 🚧 시작 전 (README 단계)

> 교육용 시뮬레이션입니다. 실제 거래소에 연결하지 않고 실제 자산을 다루지 않습니다.

---

## 이 저장소의 세 가지 역할

| 역할 | 위치 | 설명 |
|---|---|---|
| **1. 프로젝트** | 코드 모듈, `tests/`, `benchmarks/` | 실제로 동작하고 측정되는 거래소 코어 |
| **2. 아키텍처 저장소** | `docs/architecture`, `docs/adr`, `docs/experiments`, `docs/benchmarks`, `docs/incident-reports`, `docs/blog` | 설계 결정과 실험 기록. 블로그 글의 원천 자료 |
| **3. 옵시디언 위키** | `docs/` 전체 (vault 루트) | 공부한 내용을 정리하고, 코드·실험·글과 링크로 연결 |

세 역할은 한 방향으로 흐릅니다.

```text
공부(wiki) ──▶ 설계 결정(adr) ──▶ 구현(code) ──▶ 실험·측정(experiments, benchmarks)
                                                      │
                                    장애·교훈(incident-reports)
                                                      ▼
                                              블로그 글(blog)
```

모든 글과 결정은 **근거 노트로 되돌아가는 링크**를 가집니다. (예: ADR → 관련 wiki 노트, 블로그 → 실험 기록)

## 아키텍처

```text
 Client
   │ REST / WebSocket
 Gateway ── 인증, 검증, clientOrderId 멱등
   │
 Risk / Ledger (pre-trade) ── 잔고 동결, 실패 시 거절
   │
 Sequencer ── 단일 입력 큐, 전역 시퀀스·논리 시각 부여
   │
 Matching Engine ── 단일 스레드, 결정적
   │
 Journal (WAL) ──replicate──▶ Standby (재생)
   │
 Dispatcher (Outbox) ── Kafka
   ├─▶ Ledger (post-trade 정산, MySQL)
   └─▶ Market Data ── WebSocket 팬아웃 ──▶ Clients
```

**스타일:** DDD-lite + 경계별 분리 배포 (풀 MSA 아님)

| 컨텍스트 | 배포 | 내부 스타일 |
|---|---|---|
| Matching Engine + Sequencer + Journal | 단일 프로세스 | DDD 최소화. 원시 타입·배열 중심, 핫패스 무할당 지향 |
| Gateway | 별도 서비스 | 헥사고날, 얇은 도메인 |
| Ledger | 별도 서비스 | DDD 전술 패턴(Account 애그리거트, 불변식, 도메인 이벤트) |
| Market Data | 별도 서비스 | 단순 파이프라인 |

선택 이유와 대안은 `docs/adr/`에 기록합니다.

## 기술 스택

| 구분 | 기술 |
|---|---|
| 언어 | Kotlin (JVM 21). 엔진 핫패스는 Java 혼용 여부를 ADR-0001에서 벤치마크로 결정 |
| 외곽 | Spring Boot 3 (Gateway, Ledger, WebSocket) |
| DB | MySQL (InnoDB) — Ledger, 이력 조회, 감사. 체결 경로는 메모리 + WAL |
| 메시징 | Apache Kafka |
| 캐시 | Redis (선택) |
| 동시성 | JUC, 단일 라이터 원칙 |
| 성능 | JMH, JFR, async-profiler |
| 테스트 | JUnit 5, jqwik(속성 기반), Gatling |
| 인프라 | Docker, Kubernetes(kind/minikube), CI, Prometheus, Grafana |

## 저장소 구조 (목표. 생성된 모듈: common, matching-engine, sequencer, journal, gateway)

```text
exchange-core-engine/
├── README.md
│
├── docs/                      # ← Obsidian vault 루트
│   ├── 00-inbox/              # 정리 전 메모
│   ├── wiki/                  # 공부 노트 (개념 단위, 코드와 무관하게 재사용)
│   ├── architecture/          # 아키텍처 문서, 다이어그램
│   ├── adr/                   # 설계 결정 기록
│   ├── experiments/           # 실험 설계·결과
│   ├── benchmarks/            # 벤치마크 리포트 (재현 명령 포함)
│   ├── incident-reports/      # 장애·크래시 분석
│   ├── blog/
│   │   ├── drafts/
│   │   └── published/
│   └── templates/             # 노트·ADR·실험·글 템플릿
│
├── matching-engine/           # 오더북 포함
├── sequencer/
├── journal/                   # WAL, 스냅샷, 복구
├── ledger/
├── dispatcher/                # Outbox → Kafka
├── market-data/
├── gateway/
├── common/
│
├── infrastructure/            # docker, kubernetes, kafka, monitoring
├── tests/                     # correctness, property, recovery, chaos
└── benchmarks/                # JMH, Gatling 코드
```

## 빌드

JDK 21이 필요하다. Gradle은 wrapper를 쓴다.

```sh
./gradlew build   # 전 모듈 컴파일 + 테스트 (CI와 같은 명령)
```

`labs/ledger-lab`은 학습용 별도 프로젝트라 루트 빌드에 포함되지 않는다.

## 위키·문서 규칙

Obsidian에서 `docs/` 폴더를 vault로 엽니다.

**노트 종류와 접두사**

| 종류 | 위치 | 파일명 예시 |
|---|---|---|
| 공부 노트 | `wiki/` | `wal-fsync.md`, `innodb-gap-lock.md` |
| ADR | `adr/` | `0001-engine-language.md` |
| 실험 | `experiments/` | `2026-01-crash-after-persist.md` |
| 벤치마크 | `benchmarks/` | `matching-orderbook-structures.md` |
| 장애 | `incident-reports/` | `2026-02-torn-write.md` |
| 블로그 | `blog/drafts/` | `deterministic-replay.md` |

**프론트매터 (모든 노트 공통)**

```yaml
---
type: wiki | adr | experiment | benchmark | incident | blog
status: draft | review | done
tags: []
related: []          # [[링크]] 로 근거 노트 연결
updated: YYYY-MM-DD
---
```

**규칙**

- 공부 노트는 개념 하나당 한 파일. 구현이 바뀌어도 살아남는 내용만 쓴다.
- ADR은 문제 → 대안 → 결정 → 근거 → 결과 순서. 한 번 확정하면 수정하지 않고 새 ADR로 대체한다.
- 실험과 벤치마크는 **환경(HW/OS/JVM 옵션), 재현 명령, 시드**를 반드시 적는다.
- 블로그 초안은 `related`에 근거 노트를 최소 1개 연결한 뒤에만 `published/`로 옮긴다.
- `.obsidian/`은 개인 설정이므로 기본적으로 커밋하지 않는다(공유할 설정만 선별).

## 로드맵 요약

| 단계 | 주차 | 내용 |
|---|---|---|
| P0 | 1~6 | 수직 슬라이스: 매칭 → WAL → 재시작 재생까지 얇게 end-to-end |
| P1 | 7~10 | 매칭엔진 심화: 주문 유형, 자료구조·동시성 실험, 속성 기반·차분 테스트 |
| P2 | 11~14 | 저널·복구: 스냅샷, 손상 로그 처리, 크래시 실험 |
| P3 | 15~20 | Ledger(MySQL), Outbox/Kafka, 멱등 소비, 스탠바이 복제, K8s·CI |
| P4 | 21~23 | 시세 엔진: 스냅샷+증분, 갭 감지, WebSocket 팬아웃 |
| P5 | 24~26 | 통합, 부하·장애 주입, 프로파일링, 최종 리포트 |

공부는 구현 직전에 필요한 만큼만 합니다. 선행 이론 기간은 두지 않습니다.

## 엔지니어링 원칙

- 정확성이 먼저, 성능은 측정한 뒤에.
- 실험은 재현 가능해야 한다.
- 엔진은 결정적이어야 한다. 시간·난수는 입력으로만 받는다.
- 돈은 부동소수점을 쓰지 않는다 (고정소수점 long).
- exactly-once는 범위를 정의하지 않고 주장하지 않는다. 보장 범위: 저널 기준 정확히 한 번 적용, 하류는 at-least-once + 멱등 소비.
- 엔진과 외부 API의 책임을 분리한다.
- 결과가 나쁜 실험도 기록한다.

## 완료 기준 (요약)

수치 목표는 P0 기준선 측정 후 확정합니다. 아래는 초기 가설입니다.

- [ ] 속성 기반·차분 테스트에서 불변식 위반 0건
- [ ] 동일 입력 재생 시 상태 해시 항상 일치
- [ ] 크래시 지점 4종 × 1,000회 복구 후 상태 해시 일치
- [ ] Ledger 자산 합 보존, 잔고 음수 0건 (부하·장애 중 포함)
- [ ] Kafka 중복 전달에서 Ledger 중복 반영 0건
- [ ] 엔진 단독 처리량 ≥ 100k orders/s, 내부 P99 ≤ 100µs (저널 비동기 기준)
- [ ] 24시간 안정성 테스트 통과
- [ ] K8s 배포 + CI 동작
- [ ] 블로그 3편 이상, 최종 성능·장애 리포트

## 진행 현황

| 단계 | 상태 |
|---|---|
| P0 수직 슬라이스 | 🟨 진행 중 (#1 골격, #2 ADR 완료 / 값 타입 구현 중) |
| P1 매칭엔진 심화 | ⬜ |
| P2 저널·복구 | ⬜ |
| P3 Ledger·분산 | ⬜ |
| P4 시세 엔진 | ⬜ |
| P5 통합·신뢰성 | ⬜ |
