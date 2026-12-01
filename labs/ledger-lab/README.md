# ledger-lab

Ledger 사전 학습용 실습 모듈. 본 프로젝트의 모듈이 아니며 독립 Gradle 프로젝트다.
사전 노트: [`docs/wiki/gateway-and-ledger-basics.md`](../../docs/wiki/gateway-and-ledger-basics.md)

- Kotlin 2.0, Spring Boot 3.4.5, Spring Data JPA, JUnit 5, H2(MySQL 모드)
- 실행: `./gradlew test` (JDK 21 필요)

---

## 숙제 #11: 계좌이체 (복식부기)

### 요구사항

1. `account`와 `ledger_entry`를 JPA 엔티티로 만든다.
2. `transfer(fromId, toId, amount)` 서비스를 구현한다.
   - 이체 한 건은 **두 개의 ledger_entry**(`from: -amount`, `to: +amount`)를 남긴다.
   - 금액은 `Long`(최소 단위). `Double`/`Float`은 쓰지 않는다.
   - `amount <= 0`, 같은 계좌로의 이체는 거부한다.
   - 잔고가 부족하면 예외를 던지고 **아무것도 바뀌지 않는다**(잔고, ledger_entry 모두).
3. `ledger_entry`는 **추가만** 한다. 수정·삭제하지 않는다.
4. 트랜잭션 경계는 서비스 계층(`@Transactional`)에 둔다.

### 테스트 (Kotlin, JUnit 5, 먼저 쓰는 것을 권장)

최소한 다음 시나리오를 테스트로 증명한다.

- 정상 이체 후 잔고가 정확하다
- 이체 한 건이 ledger_entry 두 줄을 만들고, **두 줄의 합이 0**이다
- 잔고 부족이면 예외가 나고, **잔고 불변 + ledger_entry 0줄 증가**(롤백 증명)
- 금액 0 이하, 같은 계좌 이체는 거부된다
- 여러 건의 이체를 거친 뒤에도 **전체 계좌 잔고의 합이 보존된다**

> 롤백 테스트에서 주의: 테스트 메서드에 `@Transactional`을 붙이면 롤백 여부를 제대로 검증하지 못할 수 있다. 왜 그런지 이해하고 작성한다.

### 스스로 결정할 것 (PR 설명에 이유를 적는다)

- 잔고를 `account`의 컬럼으로 둘지, `ledger_entry` 합으로 계산할지(또는 둘 다)
- 예외 타입 설계
- 엔티티를 `data class`로 만들지 여부와 그 이유

---

## 제출 방법

1. 브랜치를 만든다: `lab/ledger-transfer`
2. 구현하고 커밋한다 (테스트 → 구현 순서의 커밋이 보이면 좋다).
3. PR을 `main`으로 올리고 본문에 `Closes #11`을 적는다.
4. PR 본문에 **설계 결정 3줄**을 적는다.
5. 리뷰를 요청하려면 Claude에게 "PR 리뷰해줘"라고 PR 번호와 함께 말한다.

## 채점 기준

| 항목 | 기준 |
|---|---|
| 정확성 | 요구사항의 모든 시나리오가 테스트로 증명되고 통과 |
| 불변식 | 이체 후 entry 합 0, 전체 잔고 합 보존이 테스트로 검증됨 |
| 롤백 증명 | 실패 시 잔고와 entry가 정말 바뀌지 않음을 검증하는 테스트가 유효함 |
| 테스트 품질 | 이름이 의도를 설명하고, 한 테스트가 한 가지만 검증 |
| 모델링 | `Long` 사용, 추가 전용 entry, 서비스 계층 트랜잭션 |
| 설명 | PR의 설계 결정 3줄이 이유를 설명 |
| 가산점 | 실패 테스트를 먼저 커밋한 이력 |

## 하지 않는 것 (이번 숙제 범위 밖)

- 동결(`available`/`frozen`): #12
- 동시성 테스트와 락 비교: #13
- REST API, Kafka, 인증
