# 암호화 기술·용어 설명

`database-encrypt` 데모([Type A](../encrypt-transit/README.md), [Type B](../encrypt-envelope/README.md))에서 쓰는 개념을 정리한 문서다.

## 1. 기본 개념

| 용어 | 설명 |
|---|---|
| **평문 / 암호문** | 암호화 전 원본(plaintext) / 암호화 결과(ciphertext). DB에는 암호문만 저장한다. |
| **대칭키 암호** | 암호화와 복호화에 **같은 키**를 쓰는 방식. 빠르고 대용량 데이터에 적합. 이 데모의 데이터 암호화는 모두 AES다. |
| **AES-256** | 대표적인 대칭키 블록 암호. 256은 키 길이(비트)다. 블록 암호 자체는 "어떤 모드로 쓰느냐"가 안전성을 좌우한다. |
| **CSPRNG** | 암호용 난수 생성기(Java의 `SecureRandom`). 키·IV는 반드시 이런 난수로 만든다. |
| **fail-closed** | 오류·장애 시 "허용"이 아니라 "차단"으로 동작하는 원칙. 이 데모는 Vault가 안 되면 평문 저장 대신 실패한다. |

## 2. AES-GCM

**GCM(Galois/Counter Mode)** 은 AES를 쓰는 운영 모드이며 **AEAD**(Authenticated Encryption with Associated Data, 인증된 암호화)를 제공한다. 한 번에 두 가지를 보장한다.

1. **기밀성**: 암호문만으로는 내용을 알 수 없다.
2. **무결성·인증**: 암호문이 한 비트라도 바뀌면 복호화 시 **검증에 실패**하고 에러가 난다(깨진 평문이 나오지 않는다).

> 단순 AES-CBC 등은 기밀성만 제공해 변조를 탐지하지 못한다. 그래서 요즘은 AEAD(GCM, ChaCha20-Poly1305)를 쓴다.

### GCM에 들어가는 값

| 값 | 역할 | 이 데모 |
|---|---|---|
| **키(Key)** | 암·복호화 키 | Type B: 레코드별 DEK(32바이트) |
| **IV / Nonce** | 암호화마다 달라야 하는 초기값 | 컬럼마다 독립 12바이트 난수 |
| **인증 태그(Tag)** | 무결성 검증값 | 128비트, 암호문 뒤에 붙여 저장 |
| **AAD** | 암호화되진 않지만 **태그 계산에 포함**되는 부가 데이터 | `{id}|{column}|{enc_alg}` |

### IV(Nonce)

- **같은 키로 같은 IV를 두 번 쓰면 안 된다.** 재사용하면 두 암호문의 XOR로 평문 정보가 새고 인증 키까지 노출될 수 있다(치명적).
- 보통 96비트 난수 IV를 쓰는데 **같은 키로 암호화하는 횟수가 아주 많으면(수십억 건)** 우연한 충돌 가능성이 생긴다.
- 이 데모의 Type B는 키(DEK)가 **레코드 단위**이고 한 DEK로 컬럼 2개만 암호화하므로 충돌 위험이 사실상 없다. 이것이 레코드별 DEK의 부수 이점이다.
- IV는 비밀이 아니다. 암호문과 함께 DB에 저장한다.

### AAD (Associated Authenticated Data)

**AAD는 "암호화하지 않지만 변조되면 복호화가 실패하도록 묶어 두는 정보"다.**

- 암호화할 때 AAD를 넣으면, 태그가 `(키, IV, 암호문, AAD)`로 계산된다.
- 복호화할 때 **같은 AAD를 다시 넣어야** 태그 검증이 통과한다. 다르면 실패.
- AAD는 저장하지 않아도 된다. 복호화 시점에 앱이 알고 있는 값(레코드 id, 컬럼명)으로 다시 만들면 된다.

**왜 쓰는가: 암호문 바꿔치기(swap) 방어**

```text
레코드 1: body_cipher = C1 (AAD = "id1|body")
레코드 2: body_cipher = C2 (AAD = "id2|body")

공격자가 DB에서 레코드 2의 body_cipher를 C1로 바꿔치기해도
복호화 시 AAD = "id2|body" 로 검증 → C1은 "id1|body"로 만들어졌으므로 태그 불일치 → 실패
```

AAD가 없으면 같은 DEK로 암호화된 다른 컬럼·다른 값을 복사해 넣어도 **정상 복호화되어** 엉뚱한 데이터를 반환할 수 있다(특히 body↔memo가 같은 DEK를 공유하므로 컬럼명을 AAD에 넣는 것이 중요하다).

| AAD 구성요소 | 막는 공격 |
|---|---|
| `id` | 다른 레코드의 암호문을 옮겨 넣기 |
| `column` | 같은 레코드의 body↔memo 서로 바꾸기 |
| `enc_alg` | 알고리즘/버전을 속이는 다운그레이드 |

## 3. 키 계층: KEK와 DEK, 봉투 암호화

| 용어 | 설명 | 이 데모 |
|---|---|---|
| **DEK** (Data Encryption Key) | **데이터를 직접 암호화**하는 키 | Type B: 레코드당 1개, 앱이 사용 |
| **KEK** (Key Encryption Key) | **다른 키(DEK)를 암호화**하는 키 | Vault Transit 키 `post-kek`, Vault 밖으로 나오지 않음 |
| **Wrap / Unwrap** | KEK로 DEK를 암호화 / 복호화하는 것 | `dek_wrapped` 컬럼 |
| **봉투 암호화** | 데이터는 DEK로, DEK는 KEK로 보호하는 2단 구조 | Type B |

```text
평문 데이터 --(AES-GCM, DEK)--> 암호문 + IV            ← DB 저장
DEK         --(Vault KEK로 wrap)--> wrapped DEK       ← DB 저장
평문 DEK는 사용 직후 메모리에서 삭제
```

**장점**: 큰 데이터를 Vault로 보내지 않아도 되고(Vault엔 DEK 32바이트만), 레코드별 키라서 한 키가 유출돼도 영향이 해당 레코드로 한정되며, KEK 교체 시 데이터를 다시 암호화할 필요가 없다.

### Zeroize
평문 DEK를 담은 `ByteArray`를 사용 후 0으로 덮어쓰는 것. 메모리에 키가 머무는 시간을 줄인다. JVM은 GC가 객체를 복사·이동할 수 있어 **완전하게 보장하지는 못한다**(완화책일 뿐).

## 4. Vault Transit 엔진

**Transit**은 "암호화 서비스(EaaS)"다. 키는 Vault 안에만 있고, 앱은 API로 암·복호화를 요청한다. 데이터를 저장하지 않는다(암호문은 호출자가 보관).

| 용어 | 설명 |
|---|---|
| **`aes256-gcm96`** | Transit 키 타입. AES-256-GCM + 96비트 nonce. 암호문 형식은 `vault:v{버전}:{base64}` |
| **encrypt / decrypt** | 평문↔암호문 변환 API (Type A가 본문에 사용) |
| **datakey** | Vault가 **새 DEK를 만들어** 평문 DEK와 KEK로 감싼 DEK를 함께 반환하는 API (Type B) |
| **rewrap** | 암호문을 **평문을 앱에 돌려주지 않고** 최신 키 버전으로 다시 암호화 |
| **rotate** | 키의 새 버전을 추가(이전 버전은 유지) |
| **키 버전** | v1, v2…. 신규 암호화는 최신 버전, 복호화는 접두사의 버전으로 |
| **`min_decryption_version`** | 이 버전 미만 키로 만든 암호문은 복호화 거부(구버전 폐기용) |
| **`exportable=false`** | 키를 Vault 밖으로 내보낼 수 없게 함 |
| **batch_input** | 여러 건을 한 번의 요청으로 처리 |

### Derived key와 context (Type A)
Transit의 `derived=true` 키는 호출마다 주어진 **context**로부터 키를 파생(HKDF)해서 암호화한다. 같은 context로만 복호화할 수 있다. 이 데모는 context에 `{id}|{column}`을 넣어 **Type B의 AAD와 같은 목적**(레코드·컬럼 결합)을 달성한다. 엄밀히는 AAD가 아니라 키 파생 입력이지만 효과는 유사하다.

## 5. 키 교체(Rotation) 용어

| 용어 | 설명 |
|---|---|
| **KEK 교체(rotate)** | KEK의 새 버전 생성. 기존 데이터는 그대로 복호화됨 |
| **KEK rewrap** | Type B: `dek_wrapped`만 최신 KEK 버전으로 갱신(데이터 암호문·IV 불변). Type A: 모든 컬럼 암호문을 갱신 |
| **DEK 교체** | Type B: 새 DEK 발급, 데이터를 새 DEK와 새 IV로 재암호화. KEK 교체와 **별개** |
| **재암호화** | 복호화 후 다시 암호화(평문이 일시적으로 앱 메모리에 존재). rewrap과 달리 평문이 노출됨 |

KEK 교체는 "열쇠 보관함의 마스터 키를 바꾸는 일", DEK 교체는 "각 레코드의 실제 잠금 키를 바꾸는 일"이다. 목적이 다르므로 분리해 둔다.

## 6. 기타 용어

| 용어 | 설명 |
|---|---|
| **Encryption as a Service (EaaS)** | 암호화 자체를 서비스(Vault)에 맡기는 방식. Type A |
| **crypto agility** | 알고리즘을 바꿔도 기존 데이터를 읽을 수 있게 설계하는 것. `enc_alg` 컬럼이 그 용도 |
| **TLS** | 앱↔Vault 통신 구간 보호. Type A는 평문 데이터가 오가므로 특히 중요 |
| **dev 모드(Vault)** | 메모리 저장·자동 unseal·고정 루트 토큰. 재시작 시 키 소실. 데모 전용 |
| **정적 토큰 인증** | 고정된 Vault 토큰으로 인증. 운영에서는 AppRole·Kubernetes 인증 + 최소 권한 정책 권장 |
| **블라인드 인덱스** | 검색을 위해 평문 해시를 저장하는 기법. 이 데모는 만들지 않는다(암호화 컬럼 검색 미지원) |

## 7. 참고

- NIST SP 800-38D (GCM), RFC 5116 (AEAD 인터페이스)
- Vault Transit: https://developer.hashicorp.com/vault/docs/secrets/transit
