# MeetingPeek

Java 21, Spring Boot, MyBatis, PostgreSQL 기반 백엔드입니다. 프로젝트에 포함된 Gradle Wrapper로 실행합니다.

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

## 테스트와 종료

```sh
./gradlew test
docker compose down
```

`docker compose down`으로 종료한 뒤에도 PostgreSQL 데이터는 볼륨에 남습니다. `.env`의 계정과 비밀번호는 빈 볼륨을 처음 초기화할 때 적용되므로, 기존 볼륨을 사용 중이라면 PostgreSQL 안에서 계정 정보를 변경한 후 `.env`를 맞춥니다.
