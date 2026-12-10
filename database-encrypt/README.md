# database-encrypt: 컬럼 암호화 아키텍처 비교

같은 게시글 API(타이틀 평문, **본문·메모 암호화**)를 두 가지 암호화 아키텍처로 각각 구현해 비교하는 데모 모음이다.

| | [encrypt-transit](./encrypt-transit/) (Type A) | [encrypt-envelope](./encrypt-envelope/) (Type B) |
|---|---|---|
| 방식 | Transit 직접 암호화 (Encryption as a Service) | 봉투 암호화 (Envelope Encryption) |
| 포트 / DB | 8081 / `encrypt_transit` | 8082 / `encrypt_envelope` |
| 스펙/설계 | [specs/20261208-column-encrypt-demo](../specs/20261208-column-encrypt-demo/) | 동일 |

공통: Spring Boot 3.4 + Kotlin + Spring Data JPA + PostgreSQL, KMS는 HashiCorp Vault(Transit), 인증은 데모용 정적 토큰.

> AES-GCM, AAD, KEK/DEK, Transit 등 용어는 [docs/crypto-concepts.md](./docs/crypto-concepts.md)에 정리했다.

## 한눈에 보는 구조

```mermaid
flowchart LR
    subgraph A["Type A: Transit 직접 암호화"]
      A1[App] -- "평문" --> AV[Vault Transit]
      AV -- "vault:vN:암호문" --> A1
      A1 --> ADB[("encrypt_transit<br/>컬럼=Vault 암호문")]
    end
    subgraph B["Type B: 봉투 암호화"]
      B1[App] -- "datakey 요청" --> BV[Vault Transit - KEK]
      BV -- "평문 DEK + wrapped DEK" --> B1
      B1 -- "AES-GCM(DEK)로 직접 암호화" --> BDB[("encrypt_envelope<br/>암호문 + IV + wrapped DEK")]
    end
```

## 비교

### 구조와 책임

| 항목 | Type A (Transit 직접) | Type B (봉투) |
|---|---|---|
| 데이터 암·복호화 주체 | Vault | 애플리케이션(AES-256-GCM) |
| Vault가 처리하는 것 | 본문·메모 평문 전체 | DEK 32바이트 |
| 키 계층 | 1단계(Transit 키) | 2단계(KEK=Transit 키, DEK=레코드별) |
| DB 저장 | `vault:vN:…` 문자열(컬럼마다) | 암호문+IV(컬럼마다), wrapped DEK(레코드당 1개), 알고리즘 식별자 |
| 레코드↔암호문 결합 | Transit `context`(`id|column`, derived key) | GCM AAD(`id|column|alg`) |

### 보안

| 항목 | Type A | Type B |
|---|---|---|
| 앱 메모리의 키 자료 | 없음 | 처리 중 평문 DEK(사용 후 zeroize, JVM은 완전 보장 못함) |
| 평문 데이터 이동 | 매 호출 Vault로 전송(TLS 필수) | 앱 안에 머묾, Vault엔 DEK만 |
| 침해 영향 범위 | Vault 키 침해 시 전체 | DEK 유출은 해당 레코드만, KEK 침해는 전체 |
| 암호 구현 책임 | Vault | 앱(IV 유일성, 태그 검증, AAD 설계) |
| 감사 | 데이터 접근 단위로 Vault 감사 로그 | DEK 접근 단위로만 기록 |

### 성능·확장성 (목록 N건 × 암호화 컬럼 C개 기준)

| 항목 | Type A | Type B |
|---|---|---|
| Vault 호출(단건 모드) | N × C | N (wrapped DEK unwrap) |
| Vault 호출(배치 모드) | 1 (페이로드 큼) | 1 (배치 unwrap 사용 시) |
| 대용량 본문 | Vault 요청 크기·지연 영향 | 영향 작음 |
| Vault 부하 | 데이터 양에 비례 | DEK 크기로 고정 |

> 실제 수치는 `./compare.sh`로 측정한다(배치/단건 모드 모두).

### 키 교체

| 작업 | Type A | Type B |
|---|---|---|
| KEK(Transit 키) 교체 후 기존 데이터 | 그대로 조회됨 | 그대로 조회됨 |
| 최신 버전으로 반영(rewrap) | 모든 컬럼 암호문 | **wrapped DEK만** (데이터 암호문·IV 불변) |
| DEK 교체 | 해당 없음 | 별도 작업(데이터 재암호화) |
| KEK 교체와 DEK 교체 분리 | 불가 | **가능** |

### 개발 복잡도

| 항목 | Type A | Type B |
|---|---|---|
| 구현량 | 적음 | 많음(AES-GCM, DEK 수명 관리, AAD, 교체 두 종류) |
| 직접 다룰 암호 요소 | 없음 | IV, 태그, AAD, DEK zeroize |
| 테스트 | 왕복, 교체, 장애 | + swap/변조 탐지, DEK 공유, 교체 분리 검증 |

## 선택 가이드

- **Type A가 맞는 경우**: 구현을 단순하게 유지하고 앱에 키 자료를 두지 않으려는 경우, 데이터 크기가 작고 암호화 컬럼이 적은 경우, 호출 단위 감사가 중요한 경우.
- **Type B가 맞는 경우**: 대용량·다중 컬럼, Vault 부하와 지연을 줄이려는 경우, KEK 교체 비용을 최소화하고 DEK 교체를 분리하려는 경우, 클라우드 KMS 등 표준 봉투 패턴을 따르려는 경우.

## 실행

```bash
# 저장소 루트
docker compose -f docker/postgresql/docker-compose.yml --profile all up -d
docker compose -f docker/vault/docker-compose.yml --profile all up -d
cd database-encrypt/encrypt-transit  && VAULT_TOKEN=demo-root-token ./gradlew bootRun   # :8081
cd database-encrypt/encrypt-envelope && VAULT_TOKEN=demo-root-token ./gradlew bootRun   # :8082
./database-encrypt/compare.sh 50    # 호출 수/지연 비교
```

- PostgreSQL DB 2개는 `docker/postgresql/initdb`가 **빈 볼륨 최초 기동 시에만** 생성한다. 기존 볼륨이면 `docker exec tutorials-postgres createdb -U postgres encrypt_transit` / `encrypt_envelope`.
- 자세한 시나리오: [quickstart.md](../specs/20261208-column-encrypt-demo/quickstart.md)

> [!WARNING]
> 정적 루트 토큰과 dev 모드 Vault는 **데모 전용**이다. dev 모드 Vault는 컨테이너 재시작 시 모든 키가 사라져 기존 암호문을 영구히 복호화할 수 없다(장애 테스트는 `docker pause`/`unpause` 사용). 운영에서는 최소 권한 정책, AppRole/Kubernetes 인증, 영속 스토리지를 쓴다.

## 공통 원칙

- 두 모듈은 코드를 공유하지 않는다(각각 단독으로 읽히는 레퍼런스).
- 평문·DEK·암호문은 로그에 남기지 않는다.
- 검색용 해시 컬럼을 만들지 않으며 암호화 컬럼 검색·정렬은 지원하지 않는다.
- 두 앱의 Vault 키는 서로 다르다(`post-data`, `post-kek`).
