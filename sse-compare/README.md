# SSE Compare: Kotlin POST SSE 베스트 아키텍처 비교 (Spring MVC vs Spring WebFlux)

Spring Boot 3.4 / Kotlin / Java 21 환경에서 실무에 바로 적용 가능한 **POST SSE 베스트 아키텍처 3종**을 동일한 API 계약(`POST /chat/stream`)으로 구현하고 성능·안정성을 비교하는 멀티모듈 프로젝트입니다.

## 비교 대상 아키텍처 (3종)

| ID | 모듈 | 서버 | 동시성 모델 | 반환 타입 | DB 접근 (S2) | 포트 | 실무 의미 |
|----|------|------|-------------|-----------|--------------|------|-----------|
| **`mvc-vt`** | `app-mvc-sseemitter` | Tomcat | Virtual Thread (기본 활성) | `SseEmitter` | JPA/JDBC (`db-jpa`) | 8081 | **MVC 베스트** (기존 JPA 자산 유지) |
| **`webflux-jdbc`** | `app-webflux-flow` | Netty | Coroutines (`suspend`) | `Flow<ServerSentEvent>` | JPA/JDBC `Dispatchers.IO` 격리 (`db-jpa`) | 8084 | **절충안** (R2DBC 전환 없이 WebFlux 도입) |
| **`webflux-r2dbc`** | `app-webflux-flow` | Netty | Coroutines (`suspend`) | `Flow<ServerSentEvent>` | R2DBC (`db-r2dbc`) | 8084 | **WebFlux 베스트** (풀 논블로킹) |

- DB 미사용 시나리오(`S1`, `S3`, `S4`): `mvc-vt` vs `webflux` (**2개 비교**)
- DB 포함 시나리오(`S2`): `mvc-vt` vs `webflux-jdbc` vs `webflux-r2dbc` (**3개 비교**)

## 프로젝트 구조

- `common/`: 요청/응답 모델, 이벤트 생성 규칙, 공통 메트릭, 계약 테스트 베이스(`testFixtures`)
- `persistence-jpa/`: 블로킹 JPA 저장소 (MySQL, HikariCP)
- `persistence-r2dbc/`: 논블로킹 R2DBC 저장소 (MySQL, r2dbc-pool)
- `app-mvc-sseemitter/`: `mvc-vt` 실행 앱 모듈
- `app-webflux-flow/`: `webflux-jdbc` / `webflux-r2dbc` 실행 앱 모듈
- `loadgen/`: Kotlin 코루틴 기반 POST SSE 부하 클라이언트(`S1`~`S4`) 및 결과 집계기
- `infra/`: Dockerfile, `compose.yml` (MySQL + 앱)
- `scripts/`: 벤치마크 실행 스크립트 (`run-benchmark.sh`)
- `results/`: 측정 결과 JSON/CSV 및 최종 보고서 (`RESULTS.md`)

## 빠른 실행

```bash
# 빌드 및 공통 계약 테스트
./gradlew test

# 벤치마크 실행 (예: S1 순수 스트리밍, S2 DB 포함)
./scripts/run-benchmark.sh mvc-vt S1
./scripts/run-benchmark.sh webflux-r2dbc S1
./scripts/run-benchmark.sh webflux-jdbc S2

# 결과 집계 및 보고서 생성
./scripts/run-benchmark.sh --report
```

## 관련 문서

- 스펙: [spec.md](../specs/20261119-sse-streaming-comparison/spec.md)
- 설계: [plan.md](../specs/20261119-sse-streaming-comparison/plan.md)
- API 계약: [chat-stream-api.yaml](../specs/20261119-sse-streaming-comparison/contracts/chat-stream-api.yaml)
- 모니터링 스택: [docker/monitoring](../docker/monitoring/README.md)

## 주의사항

- **리버스 프록시/로드밸런서**: Nginx 등 프록시 환경에서는 `proxy_buffering off`, `X-Accel-Buffering: no`, `proxy_read_timeout` 조정이 필요하며 본 벤치마크 범위에서는 제외합니다.
- **로컬 Docker 결과 해석**: macOS Docker Desktop은 VM 위에서 실행되므로 절대 성능이 아닌 **아키텍처 간 상대 비교용**으로 해석해야 합니다.
