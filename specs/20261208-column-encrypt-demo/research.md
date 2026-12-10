# Research: 컬럼 암호화 아키텍처 비교

## R1. 비교 대상: EaaS(Transit 직접) vs 봉투 암호화

- **Decision**: Type A = Vault Transit 직접 암호화, Type B = 레코드별 DEK 봉투 암호화(KEK=Transit 키). 두 앱을 별도 모듈로 구현.
- **Rationale**: 둘 다 Vault Transit을 쓰는 정석 패턴이며 "데이터 암호화를 누가 하는가"가 명확히 갈린다. 학습 가치와 비교 가치가 높다.
- **Alternatives**: (a) 로컬 AES + Vault KV 키 저장 — 키가 앱 메모리에 상주하고 키 계층이 없어 비교 가치가 낮음. (b) pgcrypto — 키가 DB에 노출. (c) 단일 앱 내 전략 인터페이스 — 스키마·키 구성이 달라 코드가 복잡해지고 독립 실행이 어려움.

## R2. 사용자 제안 외 보강 사항(채택)

| # | 제안 | 내용 | 근거 |
|---|------|------|------|
| 1 | 레코드 id를 앱 발급 UUID로 | 저장 전 id 확정 | AAD/context 결합의 전제(auto-increment id는 INSERT 후에만 확정) |
| 2 | 암호문↔레코드 결합 | Type A: Transit `context`(derived key), Type B: GCM AAD(`postId|column|algId`) | 다른 행·컬럼 암호문 복사(swap) 공격 방지, 사용자 요건에 없던 무결성 보강 |
| 3 | DEK를 Vault `datakey`로 발급 | `transit/datakey/plaintext/{kek}` | 난수 생성 위임, 평문·wrapped를 한 번에 획득(호출 1회) |
| 4 | 알고리즘 식별 컬럼 `enc_alg` | `A256GCM-v1` | 암호 알고리즘 변경(crypto agility) 대비 |
| 5 | 암호화 컬럼 2개(body, memo, memo는 선택) | DEK 공유(Type B), 호출 수 차이(Type A)를 실제로 시연, null 처리 | 요건 "동일 레코드 여러 컬럼 DEK 공유"를 검증 가능하게 함 |
| 6 | 호출 수 계측 + 비교 스크립트 | Micrometer `vault.calls`, `compare.sh` | README의 비교를 수치로 뒷받침 |
| 7 | 단건/배치 모드 토글 | `vault.batch-enabled` | 호출 수 비교의 공정성 확보 |
| 8 | 평문 DEK zeroize | `Dek` 래퍼(`use{}` 후 `fill(0)`) | 메모리 체류 시간 최소화 (JVM 한계는 README에 명시) |

**채택하지 않은 제안**: (a) 최소 권한 Vault 토큰 + 정책(데모는 dev 루트 토큰, README에서 운영 권고로 대체), (b) DEK 캐시(레코드당 1 DEK라 이득 작음), (c) 검색용 블라인드 인덱스(사용자 요건상 금지), (d) 읽기 시 lazy rewrap(범위 확대).

## R3. 두 DB 분리 방식

- **Decision**: 하나의 PostgreSQL 인스턴스에 `encrypt_transit`, `encrypt_envelope` 데이터베이스 2개. `docker/postgresql/initdb/01-encrypt-databases.sql`로 최초 기동 시 생성.
- **Rationale**: 스키마가 다르고(Type B는 bytea, wrapped DEK 컬럼) `posts` 테이블명이 같아 충돌하므로 논리 DB 분리. 서버 2개는 로컬 리소스 낭비.
- **Caveat**: initdb 스크립트는 **빈 볼륨 최초 기동에서만** 실행된다. 기존 `postgres-data` 볼륨이 있으면 README의 `createdb` 수동 절차를 따른다.
- **Alternatives**: 스키마 분리(같은 DB) → "다른 DB" 요구와 거리가 멀다. 서버 분리 → 과함.

## R4. Type A 상세

- **엔진/키**: Transit `post-data`, `aes256-gcm96`, `derived=true`(context 필요), `exportable=false`.
- **context**: 레코드 UUID(바이트). 같은 id·컬럼이어야 복호화 가능. 컬럼 구분은 context에 `postId|column`을 쓰면 컬럼 간 swap도 방지된다. 채택: `context = base64("{postId}|{column}")`.
- **적용 지점**: context에 id가 필요하므로 컬럼 단위 `AttributeConverter` 대신 서비스 계층에서 `EncryptedColumnCodec`로 암·복호화한 값을 엔티티 문자열 컬럼에 담는다. 엔티티는 DB 값(암호문)만 보유하고 응답 변환 시 복호화.
- **배치**: `opsForTransit()`의 배치 encrypt/decrypt/rewrap(`batch_input`) 사용. `vault.batch-enabled=true`면 페이지 N건×2컬럼을 1회로, `false`(기본)면 건별 호출.
- **교체**: `rotate` 후 `RewrapService`가 `transit/rewrap`(배치 가능)을 모든 컬럼 암호문에 적용. **derived 키이므로 rewrap에도 컬럼별 context(`id|column`) 필수**(배치는 항목별 context). DB 값만 갱신, 평문 미노출. 최신 버전 판정은 `vault:vN:` 접두사.
- **한계**: 본문 평문 전체가 Vault로 전송(TLS 필요), Vault 처리량이 데이터 크기에 비례.

## R5. Type B 상세

- **KEK**: Transit `post-kek`(aes256-gcm96, derived=false), 별도 키 이름으로 Type A와 분리.
- **DEK 발급**: `POST transit/datakey/plaintext/post-kek` → `{plaintext, ciphertext}`. `ciphertext`가 wrapped DEK(`vault:vN:…`).
- **데이터 암호화**: AES-256-GCM, 컬럼별 IV 12바이트(`SecureRandom`), 태그 128비트(암호문 뒤에 붙음), AAD=`"{postId}|{column}|A256GCM-v1"`.
- **IV 안전성**: 키(DEK)가 레코드 단위이고 한 DEK로 암호화하는 메시지가 컬럼 수(2)에 불과하므로 랜덤 96비트 IV 충돌 위험은 사실상 0. IV는 컬럼마다 독립 생성.
- **저장 컬럼**: `body_cipher bytea, body_iv bytea, memo_cipher bytea null, memo_iv bytea null, dek_wrapped text, enc_alg varchar(20)`.
- **조회**: wrapped DEK `transit/decrypt` → 평문 DEK → 컬럼 복호화 → DEK zeroize. 복호화 실패(태그 불일치=변조/swap)는 `CipherFailureException`.
- **KEK 교체와 DEK 교체의 분리**:

| | KEK 교체(rewrap) | DEK 교체 |
|---|---|---|
| Vault 작업 | `rotate` + 레코드별 wrapped DEK `rewrap` | 레코드별 새 `datakey` 발급 |
| 데이터 암호문/IV | **불변** | **전부 변경** |
| wrapped DEK | 최신 KEK 버전으로 갱신 | 새 DEK의 wrapped로 교체 |
| 평문 노출 | 앱에 평문 DEK도 데이터도 안 올라옴 | 처리 중 평문 DEK·데이터가 메모리에 존재 |
| 선행 조건 | 없음 | 없음(KEK 버전과 무관) |

- **DEK 교체 원자성·재실행**: 레코드 단위 트랜잭션, `UPDATE ... WHERE id=? AND dek_wrapped=?`(낙관적), 성공 시 `dek_rotated_at=now()` 갱신. 실패 시 이전 값 유지. 일괄 교체는 청크(100)별로 `dek_rotated_at < :cutoff`인 레코드만 처리(`cutoff` 기본값=요청 시작 시각 → 전체 교체), 이미 `>= cutoff`인 건은 `skipped`. 부분 실패 후 **같은 `cutoff`를 지정해 재실행**하면 남은 레코드만 재처리(idempotent). 일괄 교체 진행 중 중복 호출은 단일 실행 잠금(`AtomicBoolean`)으로 `409`.
- **KEK 폐기**: `min_decryption_version` 상향 전 모든 wrapped DEK를 rewrap해야 한다(R7).

## R6. Vault 클라이언트

- **Decision**: `spring-vault-core`. `opsForTransit()`는 encrypt/decrypt/rewrap, `VaultTransitContext`(context), 배치 연산, rotate, 키 생성·조회에 사용한다. `datakey`와 `min_decryption_version` 설정(테스트 헬퍼)은 전용 메서드 여부가 불확실해 **`VaultTemplate.write` 저수준 호출**로 확정한다. 호출은 모두 `VaultCallCounter`를 거친다. 실제 지원 범위는 구현 첫 작업에서 의존성(3.1.3)으로 확인하고 다르면 이 항목을 수정한다.
- **인증**: 정적 토큰(`VAULT_TOKEN`, 기본 `demo-root-token`). 운영은 AppRole/K8s 권고(README).
- **버전**: 3.1.3 명시, 해석 실패 시 3.1.x 최신으로 조정.

## R7. 키 교체 시 기존 데이터의 운명

- rotate는 새 버전만 추가하며 기존 암호문은 바꾸지 않는다. 신규 암호화는 `latest_version`을 쓴다. rotate 직후 DB에는 구·신 버전이 혼재하며 모두 조회된다. 앱 재시작은 불필요하다.
- **Type A**: 기존 컬럼 암호문(`vault:v1:`)은 그대로 조회, 신규는 v2. 최신으로 옮기려면 모든 컬럼 암호문을 rewrap.
- **Type B**: 데이터 암호문은 영향 없음. wrapped DEK(`vault:v1:`)만 구버전. rewrap은 wrapped DEK(수십 바이트)만 처리.
- **구버전 폐기 순서**: (1) rotate (2) 전체 rewrap 후 구버전 0건 확인 (3) `min_decryption_version` 상향. 2 전에 3을 하면 해당 레코드는 복호화 불가(500). 되돌리려면 `min_decryption_version`을 다시 내려야 한다.
- **dev 모드 주의**: 컨테이너 재시작 시 모든 키가 소실되어 기존 암호문은 영구 복호화 불가. (Type B는 KEK가 사라지면 wrapped DEK를 풀 수 없어 데이터가 모두 소실.)
- **자동 전체 재암호화 비채택**: 대량 데이터에서 Vault 부하·부분 실패 복잡도 증가 → 명시적 API + 청크 + 집계.

## R8. 오류 매핑

| 상황 | 예외 | HTTP |
|------|------|------|
| 검증 실패 | `MethodArgumentNotValidException` | 400 |
| 게시글 없음 | `PostNotFoundException` | 404 |
| Vault 연결·인증 실패 | `CipherUnavailableException` | 503 |
| 복호화 실패(변조, swap, 폐기된 키 버전, GCM 태그 불일치) | `CipherFailureException` | 500 |

Type A는 JPA 콜백이 아닌 서비스 계층에서 호출하므로 예외 래핑이 단순하다.

## R9. API 설계

- 공통 API(양 앱 동일): `POST /api/posts`, `GET /api/posts/{id}`, `GET /api/posts?page&size`. 오류는 ProblemDetail. 목록 `size` 상한 100, 정렬 `createdAt DESC, id DESC`.
- 입력 제한: title 1~200, body 1~100,000, memo 0~10,000.
- 관리 API는 타입별로 다르다([contracts](./contracts/)). 데모용이며 인증 없음.
- 포트: Type A 8081, Type B 8082.

## R10. 호출 수 계측

- Micrometer `Counter("vault.calls", "operation", encrypt|decrypt|rewrap|datakey|rotate)`, `/actuator/metrics/vault.calls?tag=operation:decrypt`로 조회. 앱 외부(Prometheus 등) 없이 `curl`만으로 확인.
- `compare.sh`: 두 앱에 N건(기본 50) 저장 → 카운터 리셋(차이 계산) → 목록 조회 → 호출 수·소요 시간 출력. 단건/배치 모드는 `VAULT_BATCH_ENABLED` 환경 변수로 전환해 재기동 후 반복.

## R11. 테스트 전략

- 각 모듈 독립: Testcontainers PostgreSQL + Vault.
- 공통 시나리오: 암호문 저장 확인(SC-001), 왕복·특수문자(SC-002), 동일 평문 암호문 상이(SC-003), 레코드/컬럼 swap 거부(SC-009), Vault 장애(pause/unpause, 키 소실을 피하기 위해 stop 금지), 폐기된 키 버전, 변조.
- Type B 추가: DEK 공유(같은 레코드 두 컬럼이 같은 DEK로 복호화됨), 본문·메모 동일 평문의 암호문 상이, KEK rewrap 시 암호문·IV 불변(SC-008), DEK 교체 시 암호문·IV·wrapped DEK 변경과 원문 불변, 실패 시 원자성.
- Type A 추가: 배치/단건 호출 수 차이, rotate 후 rewrap.
