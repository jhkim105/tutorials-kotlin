# Data Model: 컬럼 암호화 아키텍처 비교

두 앱은 서로 다른 DB를 사용한다. 두 모델의 도메인 의미(Post)는 동일하다.

## 공통 규칙

- `id`는 **앱이 발급하는 UUID**(저장 전 확정, 암호문 결합에 사용).
- 암호화 컬럼: `body`(필수), `memo`(선택). 타이틀은 평문.
- 검색용 해시 컬럼 없음. 암호화 컬럼 인덱스 없음.
- 목록 정렬 `created_at DESC, id DESC`.

| 필드 | 제약 |
|------|------|
| title | 공백 불가, 1~200자 |
| body | 공백 불가, 1~100,000자 |
| memo | 선택, 0~10,000자 (생략 시 null) |

---

## Type A: `encrypt_transit.posts`

| 컬럼 | 타입 | 제약 | 설명 |
|------|------|------|------|
| id | `uuid` | PK | 앱 발급 UUID |
| title | `varchar(200)` | NOT NULL | 평문 |
| body | `text` | NOT NULL | Vault 암호문 `vault:vN:<base64>` |
| memo | `text` | NULL | Vault 암호문 또는 null |
| created_at | `timestamptz` | NOT NULL | 생성 시각 |

- 인덱스: `(created_at DESC, id DESC)`
- 암호화 컨텍스트: `body` → `"{id}|body"`, `memo` → `"{id}|memo"` (Transit `context`, 키는 `derived=true`)
- 키 버전: 각 컬럼 암호문 접두사 `vault:vN:`에서 파싱. 컬럼마다 버전이 다를 수 있다(rewrap 도중).

### Vault 리소스

| 항목 | 값 |
|------|----|
| Transit 키 | `post-data` (aes256-gcm96, derived=true, exportable=false) |

---

## Type B: `encrypt_envelope.posts`

| 컬럼 | 타입 | 제약 | 설명 |
|------|------|------|------|
| id | `uuid` | PK | 앱 발급 UUID |
| title | `varchar(200)` | NOT NULL | 평문 |
| body_cipher | `bytea` | NOT NULL | AES-256-GCM 암호문 + 태그(16B) |
| body_iv | `bytea` | NOT NULL | 12바이트 IV (컬럼 독립) |
| memo_cipher | `bytea` | NULL | memo가 있을 때만 |
| memo_iv | `bytea` | NULL | memo가 있을 때만 (body_iv와 다름) |
| dek_wrapped | `text` | NOT NULL | Vault KEK로 암호화한 DEK `vault:vN:<base64>` (레코드당 1개) |
| enc_alg | `varchar(20)` | NOT NULL | `A256GCM-v1` (알고리즘 식별, 지원하는 값만 허용, 그 외는 복호화 거부) |
| dek_rotated_at | `timestamptz` | NOT NULL | 마지막 DEK 발급 시각(저장 시 `created_at`과 동일). 일괄 DEK 교체의 `cutoff` 비교와 재실행에 사용 |
| created_at | `timestamptz` | NOT NULL | 생성 시각 |

- 제약: `(memo_cipher IS NULL) = (memo_iv IS NULL)` CHECK.
- 인덱스: `(created_at DESC, id DESC)`
- **저장하지 않는 것**: 평문 DEK, KEK, 평문 데이터.
- AAD: `"{id}|{column}|{enc_alg}"` (column ∈ {`body`, `memo`}).
- KEK 버전: `dek_wrapped` 접두사에서 파싱.

### Vault 리소스

| 항목 | 값 |
|------|----|
| Transit 키(KEK) | `post-kek` (aes256-gcm96, derived=false, exportable=false) |
| DEK 발급 | `transit/datakey/plaintext/post-kek` |

### 암호화 흐름 (저장)

```mermaid
sequenceDiagram
    participant App
    participant V as Vault Transit
    participant DB
    App->>V: datakey/plaintext/post-kek
    V-->>App: 평문 DEK + wrapped DEK
    Note over App: IV_body, IV_memo 생성<br/>AES-GCM(DEK, IV, AAD)로 body, memo 암호화
    Note over App: 평문 DEK zeroize
    App->>DB: INSERT cipher, iv, dek_wrapped, enc_alg
```

### 상태 전이

```mermaid
stateDiagram-v2
    [*] --> S0: 저장 (DEK1, KEK v1)
    S0 --> S1: KEK rotate + rewrap (wrapped DEK만 v2, 데이터 불변)
    S1 --> S2: DEK 교체 (DEK2, 새 IV, 새 암호문, 최신 KEK)
    S0 --> S3: DEK 교체 (KEK v1 유지, 데이터 재암호화)
```

---

## DTO (공통 형태)

- `PostCreateRequest(title, body, memo?)`
- `PostResponse(id, title, body, memo?, createdAt)`
- `PostPageResponse(content[], page, size, totalElements, totalPages)`
- `RewrapResult(total, rewrapped, skipped, failed, latestVersion)`
- `KeyInfoResponse(name, latestVersion, minDecryptionVersion)`
- Type A: `CiphertextView(id, columns{body{ciphertext,keyVersion}, memo?{...}})`
- `RecordCryptoView(id, bodyCipherHex, bodyIvHex, memoCipherHex?, memoIvHex?, dekWrapped, kekVersion, encAlg, dekRotatedAt)`, `DekRotationResult(total, rotated, skipped, failed, cutoff)`
