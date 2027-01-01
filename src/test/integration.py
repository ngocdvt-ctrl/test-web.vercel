"""Exercise the built image against disposable PostgreSQL data."""

import base64
import http.client
import json
import subprocess
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import parse_qs, urlparse


ROOT = Path(__file__).resolve().parents[2]
suffix = uuid.uuid4().hex[:12]
network = f"ngoc-test-{suffix}"
database = f"ngoc-test-db-{suffix}"
app = f"ngoc-test-app-{suffix}"
unconfigured_app = f"ngoc-test-unconfigured-{suffix}"
mail_app = f"ngoc-test-mail-{suffix}"
post_id = "00000000-0000-4000-8000-000000000001"
attachment_id = "00000000-0000-4000-8000-000000000002"


def docker(*args, input=None, check=True):
    return subprocess.run(
        ["docker", *args], input=input, text=True, capture_output=True, check=check
    ).stdout.strip()


def sql(statement):
    return docker(
        "exec", "-i", database, "psql", "-U", "test", "-d", "test",
        "-v", "ON_ERROR_STOP=1", "-tA", input=statement
    )


def request(method, path, body=None, cookie=None, target_port=None, authorization=None):
    connection = http.client.HTTPConnection("127.0.0.1", target_port or port, timeout=15)
    headers = {}
    if cookie:
        headers["Cookie"] = cookie
    if authorization:
        headers["Authorization"] = authorization
    if body is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(body).encode()
    connection.request(method, path, body=body, headers=headers)
    response = connection.getresponse()
    data = response.read()
    result = (response.status, {key.lower(): value for key, value in response.getheaders()}, data)
    connection.close()
    return result


def expect(actual, expected):
    assert actual == expected, f"Expected {expected!r}, got {actual!r}"


try:
    docker("network", "create", network)
    docker(
        "run", "-d", "--name", database, "--network", network,
        "--network-alias", "db", "-e", "POSTGRES_USER=test",
        "-e", "POSTGRES_PASSWORD=test", "-e", "POSTGRES_DB=test",
        "postgres:16-alpine",
    )
    for _ in range(60):
        logs = subprocess.run(["docker", "logs", database], text=True, capture_output=True)
        if "PostgreSQL init process complete" in logs.stdout + logs.stderr and subprocess.run(
            ["docker", "exec", database, "psql", "-U", "test", "-d", "test", "-c", "SELECT 1"],
            capture_output=True,
        ).returncode == 0:
            break
        time.sleep(1)
    else:
        raise RuntimeError("PostgreSQL did not start")
    for migration in ("001_create_users.sql", "002_create_sessions.sql", "003_create_posts.sql",
                      "004_add_failed_login_count.sql"):
        sql((ROOT / "db" / migration).read_text(encoding="utf-8"))
    sql(f"""
        INSERT INTO posts(id, title, content, published) VALUES
          ('{post_id}', 'Test post', 'Content', true);
        INSERT INTO attachments(id, post_id, filename, storage_provider, storage_key, content_type)
          VALUES ('{attachment_id}', '{post_id}', 'file.pdf', 'gcs', 'test/file.pdf', 'application/pdf');
    """)
    private_key = docker("run", "--rm", "--entrypoint", "openssl",
                         "ngoc-web-migration-test:local", "genpkey", "-algorithm", "RSA",
                         "-pkeyopt", "rsa_keygen_bits:2048")
    credentials = base64.b64encode(json.dumps({
        "private_key": private_key,
        "client_email": "test@test-project.iam.gserviceaccount.com",
    }).encode()).decode()
    docker(
        "run", "-d", "--name", app, "--network", network, "-p", "127.0.0.1::80",
        "-e", "DATABASE_URL=postgresql://test:test@db:5432/test?sslmode=disable",
        "-e", "NODE_ENV=development",
        "-e", "CRON_SECRET=test-cron-secret-1234",
        "-e", "GCS_BUCKET=test-bucket",
        "-e", "GCS_SERVICE_ACCOUNT_JSON_B64=" + credentials,
        "ngoc-web-migration-test:local",
    )
    port = int(docker("port", app, "80/tcp").rsplit(":", 1)[1])
    for _ in range(60):
        try:
            if request("GET", "/")[0] == 200:
                break
        except OSError:
            pass
        time.sleep(1)
    else:
        raise RuntimeError("Application did not start")

    expect(request("GET", "/api/me")[0], 401)
    expect(request("GET", "/api/admin/users")[0], 401)
    expect(request("POST", "/api/resend", {"email": "test@example.test"})[0], 500)
    expect(request("GET", f"/api/posts/{post_id}")[0], 200)
    expect(request("GET", f"/api/posts/{post_id}/attachments")[0], 401)
    expect(request("GET", f"/api/attachments/{attachment_id}/download")[0], 401)
    expect(request("POST", "/api/login", {})[0], 400)
    account = {"name": "Test", "email": "test@example.test", "phone": "123", "password": "migration-test-password"}
    status, _, data = request("POST", "/api/register", account)
    expect(status, 201)
    expect(json.loads(data)["emailSent"], False)
    expect(request("POST", "/api/register", account)[0], 409)
    verification = sql("SELECT verification_token FROM users WHERE email = 'test@example.test';")
    expect(request("GET", "/api/verify?token=invalid")[0], 400)
    expect(request("GET", "/api/verify?token=" + verification)[0], 302)
    expect(request("GET", "/api/verify?token=" + verification)[0], 400)
    sql("""
        INSERT INTO users (name, email, phone, password_hash, role, status)
        VALUES ('Legacy', 'legacy@example.test', '123',
                '$2b$12$US00g/uMhoSBm.HiuieBjeMtoN69SN.GE25fCpldebzkryUyopws6', 'user', 'active');
    """)
    expect(request("POST", "/api/login", {"email": "legacy@example.test", "password": "1234"})[0], 200)
    long_account = {"name": "Long", "email": "long@example.test", "phone": "123", "password": "x" * 80}
    expect(request("POST", "/api/register", long_account)[0], 201)
    sql("UPDATE users SET status = 'active' WHERE email = 'long@example.test';")
    expect(request("POST", "/api/login", {"email": long_account["email"], "password": long_account["password"]})[0], 200)
    legacy = {"email": " Legacy@Example.TEST ", "password": "1234"}
    wrong = {"email": "legacy@example.test", "password": "wrong"}
    for _ in range(4):
        expect(request("POST", "/api/login", wrong)[0], 401)
    expect(request("POST", "/api/login", legacy)[0], 200)  # 5th try succeeds and resets the counter
    for _ in range(4):
        expect(request("POST", "/api/login", wrong)[0], 401)
    expect(request("POST", "/api/login", wrong)[0], 423)
    expect(request("POST", "/api/login", legacy)[0], 423)
    sql("UPDATE users SET failed_login_count = 0 WHERE email = 'legacy@example.test';")
    with ThreadPoolExecutor(max_workers=12) as executor:
        statuses = list(executor.map(lambda _: request("POST", "/api/login", wrong)[0], range(12)))
    expect(sorted(statuses), [401] * 4 + [423] * 8)
    sql("UPDATE users SET failed_login_count = 0 WHERE email = 'legacy@example.test';")
    expect(request("POST", "/api/login", legacy)[0], 200)
    # Existing Node bcrypt hashes commonly use the $2b$ prefix.
    sql("UPDATE users SET password_hash = '$2b$' || substring(password_hash FROM 5) WHERE email = 'test@example.test';")
    status, headers, _ = request("POST", "/api/login", {"email": account["email"], "password": account["password"]})
    expect(status, 200)
    cookie = headers["set-cookie"].split(";", 1)[0]
    assert "Max-Age=10800" in headers["set-cookie"]
    token = cookie.split("=", 1)[1]
    def session_has_three_hours():
        return sql(f"""SELECT expires_at BETWEEN now() + interval '2 hours 59 minutes'
                       AND now() + interval '3 hours'
                       FROM sessions WHERE session_token = '{token}';""")

    expect(session_has_three_hours(), "t")
    sql(f"UPDATE sessions SET expires_at = now() + interval '10 minutes' WHERE session_token = '{token}';")
    status, headers, _ = request("PATCH", "/api/me", {"name": ""}, cookie)
    expect(status, 400)
    assert "set-cookie" not in headers
    expect(sql(f"""SELECT expires_at < now() + interval '11 minutes' FROM sessions
                   WHERE session_token = '{token}';"""), "t")
    status, headers, data = request("GET", "/api/me", cookie=cookie)
    expect(status, 200)
    expect(json.loads(data)["name"], "Test")
    expect(headers.get("cache-control"), "no-store")
    assert headers["set-cookie"].startswith(cookie + ";")
    assert "Max-Age=10800" in headers["set-cookie"]
    expect(session_has_three_hours(), "t")
    sql(f"UPDATE sessions SET expires_at = now() + interval '10 minutes' WHERE session_token = '{token}';")
    status, headers, data = request("PATCH", "/api/me", {"name": "Updated", "phone": ""}, cookie)
    expect(status, 200)
    expect(json.loads(data)["phone"], None)
    assert headers["set-cookie"].startswith(cookie + ";")
    assert "Max-Age=10800" in headers["set-cookie"]
    expect(session_has_three_hours(), "t")
    status, _, data = request("PATCH", "/api/me", {"name": "Again"}, cookie)
    expect(status, 200)
    expect(json.loads(data)["phone"], None)
    sql("""
        INSERT INTO sessions (user_id, session_token, expires_at)
        SELECT id, 'expired-test-session', now() - interval '1 minute'
        FROM users WHERE email = 'test@example.test';
    """)
    status, headers, _ = request("GET", "/api/me", cookie="session=expired-test-session")
    expect(status, 401)
    assert "Max-Age=0" in headers["set-cookie"]
    expect(request("GET", "/api/cron/cleanup-sessions")[0], 401)
    expect(request("GET", "/api/cron/cleanup-sessions", authorization="Bearer wrong")[0], 401)
    expect(request("POST", "/api/cron/cleanup-sessions", authorization="Bearer test-cron-secret-1234")[0], 405)
    expect(sql("SELECT count(*) FROM sessions WHERE session_token = 'expired-test-session';"), "1")
    status, headers, data = request("GET", "/api/cron/cleanup-sessions", authorization="Bearer test-cron-secret-1234")
    expect(status, 200)
    expect(headers.get("cache-control"), "no-store")
    expect(json.loads(data)["deleted"], 1)
    expect(sql("SELECT count(*) FROM sessions WHERE session_token = 'expired-test-session';"), "0")
    expect(sql(f"SELECT count(*) FROM sessions WHERE session_token = '{token}';"), "1")
    expect(request("GET", "/api/me", cookie=cookie)[0], 200)
    status, headers, data = request("GET", f"/api/posts/{post_id}/attachments", cookie=cookie)
    expect(status, 200)
    expect(headers.get("cache-control"), "no-store")
    expect(json.loads(data)[0]["id"], attachment_id)
    status, headers, _ = request("GET", f"/api/attachments/{attachment_id}/download", cookie=cookie)
    expect(status, 302)
    signed_url = urlparse(headers["location"])
    expect(signed_url.hostname, "storage.googleapis.com")
    expect(signed_url.path, "/test-bucket/test/file.pdf")
    params = parse_qs(signed_url.query)
    assert "X-Goog-Signature" in params
    expect(params["X-Goog-Expires"], ["300"])
    expect(params["response-content-type"], ["application/pdf"])
    expect(params["response-content-disposition"], ['inline; filename="file.pdf"'])
    sql(f"UPDATE posts SET published = FALSE WHERE id = '{post_id}';")
    expect(request("GET", f"/api/posts/{post_id}")[0], 404)
    expect(request("GET", f"/api/attachments/{attachment_id}/download", cookie=cookie)[0], 404)
    expect(request("PATCH", "/api/admin/users/role", {"email": account["email"], "role": "admin"}, cookie)[0], 403)
    expect(request("GET", "/api/admin/users", cookie=cookie)[0], 403)
    expect(request("DELETE", "/api/admin/users", {"id": "missing"}, cookie)[0], 403)
    sql("UPDATE users SET role = 'admin' WHERE email = 'test@example.test';")
    sql("UPDATE users SET status = 'pending' WHERE email = 'test@example.test';")
    expect(request("GET", "/api/admin/users", cookie=cookie)[0], 403)
    expect(request("DELETE", "/api/admin/users", {"id": "missing"}, cookie)[0], 403)
    sql("UPDATE users SET status = 'active' WHERE email = 'test@example.test';")
    expect(request("GET", "/api/admin/users", cookie="session=invalid")[0], 401)
    status, headers, data = request("GET", "/api/admin/users", cookie=cookie)
    expect(status, 200)
    expect(headers.get("cache-control"), "no-store")
    listed = json.loads(data)["users"]
    assert listed and all(set(user) == {"id", "name", "email", "phone", "role", "status", "created_at"} for user in listed)
    admin_id = sql("SELECT id FROM users WHERE email = 'test@example.test';")
    expect(request("DELETE", "/api/admin/users", {"id": admin_id}, cookie)[0], 409)
    expect(request("DELETE", "/api/admin/users", {"id": ""}, cookie)[0], 400)
    expect(request("DELETE", "/api/admin/users", {"id": "not-found"}, cookie)[0], 404)
    sql("""
        INSERT INTO users (name, email, phone, password_hash, role, status)
        SELECT 'Victim', 'victim@example.test', phone, password_hash, 'admin', 'active'
        FROM users WHERE email = 'test@example.test';
        INSERT INTO sessions (user_id, session_token, expires_at)
        SELECT id, 'victim-session', now() + interval '1 day' FROM users WHERE email = 'victim@example.test';
    """)
    victim_id = sql("SELECT id FROM users WHERE email = 'victim@example.test';")
    expect(request("DELETE", "/api/admin/users", {"id": victim_id}, cookie)[0], 200)
    expect(sql("SELECT count(*) FROM sessions WHERE session_token = 'victim-session';"), "0")
    expect(request("GET", "/api/me", cookie="session=victim-session")[0], 401)
    expect(request("PATCH", "/api/admin/users/role", {"email": account["email"], "role": "user"}, cookie)[0], 409)
    sql("""
        INSERT INTO users (name, email, phone, password_hash, role, status)
        SELECT 'Other', 'other@example.test', phone, password_hash, 'admin', 'active'
        FROM users WHERE email = 'test@example.test';
    """)
    status, headers, _ = request("POST", "/api/login", {"email": "other@example.test", "password": account["password"]})
    expect(status, 200)
    other_cookie = headers["set-cookie"].split(";", 1)[0]
    with ThreadPoolExecutor(max_workers=2) as executor:
        first = executor.submit(request, "PATCH", "/api/admin/users/role",
                                {"email": "other@example.test", "role": "user"}, cookie)
        second = executor.submit(request, "PATCH", "/api/admin/users/role",
                                 {"email": account["email"], "role": "user"}, other_cookie)
        expect(sorted([first.result()[0], second.result()[0]]), [204, 403])
    expect(sql("SELECT count(*) FROM users WHERE role = 'admin';"), "1")
    expect(request("POST", "/api/logout", cookie=cookie)[0], 204)
    expect(request("GET", "/api/me", cookie=cookie)[0], 401)

    docker("run", "-d", "--name", unconfigured_app, "--network", network,
           "-p", "127.0.0.1::80", "ngoc-web-migration-test:local")
    unconfigured_port = int(docker("port", unconfigured_app, "80/tcp").rsplit(":", 1)[1])
    for _ in range(60):
        try:
            if request("GET", "/", target_port=unconfigured_port)[0] == 200:
                break
        except OSError:
            pass
        time.sleep(1)
    else:
        raise RuntimeError("Unconfigured application did not start")
    expect(request("GET", "/api/cron/cleanup-sessions", target_port=unconfigured_port,
                   authorization="Bearer test-cron-secret-1234")[0], 503)

    docker(
        "run", "-d", "--name", mail_app, "--network", network, "-p", "127.0.0.1::8080",
        "-e", "DATABASE_URL=postgresql://test:test@db:5432/test?sslmode=disable",
        "ngoc-web-migration-test-build:local",
        "java", "-cp", "target/test-classes:target/ngoc-web-1.0.0.jar", "ngocweb.TestMailServer",
    )
    mail_port = int(docker("port", mail_app, "8080/tcp").rsplit(":", 1)[1])
    for _ in range(60):
        try:
            if request("GET", "/capture", target_port=mail_port)[0] == 200:
                break
        except OSError:
            pass
        time.sleep(1)
    else:
        raise RuntimeError("Test mail server did not start")
    mail_account = {"name": "<Test>", "email": "mail@example.test", "phone": "123", "password": "password"}
    status, _, data = request("POST", "/api/register", mail_account, target_port=mail_port)
    expect(status, 201)
    expect(json.loads(data)["emailSent"], True)
    _, _, data = request("GET", "/capture", target_port=mail_port)
    captured = json.loads(data)
    expect(captured["calls"], 1)
    expect(captured["last"]["key"], "test-key")
    payload = captured["last"]["body"]
    expect(payload["sender"], {"email": "sender@example.test"})
    expect(payload["to"], [{"email": "mail@example.test"}])
    assert "&lt;Test&gt;" in payload["htmlContent"]
    verification = sql("SELECT verification_token FROM users WHERE email = 'mail@example.test';")
    assert "https://example.test/api/verify?token=" + verification in payload["htmlContent"]
    sql("UPDATE users SET verification_token_expires_at = now() - interval '1 hour' WHERE email = 'mail@example.test';")
    status, _, _ = request("POST", "/api/resend", {"email": "mail@example.test"}, target_port=mail_port)
    expect(status, 200)
    renewed = sql("SELECT verification_token FROM users WHERE email = 'mail@example.test';")
    assert renewed != verification and len(renewed) == 64
    _, _, data = request("GET", "/capture", target_port=mail_port)
    captured = json.loads(data)
    expect(captured["calls"], 2)
    assert renewed in captured["last"]["body"]["htmlContent"]
    expect(request("POST", "/api/resend", {"email": "mail@example.test"}, target_port=mail_port)[0], 200)
    expect(json.loads(request("GET", "/capture", target_port=mail_port)[2])["calls"], 2)
    sql("UPDATE users SET last_verification_email_sent_at = NULL WHERE email = 'mail@example.test';")
    expect(request("POST", "/api/resend", {"email": "mail@example.test"}, target_port=mail_port)[0], 200)
    expect(sql("SELECT verification_token FROM users WHERE email = 'mail@example.test';"), renewed)
    sql("UPDATE users SET last_verification_email_sent_at = NULL, verification_token = NULL, verification_token_expires_at = NULL WHERE email = 'mail@example.test';")
    expect(request("POST", "/api/resend", {"email": "mail@example.test"}, target_port=mail_port)[0], 200)
    renewed = sql("SELECT verification_token FROM users WHERE email = 'mail@example.test';")
    assert len(renewed) == 64
    sql("UPDATE users SET last_verification_email_sent_at = NULL, verification_token_expires_at = now() - interval '1 hour' WHERE email = 'mail@example.test';")
    expect(request("GET", "/status?code=401", target_port=mail_port)[0], 204)
    expect(request("POST", "/api/resend", {"email": "mail@example.test"}, target_port=mail_port)[0], 502)
    expect(sql("SELECT verification_token FROM users WHERE email = 'mail@example.test';"), renewed)
    expect(sql("SELECT last_verification_email_sent_at IS NULL FROM users WHERE email = 'mail@example.test';"), "t")
    failed_account = {"name": "Failure", "email": "failure@example.test", "phone": "123", "password": "password"}
    status, _, data = request("POST", "/api/register", failed_account, target_port=mail_port)
    expect(status, 201)
    expect(json.loads(data)["emailSent"], False)
    print("Integration tests passed")
except Exception:
    for container in (app, unconfigured_app, mail_app, database):
        logs = subprocess.run(["docker", "logs", container], text=True, capture_output=True)
        print(logs.stdout + logs.stderr, file=sys.stderr)
    raise
finally:
    docker("rm", "-f", app, unconfigured_app, mail_app, database, check=False)
    docker("network", "rm", network, check=False)
