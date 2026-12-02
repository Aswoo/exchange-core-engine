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

---

## 숙제 #12: 입금과 동결 (available / frozen)

#11 코드 위에 쌓는다. #11의 테스트는 계속 통과해야 한다.

### 배경

#11 리뷰에서 나온 한계를 이번에 해결한다: 계좌를 잔고와 함께 만들면 그 돈의 출처가 원장에 남지 않아 **"잔고 = entry 합"으로 대사할 수 없다.** 이번에는 계좌를 잔고 0으로 만들고, 돈은 **입금 거래**로만 넣는다.

### 요구사항

1. **외부 계정:** 외부에서 들어오는 돈의 상대편이 되는 시스템 계정을 둔다(모델링 방법은 직접 결정).
2. **입금** `deposit(accountId, amount)`: 두 줄의 entry(`외부: -amount`, `계좌: +amount`).
3. **계좌 잔고를 `available`과 `frozen`으로 나눈다.** 계좌 개설 시 둘 다 0이다.
4. **동결** `freeze(accountId, amount)`: `available -= amount`, `frozen += amount`. `available` 부족이면 거부.
5. **해제** `release(accountId, amount)`: `frozen -= amount`, `available += amount`(주문 취소에 해당). `frozen` 부족이면 거부.
6. **정산** `settle(fromId, toId, amount)`: `from.frozen -= amount`, `to.available += amount`, entry 두 줄(`from: -amount`, `to: +amount`)(체결에 해당). `from.frozen` 부족이면 거부.
7. 기존 `transfer`는 `available` 기준으로 유지한다.
8. 금액은 `Long`, `amount <= 0` 거부, 모든 연산은 서비스 계층 트랜잭션.

> 동결·해제는 돈이 계좌 안에서 칸만 옮기는 것이라 entry를 남기지 않아도 총액은 변하지 않는다. 남길지 말지는 직접 결정하고 PR에 이유를 적는다.

### 불변식 (테스트로 증명)

- 모든 고객 계좌에서 `available >= 0`, `frozen >= 0`; 외부 clearing 계정은 반대 분개를 표현하므로 `available` 음수를 허용하고 `frozen`은 항상 0이다
- **모든 계좌에서 `available + frozen == 그 계좌의 entry 합`** (대사)
- **외부 계정을 포함한 전체 entry 합 == 0**

### 테스트 (Kotlin, JUnit 5)

- 입금 후 대사 불변식이 성립한다
- 동결 → `available`·`frozen` 변화, 부족 시 거부(값 불변)
- 해제 → 칸이 원복된다, `frozen` 초과 해제 거부
- 정산 → entry 두 줄, 상대 계좌 `available` 증가, `from.frozen` 감소
- 여러 연산(입금, 동결, 정산, 해제, 이체)을 섞은 뒤에도 위 세 불변식이 성립한다
- **쓰기 후 실패 주입 롤백 테스트를 최소 하나** 쓴다(예: `settle`에서 entry 저장 후 예외). 서비스의 `@Transactional`을 빼면 **이 테스트가 실패하는지 직접 확인**하고, PR에 그 결과를 한 줄로 적는다.
- 잘못된 금액 테스트는 `@ParameterizedTest`로 케이스를 나눈다.

> 이슈 #12 체크리스트의 "종료 상태 이후 동결 변경 불가"는 주문 개념이 필요해 이번 숙제에서 제외한다(주문 상태 머신은 P0/P1).

### PR 설계 결정 3줄 (이유 포함)

- 외부 계정을 어떻게 모델링했는가
- 동결·해제가 entry를 남기는가, 남기지 않는가
- 예외 설계(도메인 예외 종류와 롤백 규칙)

### 채점 기준

| 항목 | 기준 |
|---|---|
| 정확성 | 요구사항의 모든 시나리오가 테스트로 증명되고 통과, #11 테스트 유지 |
| 불변식 | 대사(`available + frozen == entry 합`)와 전체 합 0이 섞인 연산 뒤에도 검증됨 |
| 롤백 증명 | 쓰기 후 실패 주입 테스트가 있고, `@Transactional` 제거 시 실패함을 확인한 기록 |
| 테스트 품질 | 이름이 의도를 설명, 한 테스트에 한 가지 검증, 파라미터화 사용 |
| 모델링 | `Long`, 외부 계정 설계, 추가 전용 entry |
| 설명 | PR의 설계 결정 3줄이 이유를 설명 |
| 가산점 | 실패하는 테스트를 먼저 커밋한 이력(최소 1회), #11 리뷰의 미반영 항목(`AccountNotFound`·`addExact` 테스트) 보강 |

### 범위 밖

- 동시성 테스트와 락 비교: #13
- 주문 객체와 상태 머신, REST API, Kafka
