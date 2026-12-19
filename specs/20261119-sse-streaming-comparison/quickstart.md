# Quickstart: SSE 베스트 아키텍처 비교 검증 가이드

구현 완료 후 end-to-end로 동작을 확인하는 절차다. (`sse-compare/` 기준)

## 사전 준비

- Java 21, Docker (Compose v2)
- 파일 디스크립터 상향: `ulimit -n 65535` (연결 1만 개 이상 시나리오)
- 계약: [chat-stream-api.yaml](contracts/chat-stream-api.yaml), 모델: [data-model.md](data-model.md)

## 1. 빌드와 계약 테스트

```bash
cd sse-compare
./gradlew build            # 전체 컴파일
./gradlew test             # 공통 계약 테스트 (mvc-vt, webflux-jdbc, webflux-r2dbc; DB 통합은 Testcontainers)
```

**기대 결과**: `app-mvc-sseemitter`, `app-webflux-flow`, `persistence-jpa`, `persistence-r2dbc`, `loadgen` 전체 테스트 통과 (SC-001).

## 2. 단일 아키텍처 수동 확인

```bash
# MVC 베스트 (Virtual Thread 기본 활성, 포트 8081)
./gradlew :app-mvc-sseemitter:bootRun

# WebFlux 베스트 (Coroutine Flow, 포트 8084)
./gradlew :app-webflux-flow:bootRun
```

요청 확인:
```bash
curl -N -X POST localhost:8081/chat/stream \
  -H 'Content-Type: application/json' \
  -d '{"prompt":"hi","events":3,"intervalMs":500}'
```

**기대 결과**: `message` 3개가 약 0.5초 간격으로 출력되고 `done` 이벤트 후 종료.
잘못된 요청(`"events":-1`)은 `400`과 `{code, message}` 응답.

## 3. 모니터링 및 DB 스택

```bash
docker compose -f ../docker/monitoring/docker-compose.yml up -d   # Prometheus + Grafana
docker compose -f infra/compose.yml up -d mysql                   # DB 시나리오(S2)용
```

- Prometheus: http://localhost:9090, Grafana: http://localhost:3000

**기대 결과**: 앱 기동 시 Prometheus 타깃이 UP, Grafana에서 스레드/힙/활성 연결 수 확인.

## 4. 벤치마크 실행

```bash
./scripts/run-benchmark.sh <arch> <scenario>
# 예:
# ./scripts/run-benchmark.sh mvc-vt S1
# ./scripts/run-benchmark.sh webflux-r2dbc S1
# ./scripts/run-benchmark.sh webflux-jdbc S2
```

**기대 결과**: `results/<date>/<arch>-<scenario>-run1.json` 생성. 클라이언트 지표(TTFB, 이벤트 간 지연 p50/95/99, 에러율)와 서버 지표 스냅샷 포함 (SC-006).

## 5. 시나리오별 검증 체크

| 시나리오 | 대상 아키텍처 | 확인 항목 |
|----------|---------------|-----------|
| `S1` | `mvc-vt`, `webflux-r2dbc` | 단계별 한계 연결 수 식별 (SC-002) |
| `S2` | `mvc-vt`, `webflux-jdbc`, `webflux-r2dbc` | DB 저장 건수 = 완료 스트림 수 × 2, 커넥션 풀 지표 및 성능 저하 비교 (SC-003) |
| `S3` | `mvc-vt`, `webflux-r2dbc` | 종료 후 활성 연결/스레드 수가 부하 전 수준으로 복귀 (SC-004) |
| `S4` | `mvc-vt`, `webflux-r2dbc` | 장시간 유지 중 메모리·스레드 수 지속 증가 없음 (SC-004) |

## 6. 보고서 생성

```bash
./scripts/run-benchmark.sh --report     # results/ 집계 → results/summary.csv, results/RESULTS.md
```

**기대 결과**: 아키텍처 × 시나리오 × 지표 표, 한계 연결 수, 실무 선택 가이드가 포함된 `RESULTS.md` (SC-007).
