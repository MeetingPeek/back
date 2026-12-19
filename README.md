# MeetingPeek

Java 21, Spring Boot, MyBatis, PostgreSQL 기반 백엔드입니다. 프로젝트에 포함된 Gradle Wrapper로 실행합니다.

구글 가입과 로그인, JWT 설정 및 프론트 콜백은 [인증 API 연동](docs/auth.md)을 참고하세요.

## 로컬 실행

Java 21과 Docker Compose가 필요합니다. 저장소를 클론한 뒤 루트 디렉터리에서 실행합니다.

1. 환경변수 파일을 만듭니다.

   ```sh
   cp .env.example .env
   ```

   Windows PowerShell에서는 `Copy-Item .env.example .env`를 사용합니다. `.env`의 `POSTGRES_PASSWORD`를 로컬 개발용 비밀번호로 바꿉니다. Spring Boot와 Docker Compose가 같은 파일을 읽으므로 따옴표 없이 영문, 숫자, `-`, `_`를 사용하세요. 실제 비밀번호와 API 키는 `.env`에 두고, `.env.example`에는 변수 이름과 예시 값만 둡니다.

2. PostgreSQL이 준비될 때까지 기다린 다음 백엔드를 실행합니다.

   ```sh
   docker compose up -d --wait postgres
   ./gradlew bootRun
   ```

   Windows PowerShell에서는 `./gradlew` 대신 `.\gradlew.bat`를 사용합니다. 백엔드는 `http://localhost:8080`에서 실행됩니다. PostgreSQL은 `127.0.0.1:5433`에서 접속할 수 있습니다. 포트가 이미 사용 중이면 `.env`의 `DB_PORT`를 바꿉니다.

   이미 실행 중인 PostgreSQL을 사용하려면 접근 가능한 데이터베이스와 계정을 준비하고 `.env`의 접속 정보를 맞춘 뒤 Gradle 명령만 실행합니다.

## pgvector

Compose는 PostgreSQL 18에 pgvector가 포함된 이미지를 사용합니다. 새 볼륨에서는 `docker/postgres/01-vector.sql`이 처음 시작할 때 앱 DB에 `vector` 확장을 활성화합니다.

**기존 볼륨**은 초기화 스크립트를 다시 실행하지 않습니다. 데이터를 보존한 채 위의 Compose 실행 명령으로 이미지를 교체한 후 아래 명령을 한 번 실행합니다. 이미 활성화되어 있어도 안전합니다.

```sh
docker compose exec -T postgres sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -f /docker-entrypoint-initdb.d/01-vector.sql'
```

다음 명령으로 설치된 버전을 확인합니다. 결과에 `vector`가 표시되어야 합니다.

```sh
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "\dx vector"'
```

외부 PostgreSQL을 사용한다면 해당 서버에 맞는 [pgvector](https://github.com/pgvector/pgvector)를 설치하고 앱이 접속하는 DB에서 같은 SQL 파일을 실행합니다.

## 테스트와 종료

```sh
./gradlew test
docker compose down
```

`docker compose down`으로 종료한 뒤에도 PostgreSQL 데이터는 볼륨에 남습니다. `.env`의 계정과 비밀번호는 빈 볼륨을 처음 초기화할 때 적용되므로, 기존 볼륨을 사용 중이라면 PostgreSQL 안에서 계정 정보를 변경한 후 `.env`를 맞춥니다.
