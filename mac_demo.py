"""Local macOS demo supervisor. No installation, external service or persistent server required."""
import ctypes as ct
import fcntl
import hashlib
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request

ROOT = Path(__file__).resolve().parent
RUNTIME = ROOT / "runtime"
HOME = ROOT / ".local-demo"
PG = HOME / "postgres"
DATA = HOME / "data"
JAR = RUNTIME / "platform.jar"
ARCHIVE = RUNTIME / "postgres-darwin-arm_64.txz"
ARCHIVE_SHA256 = "746918d0d88eb766e51b43d93ac0d4dbcd6730ff0ac61399a4fcfd626d6ea287"
LOGINS = ("employee", "employee2", "customer", "customer2", "traveler", "librarian", "admin")
DATABASE_KEYS = ("APP_DB_PASSWORD", "QUERY_DB_PASSWORD", "AUTH_DB_PASSWORD")
LOCAL = "127.0.0.1"
# Explicit allowlist. Unrelated application secrets and Spring overrides never enter this demo.
ENV = {k: os.environ[k] for k in ("HOME", "USER", "TMPDIR", "LANG", "JAVA_HOME") if k in os.environ}
ENV.update(PATH="/usr/bin:/bin:/usr/sbin:/sbin", LC_ALL="C")


def run(*args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, env=ENV, **kwargs)


def free_port(preferred=0):
    with socket.socket() as server:
        try:
            server.bind((LOCAL, preferred))
        except OSError:
            server.bind((LOCAL, 0))
        return server.getsockname()[1]


def model_settings(mode):
    if mode not in ("offline", "live"):
        raise RuntimeError("Choose offline or live.")
    allowed = ("PLAN_CACHE_MAX_ENTRIES", "PLAN_CACHE_TTL_SECONDS",
               "CONVERSATION_MAX_ENTRIES", "CONVERSATION_TTL_SECONDS",
               "SEMANTIC_CACHE_ENABLED", "INTENT_CACHE_ENABLED", "SEMANTIC_CACHE_MIN_SIMILARITY")
    allowed += ('QUERY_MAX_COST', 'QUERY_MAX_PLAN_ROWS', 'QUERY_MAX_PLAN_NODES', 'QUERY_MAX_PLAN_JOINS', 'QUERY_MAX_PLAN_DEPTH', 'QUERY_USER_PER_MINUTE', 'QUERY_TENANT_PER_MINUTE', 'QUERY_USER_CONCURRENCY', 'QUERY_TENANT_CONCURRENCY', 'QUERY_GLOBAL_CONCURRENCY')
    if mode == "live":
        allowed += ("LLM_PROVIDER", "GEMINI_FALLBACK_MODEL", "MODEL_URL", "MODEL_NAME", "MODEL_KEY", "MODEL_DATA_EXAMPLES",
                    "MODEL_TIMEOUT_MS", "MODEL_MAX_RETRIES", "MODEL_RETRY_DELAY_MS",
                    "MODEL_OPEN_SECONDS",
                    "SEMANTIC_CACHE_PROVIDER", "EMBEDDING_URL", "EMBEDDING_MODEL", "EMBEDDING_KEY")
    values = {}
    file = ROOT / ".env"
    if file.is_file() and not file.is_symlink():
        if file.stat().st_mode & 0o077:
            raise RuntimeError("Keep the model settings private. Run chmod 600 .env first.")
        for line in file.read_text().splitlines():
            name, _, val = line.partition("=")
            if name.strip() in allowed:
                values[name.strip()] = val.strip().strip("\"'")
    values.update({k: os.environ[k] for k in allowed if k in os.environ})
    if mode == "offline":
        return dict(values, MODEL_MODE="offline")
    if not values.get("MODEL_NAME") or (values.get("LLM_PROVIDER", "compatible") == "compatible" and not values.get("MODEL_URL")):
        raise RuntimeError("Set MODEL_NAME and the settings for your provider in .env. See START-HERE.md.")
    return dict(values, MODEL_MODE="live")


def provision():
    if not ARCHIVE.is_file() or not JAR.is_file():
        raise RuntimeError("Open the prebuilt Text-to-SQL-v2-Mac release to use this launcher.")
    if not (PG / "bin/postgres").is_file():
        if hashlib.sha256(ARCHIVE.read_bytes()).hexdigest() != ARCHIVE_SHA256:
            raise RuntimeError("Database runtime failed its integrity check. Extract a fresh copy.")
        with tempfile.TemporaryDirectory(dir=HOME) as folder:
            run("/usr/bin/tar", "-xJf", ARCHIVE, "-C", folder)
            Path(folder).rename(PG)
    file = HOME / "credentials.json"
    names = [name.upper()+"_PASSWORD" for name in LOGINS] + list(DATABASE_KEYS)
    if not file.exists():
        if DATA.exists():
            raise RuntimeError("Existing data has no login file. Restore the matching credentials.")
        with file.open("x") as out:
            json.dump({name: secrets.token_hex(18) for name in names}, out, indent=2)
    if file.is_symlink() or file.stat().st_mode & 0o077:
        raise RuntimeError("The demo login file must be private.")
    credentials = json.loads(file.read_text())
    if not isinstance(credentials, dict):
        raise RuntimeError("Restore the matching private login file.")
    missing = set(names).difference(credentials)
    if missing:
        # Older releases had no identity service and some had no library login.
        # Never replace a database password that the existing cluster already uses.
        if not missing.issubset({"AUTH_DB_PASSWORD", "LIBRARIAN_PASSWORD"}):
            raise RuntimeError("The private login file is incomplete. Restore the matching copy.")
        credentials.update({key: secrets.token_hex(18) for key in missing})
        with tempfile.TemporaryDirectory(dir=HOME) as folder:
            updated = Path(folder) / "credentials.json"
            updated.write_text(json.dumps(credentials, indent=2))
            updated.replace(file)
    return {key: credentials[key] for key in names}


def bootstrap(directory, port, credentials, first):
    # The owner connection exists only for the packaged initialization scripts.
    # Its socket directory is private to this launch. TCP always requires SCRAM.
    lib = ct.CDLL(str(PG / "lib/libpq.5.dylib"))
    ptr, buf = ct.c_void_p, ct.c_char_p

    def function(name, result, *args):
        f = getattr(lib, name)
        f.argtypes, f.restype = args, result
        return f

    connect = function("PQconnectdb", ptr, buf)
    execute = function("PQexec", ptr, ptr, buf)
    status = function("PQresultStatus", ct.c_int, ptr)
    value = function("PQgetvalue", buf, ptr, ct.c_int, ct.c_int)
    clear = function("PQclear", None, ptr)
    close = function("PQfinish", None, ptr)
    db = connect(f"host={directory} port={port} user=demo_owner dbname=postgres".encode())
    if not db:
        raise RuntimeError("Local database was unavailable.")
    try:
        migrations = ROOT / "db/init"
        if first:
            scripts = sorted(migrations.glob("*.sql"))
        else:
            # Docker and Mac releases keep the same numbered, owner-run SQL.
            # Do not rerun business fixtures against an existing database.
            result = execute(db, b"SELECT to_regnamespace('library') IS NULL, "
                                 b"to_regclass('identity_store.accounts') IS NULL")
            if not result:
                raise RuntimeError("Could not read the local database version.")
            try:
                if status(result) != 2:
                    raise RuntimeError("Could not read the local database version.")
                scripts = [migrations / script for column, script in
                           enumerate(("07-library.sql", "08-identities.sql"))
                           if value(result, 0, column) == b"t"]
            finally:
                clear(result)
        for script in scripts:
            sql = "\n".join(line for line in script.read_text().splitlines()
                            if not line.startswith("\\getenv "))
            for variable, key in (("publisher_password", "APP_DB_PASSWORD"),
                                  ("reader_password", "QUERY_DB_PASSWORD"),
                                  ("identity_password", "AUTH_DB_PASSWORD")):
                password = credentials[key]
                if not password.isascii() or not password.isalnum():
                    raise RuntimeError("Unexpected database credential format.")
                sql = sql.replace(":'"+variable+"'", "'"+password+"'")
            result = execute(db, sql.encode())
            if not result:
                raise RuntimeError(f"Could not apply {script.name}.")
            try:
                if status(result) not in (1, 2):
                    raise RuntimeError(f"Could not apply {script.name}. Check the local database log.")
            finally:
                clear(result)
    finally:
        close(db)


def wait_ready(process, address):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    # Operators may have disabled or reset every sample login since first launch.
    request = urllib.request.Request(address+"/actuator/health/readiness")
    for _ in range(180):
        if process.poll() is not None:
            break
        try:
            with opener.open(request, timeout=2) as response:
                if json.load(response).get("status") == "UP":
                    return
        except (OSError, ValueError):
            pass
        time.sleep(0.35)
    raise RuntimeError("Spring Boot did not become ready. See .local-demo/app.log.")


def serve(mode, port, credentials, settings):
    app_port = free_port(8080)
    address = f"http://{LOCAL}:{app_port}"
    env = dict(ENV, **credentials, **settings, DB_URL=f"jdbc:postgresql://{LOCAL}:{port}/postgres",
               SERVER_ADDRESS=LOCAL, SERVER_PORT=str(app_port), DEMO_CATALOGS="true",
               APPROVALS_LOCATION=(ROOT / "config/approvals.json").as_uri(),
               AUTH_SEED_DEMO="true",
               DEMO_MANIFEST_LOCATION=(ROOT / "config/demo-catalogs.json").as_uri())
    with (HOME / "app.log").open("w") as log:
        proc = subprocess.Popen(["/usr/bin/java", "-jar", str(JAR)], env=env, cwd=ROOT,
                                stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            wait_ready(proc, address)
            print(f"\nReady ({mode})   {address}/login.html\n", flush=True)
            print("Use employee for your branch, customer for your accounts and loans, or admin for catalogs and logins.")
            print("Type a listed username to copy its initial demo password. Return alone selects employee.")
            print("Logins: " + ", ".join(LOGINS))
            print("Keep this window open. Type stop and press Return to shut down.", flush=True)
            if os.environ.get("DEMO_NO_BROWSER") != "1":
                subprocess.run(["/usr/bin/open", address+"/login.html"], env=ENV, check=False)
            while proc.poll() is None:
                try:
                    name = input("Login or stop > ").strip().lower() or "employee"
                except EOFError:
                    break
                if name == "stop":
                    break
                if name in LOGINS:
                    run("/usr/bin/pbcopy", input=credentials[name.upper()+"_PASSWORD"].encode())
                    print(f"Copied the initial password for {name}. If it has been reset, use the new password instead.")
                else:
                    print("Choose a listed login or type stop.")
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


def main():
    os.umask(0o077)
    mode = sys.argv[1] if len(sys.argv) > 1 else "offline"
    settings = model_settings(mode)
    if HOME.is_symlink():
        raise RuntimeError("The private demo folder must be a local directory.")
    HOME.mkdir(mode=0o700, exist_ok=True)
    if HOME.stat().st_mode & 0o077:
        raise RuntimeError("The local demo directory must be private.")
    lock = (HOME / "running.lock").open("a")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise RuntimeError("This demo is already running. Use its existing Terminal window.")
    print("Text to SQL v2.10   |   Starting the local database and Spring Boot…", flush=True)
    run("/usr/bin/java", "-version", stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    credentials = provision()
    port = free_port()
    ctl = [PG / "bin/pg_ctl", "-D", DATA]
    with tempfile.TemporaryDirectory(dir="/private/tmp", prefix="textsql-") as private:
        first = not (DATA / "PG_VERSION").exists()
        if first:
            password = Path(private) / "initial"
            password.write_text(secrets.token_hex(36)+"\n")
            run(PG / "bin/initdb", "-D", DATA, "-U", "demo_owner", "-E", "UTF8", "--no-locale",
                "--auth-host=scram-sha-256", "--auth-local=trust", f"--pwfile={password}",
                stdout=subprocess.DEVNULL)
            password.unlink()
        elif not (HOME / "initialized").exists():
            raise RuntimeError("Partial first launch detected. Keep this copy for review and extract a fresh release.")
        options = (f"-k {private} -p {port} -c listen_addresses={LOCAL} -c unix_socket_permissions=0700"
                   " -c log_min_error_statement=panic -c log_parameter_max_length_on_error=0")
        run(*ctl, "-l", HOME / "postgres.log", "-o", options, "-w", "start", stdout=subprocess.DEVNULL)
        try:
            bootstrap(private, port, credentials, first)
            if first:
                (HOME / "initialized").touch()
            serve(mode, port, credentials, settings)
        finally:
            run(*ctl, "-m", "fast", "-w", "stop", stdout=subprocess.DEVNULL)
            print("Stopped Spring Boot and PostgreSQL. Your demo data is saved.", flush=True)


if __name__ == "__main__":
    def stop(*unused):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGHUP, stop)
    try:
        main()
    except KeyboardInterrupt:
        pass
    except (RuntimeError, OSError, ValueError, subprocess.CalledProcessError) as error:
        print("Unable to start the demo.", str(error), file=sys.stderr)
        sys.exit(1)
