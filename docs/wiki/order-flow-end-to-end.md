---
type: wiki
status: draft
tags: [architecture, order-flow, interview]
related: []
updated: 2026-12-01
---

# 주문 흐름 end-to-end

> 이 프로젝트의 설계 기준 흐름입니다. 실제 거래소의 내부 구조가 아니라, 이 프로젝트가 택한 단순화된 모델입니다.

## 한 줄 정의

주문 한 건이 접수 → 잔고 동결 → 순서 부여 → 영속화 → 매칭 → 이벤트 발행 → 정산 → 시세 전파를 거치는 경로. **체결 경로(엔진)는 메모리·로그, 잔고(Ledger)는 DB**로 역할이 갈린다.

## 핵심 내용

```text
Client ─▶ ① Gateway ─▶ ② Ledger(동결) ─▶ ③ Sequencer ─▶ ④ Journal(커맨드 영속화)
                                                              │
                                                  ⑤ Matching Engine
                                                              │ 체결·잔량·취소 이벤트
                                                  ⑥ Dispatcher(Outbox) ─▶ Kafka
                                                      ├─▶ ⑦ Ledger(정산)
                                                      └─▶ ⑧ Market Data ─▶ WebSocket
```

| # | 단계 | 하는 일 | 저장소 |
|---|---|---|---|
| ① | Gateway | 인증, 입력 검증(호가단위·최소수량), `clientOrderId` 멱등 체크 | 메모리/Redis(선택) |
| ② | 사전 리스크 | 매수면 (가격×수량+수수료) 금액, 매도면 수량을 **동결**. 부족하면 거절 | MySQL 트랜잭션 |
| ③ | Sequencer | 입력을 한 줄로 직렬화, 전역 시퀀스 번호·논리 시각 부여 | 메모리 |
| ④ | Journal | 입력 **커맨드**를 로그에 append (fsync 정책에 따라) | WAL 파일 |
| ⑤ | Matching Engine | 단일 스레드로 가격-시간 우선 매칭, 이벤트 생성 | 메모리 |
| ⑥ | Dispatcher | 이벤트를 Outbox를 거쳐 Kafka로 발행 | 저널/Outbox → Kafka |
| ⑦ | Ledger 정산 | 체결 이벤트를 소비해 복식부기로 반영, 동결 해제, 수수료 | MySQL |
| ⑧ | Market Data | 호가 변동·체결을 스냅샷+증분으로 팬아웃 | 메모리 |

**응답 시점:** 동기 응답은 "접수됨"(④ 영속화 이후)까지. 체결 결과는 비동기 통지.

## 왜 이렇게 나누는가

- **엔진은 잔고를 모른다.** 엔진이 DB를 기다리면 지연과 결정성이 깨진다. 그래서 동결을 엔진 **앞**(②)에서 끝내고, 엔진은 순수한 주문 처리 함수로 둔다.
- **입력을 먼저 저장한다.** 커맨드를 ④에서 저장한 뒤 처리해야 크래시 후 같은 입력을 재생해 같은 상태를 만들 수 있다(결정적 재생).
- **정산은 비동기.** 체결 직후 잔고가 즉시 일치하지 않지만, ②의 동결이 과다 사용을 막고 ⑦은 멱등(체결 ID 기준)이라 중복 전달돼도 한 번만 반영된다.

## 주문 상태 머신

| 현재 상태 | 이벤트 | 다음 상태 |
|---|---|---|
| (없음) | 검증·동결 실패 | `REJECTED` |
| (없음) | 엔진 수락 | `NEW` |
| `NEW` | 일부 체결 | `PARTIALLY_FILLED` |
| `NEW` / `PARTIALLY_FILLED` | 전량 체결 | `FILLED` |
| `NEW` / `PARTIALLY_FILLED` | 취소 성공 | `CANCELED` (이미 체결된 수량은 유지) |

- `FILLED`, `CANCELED`, `REJECTED`는 **종료 상태**다. 종료 상태에서는 어떤 이벤트도 전이를 일으키지 않는다(불변식, 테스트 대상).
- IOC/FOK의 미체결 잔량 처리는 P1에서 이 표에 추가한다.

## 취소 흐름

- 취소도 **주문과 같은 경로**(Gateway → 시퀀서 → 저널 → 엔진)를 탄다. 별도 경로로 엔진을 건드리면 순서 보장이 깨진다.
- **체결과 취소가 경합하면 시퀀스 번호가 승자를 정한다.** 체결 커맨드가 앞이면 취소는 "이미 체결됨"으로 거절되고, 취소가 앞이면 이후 매칭에서 제외된다. 같은 입력이면 항상 같은 결과이므로 결정적이다.
- 취소 성공 이벤트를 Ledger(⑦)가 받아 **남은 동결을 해제**한다.

## 시장가 주문의 동결 문제

- 매도는 수량을 동결하면 된다.
- 매수는 **체결가를 모른다.** 가격×수량으로 동결할 수 없다. 선택지:
  1. 금액 기준 주문(총액을 지정하고 그만큼 동결)
  2. 최우선 호가에 보수적 상한(허용 슬리피지)을 더한 금액으로 동결하고, 체결 후 차액을 환급
  3. 시장가 매수를 상한가 지정 방식으로 제한
- 이 프로젝트의 선택은 P1에서 ADR로 확정한다.

## 같은 계정의 동시 주문

두 주문이 동시에 같은 잔고를 동결하면 "확인 후 차감" 사이에 경쟁이 생긴다.

- 단일 조건부 갱신으로 원자화:
  `UPDATE account SET available = available - :x, frozen = frozen + :x WHERE id = :id AND available >= :x` → 영향 행 0이면 잔고 부족
- 대안: 비관적 락(`SELECT ... FOR UPDATE`), 낙관적 락(버전 컬럼).
- 어느 쪽이 나은지는 P3 Ledger에서 데드락 재현 실험과 함께 비교한다.

## 확장: 마켓별 샤딩

- 마켓(예: BTC-KRW)마다 오더북이 독립이므로 **마켓 단위로 엔진 인스턴스를 나누면** 수평 확장이 된다. Kafka 파티션 키도 마켓으로 맞춘다.
- 한계: **한 마켓 안에서는 단일 스레드로 직렬**이라 마켓 내 확장은 안 된다.
- 가장 어려운 지점은 **계정 잔고**다. 한 계정이 여러 마켓에 주문하므로 Ledger가 샤드 사이의 경합 지점이 된다.

## ID 종류

| ID | 발급 주체 | 용도 |
|---|---|---|
| `orderId` | 서버 | 주문의 영속 식별자 |
| `clientOrderId` | 클라이언트 | 중복 제출 방지(멱등 키), 계정 단위 유일 |
| `sequence` | 시퀀서 | 전역 입력 순서, 재생의 기준 |
| `tradeId` | 엔진 | 체결 한 건의 식별자, **정산 멱등 키** |

## 용어

- **호가(Order Book):** 가격별로 쌓인 대기 주문.
- **maker / taker:** 호가를 걸어 두는 쪽 / 걸려 있는 호가를 소진하는 쪽.
- **체결가:** 이미 걸려 있던(maker) 호가의 가격으로 체결된다.

## 단계별 실패 시 어떻게 되나

| 실패 지점 | 결과 | 대응 |
|---|---|---|
| ② 동결 실패 | 주문 거절, 엔진 도달 안 함 | 사용자에게 거절 응답 |
| ②는 성공, ③~④ 전에 크래시 | 동결만 남음 | 동결 만료·정리 작업 필요 (설계 과제) |
| ④ 영속화 직후, 응답 전 크래시 | 클라이언트는 결과를 모름 | 재시도 시 `clientOrderId`로 중복 방지 |
| ⑤ 처리 중 크래시 | 메모리 상태 소실 | 스냅샷+저널 재생으로 복구 |
| ⑥ 발행 중복 | Ledger가 같은 이벤트 두 번 수신 | 체결 ID로 멱등 처리 |
| ⑦ 정산 지연 | 잔고 일시 불일치(조회 지연) | 동결이 과다 사용 방지, 따라잡기 |

## 미해결 설계 질문 (ADR 후보)

1. **README의 그림과 이 노트의 순서가 다르다.** README는 `Engine → Journal`, 이 노트는 `Journal → Engine`이다. 재생 가능성을 위해 **커맨드 저널이 엔진 앞**이 맞다고 판단했지만, 이벤트 저널을 엔진 뒤에 둘지 둘 다 둘지는 P0에서 ADR로 확정한다. (README 그림은 그때 정정)
2. 동결과 주문 사이의 **고아 동결**(② 성공 후 ④ 실패)을 어떻게 정리할 것인가.
3. 응답을 ④ 이후에 줄지, ⑤ 이후에 줄지(지연 vs 정보량).

## 이 프로젝트와의 연결

- P0: ③④⑤ 수직 슬라이스, 도메인 모델 ADR
- P3: ②⑦ Ledger, ⑥ Outbox/Kafka
- P4: ⑧ Market Data

## 면접 질문

### 30초 답변

주문은 Gateway에서 검증과 멱등 체크를 거치고, Ledger에서 잔고를 동결한 뒤 시퀀서가 순서를 매깁니다. 그 입력을 로그에 먼저 저장하고 단일 스레드 매칭엔진이 처리해 체결 이벤트를 만듭니다. 이벤트는 Outbox로 Kafka에 나가 Ledger 정산과 시세 전파로 이어집니다. 체결 경로는 메모리와 로그, 잔고는 DB로 역할을 나눈 게 핵심입니다.

### 3분 답변

(직접 써 보기: 위 흐름을 실패 지점 두 가지와 함께 설명. 쓰고 나면 모의 면접으로 검증)

### 예상 꼬리 질문
1. Q: 잔고 동결을 왜 엔진 안이 아니라 밖에서 하나요?
   A: 엔진이 DB를 기다리면 지연이 늘고 결정성이 깨집니다. 엔진은 순수한 주문 처리 함수로 두고, 자금 검증은 앞단에서 끝냅니다. 대신 동결과 주문 사이 불일치(고아 동결)를 관리해야 하는 비용이 생깁니다.
2. Q: 체결 후 정산이 비동기면 정합성은 어떻게 보장하나요?
   A: 즉시 일관성이 아니라 최종 일관성입니다. 동결이 과다 사용을 막고, 정산은 체결 ID 기준 멱등이라 중복 전달돼도 한 번만 반영됩니다. 전체 자산 합 보존 같은 불변식을 테스트로 검증합니다.
3. Q: 저장 직후 응답 전에 서버가 죽으면?
   A: 클라이언트는 결과를 모르니 같은 `clientOrderId`로 재시도합니다. 서버는 이미 처리된 주문이면 같은 결과를 돌려줍니다(멱등).

4. Q: 매칭엔진 복제에 Raft를 쓰지 않고 스탠바이 복제를 택한 이유는?
   A: Raft는 쓰기마다 과반 합의가 필요해 지연이 늘고 구현·검증 복잡도가 큽니다. 이 프로젝트는 저널 복제와 수동 failover로 RPO/RTO를 측정하는 범위까지만 잡았습니다. 대가는 자동 failover와 스플릿브레인 방지가 없다는 점이고, 동기 복제가 아니면 최근 커맨드가 유실될 수 있습니다. 실제 서비스라면 직접 구현하지 않고 검증된 합의 구현(예: Aeron Cluster)을 쓰는 쪽을 검토하겠습니다.

## 참고 자료

신뢰도 태그: **[1차]** 원 저자·회사 자료 / **[벤더]** 제품 판매사 자료(수치는 참고만) / **[2차]** 일반화된 해설(사실 근거로 쓰지 말 것) / **[미확인]** 검색 요약만 보았고 원문은 읽지 않음

- [1차·미확인] Martin Fowler, [The LMAX Architecture](https://www.martinfowler.com/articles/lmax.html): 단일 스레드 비즈니스 로직, 이벤트 소싱
- [1차·미확인] Coinbase, [USENIX SRE 2023 슬라이드](https://www.usenix.org/sites/default/files/conference/protected-files/sre23amer_slides_sun.pdf): 주문 관리 / 매칭 / 시세 분리, 핫패스와 웜패스(정산), 결정적·단일 스레드 제약
- [1차·미확인] Coinbase, [새 매칭엔진 발표](https://coinbase.com/blog/coinbase-launches-a-new-matching-engine): 초당 10만 건·1ms 미만 지연은 회사 주장
- [1차·미확인] Jane Street, [How to Build an Exchange](https://www.janestreet.com/tech-talks/building-an-exchange/): 제목만 확인
- [벤더] [Google Cloud: 디지털 거래소 인프라](https://cloud.google.com/blog/topics/financial-services/google-cloud-optimized-infrastructure-for-digital-exchanges), [AWS: Aeron과 자본시장](https://aws.amazon.com/blogs/industries/aeron-performance-enables-capital-markets-to-move-to-the-cloud-on-aws): Aeron Cluster(Raft 기반)
- [2차] [Fault-Tolerant Exchange](https://tuanhiep.github.io/posts/series_1/3.stock_exchange_architecture/), [System Design: Cryptocurrency Exchange](https://www.techinterview.org/post/3233462538/system-design-cryptocurrency-exchange/)
- 오픈소스 비교 기준: `mzheravin/exchange-core` (Java, LMAX Disruptor 기반, 저널링·스냅샷 지원). README 성능 수치는 프로젝트 자체 주장
- 국내 참고: 업비트 체결엔진 고도화 기사 [비즈워치](https://news.bizwatch.co.kr/article/mobile/2023/12/07/0024). 수평 확장 구조라는 회사 측 설명만 있고 내부 설계는 공개되지 않음
- 책 **[미확인]**: *Designing Data-Intensive Applications*(Kleppmann), *Release It!*(Nygard), *Domain-Driven Design Distilled*(Vernon)
