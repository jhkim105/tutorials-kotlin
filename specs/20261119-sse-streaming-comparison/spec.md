# Feature Specification: Kotlin POST SSE 베스트 아키텍처 비교 (Spring MVC vs Spring WebFlux)

**Feature Directory**: `specs/20261119-sse-streaming-comparison`  
**Created**: 2026-11-19  
**Updated**: 2026-12-19  
**Status**: Draft  
**Input**: 기존 6개 조합(A~E) 나열 비교에서 복잡도를 낮추고, 실무에 바로 적용할 수 있는 **환경별 실무 베스트 아키텍처 3가지(`mvc-vt`, `webflux-jdbc`, `webflux-r2dbc`)**를 정의·구현하여 동일한 POST SSE 계약과 성능/안정성 기준으로 비교한다. (`sse-compare`)

## Clarifications

### Session 2026-12-19 (범위 재정의)

- Q: 비교 대상을 어떻게 단순화할까? → A: 구현 유형을 모두 나열하지 않고, 실무에서 실제로 선택할 만한 **3가지 아키텍처**만 비교한다.
  1. **`mvc-vt` (Spring MVC 베스트)**: Spring MVC + `SseEmitter` + Java 21 Virtual Thread + JPA/JDBC(블로킹 DB)
  2. **`webflux-jdbc` (WebFlux + 기존 DB 절충안)**: Spring WebFlux + Kotlin Coroutine `Flow` + JPA/JDBC(`Dispatchers.IO` 격리)
  3. **`webflux-r2dbc` (Spring WebFlux 베스트)**: Spring WebFlux + Kotlin Coroutine `Flow` + R2DBC(논블로킹 DB)
- Q: 왜 이 3가지가 실무 비교의 핵심인가? → A:
  - **`mvc-vt`**: `SseEmitter`는 Spring MVC의 공식 SSE 프리미티브로 타임아웃/완료/오류 콜백과 heartbeat 제어가 명확하고, Virtual Thread가 기존 플랫폼 스레드 블로킹/고갈 문제를 해결하면서 기존 JPA/JDBC 자산을 그대로 활용할 수 있다.
  - **`webflux-jdbc`**: 실무에서 WebFlux를 도입할 때 가장 큰 장벽이 R2DBC 전환이다. WebFlux + Coroutine `Flow`에 기존 JPA/JDBC를 `Dispatchers.IO`로 격리했을 때 `mvc-vt` 대비 이점이 있는지 검증한다.
  - **`webflux-r2dbc`**: Kotlin 환경에서 `Flow` + `suspend`는 Reactor `Flux` 대비 가독성과 유지보수성이 높고 구조적 동시성으로 연결 종료 시 취소가 자연스럽게 전파되며, R2DBC와 결합해 엔드투엔드 논블로킹을 완성한다.
- Q: 시나리오별 측정 대상은? → A: DB 없는 시나리오(S1, S3, S4)에서는 `webflux-jdbc`와 `webflux-r2dbc`가 동일하므로 **`mvc-vt` vs `webflux` 2개만 측정**한다. DB 포함 시나리오(S2)에서만 **`mvc-vt` vs `webflux-jdbc` vs `webflux-r2dbc` 3개를 비교**한다.
- Q: 데모 복잡도를 줄이기 위해 무엇을 제거할까? → A: 플랫폼 스레드 기반 MVC(블로킹 이슈로 비실무적), MVC + R2DBC(VT 장점 상충·실무 무의미), MVC + `Flow`, WebFlux + Reactor `Flux`, `GET /stream` 기준선 엔드포인트, 보조 부하기(k6), 중복 부하 시나리오를 제거하고 실무 도입 판단에 직접 필요한 요소만 남긴다.
- Q: 한계 연결 수는 어떤 기준으로 판정할까? → A: 에러율 1% 초과 또는 이벤트 간 지연 p99가 설정 간격(`intervalMs`)의 2배를 넘는 최초 단계.
- Q: 벤치마크 환경과 부하 생성기는? → A: 로컬 Docker(리소스 제한)를 기본으로 하며, Kotlin 코루틴 커스텀 부하 생성기 하나로 통일한다.

---

## User Scenarios & Testing *(mandatory)*

### User Story 1 - 동일 계약의 POST SSE를 실무 아키텍처별로 제공 (Priority: P1)

개발자는 **Spring MVC 베스트(`mvc-vt`)**와 **Spring WebFlux(`webflux-jdbc`, `webflux-r2dbc`)**가 **완전히 동일한 외부 계약**의 POST SSE 엔드포인트를 제공하고, 실무에 바로 복제·적용할 수 있는 깔끔한 코드 구조를 갖추고 있는지 확인할 수 있어야 한다.

**Why this priority**: 공정한 비교의 전제 조건이자, 실무 레퍼런스 코드로서의 핵심 가치다.

**Independent Test**: 각 아키텍처(`mvc-vt`, `webflux-jdbc`, `webflux-r2dbc`)를 단독으로 기동하고, 동일한 공통 계약 테스트를 실행해 이벤트 순서, 이벤트 타입, 오류 처리, heartbeat, 연결 종료 정리가 모두 동일하게 동작하는지 검증한다.

**Acceptance Scenarios**:

1. **Given** 임의의 대상 아키텍처 앱이 기동된 상태, **When** 클라이언트가 `POST /chat/stream`에 `{prompt, events, intervalMs}`를 보내면, **Then** 서버는 `Content-Type: text/event-stream`으로 `message` 이벤트를 `events`개, `intervalMs` 간격으로 순서대로 전송하고 마지막에 `done` 이벤트를 보낸 뒤 스트림을 종료한다.
2. **Given** 스트리밍 진행 중, **When** 클라이언트가 연결을 끊으면, **Then** 서버는 해당 스트림의 작업을 즉시 중단하고 리소스를 정리한다.
3. **Given** 잘못된 요청 본문(예: `events` 범위 초과, 필수 필드 누락), **When** 요청을 보내면, **Then** 스트림을 시작하지 않고 모든 아키텍처가 동일한 400 오류 응답을 반환한다.
4. **Given** 이벤트 간격이 긴 스트림, **When** 설정된 heartbeat 주기가 도래하면, **Then** 서버는 연결 유지를 위한 heartbeat(`: ping`)를 전송한다.

---

### User Story 2 - 순수 스트리밍 확장성 비교 (DB 없음) (Priority: P1)

개발자는 DB 의존 없이 지연만으로 스트림을 생성해 **MVC(Virtual Thread)**와 **WebFlux(Coroutine Flow)**의 연결 확장성, 지연 시간, 메모리/스레드 사용량 차이를 비교할 수 있어야 한다.

**Why this priority**: 두 아키텍처의 순수 스트리밍 오버헤드와 한계 연결 수를 잡음 없이 비교하는 기준점이다.

**Independent Test**: 각 앱을 동일한 Docker 리소스 제한과 JVM 설정으로 띄우고, 동시 연결 수를 단계적으로 늘려 지표를 수집·비교한다.

**Acceptance Scenarios**:

1. **Given** 두 앱이 동일한 리소스 제한과 JVM 설정으로 기동, **When** 동시 연결 수를 100 → 1,000 → 5,000 → 10,000으로 단계별 증가시키면, **Then** 단계마다 TTFB, 이벤트 간 지연(p50/p95/p99), 에러율, 활성 스레드 수, 메모리 사용량이 기록된다.
2. **Given** 부하 실행 완료, **When** 결과를 집계하면, **Then** 두 아키텍처의 비교표와 한계 연결 수(에러율 1% 초과 또는 p99 > 2 × `intervalMs`)가 산출된다.

---

### User Story 3 - 실무형 DB 저장 포함 스트리밍 비교 (JPA vs JDBC 격리 vs R2DBC) (Priority: P1)

개발자는 스트림 시작 시 사용자 메시지를, 종료 시 완성된 응답을 RDB에 저장하는 **실무 시나리오**에서 **`mvc-vt`(JPA)**, **`webflux-jdbc`(JDBC `Dispatchers.IO` 격리)**, **`webflux-r2dbc`(R2DBC)** 3가지 아키텍처의 성능과 병목 특성을 비교할 수 있어야 한다.

**Why this priority**: 실서비스에서는 거의 항상 DB 저장이 동반되며, 특히 "R2DBC 없이 WebFlux를 써도 되는가 vs MVC + VT가 나은가"는 실무 의사결정의 핵심 질문이다.

**Independent Test**: DB 저장(`persist=true`)을 활성화한 상태로 3가지 아키텍처에 동일한 부하를 실행하고, DB 없는 결과 및 아키텍처 간 결과를 비교한다.

**Acceptance Scenarios**:

1. **Given** DB 저장이 활성화된 상태, **When** `persist=true`로 스트림을 요청하면, **Then** 시작 시 요청 메시지가, 종료 시 응답 전체가 저장되고 저장 건수가 완료된 스트림 수와 일치한다.
2. **Given** `webflux-jdbc`에서 블로킹 DB 호출, **When** `Dispatchers.IO`로 격리 실행하면, **Then** Netty 이벤트 루프 스레드가 블로킹되지 않고 이벤트 전달 지연 영향이 측정·기록된다.
3. **Given** 동시 연결 수가 DB 커넥션 풀 크기를 초과하는 부하, **When** 부하가 지속되면, **Then** 커넥션 획득 대기 시간, 풀 사용량, 처리량 저하율이 기록되어 각 아키텍처의 병목 지점을 확인할 수 있다.

---

### User Story 4 - 실무 안정성 검증 (중도 이탈 & 장시간 유지) (Priority: P2)

개발자는 **클라이언트 중도 이탈**과 **장시간 연결 유지** 상황에서 두 아키텍처의 리소스 누수 여부와 정리 동작을 검증할 수 있어야 한다.

**Why this priority**: 실서비스 운영 시 메모리/스레드 누수는 장애로 직결되므로 배포 전 반드시 확인해야 한다.

**Independent Test**: 중도 이탈 시나리오와 장시간 유지 시나리오를 각각 실행해 종료 후 활성 연결 수, 스레드 수, 메모리 추이를 확인한다.

**Acceptance Scenarios**:

1. **Given** 연결의 일정 비율이 스트리밍 도중 임의로 끊기는 부하, **When** 부하가 종료되면, **Then** 끊긴 스트림의 서버 작업이 정리되고 활성 연결 수와 스레드 수가 부하 전 수준으로 복귀한다.
2. **Given** 고정 수의 장시간 연결 유지, **When** 일정 시간 지속되면, **Then** 메모리와 스레드 수가 지속 증가하지 않는다(누수 없음).

---

### User Story 5 - 실무 도입 가이드 및 비교 보고서 (Priority: P2)

개발자는 측정 결과와 코드 복잡도·운영 관점을 종합한 보고서를 통해 **우리 팀/서비스에 `mvc-vt`, `webflux-jdbc`, `webflux-r2dbc` 중 무엇을 선택할지** 바로 결정할 수 있어야 한다.

**Why this priority**: 벤치마크의 최종 목적은 실무 의사결정이다.

**Independent Test**: 보고서만 읽고 "기존 Spring MVC/JPA 기반 팀", "R2DBC 없이 WebFlux 도입을 고민하는 팀", "신규 고동시성 I/O 중심 서비스" 각각에 어떤 아키텍처를 선택할지 근거와 함께 판단할 수 있다.

**Acceptance Scenarios**:

1. **Given** 모든 시나리오 측정 완료, **When** 보고서를 작성하면, **Then** `mvc-vt` / `webflux-jdbc` / `webflux-r2dbc` 시나리오별 지표 비교표, 한계 연결 수, DB 포함 시 성능 변화가 포함된다.
2. **Given** 보고서의 선택 가이드 섹션, **When** 읽으면, **Then** 측정 수치뿐 아니라 실무 적용 관점(코드 복잡도, 팀 학습 곡선, 기존 JPA/QueryDSL 자산 활용, R2DBC 전환 비용, 디버깅/모니터링 용이성)의 트레이드오프가 명시된다.
3. **Given** 재현 실행 스크립트, **When** 한 명령으로 아키텍처와 시나리오를 지정해 실행하면, **Then** 동일한 조건으로 재측정하고 결과 파일이 생성된다.

---

### Edge Cases

- **클라이언트 끊김과 서버 정상 종료가 동시에 발생**: 취소를 우선하며 오류 없이 종료하고, 활성 연결 지표는 정확히 한 번만 감소한다.
- **요청 파라미터 범위 초과**: `events` 1~100,000, `intervalMs` 0~60,000 범위를 벗어나면 스트림 시작 전 400으로 거부한다(`intervalMs=0` 허용).
- **스트리밍 중 예외 발생**: `error` 이벤트를 전송한 뒤 스트림을 정상 종료한다(연결을 강제로 끊지 않음).
- **DB 저장 실패**: 시작 시 저장 실패는 `error` 이벤트(`DB_ERROR`) 후 종료한다. 종료 시 저장 실패는 이미 `done` 전송 이후이므로 스트림은 정상 완료로 처리하고 에러 로그와 실패 메트릭만 기록한다.
- **DB 커넥션 풀 고갈**: 획득 대기 타임아웃(기본 5초) 초과 시 `error` 이벤트(`DB_TIMEOUT`)로 종료하고 대기 시간을 메트릭으로 기록한다.
- **프록시/로드밸런서 버퍼링**: 범위 밖이나 실무 필수 주의사항(`X-Accel-Buffering: no`, Nginx/ALB 타임아웃 설정)을 문서에 명시한다.

---

## Requirements *(mandatory)*

### Functional Requirements

**API 계약**

- **FR-001**: 두 아키텍처 모두 `POST /chat/stream`을 제공해야 하며, 요청 본문은 `prompt`(문자열), `events`(전송할 이벤트 수), `intervalMs`(이벤트 간격 ms)를 필수로, `persist`(요청 단위 DB 저장 여부, 기본 `false`)와 `failAt`(테스트용 오류 유발 1-based 순번, 선택)를 선택 필드로 포함한다.
- **FR-002**: 응답은 `Content-Type: text/event-stream`이며 `message` 이벤트 N개(순번 포함)와 마지막 `done` 이벤트로 구성된다.
- **FR-003**: 처리 중 오류가 발생하면 `error` 이벤트를 전송한 뒤 스트림을 종료해야 하며, `failAt` 지정 시 해당 순번 직전에 오류를 발생시켜 두 아키텍처의 오류 처리를 동일하게 검증할 수 있어야 한다.
- **FR-004**: 설정 가능한 주기로 heartbeat(SSE 주석 행 `: ping`)를 전송해야 한다.
- **FR-005**: 클라이언트 연결 종료를 감지하면 해당 스트림의 작업을 즉시 취소하고 리소스를 해제해야 한다.
- **FR-006**: 잘못된 요청은 스트림 시작 전에 동일한 HTTP 400 오류 형식으로 거부해야 한다.

**아키텍처 구성 (3개 실무 아키텍처)**

- **FR-007**: 다음 3개 실무 아키텍처를 각각 독립적으로 실행 가능해야 한다(모듈 2개 + WebFlux DB 프로파일 전환으로 중복 최소화).
  - **`mvc-vt` (Spring MVC 베스트)**: Spring MVC + `SseEmitter` + Java 21 Virtual Thread + Spring Data JPA(JDBC)
  - **`webflux-jdbc` (WebFlux + 기존 DB 절충안)**: Spring WebFlux + Kotlin Coroutine `Flow` (`suspend`) + JPA/JDBC(`Dispatchers.IO` 격리)
  - **`webflux-r2dbc` (Spring WebFlux 베스트)**: Spring WebFlux + Kotlin Coroutine `Flow` (`suspend`) + Spring Data R2DBC
- **FR-008**: 공통 요소(요청/응답 DTO, 이벤트 생성 규칙, 공통 계약 테스트)는 공유 모듈에 두어 중복을 제거하고 계약 일치를 보장한다.
- **FR-009**: 이벤트 지연은 `mvc-vt`에서는 Virtual Thread 상의 블로킹 `Thread.sleep`, `webflux-*`에서는 코루틴 논블로킹 `delay`로 구현하되 동일한 시간 의미를 가져야 한다.
- **FR-010**: 각 모듈은 실무에 바로 참고·복제할 수 있도록 불필요한 추상화나 데모용 분기를 최소화하고, 타임아웃·heartbeat·취소 처리·예외 처리 등 실무 필수 패턴을 명확하게 구현한다.

**DB 시나리오**

- **FR-011**: 각 모듈은 DB 프로파일로 DB 저장 기능을 활성화할 수 있으며, 활성화된 상태에서 `persist=true`인 요청만 시작 시 요청 메시지, 종료 시 응답 전체를 저장한다. DB 프로파일이 비활성화된 경우 `persist`는 무시한다.
- **FR-012**: `mvc-vt`는 Spring Data JPA(HikariCP), `webflux-jdbc`는 블로킹 JPA/JDBC(HikariCP, `Dispatchers.IO` 격리), `webflux-r2dbc`는 Spring Data R2DBC(r2dbc-pool)를 사용한다.
- **FR-013**: 3개 아키텍처의 DB 커넥션 풀 크기는 동일하게 설정하고 결과 보고서에 명시한다.

**성능 측정**

- **FR-014**: 실무 의사결정에 필요한 핵심 부하 시나리오 4가지를 정의하고 실행할 수 있어야 한다.
  - **S1**: 동시 연결 단계 증가 (DB 없음 — `mvc-vt` vs `webflux` 순수 스트리밍 한계 비교)
  - **S2**: DB 저장 포함 스트리밍 (`persist=true` — `mvc-vt` vs `webflux-jdbc` vs `webflux-r2dbc` 실무 비교)
  - **S3**: 클라이언트 중도 이탈 (`mvc-vt` vs `webflux` 연결 취소 및 리소스 정리 검증)
  - **S4**: 장시간 연결 유지 (`mvc-vt` vs `webflux` 메모리/스레드 누수 검증)
- **FR-015**: Kotlin 코루틴 기반 부하 생성기 하나로 POST SSE의 TTFB, 이벤트별 수신 지연, 에러율, 처리량을 측정한다.
- **FR-016**: 서버 핵심 지표(활성 연결 수, 스레드 수, CPU, 힙/RSS, GC pause, DB 커넥션 풀 상태)를 Micrometer/Prometheus로 수집한다.
- **FR-017**: 모든 대상 아키텍처는 동일한 Docker CPU/메모리 제한, 동일한 JVM 설정, 동일한 페이로드로 순차 측정하며, 워밍업 후 시나리오당 3회 이상 반복한다.
- **FR-018**: 하나의 명령으로 아키텍처(`mvc-vt` | `webflux-jdbc` | `webflux-r2dbc`)와 시나리오(`S1`~`S4`)를 지정해 실행하고 결과를 파일로 저장할 수 있어야 한다.
- **FR-019**: 결과 보고서는 시나리오별 지표 비교표, 한계 연결 수, 그리고 실무 도입 선택 가이드(성능 수치 + 코드/운영 트레이드오프)를 포함한다.

**검증**

- **FR-020**: 공통 계약 테스트는 `mvc-vt`, `webflux-jdbc`, `webflux-r2dbc` 모두에 동일하게 실행되어야 하며, DB 통합 테스트는 Testcontainers(MySQL)로 검증한다.

### Key Entities

- **StreamRequest**: 스트림 요청. `prompt`, `events`, `intervalMs`, 선택 필드 `persist`(기본 `false`), `failAt`(오류 유발 위치).
- **StreamEvent**: 전송 이벤트. 타입(`message`, `done`, `error`, heartbeat), 순번, 내용, 서버 전송 시각.
- **Architecture**: 비교 대상 실무 아키텍처 3종(`mvc-vt`, `webflux-jdbc`, `webflux-r2dbc`).
- **Scenario**: 핵심 부하 시나리오 4종(`S1`~`S4`).
- **BenchmarkResult**: 아키텍처 × 시나리오 측정 결과(클라이언트 지표 + 서버 지표).
- **ChatMessage**: DB 저장 엔티티. 스트림 식별자, 요청 메시지, 응답 전체, 생성 시각.

---

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: `mvc-vt`, `webflux-jdbc`, `webflux-r2dbc` 3개 아키텍처 모두 동일한 공통 계약 테스트를 100% 통과한다.
- **SC-002**: 시나리오 S1(순수 스트리밍)에서 `mvc-vt`와 `webflux`의 지표(TTFB, 이벤트 지연 p50/p95/p99, 에러율, 스레드 수, 메모리)와 한계 연결 수(에러율 1% 초과 또는 p99 > 2 × `intervalMs`)가 확보된다.
- **SC-003**: 시나리오 S2(DB 포함)에서 `mvc-vt`, `webflux-jdbc`, `webflux-r2dbc`의 DB 미사용 대비 성능 변화와 병목 위치(커넥션 풀, 스레드, 이벤트 루프)가 수치로 비교된다.
- **SC-004**: 시나리오 S3(중도 이탈) 및 S4(장시간 유지)에서 `mvc-vt`와 `webflux` 모두 리소스 누수 없이 활성 연결 수와 스레드 수가 정상 복귀한다.
- **SC-005**: 동일 조건 3회 반복 시 핵심 지표(p95 지연, 처리량) 편차가 ±15% 이내로 재현되며, 초과 시 원인이 기록된다.
- **SC-006**: 단일 명령으로 임의의 아키텍처·시나리오 벤치마크를 재현하고 결과 파일을 생성할 수 있다.
- **SC-007**: 보고서를 읽은 개발자가 "기존 MVC/JPA 기반 서비스", "R2DBC 없이 WebFlux 도입을 검토하는 서비스", "신규 고동시성 I/O 중심 서비스" 각각에 어떤 아키텍처를 선택할지 수치와 운영 근거로 판단할 수 있다.

---

## Assumptions

- **대상 사용자**: Kotlin/Spring 개발자가 실무에 POST SSE를 도입할 때 아키텍처 선택 및 레퍼런스 구현으로 바로 활용한다.
- **런타임**: Java 21(Virtual Thread), Spring Boot 3.x, Kotlin, Gradle Kotlin DSL. 프로젝트 규칙에 따라 로깅은 `kotlin-logging`, 테스트는 Kotest를 사용한다.
- **위치**: 저장소 루트의 멀티모듈 프로젝트 `sse-compare/`로 구성한다.
- **실제 LLM 연동 없음**: 이벤트는 합성 데이터를 지연 간격으로 생성해 업스트림을 시뮬레이션한다.
- **범위 밖**: 인증, 프런트엔드 UI, 리버스 프록시/로드밸런서 튜닝(단, 실무 주의사항은 문서에 기록).
- **실행 환경**: 로컬 Docker(컨테이너 리소스 제한)를 기본으로 하며, 결과는 절대 성능이 아닌 **아키텍처 간 상대 비교**로 해석한다.
- **부하 도구와 모니터링**: Kotlin 코루틴 부하 생성기(단일화), Micrometer + Prometheus + Grafana를 사용한다.
- **DB**: MySQL을 기본으로 하며, 통합 테스트에는 Testcontainers를 사용한다.
- **제외한 구현 변형**: 플랫폼 스레드 기반 MVC(블로킹/스레드 고갈 이슈로 비실무적), MVC + R2DBC(Virtual Thread 이점과 상충·실무 효용 없음), MVC + Coroutine `Flow`, WebFlux + Reactor `Flux`는 실무 베스트 아키텍처 비교 범위에서 제외한다.
