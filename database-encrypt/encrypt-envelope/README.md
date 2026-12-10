# encrypt-envelope (Type B: 봉투 암호화)

**레코드당 DEK 1개**를 만들어 앱이 AES-256-GCM으로 데이터를 암·복호화하고, DEK는 Vault Transit 키(**KEK**)로 보호해 DB에 함께 저장한다.
비교 문서: [../README.md](../README.md) · 스펙: [specs/20261208-column-encrypt-demo](../../specs/20261208-column-encrypt-demo/)

- 포트 `8082`, DB `encrypt_envelope`, Vault KEK `post-kek`

## 아키텍처

```mermaid
sequenceDiagram
    participant C as Client
    participant App
    participant V as Vault Transit (KEK)
    participant DB
    C->>App: POST /api/posts (title, body, memo)
    Note over App: id = UUID 발급
    App->>V: datakey/plaintext/post-kek
    V-->>App: 평문 DEK + wrapped DEK
    Note over App: body, memo를 같은 DEK로 AES-GCM 암호화<br/>(컬럼별 독립 IV, AAD=id|column|alg)<br/>평문 DEK zeroize
    App->>DB: INSERT cipher, iv, dek_wrapped, enc_alg
    C->>App: GET /api/posts/{id}
    App->>DB: SELECT
    App->>V: decrypt (dek_wrapped)
    V-->>App: 평문 DEK
    Note over App: 컬럼 복호화 후 DEK zeroize
    App-->>C: 원문
```

### 핵심 설계

| 항목 | 내용 |
|---|---|
| DEK | 레코드당 1개, Vault `datakey`로 발급(평문 + wrapped 동시 반환) |
| DEK 공유 | 같은 레코드의 body·memo는 같은 DEK 사용 |
| 데이터 암호화 | 앱에서 AES-256-GCM, 태그 128비트(암호문 뒤에 포함) |
| IV | 컬럼마다 독립 12바이트 `SecureRandom` |
| AAD | `{id}|{column}|{enc_alg}` — 다른 레코드·컬럼으로 옮겨 붙이면 복호화 실패 |
| 저장 항목 | 암호문, IV, wrapped DEK, 알고리즘 식별자. **평문 DEK·KEK는 저장 안 함** |
| 검색 | 검색용 해시 컬럼 없음 |
| DEK 캐시 | 없음(레코드당 1 DEK) |

### DB 모델 (`encrypt_envelope.posts`)

| 컬럼 | 타입 | 설명 |
|---|---|---|
| id | uuid PK | 앱 발급 |
| title | varchar(200) | 평문 |
| body_cipher / body_iv | bytea | 본문 암호문(+태그) / IV |
| memo_cipher / memo_iv | bytea null | 메모가 있을 때만 |
| dek_wrapped | text | `vault:vN:…` (KEK로 감싼 DEK) |
| enc_alg | varchar(20) | `A256GCM-v1` (지원 값만 허용) |
| dek_rotated_at | timestamptz | 마지막 DEK 발급 시각 (일괄 교체의 cutoff 비교) |
| created_at | timestamptz | |

### KEK 교체와 DEK 교체 (분리)

| | KEK 교체 | DEK 교체 |
|---|---|---|
| API | `POST /api/admin/keks/post-kek/rotate` → `POST /api/admin/posts/rewrap-deks` | `POST /api/admin/posts/{id}/rotate-dek`, `POST /api/admin/posts/rotate-deks` |
| 하는 일 | 새 KEK 버전 생성, wrapped DEK를 최신 버전으로 rewrap | 레코드의 새 DEK 발급, 데이터 재암호화 |
| 데이터 암호문/IV | **불변** | **전부 변경** |
| 선행 조건 | 없음 | 없음(KEK 교체와 독립) |
| 비용 | wrapped DEK(수십 바이트)만 Vault 처리 | 레코드 데이터 크기만큼 앱에서 처리 |
| 평문 노출 | 앱에 평문이 올라오지 않음 | 처리 중 메모리에 평문 존재 |

- DEK 교체는 **레코드 단위 트랜잭션**이며 `UPDATE ... WHERE id=? AND dek_wrapped=?`로 동시성을 보호한다. 실패 시 이전 상태 유지. 일괄 교체(`rotate-deks`)는 `?cutoff=` 시각 이후에 이미 교체된 레코드를 건너뛰므로(기본값 = 요청 시작 시각 = 전체 교체) 부분 실패 후 **같은 cutoff로 재실행**하면 남은 레코드만 처리한다. 진행 중 중복 호출은 `409`. 성공/실패/건너뜀 집계를 보고한다.
- KEK 폐기 순서: rotate → rewrap-deks 후 구버전 0건 확인 → `min_decryption_version` 상향. 순서를 어기면 해당 레코드는 복호화할 수 없다(500).

### 장점·한계

- 장점: Vault 호출이 레코드당 DEK 처리뿐이라 부하·지연이 작음, 대용량·다중 컬럼에 유리, KEK 교체 비용이 작음, KEK/DEK 분리, 표준 봉투 패턴.
- 한계: 앱이 암호 구현을 책임짐(IV, AAD, 태그), 평문 DEK가 일시적으로 앱 메모리에 존재(JVM은 zeroize 완전 보장 불가), 구현 복잡.

### 장애 동작

Vault 불가 시 저장·조회 모두 `503`(fail-closed). GCM 태그 불일치(변조, swap)·폐기된 KEK 버전은 `500`.

### dev 모드 주의

KEK가 사라지면 wrapped DEK를 풀 수 없어 **모든 데이터가 복호화 불가**가 된다. 컨테이너 재시작 금지, 장애 테스트는 `docker pause`/`unpause`.

## 실행

```bash
VAULT_TOKEN=demo-root-token ./gradlew bootRun
./gradlew test   # Testcontainers(PostgreSQL, Vault), Docker 필요
```
