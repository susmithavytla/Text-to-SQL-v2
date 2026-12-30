# Build and run Text to SQL on Windows, Linux and macOS

Start with the **v2.11.4 source ZIP** or clone the supplied Git bundle with `git clone text-to-sql-platform-2.11.4.bundle text-to-sql-platform` for Docker or a Java build. For a ZIP, extract the entire archive, including the hidden `.mvn` folder. Open a terminal in the folder that contains `pom.xml`, `compose.yaml` and `mvnw.cmd`. Only the separate Mac bundle contains `Run Live.command`, the packaged JAR and a local macOS PostgreSQL runtime.

| Platform | First run | Build locally if editing Java |
|---|---|---|
| Windows | [PowerShell and Docker Desktop](#windows) | JDK 17 and `.\mvnw.cmd package` |
| Linux | [Docker Engine with Compose](#linux) | JDK 17 and `./mvnw package` |
| macOS | [Mac bundle or Docker Desktop](#macos) | JDK 17 and `./mvnw package` |

Docker builds Java and runs PostgreSQL 17 for you. Use Compose v2.24 or newer. The first build needs internet access to download images and Maven dependencies. Start in offline mode to check login and database access before adding a model key. Keep your checkout private and use only synthetic data for the demo.

## Windows

Start Docker Desktop with Linux containers. In PowerShell, change the path if you extracted the archive elsewhere.

```powershell
Set-Location "$HOME\Downloads\text-to-sql-platform"
docker compose version
docker info
Get-Item .\compose.yaml, .\mvnw.cmd
```

**First setup only.** For a fresh demo with no existing database volume, paste this block to generate a private set of random passwords. It refuses to overwrite an existing file. If the project already has a database, retain its matching `.env` and skip this block. For a separate fresh demo alongside an older installation, set a distinct `$env:COMPOSE_PROJECT_NAME` and use a free `APP_PORT`.

```powershell
& {
if (Test-Path -LiteralPath .env) { throw "Keep your existing .env and skip this step." }
$names = @(
  'POSTGRES','APP_DB','QUERY_DB','AUTH_DB','ADMIN','CUSTOMER','CUSTOMER2',
  'EMPLOYEE','EMPLOYEE2','TRAVELER','LIBRARIAN'
)
$lines = @('MODEL_MODE=offline','DEMO_CATALOGS=true','AUTH_SEED_DEMO=true','APP_PORT=8080')
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try {
  foreach ($name in $names) {
    $bytes = New-Object byte[] 24
    $rng.GetBytes($bytes)
    $secret = [BitConverter]::ToString($bytes).Replace('-', '')
    $lines += "$($name)_PASSWORD=$secret"
  }
  $lines | Set-Content -LiteralPath .env -Encoding ascii
} finally {
  $rng.Dispose()
  Remove-Variable lines,secret,bytes -ErrorAction SilentlyContinue
}
}
```

Use a folder accessible only to your Windows account. Start both services and check readiness.

```powershell
docker compose config --quiet
docker compose up -d --build --wait
docker compose ps
Invoke-RestMethod http://127.0.0.1:8080/actuator/health/readiness
notepad.exe .env
```

Find `EMPLOYEE_PASSWORD` in the file. Keep the filename exactly `.env` when editing. If the app is still starting, repeat the readiness command after a few seconds. Continue to [sign in](#sign-in-and-check-the-data).

## Linux

Use Docker Engine with the Compose plugin, OpenSSL and curl. Your account needs access to the running Docker daemon. From the source directory run the following commands.

```sh
docker compose version
docker info
openssl version
chmod +x start.sh test-docker.sh mvnw
./start.sh
docker compose ps
curl -fsS http://127.0.0.1:8080/actuator/health/readiness
```

On a fresh checkout with no model settings, `start.sh` writes a private `.env`, generates passwords, builds the app and starts a recorded demo. Open `.env` locally with your editor to find `EMPLOYEE_PASSWORD`. Do not copy the full template with empty password assignments before this first run. Use the printed port if it differs from 8080.

## macOS

**Docker** users can follow the [Linux commands](#linux) with Docker Desktop running. For a **Mac bundle** use Java 17 and Python 3. Check the folder and start the demo in Terminal.

```sh
cd "$HOME/Downloads/Text-to-SQL-v2-Mac"
java -version
/usr/bin/python3 --version
./"Run Demo.command"
```

Use the printed address. Type `employee` at the Terminal prompt and press Return to copy its initial password. Type `stop` there before switching to `./"Run Live.command"`. The Mac launcher creates its own database and passwords in `.local-demo`. Keep this directory private. Mac and Docker store their login data separately.

## Sign in and check the data

1. Open [the sign-in page](http://127.0.0.1:8080/login.html) or use the host port printed by the launcher. In Docker, access is bound to the local machine.
2. Use `employee` for branch 10, `employee2` for branch 20, `customer` for personal data or `admin` for catalog management. Docker initial passwords use the corresponding uppercase name plus `_PASSWORD`. Existing users retain database password changes.
3. Ask **How many loans did we issue in January 2026?** In the banking v1 demo, employee sees **4** and employee2 sees **1**. The offline check exercises the recorded intent, permissions and real SQL. It does not check provider availability.

## Enable Gemini on any platform

Open the project-root `.env` privately. Use `notepad.exe .env` on Windows or `nano .env` on Linux and macOS. For the Mac bundle, first run `touch .env && chmod 600 .env` in its folder. Merge the [Gemini example](../config/gemini.env.example) below. Replace existing settings once each and preserve all passwords. Enter your API key after `MODEL_KEY=` locally.

```dotenv
MODEL_MODE=live
LLM_PROVIDER=gemini
MODEL_NAME=gemini-flash-latest
GEMINI_FALLBACK_MODEL=gemini-flash-lite-latest
MODEL_KEY=
MODEL_URL=
MODEL_TIMEOUT_MS=60000
MODEL_MAX_RETRIES=1
MODEL_RETRY_DELAY_MS=1000
MODEL_OPEN_SECONDS=30
```

The 60-second timeout applies per HTTP attempt. The default is 10 seconds when omitted. A timeout or HTTP 408, 500, 502, 503 or 504 can use the one retry on Flash Lite. A temporary HTTP 429 retries the same model. A confirmed daily limit stops retries and returns MODEL_QUOTA_EXHAUSTED. Authentication and validation failures do not switch models. Each metadata or intent round starts on the primary and can incur provider charges. Clear `GEMINI_FALLBACK_MODEL` to disable switching. See [all providers](../README.md#2-choose-how-to-run-questions) and [the complete environment reference](../.env.example).

For Docker run `docker compose up -d --force-recreate app` after editing model settings. For the Mac bundle, stop the previous launcher and start `./"Run Live.command"`. Shell environment variables can override file values. The Mac launcher selects mode through the command you open. A plain Java process gets settings from the process environment.

## Build from source

Install a JDK 17 to compile locally. Set `JAVA_HOME` to the JDK folder and ensure `java` and `javac` are on PATH. Maven Wrapper downloads Maven on first use. Run the commands from the source root.

**Windows PowerShell**

```powershell
java -version
javac -version
.\mvnw.cmd clean package
Get-Item .\target\platform.jar
```

**Linux and macOS**

```sh
java -version
javac -version
chmod +x mvnw
./mvnw clean package
ls -lh target/platform.jar
```

The package phase runs tests and produces the executable JAR. Database-dependent tests require an isolated test database. To deploy source changes with Docker, run `docker compose up -d --build`. The Dockerfile builds its own JAR. In the Mac bundle stop the launcher first, back up `runtime/platform.jar`, then copy `target/platform.jar` to `runtime/platform.jar`.

For a direct JVM launch, first provision PostgreSQL with [the initialization scripts](../db/init) in filename order and matching roles. The Docker database is internal by default. Export `DB_URL`, `APP_DB_PASSWORD`, `QUERY_DB_PASSWORD`, `AUTH_DB_PASSWORD`, `ADMIN_PASSWORD` and the desired model settings in the Java process environment. Enable `DEMO_CATALOGS=true` to publish demo catalogs and `AUTH_SEED_DEMO=true` with all demo passwords for the first sample login setup. Start from the project root with `java -jar target/platform.jar`. Docker Compose is the simplest way to provision both services together.

## Test, troubleshoot and stop

- **Database integration tests** — On Linux or macOS run `./test-docker.sh`. On Windows use Git Bash with OpenSSL and Docker available, or use PowerShell with the populated Docker `.env` and the commands below. The test Compose file uses an isolated temporary database.
- **Logs** — Run `docker compose logs --tail=100 app` or inspect `.local-demo/app.log` in the Mac bundle. Search for the request ID. A readiness result of UP checks application availability. A live model may still time out.
- **Model errors** — Check credentials, provider availability and timeout logs for `502 MODEL_ERROR`. For `422 UNSUPPORTED`, check the role grants and available metrics in the active catalog. Increasing the timeout cannot add missing permissions.
- **Stop** — Use `docker compose down` to keep database volumes, or type `stop` in the Mac launcher. Avoid `down -v` when retaining data. Keep the original password file with the corresponding volume.
- **Secrets** — Never commit or share `.env`, `.local-demo` or a rendered Compose configuration containing secrets. Use `docker compose config --quiet` for validation.

```powershell
docker compose -p textsql-integration -f compose.test.yaml up --build --abort-on-container-exit --exit-code-from tests
docker compose -p textsql-integration -f compose.test.yaml down
```
