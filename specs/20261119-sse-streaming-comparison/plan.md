# Implementation Plan: Kotlin POST SSE 베스트 아키텍처 비교 (Spring MVC vs Spring WebFlux)

**Branch**: `20261119-sse-streaming-comparison` | **Date**: 2026-12-19 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `specs/20261119-sse-streaming-comparison/spec.md`

## Summary

저장소 루트의 멀티모듈 Gradle 프로젝트 `sse-compare/`에서 동일한 `POST /chat/stream` SSE 계약을 **실무 베스트 아키텍처 3종(`mvc-vt`, `webflux-jdbc`, `webflux-r2dbc`)**으로 구현하고 비교한다. 실행 앱 모듈은 2개(`app-mvc-sseemitter`, `app-webflux-flow`)로 최소화하고, WebFlux의 DB 접근 방식(`db-jpa` vs `db-r2dbc`)은 프로파일로 전환한다. 공통 모듈이 요청/이벤트 모델, 이벤트 생성 규칙, 계약 테스트 베이스를 제공하고, Kotlin 코루틴 부하 클라이언트(`loadgen`)와 Docker Compose(MySQL + `docker/monitoring` Prometheus/Grafana)로 핵심 시나리오 `S1`~`S4`를 실행해 실무 의사결정 보고서를 생성한다. 설계 근거는 [research.md](research.md)에 있다.

## Technical Context

**Language/Version**: Kotlin 1.9.25, Java 21 (Virtual Thread 필요)

**Primary Dependencies**:
- Spring Boot 3.4.x (`spring-boot-starter-web`, `spring-boot-starter-webflux`, `spring-boot-starter-actuator`, `spring-boot-starter-validation`)
- Kotlin Coroutines (`kotlinx-coroutines-core`, `kotlinx-coroutines-reactor`, `kotlinx-coroutines-slf4j`)
- Micrometer Prometheus (`micrometer-registry-prometheus`)
- Kotlin Logging (`io.github.oshai:kotlin-logging-jvm`)
- 부하 클라이언트: JDK `HttpClient` + Kotlin Coroutines (`loadgen` 단일화)
- 영속성: `spring-boot-starter-data-jpa` + MySQL Connector/J (블로킹), `spring-boot-starter-data-r2dbc` + `r2dbc-mysql` (논블로킹)

**Monitoring**: Prometheus + Grafana (Docker, `docker/monitoring/`)

**Storage**: MySQL 8.4 (Docker Compose, 테스트는 Testcontainers). 테이블 `chat_message` 하나.

**Testing**: Kotest 5.9.x (`BehaviorSpec`), `kotest-extensions-spring`, MockK, Testcontainers(MySQL). 공통 계약 테스트는 `common`의 `testFixtures`에 두고 두 앱 모듈이 상속한다.

**Target Platform**: macOS 로컬 Docker (기본), Linux 재실행 가능

**Project Type**: 멀티모듈 Gradle 웹 서비스 + 벤치마크 도구

**Performance Goals**: 스펙 SC-002~SC-004 기준. 절대 수치 목표보다 실무 아키텍처 간 상대 비교와 한계 연결 수·병목 지점 식별이 목적이다.

**Constraints**:
- 모든 앱 컨테이너 동일 제한: `cpus: 2`, `memory: 1g`, `-Xmx512m`, 동일 GC(G1)
- 아키텍처는 한 번에 하나만 실행, 워밍업 후 측정, 3회 반복
- HikariCP/R2DBC 풀 크기 동일(`10`)
- 부하기는 별도 프로세스/컨테이너에서 실행하고 CPU 사용률을 함께 기록

**Scale/Scope**: 앱 모듈 2개(+공통 1, 영속성 2, 부하기 1), 실무 아키텍처 3종, 핵심 시나리오 4개(`S1`~`S4`), 연결 수 최대 10,000(로컬 한계 확인 후 조정)

## Constitution Check

| Principle | Requirement | Status | Notes |
|:---|:---|:---:|:---|
| **1. Kotlin & Spring Boot Standards** | Kotlin 관용구, Spring Boot 3.x, Gradle Kotlin DSL | **PASS** | Boot 3.4.x, Java 21, `build.gradle.kts` |
| **2. Kotlin-friendly Logging** | `kotlin-logging` 사용 | **PASS** | 모든 모듈에서 `KotlinLogging.logger {}` |
| **3. BDD-Style Testing** | Kotest `BehaviorSpec`, MockK, Testcontainers | **PASS** | 공통 계약 테스트와 DB 통합 테스트를 Kotest로 작성 |
| **4. Modular PoC Structure** | 자체 완결, `./gradlew bootRun`/`test` 가능 | **PASS** | 루트 `sse-compare/`, 모듈별 실행 가능 |
| **5. Spec-Driven Knowledge Archiving** | 목적, 인수 기준, 검증 | **PASS** | spec/plan/research/quickstart + `sse-compare/docs/research/` |
| **Spec Directory Naming** | `specs/<yyyyMMdd>-<short-name>` | **PASS** | `20261119-sse-streaming-comparison` |

## Project Structure

### Documentation (this feature)

```text
specs/20261119-sse-streaming-comparison/
├── spec.md
├── plan.md              # 이 파일
├── research.md          # 설계 결정 근거
├── data-model.md        # 요청/응답/엔티티/결과 모델
├── quickstart.md        # 검증 및 실행 가이드
├── contracts/
│   └── chat-stream-api.yaml
└── checklists/
    └── requirements.md
```

### Source Code Layout

```text
sse-compare/
├── settings.gradle.kts
├── build.gradle.kts                 # 공통 플러그인/버전 관리
├── gradle/wrapper/...
├── README.md
├── common/                          # 공통: StreamRequest, StreamEvent, EventSource, 메트릭, 계약 테스트(testFixtures)
├── persistence-jpa/                 # 블로킹 저장소 (JPA/HikariCP, MySQL)
├── persistence-r2dbc/               # 논블로킹 저장소 (R2DBC/r2dbc-pool, MySQL)
├── app-mvc-sseemitter/              # mvc-vt: Spring MVC + SseEmitter + Virtual Thread(기본 활성) + JPA
├── app-webflux-flow/                # webflux-jdbc(db-jpa) / webflux-r2dbc(db-r2dbc): WebFlux + Coroutine Flow
├── loadgen/                         # Kotlin 코루틴 부하 클라이언트 (S1~S4) 및 결과 집계기
├── infra/
│   ├── compose.yml                  # MySQL, 앱(프로파일별). 모니터링은 docker/monitoring 사용
│   ├── Dockerfile                   # 앱 공용 이미지 (모듈명 ARG)
│   └── mysql/init.sql
├── scripts/
│   └── run-benchmark.sh             # <arch> <scenario> 실행, 결과 저장 및 보고서 생성
├── results/                         # 측정 결과(CSV/JSON), combinations.json, RESULTS.md
└── docs/
    └── research/
        └── benchmark-environment.md

docker/monitoring/                   # 저장소 공용 모니터링 스택 (Prometheus + Grafana, Docker)
├── docker-compose.yml
├── prometheus/prometheus.yml
├── grafana/provisioning/{datasources,dashboards}/
├── grafana/dashboards/sse-compare.json
└── README.md
```

**Structure Decision**: 실무에서 선택할 만한 3가지 아키텍처를 2개 앱 모듈(`app-mvc-sseemitter`, `app-webflux-flow`)로 구현한다. `app-mvc-sseemitter`는 Virtual Thread를 기본 활성화(`spring.threads.virtual.enabled=true`)하여 실무 MVC 베스트 구성을 그대로 제공하고, `app-webflux-flow`는 DB 어댑터만 프로파일(`db-jpa` vs `db-r2dbc`)로 전환해 코드 중복을 최소화한다.

### 아키텍처 매핑

| 식별자 | 모듈 | 프로파일 / 설정 | 서버 | 동시성 모델 | DB 접근 |
|--------|------|-----------------|------|-------------|---------|
| `mvc-vt` | `app-mvc-sseemitter` | 기본(VT 활성), DB 시 `db-jpa` | Tomcat | `SseEmitter` + Virtual Thread | Spring Data JPA (HikariCP) |
| `webflux-jdbc` | `app-webflux-flow` | 기본, DB 시 `db-jpa` | Netty | Coroutine `Flow` | JPA/JDBC (`Dispatchers.IO` 격리) |
| `webflux-r2dbc` | `app-webflux-flow` | 기본, DB 시 `db-r2dbc` | Netty | Coroutine `Flow` | Spring Data R2DBC (`r2dbc-pool`) |

- DB 미사용 시나리오(`S1`, `S3`, `S4`): `mvc-vt` vs `webflux` (2개 비교)
- DB 포함 시나리오(`S2`): `mvc-vt` vs `webflux-jdbc` vs `webflux-r2dbc` (3개 비교)

## Complexity Tracking

| 항목 | 필요한 이유 | 더 단순한 대안을 거부한 이유 |
|------|-------------|------------------------------|
| 앱 모듈 2개 + 지원 모듈 4개 | Tomcat(MVC)과 Netty(WebFlux) 스택은 같은 앱에서 동시에 쓸 수 없고, JPA/R2DBC 의존성 격리가 필요함 | 단일 모듈은 스타터 충돌과 클래스패스 오염으로 성능 비교가 왜곡됨 |
| Docker Compose(`docker/monitoring`) + Prometheus + Grafana | FR-016 서버 지표 수집/시각화 | 로그/JFR만으로는 실시간 비교 시각화가 어려움 |
| 커스텀 Kotlin 부하기(`loadgen`) | FR-015 POST SSE 이벤트 단위 지연 측정 단일화 | k6는 POST SSE 이벤트별 측정이 제한적이며 보조 도구 중복 유지 비용이 큼 |
