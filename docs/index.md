# Exchange Core Engine Wiki

이 폴더(`docs/`)가 Obsidian vault 루트입니다. 코드와 같은 repo에서 함께 버전 관리됩니다.

## 지도

| 폴더 | 용도 |
|---|---|
| `00-inbox/` | 정리 전 메모, 주간 회고 |
| `wiki/` | 공부 노트. 개념 하나당 한 파일 |
| `architecture/` | 아키텍처 문서, 다이어그램 |
| `adr/` | 설계 결정 기록 |
| `experiments/` | 실험 설계와 결과 |
| `benchmarks/` | 벤치마크 리포트 |
| `incident-reports/` | 장애·크래시 분석 |
| `blog/drafts/`, `blog/published/` | 블로그 초안과 게시본 |
| `templates/` | 노트 템플릿 |

## 흐름

공부(wiki) → 결정(adr) → 구현 → 실험·측정(experiments, benchmarks) → 장애(incident-reports) → 글(blog)

모든 노트는 프론트매터의 `related`로 근거 노트에 링크합니다.

## 시작하기

1. Obsidian에서 이 `docs/` 폴더를 vault로 연다.
2. Settings → Core plugins → Templates 활성화, 템플릿 폴더를 `templates`로 지정.
3. 새 노트를 만들고 해당 종류의 템플릿을 삽입한다.

## 원칙

- 공부 노트에는 일반 개념과 이 프로젝트의 실험만 적는다.
- 실험·벤치마크에는 환경, 재현 명령, 시드를 반드시 적는다.
- ADR은 확정 후 수정하지 않고 새 ADR로 대체한다.
