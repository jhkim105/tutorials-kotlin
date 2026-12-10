# encrypt-transit (Type A: Transit 직접 암호화)

본문·메모를 **Vault Transit 엔진이 직접 암·복호화**한다(Encryption as a Service). 앱은 키 자료를 전혀 보유하지 않는다.
비교 문서: [../README.md](../README.md) · 스펙: [specs/20261208-column-encrypt-demo](../../specs/20261208-column-encrypt-demo/)

- 포트 `8081`, DB `encrypt_transit`, Vault 키 `post-data`

## 아키텍처

```mermaid
sequenceDiagram
    participant C as Client
    participant App
    participant V as Vault Transit
    participant DB
    C->>App: POST /api/posts (title, body, memo)
    Note over App: id = UUID 발급
    App->>V: encrypt post-data (body, context=id|body)
    App->>V: encrypt post-data (memo, context=id|memo)
    V-->>App: vault:v1:… (컬럼별)
    App->>DB: INSERT (id, title, body=vault:v1:…, memo=vault:v1:…)
    C->>App: GET /api/posts/{id}
    App->>DB: SELECT
    App->>V: decrypt (body, memo)
    V-->>App: 평문
    App-->>C: 원문
```

### 핵심 설계

| 항목 | 내용 |
|---|---|
| 키 | Transit `post-data`: aes256-gcm96, `derived=true`, `exportable=false` |
| 저장 값 | `vault:v{버전}:{base64}` 문자열을 `text` 컬럼에 그대로 저장 |
| 레코드 결합 | Transit `context`에 `"{id}|{column}"`을 넣어 다른 행·컬럼으로 복사해도 복호화 불가 |
| UUID 선발급 | context에 id가 필요하므로 저장 전에 앱이 UUID 생성 |
| 적용 지점 | 컬럼 단위 `AttributeConverter`는 context 전달이 어려워 서비스 계층 `EncryptedColumnCodec` 사용 |
| 배치 | 목록·rewrap은 Transit `batch_input`으로 호출 수 절감 (`VAULT_BATCH_ENABLED`) |
| 동일 평문 | 호출마다 nonce가 달라 암호문이 매번 다름 |
| null memo | 암호화하지 않고 null 저장 |

### DB 모델 (`encrypt_transit.posts`)

| 컬럼 | 타입 | 설명 |
|---|---|---|
| id | uuid PK | 앱 발급 |
| title | varchar(200) | 평문 |
| body | text | Vault 암호문 |
| memo | text null | Vault 암호문 |
| created_at | timestamptz | |

### 키 교체

- `POST /api/admin/keys/post-data/rotate`: 새 버전 생성. 기존 암호문 불변, 조회는 그대로 가능, 신규 저장은 최신 버전.
- `POST /api/admin/posts/rewrap`: 모든 컬럼 암호문을 Transit `rewrap`으로 최신 버전으로 갱신(평문이 앱에 노출되지 않음). 데이터 크기에 비례해 Vault가 처리한다.
- 폐기 순서: rotate → rewrap으로 구버전 0건 확인 → `min_decryption_version` 상향. 순서를 어기면 남은 구버전 행은 복호화 불가(500).

### 장점·한계

- 장점: 구현 단순, 앱에 키 없음, 암호 구현 실수 위험 낮음, Vault 감사 로그가 데이터 접근 단위.
- 한계: 평문이 매번 Vault로 전송(TLS 필수), 대용량·다중 컬럼에서 Vault 부하·지연 증가, KEK/DEK 분리 불가.

### 장애 동작

Vault 불가 시 저장·조회 모두 `503`(fail-closed). 복호화 실패(변조, context 불일치, 폐기된 버전)는 `500`.

### dev 모드 주의

컨테이너 재시작 시 키가 사라져 기존 암호문은 복호화할 수 없다. 장애 테스트는 `docker pause`/`unpause`를 사용한다.

## 실행

```bash
VAULT_TOKEN=demo-root-token ./gradlew bootRun
./gradlew test   # Testcontainers(PostgreSQL, Vault), Docker 필요
```
