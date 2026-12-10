# Quickstart: 컬럼 암호화 아키텍처 비교

API는 [contracts](./contracts/), 데이터 구조는 [data-model.md](./data-model.md) 참고. 아래 명령은 저장소 루트 기준이다.

## 1. 인프라 기동

```bash
docker compose -f docker/postgresql/docker-compose.yml --profile all up -d
docker compose -f docker/vault/docker-compose.yml --profile all up -d
```

- PostgreSQL `localhost:5432` (`postgres`/`password`), DB `encrypt_transit`, `encrypt_envelope` (최초 기동 시 자동 생성)
- 기존 볼륨이 있어 DB가 없다면: `docker exec tutorials-postgres createdb -U postgres encrypt_transit` / `encrypt_envelope`
- Vault dev `http://localhost:8200`, 토큰 `demo-root-token`

## 2. 두 앱 기동 (각각 별도 터미널)

```bash
cd database-encrypt/encrypt-transit && VAULT_TOKEN=demo-root-token ./gradlew bootRun   # :8081
cd database-encrypt/encrypt-envelope && VAULT_TOKEN=demo-root-token ./gradlew bootRun  # :8082
```

## 3. 시나리오

### 3-1. 저장·조회·목록 (양 앱 공통, 포트만 다름)

```bash
curl -s -X POST localhost:8081/api/posts -H 'Content-Type: application/json' \
  -d '{"title":"hello","body":"비밀 본문 😀","memo":"비밀 메모"}'   # 201, UUID 반환
curl -s localhost:8081/api/posts/{id}
curl -s 'localhost:8081/api/posts?page=0&size=10'
```
8082도 동일하게 실행한다.

### 3-2. DB 원본 확인

```bash
curl -s localhost:8081/api/admin/posts/{id}/ciphertext   # body/memo: vault:v1:...
curl -s localhost:8082/api/admin/posts/{id}/crypto        # *_cipher, *_iv, dek_wrapped
docker exec tutorials-postgres psql -U postgres -d encrypt_transit  -c "select * from posts"
docker exec tutorials-postgres psql -U postgres -d encrypt_envelope -c "select * from posts"
```
같은 평문을 body와 memo에 넣어도 두 암호문(및 IV)이 다른지 확인한다.

### 3-3. KEK 교체 (Type A vs Type B 차이)

```bash
# Type A: rotate 후 모든 컬럼 암호문 rewrap
curl -s -X POST localhost:8081/api/admin/keys/post-data/rotate
curl -s -X POST localhost:8081/api/admin/posts/rewrap

# Type B: rotate 후 wrapped DEK만 rewrap — 데이터 암호문/IV 불변 확인
curl -s localhost:8082/api/admin/posts/{id}/crypto      # bodyCipherHex 기록
curl -s -X POST localhost:8082/api/admin/keks/post-kek/rotate
curl -s -X POST localhost:8082/api/admin/posts/rewrap-deks
curl -s localhost:8082/api/admin/posts/{id}/crypto      # bodyCipherHex 동일, dekWrapped만 v2
```

### 3-4. DEK 교체 (Type B 전용)

```bash
curl -s -X POST localhost:8082/api/admin/posts/{id}/rotate-dek
curl -s localhost:8082/api/admin/posts/{id}/crypto      # cipher, iv, dekWrapped 모두 변경
curl -s localhost:8082/api/posts/{id}                    # 원문 동일
```

### 3-5. Vault 장애 (양 앱)

```bash
docker pause tutorials-vault          # stop 금지: dev 모드는 재시작 시 키 소실
curl -i localhost:8081/api/posts/{id}   # 503
curl -i localhost:8082/api/posts/{id}   # 503
docker unpause tutorials-vault          # 복구
```

### 3-6. 호출 수·지연 비교

```bash
database-encrypt/compare.sh 50          # 50건 저장 후 목록 조회, 양 앱의 Vault 호출 수/시간 출력
curl -s 'localhost:8081/actuator/metrics/vault.calls?tag=operation:decrypt'
```
단건/배치 모드 전환: 앱을 `VAULT_BATCH_ENABLED=false`(또는 true)로 재기동 후 반복.

## 4. 자동화 테스트

```bash
cd database-encrypt/encrypt-transit  && ./gradlew test   # Docker 필요
cd database-encrypt/encrypt-envelope && ./gradlew test
```
