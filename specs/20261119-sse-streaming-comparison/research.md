# Phase 0 Research: SSE 베스트 아키텍처 비교 설계 결정

실무 적용성과 비교 명확성을 기준으로 확정한 설계 결정과 근거다.

## 1. 비교 대상 3종 선정 근거

- **Decision**: 6개 조합(A~E) 대신 실무에서 실제로 선택할 만한 **3개 아키텍처**로 축소한다.
  1. `mvc-vt`: Spring MVC + `SseEmitter` + Java 21 Virtual Thread + JPA
  2. `webflux-jdbc`: Spring WebFlux + Kotlin Coroutine `Flow` + JPA/JDBC (`Dispatchers.IO` 격리)
  3. `webflux-r2dbc`: Spring WebFlux + Kotlin Coroutine `Flow` + R2DBC
- **Rationale**:
  - 플랫폼 스레드 기반 MVC(`SseEmitter`)는 연결 수만큼 OS 스레드를 점유하는 블로킹 이슈로 Java 21 실무 권장안이 아니다.
  - MVC + R2DBC는 Virtual Thread의 핵심 이점(블로킹 JPA/JDBC를 그대로 확장)과 상충하며 서블릿 스택 브릿지 오버헤드만 유발한다.
  - MVC + `Flow`와 WebFlux + Reactor `Flux`는 Kotlin 실무에서 각각 `SseEmitter + VT`와 `Coroutine Flow` 대비 우선순위가 낮다.

## 2. MVC 베스트 아키텍처 (`mvc-vt`)

- **Decision**: `app-mvc-sseemitter`에서 `spring.threads.virtual.enabled=true`를 기본 활성화하고, `SseEmitter` 작업 실행에도 전용 Virtual Thread 실행기(`Executors.newVirtualThreadPerTaskExecutor()`)를 사용한다.
- **Rationale**: Spring Boot 3.4 + Java 21 공식 설정으로 Tomcat 요청 처리와 SSE 이벤트 생성·JPA 저장이 모두 Virtual Thread에서 실행된다. `SseEmitter`의 `onCompletion`/`onTimeout`/`onError` 콜백으로 리소스 정리와 heartbeat 제어가 명확하다.
- **주의사항**: Java 21에서는 `synchronized` 블록 내부 블로킹 호출이 캐리어 스레드를 pinning할 수 있으므로 `ReentrantLock` 또는 lock-free(`AtomicBoolean`) 구조를 사용한다.

## 3. WebFlux 아키텍처 (`webflux-jdbc`, `webflux-r2dbc`)

- **Decision**: `app-webflux-flow` 단일 모듈에서 `Flow<ServerSentEvent<String>>`를 반환하고, DB 접근 방식만 프로파일(`db-jpa` vs `db-r2dbc`)로 전환한다.
  - `webflux-jdbc` (`db-jpa`): 블로킹 JPA 호출을 `withContext(Dispatchers.IO)`로 격리해 Netty 이벤트 루프 블로킹을 방지한다.
  - `webflux-r2dbc` (`db-r2dbc`): Spring Data R2DBC(`CoroutineCrudRepository`)로 엔드투엔드 논블로킹을 구현한다.
- **Rationale**: 실무에서 "R2DBC 전환 없이 WebFlux만 도입할 수 있는가 vs `mvc-vt`가 나은가"는 가장 빈번한 의사결정 포인트다. 동일 모듈 내 프로파일 분기로 코드 중복을 최소화하면서 두 방식을 공정 비교한다.

## 4. 부하 클라이언트 단일화

- **Decision**: Kotlin 코루틴 + JDK `HttpClient` 기반 `loadgen` 모듈 하나로 통일하고 k6 보조 스크립트는 제거한다.
- **Rationale**: 코루틴 기반 부하기가 POST SSE의 이벤트별 수신 시각(`eventGapMs`)과 TTFB를 정밀 측정할 수 있고, 별도 k6 스크립트 유지보수 비용을 줄인다.

## 5. 메트릭 수집

- **Decision**: Micrometer + Actuator `/actuator/prometheus`, Prometheus 5초 간격 수집, Grafana 대시보드 프로비저닝(`docker/monitoring/`). 커스텀 지표: `sse.active.connections`(Gauge), `sse.events.sent`(Counter), `sse.persist.failures`(Counter).
- **Rationale**: 서버 지표(스레드, 힙, GC, Hikari/R2DBC 풀, Tomcat/Netty)는 기본 지표와 최소한의 커스텀 지표로 충분하다.

## 6. 공정성 조건

- **Decision**: 모든 앱을 같은 베이스 이미지, `cpus: 2`, `memory: 1g`, `-Xmx512m -XX:+UseG1GC`로 실행한다. DB 커넥션 풀(Hikari/R2DBC) 크기는 10으로 통일하고, Tomcat `max-connections`는 20,000으로 명시한다. 한 번에 한 앱만 기동한다.
- **리스크**: macOS Docker Desktop(VM)은 편차가 있으므로 결과는 아키텍처 간 상대 비교로 해석한다.

## 7. 오류·취소·heartbeat 동작 통일

- **Decision**:
  - 오류: 스트림 시작 후 오류 시 `event: error` + `data: {code, message}`를 보내고 정상 종료(`failAt` 지정 시 `SIMULATED_ERROR`).
  - 검증 오류: 스트림 시작 전 `400` + `{code, message}`.
  - heartbeat: SSE 주석 행(`: ping`)을 기본 15초 간격(설정 가능).
  - 취소: 연결 종료 시 생성 작업을 즉시 중단하고 `sse.active.connections`를 정확히 한 번 감소.

## 8. 공통 계약 테스트 공유 방식

- **Decision**: `common`의 `java-test-fixtures`로 추상 Kotest 스펙(`ChatStreamContractSpec`)을 제공하고, `app-mvc-sseemitter`와 `app-webflux-flow`가 `@SpringBootTest(webEnvironment = RANDOM_PORT)`로 상속해 검증한다.
- **Rationale**: 한 곳에서 외부 계약을 정의해 SC-001을 자동 보장한다. `GET /stream` 기준선은 실무 불필요 요소로 제거하고 `POST /chat/stream`에 집중한다.
