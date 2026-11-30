# SSE 삽화 전달 개선 명세

동화 생성 중 "문장은 뜨는데 삽화가 늦게 뜨거나 안 뜨는" 문제를 백엔드(Joonseok-Lee/Kkumteul_BE)와 프론트(Reform-Party/StarBooks_FE)에서 함께 고치기 위한 계약 · 작업 범위.

## 1. 원인

| # | 위치 | 원인 |
|---|---|---|
| 1 | 백엔드 `SseServiceImpl` · nginx | 하트비트 없음 + nginx `proxy_read_timeout` 기본 60초 → 삽화 1장(쪽당 1~3분) 대기 중 연결 끊김 |
| 2 | 프론트 `generation-store.ts` | 끊길 때마다 `GET /api/fairytales/{id}` 로 빈 쪽을 채움 → DB 에 문장만 있고 `imageUrl` 은 null → 문장만 표시 |
| 3 | 백엔드 `FairytaleCheckServiceImpl` | `page_content` 는 삽화 · 단어 · 음성 3개 완료 후에만 전송 → 삽화가 TTS 를 기다림 |
| 4 | 백엔드 `FairytaleCheckServiceImpl` | 끊긴 사이에 보낸 쪽은 재전송 없음(전송 후 Redis 키 삭제) |
| 5 | 백엔드 `SseServiceImpl` | 콜백이 `remove(fairytaleId)` → 재연결 뒤 늦게 온 이전 연결 콜백이 새 연결을 지울 수 있음 |
| 6 | 프론트 `generation-store.ts` | 진척 없는 라운드 3회 또는 10분(`MAX_WAIT_MS`) → 듣기 중단, 이후 그림 없는 쪽은 기본 밤하늘 그림으로 고정 |

## 2. SSE 계약 (변경 후)

- 엔드포인트: `GET /api/fairytales/{fairytaleId}/sse`, `Authorization: Bearer <token>`, 연결 최대 1시간
- 이벤트

| 이벤트 | data | 시점 |
|---|---|---|
| `connect` | `"sse connect..."` | 구독 직후 1회 |
| `:heartbeat` (주석 줄) | 없음 | 20초마다. 이벤트로 처리하지 않음. 앱은 무응답 타이머만 갱신 |
| `page_content` | `{ fairytaleId, pageNo, text: string[], vocab: {word, meaning} \| null, imageUrl: string \| null, ttsUrl: string \| null }` | 아래 참고 |
| `done` | `"<fairytaleId>"` | 완료된 쪽 수 = 총 쪽 수가 된 시점 1회, 이후 서버가 연결 종료 |
| `error` | `"문단 데이터 없음"` | 문단 행이 없을 때 |

- `page_content` 는 같은 `pageNo` 로 최대 2번 옴
  - (1) 삽화 도착 즉시: `text` + `imageUrl` (+ 그 시점까지 있는 `vocab` · `ttsUrl`). 완료 집계에는 넣지 않음
  - (2) 삽화 · 단어 · 음성 모두 완료: 전체 값. 완료 집계 +1
  - (2) 는 쪽마다 정확히 1번. 여러 리스너가 동시에 완료를 보거나 같은 메시지가 다시 와도 Redis 선점 마커(`page_sent:{id}:{page}`, TTL 1시간)를 먼저 잡은 쪽만 보냄. (2) 를 보낸 뒤에는 (1) 도 다시 보내지 않음
  - 두 이벤트의 도착 순서는 보장하지 않음. 드물게 (2) 뒤에 (1) 이 올 수 있음
- 앱은 `pageNo` 로 합침. 새 값이 null 인 필드는 이전 값 유지 (그래서 (2) 뒤에 (1) 이 와도 값이 되돌아가지 않음)
- 끊긴 사이에 보낸 이벤트는 다시 오지 않음 → 앱은 재연결 전 `GET /api/fairytales/{id}` 로 채움(현행 유지)

## 3. 백엔드 작업 (Kkumteul_BE, 브랜치 `fix/sse-image-delivery`)

- [x] `SseServiceImpl`: 20초 하트비트(`@Scheduled`), 콜백 · 전송 실패 시 `remove(fairytaleId, emitter)`, 완료된 emitter 전송 시 `IllegalStateException` 처리
- [x] `FairytaleCheckServiceImpl`: `markImageDone` 에서 전체 전송이 안 되면 `sendImageReady` 로 부분 `page_content` 전송. 완료 집계 · Redis 키는 그대로
- [x] `nginx/conf.d/default.conf`: `/api/fairytales/{id}/sse` 정규식 location — `proxy_buffering off`, `proxy_cache off`, `proxy_set_header Connection ""`, `proxy_read_timeout 1h`, `proxy_send_timeout 1h`
- [x] 단위 테스트: 삽화 먼저 도착 시 부분 전송 1회 · 집계 없음, 세 작업 완료 시 전체 전송 1회 · 키 삭제 · 집계, 하트비트 전송 · 실패 emitter 정리, 다른 emitter 는 지우지 않음
- [x] 기존 `FairytaleCheckServiceFallbackTest` 단언 수정: 삽화 즉시 전송이 문단을 읽으므로 `never().findByFairytaleIdAndPage` 는 더 이상 성립하지 않음
- [x] 쪽 단위 전체 전송 선점(`setIfAbsent("page_sent:{id}:{page}", ttl 1h)`): 동시 완료 판단 시 전체 전송 · 완료 집계 중복(→ `done` 조기 전송) 방지, 전체 전송 뒤 삽화 재전달 시 부분 전송 방지. 문단이 없어 못 보내면 선점 해제

## 4. 프론트 작업 (StarBooks_FE)

- [ ] `MAX_WAIT_MS` 10분 → 60분(서버 연결 1시간과 맞춤). 하트비트로 연결이 유지되면 라운드가 끝나지 않아 `run()` 의 10분 타이머가 생성 중인 동화를 오류로 끝냄
- [ ] 라운드 무진척 타이머: 하트비트만 오고 `page_content` 가 3분 동안 없으면 그 연결을 닫고 상세 조회 → 기존 무진척 3라운드 판단 유지(TTS 미도착 등으로 `done` 이 안 오는 경우 대비)
- [ ] 추정 종료(`done` 미수신) 뒤 그림 없는 쪽이 남으면 상세 조회를 주기적으로 다시 해서 채움(예: 15초 간격, 최대 10분). 다 채워지면 중단
- [ ] 같은 `pageNo` 의 `page_content` 2회 수신 시 회귀 없음 확인(`mergePages` 는 이미 null 이면 이전 값 유지)

## 5. 완료 기준

- 백엔드: `./gradlew compileJava compileTestJava` 성공, 추가 · 수정한 단위 테스트 통과, PR(→ `main`) 생성. 머지 · 배포는 하지 않음
- 프론트: `pnpm lint`, `pnpm typecheck`, `pnpm exec prettier --check .` 통과, 이슈 → `fix/#<이슈>-…` 브랜치 → PR(→ `develop`, `closes #<이슈>`). 머지하지 않음
