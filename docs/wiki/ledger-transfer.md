---
type: wiki
status: draft
tags: [ledger, database, jpa]
related: ["[[gateway-and-ledger-basics]]"]
updated: 2026-12-01
---

# Ledger 이체 설계 메모

## 면접 답변

잔고는 빠르게 확인하고 부족한 잔고를 원자적으로 거부해야 해서 `account`에 현재 잔고를 둡니다. 이체 내역은 감사와 검증을 위해 `ledger_entry`에 추가하고, 한 이체에서 출금과 입금 금액의 합이 0이 되게 합니다. 잔고 변경과 두 ledger 행 저장은 서비스의 한 트랜잭션으로 묶어 일부만 반영되는 일을 막습니다.

> **미검증(#13):** 이체는 `PESSIMISTIC_WRITE` 행 잠금을 요청하고 계좌 ID 순으로 잠급니다. 동시 이체에서 이 잠금 동작과 교착 상태 감소 효과는 H2 테스트에서 검증하지 않았습니다. 운영 DB 동작 및 동시성 검증은 숙제 #13 범위입니다.

금액은 최소 단위 `Long`으로 받아 부동소수점 오차를 피하고, 0 이하 금액과 자기 계좌 이체를 거부합니다.

Ledger 행의 금액과 계좌 FK에는 `updatable = false`를 지정해 JPA가 해당 컬럼을 UPDATE SQL에 포함하지 않도록 합니다. 이는 애플리케이션 수준의 의도 표현이며 DB의 직접 UPDATE나 DELETE까지 금지하지는 않습니다.

## 외래 키가 필요한 이유

`ledger_entry.account_id`는 각 원장 행이 어느 계좌의 입출금인지 가리킵니다. 이 FK가 있으면 DB가 다음 관계를 확인할 수 있습니다.

- 원장 행을 저장할 때 참조하는 계좌가 실제로 존재해야 합니다.
- 계좌와 원장 행을 조인해 해당 계좌의 거래 내역이나 원장 합계를 조회할 수 있습니다.
- 계좌 ID를 임의의 숫자나 잘못된 계좌로 잘못 기록하는 일을 DB 제약으로 막습니다.

이체 한 건은 출금 계좌를 가리키는 행 하나와 입금 계좌를 가리키는 행 하나를 만듭니다. 예를 들어 계좌 10에서 20으로 300을 보내면 다음처럼 저장합니다.

| account_id | amount |
|---:|---:|
| 10 | -300 |
| 20 | +300 |

두 행 모두 `account_id` FK로 각 계좌와 연결됩니다. FK는 “이 계좌가 존재한다”는 참조 무결성을 보장하지만, 두 행의 합이 0인지 또는 이체 쌍이 항상 함께 저장되는지는 보장하지 않습니다. 그 불변식은 서비스 트랜잭션과 테스트가 담당합니다.

## Available / frozen과 외부 계정

고객 계좌는 새로 만들 때 available과 frozen이 모두 0입니다. 입금은 외부 clearing 계정에 `-amount`, 고객 계정에 `+amount`인 두 entry를 기록합니다. clearing 계정은 고객 자산과 반대 부호로 외부 자금 흐름을 나타내므로 음수 available 잔고를 허용합니다. 음수 금지 불변식은 고객 계좌의 available/frozen에 적용합니다.

Freeze와 release는 같은 고객 계좌 안에서 available과 frozen 사이로 잔액을 옮깁니다. 계좌 총액이 바뀌지 않으므로 ledger entry는 만들지 않습니다. Settlement는 출발 계좌의 frozen 잔액을 차감하고 도착 계좌의 available 잔액을 늘리며, 두 계좌에 반대 부호 entry를 기록합니다.

테스트는 각 계좌의 `available + frozen`이 해당 계좌의 entry 합과 같은지, clearing 계정을 포함한 전체 잔액 합이 0인지 확인합니다.

## 현재 코드의 관계 매핑

`LedgerEntry.account`의 `@ManyToOne`은 여러 ledger 행이 하나의 계좌를 참조할 수 있다는 뜻입니다. `@JoinColumn(name = "account_id")`는 그 관계를 `ledger_entry` 테이블의 `account_id` 컬럼으로 저장하라고 지정합니다. `optional = false`와 `nullable = false`는 계좌 참조를 필수로 표현합니다.

`updatable = false`는 FK 컬럼을 생성 후 JPA UPDATE에서 제외합니다. 거래가 발생한 뒤 원장 행의 소속 계좌를 다른 계좌로 바꾸는 것은 이력의 의미를 훼손할 수 있기 때문입니다. 이 속성은 FK를 만드는 설정이 아니며, 실제 참조 검증은 JPA가 생성한 DB 외래 키 제약이 수행합니다.

## 설계 한계

- `account.balance`와 원장 합계를 함께 저장하므로 다른 쓰기 경로가 생기면 둘이 어긋날 수 있습니다. 잔고 변경 경로를 통제하고 주기적으로 대사해야 합니다.
- `updatable = false`만으로 ledger의 수정·삭제를 완전히 막을 수 없습니다. DB 권한이나 트리거가 필요한 강한 추가 전용 정책과는 구분해야 합니다.
- 잠금 동작과 외래 키 제약은 운영 DB에서도 확인해야 합니다. 현재 실습 테스트는 H2를 사용합니다.
