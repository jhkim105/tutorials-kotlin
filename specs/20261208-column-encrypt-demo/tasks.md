# Tasks: 컬럼 암호화 아키텍처 비교 데모 (Column Encryption Demo)

**Input**: Design documents from `/specs/20261208-column-encrypt-demo/`

**Prerequisites**: plan.md, spec.md, research.md, data-model.md, contracts/(transit-api.yaml, envelope-api.yaml), quickstart.md

**Tests**: 포함. constitution 원칙 3(Kotest + Testcontainers, 모든 데모에 실행 가능한 검증)이 요구한다.

**Organization**: 사용자 스토리별 단계. 각 스토리는 **Type A(encrypt-transit)** 와 **Type B(encrypt-envelope)** 작업을 함께 포함하지만 두 모듈은 코드를 공유하지 않으므로 **A 트랙과 B 트랙은 서로 병렬로 진행**할 수 있다.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: 병렬 가능 (다른 파일, 미완료 작업에 대한 의존 없음)
- **[Story]**: US1~US7
- 설명 끝의 `(A)` = encrypt-transit, `(B)` = encrypt-envelope, `(A+B)`는 두 모듈 각각에 동일 성격 작업

## Path Conventions (표기 약어)

- `AM/` = `database-encrypt/encrypt-transit/src/main/kotlin/jhkim105/tutorials/encrypt/transit/`
- `AT/` = `database-encrypt/encrypt-transit/src/test/kotlin/jhkim105/tutorials/encrypt/transit/`
- `AR/` = `database-encrypt/encrypt-transit/src/main/resources/`
- `BM/` = `database-encrypt/encrypt-envelope/src/main/kotlin/jhkim105/tutorials/encrypt/envelope/`
- `BT/` = `database-encrypt/encrypt-envelope/src/test/kotlin/jhkim105/tutorials/encrypt/envelope/`
- `BR/` = `database-encrypt/encrypt-envelope/src/main/resources/`
- `DE/` = `database-encrypt/`

---

## Phase 1: Setup (Shared Infrastructure)

**Purpose**: 두 모듈과 인프라 초기화

- [ ] T001 `docker/postgresql/initdb/01-encrypt-databases.sql`과 `docker/vault/docker-compose.yml` 동작을 확인(DB 2개 생성, Vault 기동, **한 DB의 테이블을 비워도 다른 DB 데이터에 영향 없음**, FR-016)하고 `docker/README.md`에 vault·initdb 항목과 "기존 볼륨은 `createdb` 수동 실행" 안내를 추가
- [ ] T002 [P] `DE/encrypt-transit/build.gradle.kts` 의존성 정리: validation, actuator(micrometer), `spring-vault-core:3.1.3`, `org.testcontainers:vault`, kotest-extensions-spring, mockk (A)
- [ ] T003 [P] `DE/encrypt-envelope/build.gradle.kts` 의존성 정리: T002와 동일 구성 (B)
- [ ] T004 [P] `AR/application.yml`: port 8081, datasource `encrypt_transit`(postgres/password), `ddl-auto=update`, problemdetails 활성화, `vault.uri/token(${VAULT_TOKEN:demo-root-token})/key-name=post-data/batch-enabled(${VAULT_BATCH_ENABLED:false})`, actuator `metrics` 노출 (A)
- [ ] T005 [P] `BR/application.yml`: port 8082, datasource `encrypt_envelope`, `vault.kek-name=post-kek`, `batch-enabled`, DEK 교체 청크 크기(100), actuator `metrics` 노출 (B)
- [ ] T006 [P] 저장소 루트 `.gitignore`가 `build/`, `.gradle/`, `.idea/`를 이미 포함함을 확인하고, 두 모듈의 `build/`·`.gradle/`가 git status에 나타나지 않는지 점검(모듈별 `.gitignore`는 추가하지 않음)
- [ ] T007 spring-vault-core 3.1.3 API 확인: `opsForTransit()`의 `VaultTransitContext`·배치 encrypt/decrypt/rewrap·rotate·키 생성 지원과 `datakey` 전용 메서드 유무를 클래스패스로 확인(`./gradlew dependencies` + `javap`)하고 결과를 `specs/20261208-column-encrypt-demo/research.md` R6에 반영 (depends on T002)

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: 두 모듈의 Vault 연동·암호화 기반. 이 단계 전에는 어떤 스토리도 시작할 수 없다.

**⚠️ CRITICAL**: A 트랙(T008~T018)과 B 트랙(T019~T034)은 서로 독립이므로 병렬 진행 가능

### Foundational — Type A (encrypt-transit)

- [ ] T008 [P] `AM/crypto/VaultProperties.kt`: `@ConfigurationProperties("vault")`(uri, token, keyName, batchEnabled) (A)
- [ ] T009 [P] `AM/crypto/VaultCallCounter.kt`: Micrometer `Counter("vault.calls", tag operation=encrypt|decrypt|rewrap|rotate)` (A)
- [ ] T010 [P] `AM/common/Exceptions.kt`: `CipherUnavailableException`(503용), `CipherFailureException`(500용), `PostNotFoundException` (A)
- [ ] T011 `AM/crypto/VaultConfig.kt`: `VaultTemplate` 빈, `TokenAuthentication` 정적 토큰 (A) (depends on T008)
- [ ] T012 `AM/crypto/TransitCipher.kt`: `opsForTransit()` 기반 encrypt/decrypt/**rewrap**(단건·배치). `derived=true` 키이므로 **세 연산 모두 항목별 `VaultTransitContext`(context) 필수**(배치는 항목마다 각자의 context), `batchEnabled`로 모드 전환, 호출마다 T009 카운터 증가, Vault 예외를 T010 예외로 변환, 평문·암호문 로깅 금지 (A) (depends on T007, T009, T010, T011)
- [ ] T013 `AM/crypto/TransitKeyInitializer.kt`: 기동 시 transit 마운트 활성화, 키 `post-data`(aes256-gcm96, `derived=true`, `exportable=false`) 없으면 생성, 접속 불가 시 기동 실패 (A) (depends on T011)
- [ ] T014 `AM/crypto/EncryptedColumnCodec.kt`: context=`"{id}|{column}"`, null 통과, `vault:vN:` 접두사에서 키 버전 파싱 (A) (depends on T012)
- [ ] T015 [P] `AM/common/ApiExceptionHandler.kt`: 400(검증), 404, `CipherUnavailableException`→503, `CipherFailureException`→500 ProblemDetail, 메시지에 평문·암호문 미포함 (A) (depends on T010)
- [ ] T016 [P] `AT/support/ContainersSupport.kt`: PostgreSQL 16 + Vault 1.17 Testcontainers, `@DynamicPropertySource`, Vault `pause/unpause` 헬퍼(stop 금지), Vault `transit/keys/{name}/config` 직접 호출 헬퍼 (A)
- [ ] T017 [P] `AT/crypto/TransitCipherSpec.kt`: 왕복, `vault:v1:` 접두사, 동일 평문 2회 암호문 상이, context 불일치 시 복호화 실패, 배치/단건 결과 동일 (A) (depends on T012, T013, T016)
- [ ] T018 [P] `AM/TransitApplication.kt`에 `@ConfigurationPropertiesScan` 적용 (A)

### Foundational — Type B (encrypt-envelope)

- [ ] T019 [P] `BM/crypto/VaultProperties.kt`: `vault.*`(uri, token, kekName, batchEnabled) (B)
- [ ] T020 [P] `BM/crypto/VaultCallCounter.kt`: `vault.calls` 카운터, operation=datakey|decrypt|rewrap|rotate (B)
- [ ] T021 [P] `BM/common/Exceptions.kt`: `CipherUnavailableException`, `CipherFailureException`, `PostNotFoundException`, `DekRotationInProgressException`(409용) (B)
- [ ] T022 `BM/crypto/VaultConfig.kt`: `VaultTemplate` 정적 토큰 (B) (depends on T019)
- [ ] T023 `BM/crypto/KekClient.kt`: `datakey/plaintext/{kek}` 발급(`VaultTemplate.write` 저수준), wrapped DEK `decrypt`(단건·배치), `rewrap`, `rotate`, 키 정보 조회, 카운터 증가, 예외 변환 (B) (depends on T007, T020, T021, T022)
- [ ] T024 `BM/crypto/KekInitializer.kt`: transit 마운트, KEK `post-kek`(aes256-gcm96, `derived=false`, `exportable=false`) 생성, 접속 불가 시 기동 실패 (B) (depends on T022)
- [ ] T025 [P] `BM/crypto/Dek.kt`: 평문 DEK 래퍼, `use {}` 종료 시 `fill(0)` zeroize, 로그 출력 시 마스킹(toString 금지) (B)
- [ ] T026 [P] `BM/crypto/AesGcmCipher.kt`: AES-256-GCM, 12바이트 `SecureRandom` IV(컬럼마다 독립), 태그 128비트, AAD=`"{id}|{column}|{encAlg}"`, `encAlg=A256GCM-v1`만 허용(그 외 `CipherFailureException`) (B)
- [ ] T027 `BM/crypto/EnvelopeCodec.kt`: 레코드 단위 암호화(DEK 1개 발급 → body·memo 암호화 → wrapped DEK·IV·암호문 반환, memo null 처리)와 복호화(wrapped DEK unwrap → 컬럼 복호화 → zeroize) (B) (depends on T023, T025, T026)
- [ ] T028 [P] `BM/common/ApiExceptionHandler.kt`: 400/404/409/500/503 ProblemDetail 매핑 (B) (depends on T021)
- [ ] T029 [P] `BT/support/ContainersSupport.kt`: PostgreSQL + Vault Testcontainers, `pause/unpause`, Vault 직접 호출 헬퍼 (B)
- [ ] T030 [P] `BT/crypto/AesGcmCipherSpec.kt`: 왕복, AAD 불일치 실패, 암호문 1비트 변조 실패, 같은 DEK로 컬럼 IV 상이, 알 수 없는 `encAlg` 거부 (B) (depends on T026)
- [ ] T031 [P] `BT/crypto/KekClientSpec.kt`: `datakey` 발급·unwrap 왕복, rewrap 후 새 버전, rotate (B) (depends on T023, T024, T029)
- [ ] T032 [P] `BM/EnvelopeApplication.kt`에 `@ConfigurationPropertiesScan` 적용 (B)
- [ ] T033 [P] `BT/crypto/EnvelopeCodecSpec.kt`: 같은 레코드 body·memo가 동일 DEK로 복호화됨, 동일 평문을 body·memo에 넣어도 암호문·IV 상이, memo null이면 memo 암호문·IV 없음, 평문 DEK 배열이 사용 후 0으로 채워짐 (B) (depends on T027)
- [ ] T034 `BM/post/` 패키지 사용 전제 DB 스키마 검토: `data-model.md` Type B CHECK 제약 `(memo_cipher IS NULL) = (memo_iv IS NULL)`과 `dek_rotated_at`을 엔티티 어노테이션/DDL로 표현할 방법 결정 후 research에 한 줄 기록 (B)

**Checkpoint**: 두 모듈 모두 Vault 연동 암·복호화 기반이 테스트로 검증됨

---

## Phase 3: User Story 1 - 게시글 저장 (Priority: P1) 🎯 MVP

**Goal**: 타이틀·본문·선택 메모를 저장하고, 본문·메모는 DB에 암호문으로 기록된다(양 앱).

**Independent Test**: 저장 후 DB 원본에서 평문이 없고 Type A는 `vault:v1:`, Type B는 cipher·iv·`dek_wrapped` 구조임을 확인.

### Tests for User Story 1

> **NOTE: 먼저 작성하고 구현 전에 실패하는지 확인**

- [ ] T035 [P] [US1] `AT/post/PostCreateApiSpec.kt`: 201+Location, 빈 title/body 400, title 200/body 100,000/memo 10,000자 초과 400, memo 생략 정상 저장 (A) (contracts `transit-api.yaml` POST /api/posts)
- [ ] T036 [P] [US1] `BT/post/PostCreateApiSpec.kt`: T035와 동일 시나리오 (B)
- [ ] T037 [P] [US1] `AT/crypto/EncryptionAtRestSpec.kt`: `JdbcTemplate`으로 원본 body/memo에 평문 미포함·`vault:v` 접두사, 동일 본문 2회 저장 시 암호문 상이, memo 생략 시 memo 컬럼 null (A) (FR-004, 006, SC-001, SC-003)
- [ ] T038 [P] [US1] `BT/crypto/EncryptionAtRestSpec.kt`: 원본에 평문 미포함, body·memo에 같은 평문을 넣어도 cipher·iv 상이, `dek_wrapped`가 `vault:v` 형식, 평문 DEK 미저장, 제약(memo cipher/iv 동시 null) 확인, **스키마에 검색용 해시 컬럼이 없음**(`information_schema` 조회, FR-015) (B) (SC-001, SC-003)
- [ ] T039 [P] [US1] `BT/crypto/DekSharingSpec.kt`: 한 레코드의 body·memo가 같은 DEK를 공유(한 번의 `datakey` 호출로 저장됨: `vault.calls{datakey}` 증가량 1) (B) (FR-B01, B02)

### Implementation for User Story 1

- [ ] T040 [P] [US1] `AM/post/Post.kt`: UUID id(앱 발급, **`Persistable<UUID>` 구현으로 isNew 플래그를 관리해 save() 시 불필요한 SELECT(merge) 방지**), title(varchar 200), body(text, 암호문), memo(text null), createdAt(timestamptz), 인덱스 `(created_at DESC, id DESC)` (A)
- [ ] T041 [P] [US1] `BM/post/Post.kt`: UUID id(**`Persistable<UUID>` 구현**), title, body_cipher/body_iv, memo_cipher/memo_iv(null), dek_wrapped, enc_alg, dek_rotated_at, createdAt, 인덱스 (B) (depends on T034)
- [ ] T042 [P] [US1] `AM/post/PostRepository.kt`, `AM/post/dto/PostDtos.kt`(`PostCreateRequest`/`PostResponse`, `@NotBlank`·`@Size`) (A)
- [ ] T043 [P] [US1] `BM/post/PostRepository.kt`, `BM/post/dto/PostDtos.kt` (B)
- [ ] T044 [US1] `AM/post/PostService.kt` `create()`: UUID 발급 → 컬럼 암호화(T014) → 저장, Vault 오류 시 행 미생성(암호화는 INSERT 이전), 로그는 id만 (A) (depends on T014, T040, T042)
- [ ] T045 [US1] `BM/post/PostService.kt` `create()`: UUID 발급 → `EnvelopeCodec` 암호화(T027) → 저장, memo null 처리, Vault 오류 시 행 미생성, 로그는 id만 (B) (depends on T027, T041, T043)
- [ ] T046 [US1] `AM/post/PostController.kt` POST /api/posts → 201 + Location (A) (depends on T044)
- [ ] T047 [US1] `BM/post/PostController.kt` POST /api/posts → 201 + Location (B) (depends on T045)
- [ ] T048 [P] [US1] `AM/admin/CiphertextController.kt`: `GET /api/admin/posts/{id}/ciphertext` (JdbcTemplate, 컬럼별 암호문·keyVersion, 404) (A) (FR-010)
- [ ] T049 [P] [US1] `BM/admin/RecordCryptoController.kt`: `GET /api/admin/posts/{id}/crypto` (JdbcTemplate, cipher/iv hex, dekWrapped, kekVersion, encAlg, dekRotatedAt, 404) (B) (FR-010)

**Checkpoint**: 두 앱 모두 US1 독립 동작·검증 (MVP: A 트랙 먼저 완료 권장)

---

## Phase 4: User Story 2 - 게시글 단건 조회 (Priority: P1)

**Goal**: 식별자로 조회하면 본문·메모가 자동 복호화되어 원문으로 반환된다.

**Independent Test**: 저장 후 반환된 UUID로 조회한 본문·메모가 입력 원문과 일치.

### Tests for User Story 2

- [ ] T050 [P] [US2] `AT/post/PostGetApiSpec.kt`: 한글·이모지·개행·수만 자 본문 왕복 일치, memo 있음/없음, 없는 id 404, UUID 형식 오류 400 (A) (SC-002)
- [ ] T051 [P] [US2] `BT/post/PostGetApiSpec.kt`: T050과 동일 시나리오 (B)

### Implementation for User Story 2

- [ ] T052 [US2] `AM/post/PostService.kt`에 `get(id)`(복호화) 추가, `AM/post/PostController.kt`에 GET /api/posts/{id} 추가 (A) (depends on T046)
- [ ] T053 [US2] `BM/post/PostService.kt`에 `get(id)`(unwrap 후 복호화, 평문 DEK zeroize) 추가, `BM/post/PostController.kt`에 GET /api/posts/{id} 추가 (B) (depends on T047)

**Checkpoint**: US1 + US2 동작

---

## Phase 5: User Story 3 - 게시글 목록 조회 (Priority: P2)

**Goal**: 페이지 단위·최신순 목록에서 각 본문·메모가 복호화되어 보인다. 단건/배치 모드 모두 지원한다.

**Independent Test**: 여러 건 저장 후 목록의 모든 본문·메모가 원문과 일치, 정렬·페이징 확인.

### Tests for User Story 3

- [ ] T054 [P] [US3] `AT/post/PostListApiSpec.kt`: 최신순, page/size 범위, 빈 목록 200 + `content=[]`, size>100·음수 page 400, 단건 모드와 배치 모드 결과 동일 (A)
- [ ] T055 [P] [US3] `BT/post/PostListApiSpec.kt`: T054와 동일 시나리오 (B)

### Implementation for User Story 3

- [ ] T056 [P] [US3] `AM/post/dto/PostDtos.kt`에 `PostPageResponse` 추가 (A)
- [ ] T057 [P] [US3] `BM/post/dto/PostDtos.kt`에 `PostPageResponse` 추가 (B)
- [ ] T058 [US3] `AM/post/PostService.kt` `list(page,size)`: `createdAt DESC, id DESC`, size 상한 100, 배치 모드면 페이지 전체 (id,column)을 Transit 배치 decrypt 1회로 처리, 단건 모드면 건별 호출 (A) (depends on T052, T056)
- [ ] T059 [US3] `BM/post/PostService.kt` `list(page,size)`: 정렬·상한 동일, 단건 모드면 레코드별 unwrap(N회), 배치 모드면 wrapped DEK 배치 decrypt 1회 (B) (depends on T053, T057)
- [ ] T060 [US3] `AM/post/PostController.kt`, `BM/post/PostController.kt`에 GET /api/posts 추가(`@Validated` 쿼리 파라미터) (A+B) (depends on T058, T059)

**Checkpoint**: US1~US3 동작

---

## Phase 6: User Story 4 - KEK(Vault 키) 교체 (Priority: P2)

**Goal**: 교체 후에도 기존 데이터가 조회되고 신규는 최신 버전이며, rewrap으로 전체를 최신 버전으로 옮긴다. Type B는 wrapped DEK만 rewrap하고 데이터 암호문·IV는 불변이다.

**Independent Test**: 저장 → rotate → 구데이터 조회 성공 → 신규는 최신 버전 → rewrap 후 전부 최신. Type B는 rewrap 전후 cipher·iv 동일.

### Tests for User Story 4

- [ ] T061 [P] [US4] `AT/admin/KeyRotationSpec.kt`: rotate 후 구데이터 조회, 신규 v2, **derived key(context 필수)에서 `rewrap`이 성공**하고 후 모든 컬럼 v2·본문 불변, 단건·배치 모드 모두 동일 결과, 재실행 시 `skipped` 집계 (A) (SC-006)
- [ ] T062 [P] [US4] `BT/admin/KekRotationSpec.kt`: rotate 후 구데이터 조회, 신규 dek_wrapped v2, `rewrap-deks` 후 모든 레코드 v2, **body/memo cipher·iv 바이트 동일**, 원문 불변 (B) (SC-006, SC-008)
- [ ] T063 [P] [US4] `AT/admin/RewrapPartialFailureSpec.kt`: 일부 행의 rewrap 실패 시 `failed` 집계, 해당 행 암호문 불변 (A) (FR-012)
- [ ] T064 [P] [US4] `BT/admin/KekRewrapPartialFailureSpec.kt`: 일부 레코드 rewrap 실패 시 `failed` 집계, 해당 레코드 dek_wrapped·데이터 불변 (B) (FR-012)
- [ ] T065 [P] [US4] `AT/admin/RotationConcurrencySpec.kt`: 스레드 N개가 저장·조회 반복하는 동안 rotate 실행, 오류 0건 (A) (Edge Case)
- [ ] T066 [P] [US4] `BT/admin/RotationConcurrencySpec.kt`: T065와 동일 시나리오 (B)

### Implementation for User Story 4

- [ ] T067 [P] [US4] `AM/admin/dto/AdminDtos.kt`: `KeyInfoResponse`, `RewrapResult`, `CiphertextView`(T048과 일치) (A)
- [ ] T068 [P] [US4] `BM/admin/dto/AdminDtos.kt`: `KeyInfoResponse`, `RewrapResult`, `DekRotationResult`, `RecordCryptoView`(T049와 일치) (B)
- [ ] T069 [US4] `AM/crypto/TransitCipher.kt`에 `rotate()`, `keyInfo()`(latest/min decryption version) 추가 (A) (depends on T012)
- [ ] T070 [US4] `BM/crypto/KekClient.kt`에 `rotate()`, `keyInfo()` 확인·보강 (B) (depends on T023)
- [ ] T071 [US4] `AM/admin/RewrapService.kt`: JdbcTemplate으로 id 오름차순 청크(100) 조회, 최신 미만 버전 컬럼만 `rewrap`(**컬럼 암호문마다 `{id}|{column}` context를 함께 전달, 배치 모드는 항목별 context**), `UPDATE ... WHERE id=? AND 컬럼=?` 낙관적 갱신, 건별 try/catch로 rewrapped/skipped/failed 집계 (A) (depends on T067, T069)
- [ ] T072 [US4] `BM/admin/KekRewrapService.kt`: 청크 조회, `dek_wrapped`가 최신 KEK 미만인 레코드만 `rewrap`, `UPDATE ... SET dek_wrapped=? WHERE id=? AND dek_wrapped=?`(**cipher·iv 컬럼은 건드리지 않음**), 집계 (B) (depends on T068, T070)
- [ ] T073 [US4] `AM/admin/KeyAdminController.kt`: GET /api/admin/keys/post-data, POST …/rotate, POST /api/admin/posts/rewrap (A) (depends on T071)
- [ ] T074 [US4] `BM/admin/KekAdminController.kt`: GET /api/admin/keks/post-kek, POST …/rotate, POST /api/admin/posts/rewrap-deks (B) (depends on T072)
- [ ] T075 [US4] 키 교체·rewrap 로깅 추가(건수·버전만 기록) (A+B) in `AM/admin/RewrapService.kt`, `BM/admin/KekRewrapService.kt`

**Checkpoint**: US1~US4 동작

---

## Phase 7: User Story 5 - DEK 교체 (Priority: P2) — Type B 전용

**Goal**: 레코드의 DEK를 새로 발급해 데이터를 재암호화한다. KEK 교체와 독립이며 레코드 단위 원자성을 보장한다.

**Independent Test**: DEK 교체 전후 원문 동일, cipher·iv·dek_wrapped 모두 변경, KEK 교체 없이 동작.

### Tests for User Story 5

- [ ] T076 [P] [US5] `BT/admin/DekRotationSpec.kt`: 단건 교체 후 body/memo cipher·iv·dek_wrapped 변경, 원문 동일, body·memo가 새 DEK를 공유, KEK rotate 없이 수행 가능, KEK 교체 후에도 수행 가능, `dek_rotated_at` 갱신 (B) (SC-008)
- [ ] T077 [P] [US5] `BT/admin/DekRotationAtomicitySpec.kt`: 중간 단계(재암호화 후 UPDATE 직전) 실패를 주입해도 이전 상태 그대로 조회, 낙관적 조건 불일치 시 갱신 안 됨 (B) (FR-B09)
- [ ] T078 [P] [US5] `BT/admin/DekBulkRotationSpec.kt`: 일괄 교체 집계(rotated/skipped/failed), 일부 실패 후 **같은 cutoff로 재실행 시 남은 레코드만 처리**, 진행 중 중복 호출 `409` (B) (FR-B09)

### Implementation for User Story 5

- [ ] T079 [US5] `BM/admin/DekRotationService.kt`: 레코드 단위 트랜잭션(unwrap → 복호화 → 새 `datakey` → 새 IV로 재암호화 → cipher·iv·dek_wrapped·`dek_rotated_at` 일괄 UPDATE, `WHERE id=? AND dek_wrapped=?`), 평문 DEK zeroize, 일괄은 청크(100)·`dek_rotated_at < cutoff`만 처리, `AtomicBoolean`으로 단일 실행(중복 시 `DekRotationInProgressException`) (B) (depends on T027, T068)
- [ ] T080 [US5] `BM/admin/DekAdminController.kt`: POST /api/admin/posts/{id}/rotate-dek(204), POST /api/admin/posts/rotate-deks(`?cutoff=` 선택, 기본=요청 시작 시각) (B) (depends on T079)
- [ ] T081 [US5] DEK 교체 로깅(id·건수만, DEK·평문 미기록) in `BM/admin/DekRotationService.kt` (B)

**Checkpoint**: Type B의 KEK 교체/DEK 교체 분리가 테스트로 증명됨

---

## Phase 8: User Story 6 - Vault 장애·키 폐기·변조 시 안전한 실패 (Priority: P2)

**Goal**: Vault 장애, 키 버전 폐기, 암호문 변조·바꿔치기에서 평문 대체 저장이나 깨진 값 반환 없이 명확한 오류로 실패한다.

**Independent Test**: Vault `pause` 시 저장·조회 503이며 행이 생기지 않고 `unpause` 후 복구. 변조·swap 레코드 조회는 500.

### Tests for User Story 6

- [ ] T082 [P] [US6] `AT/crypto/VaultFailureSpec.kt`: Vault `pause` 후 저장 503 + 행 미생성, 조회 503, `unpause` 후 복구 (A) (FR-007, SC-007)
- [ ] T083 [P] [US6] `BT/crypto/VaultFailureSpec.kt`: T082와 동일 (B)
- [ ] T084 [P] [US6] `AT/crypto/TamperedCiphertextSpec.kt`: 원본 body 변조·형식 깨짐 → 조회 500 ProblemDetail, 응답에 깨진 값·암호문 미포함 (A)
- [ ] T085 [P] [US6] `BT/crypto/TamperedCiphertextSpec.kt`: body_cipher·body_iv·dek_wrapped 각각 변조 → 조회 500, 깨진 값 미반환 (B)
- [ ] T086 [P] [US6] `AT/crypto/SwapAttackSpec.kt`: 다른 레코드의 body 암호문을 복사해 넣으면 조회 실패(context 불일치), 같은 레코드 body↔memo 교환도 실패 (A) (SC-009)
- [ ] T087 [P] [US6] `BT/crypto/SwapAttackSpec.kt`: 다른 레코드의 cipher·iv 복사, 같은 레코드 body↔memo 교환 모두 AAD 불일치로 실패 (B) (SC-009)
- [ ] T088 [P] [US6] `AT/crypto/RevokedKeyVersionSpec.kt`: 테스트 헬퍼로 `min_decryption_version` 상향 후 구버전 행 조회 → 500, 깨진 값 미반환, 신규 버전 행은 정상 (A)
- [ ] T089 [P] [US6] `BT/crypto/RevokedKeyVersionSpec.kt`: KEK `min_decryption_version` 상향 후 구버전 `dek_wrapped` 레코드 조회 → 500, rewrap-deks 선행한 레코드는 정상 (B)
- [ ] T090 [P] [US6] `BT/crypto/UnknownEncAlgSpec.kt`: `enc_alg`를 미지원 값으로 바꾼 레코드 조회 → 500 (B) (FR-B11)

### Implementation for User Story 6

- [ ] T091 [US6] 오류 매핑 보강·검증: 연결·인증 오류→503, 복호화 거부·태그 불일치·`enc_alg` 불일치→500, cause 체인 탐색, 메시지에 평문·암호문·DEK 미포함 in `AM/common/ApiExceptionHandler.kt`, `BM/common/ApiExceptionHandler.kt` (A+B) (depends on T015, T028)
- [ ] T092 [US6] 저장 경로 순서 **검증**: T082·T083 테스트가 "Vault 실패 시 INSERT 없음"을 확인하는지 점검하고, 실패하면 `AM/post/PostService.kt`, `BM/post/PostService.kt`의 순서(암호화 → INSERT)를 수정 (A+B)

**Checkpoint**: 모든 보안·장애 시나리오가 두 앱에서 검증됨

---

## Phase 9: User Story 7 - 아키텍처 비교 측정 (Priority: P3)

**Goal**: 동일 부하에서 두 앱의 Vault 호출 수와 응답 시간을 단건/배치 모드 모두 비교한다.

**Independent Test**: `compare.sh`를 실행하면 두 앱의 호출 수·지연이 모드별로 출력된다.

### Tests for User Story 7

- [ ] T093 [P] [US7] `AT/crypto/VaultCallCountSpec.kt`: 목록 N건 조회 시 단건 모드 `decrypt` 호출 N×2, 배치 모드 1 (A) (SC-010)
- [ ] T094 [P] [US7] `BT/crypto/VaultCallCountSpec.kt`: 단건 모드 `decrypt` N, 배치 모드 1, 저장 시 `datakey` 레코드당 1 (B) (SC-010)

### Implementation for User Story 7

- [ ] T095 [US7] `DE/compare.sh [N] [--label NAME]`: 두 앱 헬스 확인 → N건(기본 50) 저장 → `/actuator/metrics/vault.calls` 전후 차이 계산 → 목록 조회 소요 시간 측정 → 앱별 요약 표 출력(`--label`로 모드 구분). **스크립트는 현재 기동된 모드만 측정하며 모드 전환은 사용자가 `VAULT_BATCH_ENABLED`로 앱을 재기동한 뒤 다시 실행**(앱 재기동은 범위 밖). N=100 실행 시 목록 응답 시간을 함께 출력해 SC-005(1초 이내) 확인 (depends on T060)
- [ ] T096 [US7] 측정 결과를 `DE/README.md` 비교 절에 "실측 예시" 표로 추가(실행 환경 명시, 수치는 참고용) (depends on T095)

**Checkpoint**: 비교 문서가 수치로 뒷받침됨

---

## Phase 10: Polish & Cross-Cutting Concerns

- [ ] T097 [P] `DE/README.md`, `DE/encrypt-transit/README.md`, `DE/encrypt-envelope/README.md`를 구현 결과(엔드포인트, 환경 변수, 파라미터)와 대조해 불일치 수정
- [ ] T098 [P] `DE/docs/crypto-concepts.md`와 구현(AAD 구성, 알고리즘명, IV 길이)의 일치 확인
- [ ] T099 [P] `specs/20261208-column-encrypt-demo/contracts/*.yaml`을 실제 응답과 대조해 동기화(두 파일의 공통 스키마 변경은 함께 반영)
- [ ] T100 [P] `specs/20261208-column-encrypt-demo/checklists/requirements.md`를 개편된 spec 기준으로 재검증
- [ ] T101 로깅·보안 점검: `rg`로 두 모듈에서 평문 본문·DEK·암호문이 로그/예외 메시지에 출력되지 않는지 확인, LoggerFactory 직접 사용 금지(kotlin-logging) 확인
- [ ] T102 Kotlin 관례 점검(불필요 세미콜론·보일러플레이트 제거, `Dek.toString` 마스킹)
- [ ] T103 `cd database-encrypt/encrypt-transit && ./gradlew test` 전체 통과 확인
- [ ] T104 `cd database-encrypt/encrypt-envelope && ./gradlew test` 전체 통과 확인
- [ ] T105 `specs/20261208-column-encrypt-demo/quickstart.md` 시나리오 3-1~3-6 수동 실행 검증, 필요 시 문서 수정 (SC-004: 문서만으로 10분 내 실행 가능)

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: 즉시 시작. T007은 T002 이후.
- **Foundational (Phase 2)**: Setup 완료 후. **A 트랙(T008~T018)과 B 트랙(T019~T034)은 서로 독립 → 병렬 가능.**
- **User Stories (Phase 3+)**: Foundational 완료 후.
  - US1 → US2 → US3: 같은 `PostService`/`PostController` 파일을 확장하므로 모듈 내에서는 순차. A와 B는 병렬.
  - US4(A·B), US5(B), US6, US7은 US1 완료 후 시작 가능 (US3 의존은 US7만)
- **Polish (Phase 10)**: 원하는 스토리 완료 후

### User Story Dependencies

- **US1**: Foundational 이후, 의존 없음
- **US2, US3**: US1의 엔티티·서비스·컨트롤러 확장
- **US4**: US1 저장 API 필요(테스트 데이터), 구현 파일은 `admin/` 패키지
- **US5**: US1 + US4의 DTO(T068) 필요, Type B만
- **US6**: US1(저장 경로), Foundational의 예외 핸들러·Vault 헬퍼 필요
- **US7**: US3(목록 조회)·US4 불필요, 카운터(T009, T020) 필요

### Within Each User Story

- 테스트 작성 → 실패 확인 → 구현
- 엔티티/DTO → 서비스 → 컨트롤러 → 로깅
- 같은 파일 수정 작업은 [P] 불가

### Parallel Opportunities

- Setup: T002~T006
- Foundational: A 트랙 전체와 B 트랙 전체가 서로 병렬, 각 트랙 내 [P] 작업도 병렬
- 각 스토리의 `A` 테스트와 `B` 테스트는 서로 병렬
- US4(A), US4(B), US5(B), US6는 US1 완료 후 병렬 가능 (서로 다른 파일)

---

## Parallel Example: Foundational

```bash
# A 트랙과 B 트랙을 서로 다른 개발자/에이전트가 동시에:
Track A: T008 → T011 → T012 → T013 → T014  (+ T009, T010, T015, T016, T017, T018 병렬)
Track B: T019 → T022 → T023 → T024 → T027  (+ T020, T021, T025, T026, T028~T033 병렬)
```

## Parallel Example: User Story 1 (테스트)

```bash
Task: "PostCreateApiSpec in AT/post/PostCreateApiSpec.kt"
Task: "PostCreateApiSpec in BT/post/PostCreateApiSpec.kt"
Task: "EncryptionAtRestSpec in AT/crypto/EncryptionAtRestSpec.kt"
Task: "EncryptionAtRestSpec in BT/crypto/EncryptionAtRestSpec.kt"
Task: "DekSharingSpec in BT/crypto/DekSharingSpec.kt"
```

---

## Implementation Strategy

### MVP First

1. Phase 1 Setup, Phase 2 Foundational **Type A 트랙(T008~T018)**
2. Phase 3 US1 **A 작업**(T035, T037, T040, T042, T044, T046, T048)
3. **STOP and VALIDATE**: DB 원본이 `vault:v1:` 암호문인지 확인 (SC-001/003)
4. 같은 순서로 Type B 트랙(Foundational B → US1 B) 진행해 두 앱의 저장 경로를 완성

### Incremental Delivery

1. Setup + Foundational (A, B) → 암호화 기반 완성
2. US1 → US2 → US3 → 두 앱의 기본 CRUD 완성
3. US4 (KEK 교체) → US5 (DEK 교체, B) → 키 교체 시나리오와 "분리" 증명
4. US6 → 보안·장애 시나리오 증명
5. US7 → 비교 측정으로 문서 근거 확보
6. Polish → 문서·로그·전체 테스트 검증

---

## Notes

- 두 모듈은 코드를 공유하지 않는다(의도적 중복). DTO·핸들러 변경 시 반대편 모듈과 동기화 여부를 확인한다.
- 평문 본문·DEK·암호문은 로그와 오류 메시지에 남기지 않는다.
- Vault 장애 테스트는 `docker pause`/`unpause`(또는 Testcontainers pause) — dev 모드 Vault 재시작 시 키가 사라지므로 stop/restart 금지.
- 로깅은 kotlin-logging, 테스트는 Kotest(`DescribeSpec`/`BehaviorSpec`).
- 각 작업 또는 논리적 그룹 단위로 커밋.
