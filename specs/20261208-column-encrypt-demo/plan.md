# Implementation Plan: 컬럼 암호화 아키텍처 비교 데모

**Branch**: `20261208-column-encrypt-demo` | **Date**: 2026-12-08 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `/specs/20261208-column-encrypt-demo/spec.md`

## Summary

동일한 게시글 도메인·동일한 외부 API를 두 가지 암호화 아키텍처로 각각 별도 Spring Boot 앱으로 구현하고 비교한다.

- **Type A `encrypt-transit`**: Vault Transit이 데이터를 직접 암·복호화(Encryption as a Service). 컬럼마다 `vault:vN:…` 문자열 저장. DB `encrypt_transit`, 포트 8081.
- **Type B `encrypt-envelope`**: 레코드당 DEK 1개를 Vault `transit/datakey`로 발급받아 앱이 AES-256-GCM으로 컬럼들을 암·복호화하고, wrapped DEK·IV·암호문을 저장. KEK 교체(wrapped DEK rewrap)와 DEK 교체(데이터 재암호화)를 분리. DB `encrypt_envelope`, 포트 8082.

상위 `database-encrypt/README.md`가 두 방식을 비교하고, 각 모듈 README가 자신의 아키텍처를 상세히 설명한다. 비교 측정 스크립트(`database-encrypt/compare.sh`)가 Vault 호출 수와 지연을 출력한다.

## Technical Context

**Language/Version**: Kotlin 1.9.25, Java 17

**Primary Dependencies (공통)**: Spring Boot 3.4.4 (web, data-jpa, validation, actuator + micrometer), `spring-vault-core:3.1.3`, `kotlin-logging-jvm`, PostgreSQL driver

**Primary Dependencies (Type B 추가)**: 없음 (JDK `javax.crypto` AES/GCM, `SecureRandom`)

**Storage**: PostgreSQL 16 단일 인스턴스(`docker/postgresql`), 데이터베이스 2개: `encrypt_transit`, `encrypt_envelope` (`docker/postgresql/initdb`로 생성)

**KMS**: Vault 1.17 dev 모드(`docker/vault`), Transit 엔진, 정적 토큰. 키: Type A `post-data`(derived=true), Type B `post-kek`

**Testing**: Kotest(DescribeSpec) + kotest-extensions-spring + MockK, Testcontainers(PostgreSQL, Vault)

**Target Platform**: 로컬 JVM + Docker

**Project Type**: 독립 Gradle 모듈 2개 (공유 코드 없음 — constitution 원칙 4, 각 모듈 자기 완결)

**Performance Goals**: 100건 이하 목록·수 KB 본문 요청당 1초 이내

**Constraints**: 평문·DEK·암호문 로깅 금지, Vault 장애 시 fail-closed, 토큰은 환경 변수 주입

**Scale/Scope**: 앱 2개, 엔티티 각 1개(Post), 암호화 컬럼 2개(body, memo)

## Constitution Check

| 원칙 | 판정 | 근거 |
|------|------|------|
| 1. Kotlin & Spring Boot 3.x, Gradle KTS | PASS | 두 모듈 모두 해당 |
| 2. kotlin-logging | PASS | 평문·키 자료 로깅 금지 |
| 3. Kotest + Testcontainers | PASS | 각 모듈 독립 테스트 |
| 4. 독립 실행 가능한 모듈 | PASS | 각 모듈 `bootRun`/`test` 자체 완결, 코드 공유 대신 의도적 중복(비교 가독성) |
| 5. Spec 디렉터리 명명 | PASS | `20261208-column-encrypt-demo` |

Post-Design Re-check: 위반 없음.

## Project Structure

### Documentation (this feature)

```text
specs/20261208-column-encrypt-demo/
├── spec.md
├── plan.md
├── research.md
├── data-model.md
├── quickstart.md
├── contracts/
│   ├── transit-api.yaml
│   └── envelope-api.yaml
├── checklists/requirements.md
└── tasks.md            # /speckit-tasks 로 재생성 필요 (현재 파일은 개편 이전 버전)
```

### Source Code (repository root)

```text
docker/
├── postgresql/
│   ├── docker-compose.yml
│   └── initdb/01-encrypt-databases.sql      # encrypt_transit, encrypt_envelope 생성
└── vault/docker-compose.yml

database-encrypt/
├── README.md                                 # 두 아키텍처 비교 (상위)
├── compare.sh                                # 비교 측정 스크립트 (US7)
├── encrypt-transit/                          # Type A  :8081, DB encrypt_transit
│   ├── README.md                             # Type A 상세
│   ├── build.gradle.kts, settings.gradle.kts, gradlew ...
│   └── src/
│       ├── main/kotlin/jhkim105/tutorials/encrypt/transit/
│       │   ├── TransitApplication.kt
│       │   ├── post/            Post.kt, PostRepository.kt, PostService.kt, PostController.kt, dto/
│       │   ├── crypto/          TransitCipher.kt(encrypt/decrypt/batch/rewrap, context=postId),
│       │   │                    EncryptedColumnCodec.kt, VaultConfig.kt, VaultProperties.kt,
│       │   │                    TransitKeyInitializer.kt, VaultCallCounter.kt
│       │   ├── admin/           KeyAdminController.kt, CiphertextController.kt, RewrapService.kt, dto/
│       │   └── common/          ApiExceptionHandler.kt
│       ├── main/resources/application.yml
│       └── test/kotlin/.../transit/ (support/, post/, crypto/, admin/)
└── encrypt-envelope/                         # Type B  :8082, DB encrypt_envelope
    ├── README.md                             # Type B 상세
    ├── build.gradle.kts, settings.gradle.kts, gradlew ...
    └── src/
        ├── main/kotlin/jhkim105/tutorials/encrypt/envelope/
        │   ├── EnvelopeApplication.kt
        │   ├── post/            Post.kt, PostRepository.kt, PostService.kt, PostController.kt, dto/
        │   ├── crypto/          KekClient.kt(datakey 발급, unwrap, rewrap, rotate),
        │   │                    AesGcmCipher.kt(AAD=postId|column), EnvelopeCodec.kt,
        │   │                    Dek.kt(평문 DEK 래퍼, close 시 zeroize), VaultConfig.kt,
        │   │                    VaultProperties.kt, KekInitializer.kt, VaultCallCounter.kt
        │   ├── admin/           KekAdminController.kt, DekAdminController.kt, RecordCryptoController.kt,
        │   │                    KekRewrapService.kt, DekRotationService.kt, dto/
        │   └── common/          ApiExceptionHandler.kt
        ├── main/resources/application.yml
        └── test/kotlin/.../envelope/ (support/, post/, crypto/, admin/)
```

**Structure Decision**: 두 모듈은 코드를 공유하지 않는다(공통 모듈 미생성). 각 모듈이 단독으로 읽히는 레퍼런스가 되어야 하고, 비교의 핵심(암호화 경로)이 모듈 내부에서 한눈에 보이도록 DTO/컨트롤러 등 유사 코드는 의도적으로 중복한다.

## 아키텍처 요약

### Type A — Transit 직접 암호화

- 적용 지점: JPA 엔티티 값 변환을 서비스 내 `EncryptedColumnCodec`으로 수행(레코드 id를 Transit `context`로 전달해야 하므로 컬럼 단위 `AttributeConverter`가 아닌 서비스/엔티티 콜백 방식. id는 앱이 UUID로 발급하므로 저장 전 암호화 가능).
- 목록 조회: `vault.batch-enabled=false`(기본, 단건 모드)면 (행 × 컬럼)마다 decrypt 호출(N×2회). `true`(배치 모드)면 페이지의 모든 (id, 컬럼) 쌍을 Transit **배치 decrypt 1회**로 처리(FR-A04). 배치는 호출 수는 줄지만 요청 페이로드가 커진다. 비교 스크립트는 두 모드를 모두 측정한다.
- 키: `post-data`(aes256-gcm96, `derived=true`, exportable=false). 접두사 `vault:vN:`로 버전 식별.
- 교체: `rotate` → `RewrapService`가 `transit/rewrap`으로 모든 컬럼 암호문 갱신. **`derived=true` 키이므로 rewrap에도 컬럼별 context(`id|column`)를 전달**(배치는 항목별 context).

### Type B — 봉투 암호화

- 저장 시: `transit/datakey/plaintext/post-kek` 1회 호출 → 평문 DEK + wrapped DEK. 앱이 컬럼마다 새 12바이트 IV로 AES-256-GCM 암호화(AAD = `postId|columnName|algId`). 암호문에 GCM 태그 포함. 평문 DEK는 `use {}` 블록 종료 시 `ByteArray.fill(0)`.
- 조회 시: wrapped DEK `transit/decrypt`. 단건 모드(기본)는 레코드별 1회(N회), 배치 모드는 페이지의 wrapped DEK를 배치 decrypt 1회로 처리 → 컬럼 복호화.
- KEK 교체: `rotate` → `KekRewrapService`가 wrapped DEK만 `transit/rewrap` (본문 암호문·IV 불변).
- DEK 교체: 레코드 단위 트랜잭션: 기존 DEK unwrap → 컬럼 복호화 → 새 DEK 발급 → 새 IV로 재암호화 → 암호문·IV·wrapped DEK 일괄 UPDATE(낙관적 조건으로 동시성 보호). KEK 버전과 무관.

> 공정성 메모: 두 앱 모두 **단건 모드(기본)와 배치 모드**를 `vault.batch-enabled`로 전환한다. 단건 모드에서 Type A는 N×2회, Type B는 N회, 배치 모드에서는 두 앱 모두 목록 요청당 1회(SC-010). 비교 스크립트가 두 모드를 모두 측정한다. Type B 배치는 저장·DEK 교체 경로에는 영향이 없다(저장은 레코드당 `datakey` 1회).

### Vault 클라이언트 확정 (spring-vault-core)

| 기능 | 호출 방식 |
|------|-----------|
| encrypt/decrypt/rewrap, `context`(`VaultTransitContext`), 배치 encrypt/decrypt/rewrap, rotate, 키 생성·조회 | `opsForTransit()` |
| `datakey/plaintext/{kek}`, `min_decryption_version` 설정(테스트 헬퍼) | `VaultTemplate.write` 저수준 호출 |

> `opsForTransit()`의 `context`·배치 지원은 공식 문서 기준이며, `datakey`는 전용 메서드가 없다고 가정해 저수준 호출로 확정한다. **구현 첫 작업에서 실제 클래스패스(의존성 3.1.3)로 확인**하고, 다르면 research R6을 수정한다. 모든 호출은 `VaultCallCounter`를 거친다.

### 테스트 보조

- 폐기된 키 버전(US6-3) 테스트는 관리 API 없이 테스트 코드에서 Vault `transit/keys/{name}/config`(`min_decryption_version`)를 직접 호출해 수행한다.
- `enc_alg`는 `A256GCM-v1`만 허용(FR-B11), 그 외 값은 `CipherFailureException`(500).

## Key Design Decisions (상세는 [research.md](./research.md))

1. 두 아키텍처는 별도 모듈·별도 DB·별도 Vault 키로 완전 분리.
2. 레코드 id는 앱이 발급하는 UUID — 암호문을 레코드에 결합(AAD/context)하기 위한 전제.
3. Type B의 DEK는 Vault `datakey`로 발급(난수 생성 위임, wrapped DEK 동시 획득).
4. 전체 DB 접근 코드는 JPA, 재암호화/원본 조회는 JdbcTemplate(컨버터 우회).
5. Vault 호출 수는 Micrometer 카운터(`vault.calls`, tag=operation)로 노출 → `/actuator/metrics/vault.calls`.
6. 비교 스크립트는 두 앱의 카운터와 curl 지연을 읽어 요약.

## Complexity Tracking

| 항목 | 이유 | 단순 대안을 쓰지 않은 이유 |
|------|------|----------------------------|
| 모듈 2개 + 코드 중복 | 아키텍처별 단독 레퍼런스, 비교 가독성 | 공통 모듈은 두 방식의 차이를 가리고 constitution 원칙 4와 충돌 |
| 단건/배치 모드 설정 | 호출 수 비교의 공정성 | 한쪽 모드만 쓰면 한쪽에 유리한 비교가 됨 |
