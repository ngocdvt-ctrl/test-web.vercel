package ngocweb;

import at.favre.lib.crypto.bcrypt.BCrypt;
import at.favre.lib.crypto.bcrypt.LongPasswordStrategies;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class AuthApi {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int SESSION_SECONDS = 3 * 60 * 60;
    private static final int MAX_LOGIN_ATTEMPTS = 5;
    private static final String LOCKED_MESSAGE =
            "ログインに5回失敗したため、このメールアドレスはロックされました。管理者にお問い合わせください。";
    private AuthApi() {}

    static String cookieName() {
        return System.getenv().getOrDefault("COOKIE_NAME", "session");
    }

    private static void setCookie(HttpExchange exchange, String value, int age) {
        boolean secure = "production".equals(System.getenv("NODE_ENV")) || System.getenv("VERCEL") != null;
        exchange.getResponseHeaders().set("Set-Cookie", cookieName() + "=" + value
                + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + age + (secure ? "; Secure" : ""));
    }

    private static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static void message(HttpExchange exchange, int status, String message) throws IOException {
        Http.json(exchange, status, Map.of("message", message));
    }

    @FunctionalInterface
    interface VerificationMailer {
        void send(HttpExchange exchange, String email, String name, String token, String subject)
                throws IOException, InterruptedException;
    }

    static void login(HttpExchange exchange) throws Exception {
        if (!Api.method(exchange, "POST")) return;
        Map<String, Object> input = Http.body(exchange);
        String email = Api.string(input.get("email")).trim().toLowerCase(Locale.ROOT);
        String password = Api.string(input.get("password"));
        if (email.isEmpty() || password.isEmpty()) {
            message(exchange, 400, "メールアドレスとパスワードを入力してください");
            return;
        }
        try (Connection db = Database.connect();
             PreparedStatement query = db.prepareStatement("SELECT id, password_hash, status, role FROM users WHERE email = ? LIMIT 1")) {
            query.setString(1, email);
            try (ResultSet user = query.executeQuery()) {
                if (!user.next()) {
                    message(exchange, 401, "メールアドレスまたはパスワードが違います");
                    return;
                }
                if (!"active".equals(user.getString("status"))) {
                    message(exchange, 403, "メール認証が完了していません");
                    return;
                }
                Object userId = user.getObject("id");
                // Count before checking the password, so parallel requests cannot exceed the limit.
                int attempt = countLoginAttempt(db, userId);
                if (attempt == 0) {
                    message(exchange, 423, LOCKED_MESSAGE);
                    return;
                }
                if (!BCrypt.verifyer(null, LongPasswordStrategies.truncate(BCrypt.Version.VERSION_2A))
                        .verify(password.toCharArray(), user.getString("password_hash")).verified) {
                    if (attempt >= MAX_LOGIN_ATTEMPTS) {
                        message(exchange, 423, LOCKED_MESSAGE);
                    } else {
                        message(exchange, 401, "メールアドレスまたはパスワードが違います（残り"
                                + (MAX_LOGIN_ATTEMPTS - attempt) + "回）");
                    }
                    return;
                }
                resetLoginAttempts(db, userId);
                String session = token();
                try (PreparedStatement insert = db.prepareStatement(
                        "INSERT INTO sessions (user_id, session_token, expires_at) VALUES (?, ?, now() + ? * interval '1 second')")) {
                    insert.setObject(1, user.getObject("id"));
                    insert.setString(2, session);
                    insert.setInt(3, SESSION_SECONDS);
                    insert.executeUpdate();
                }
                setCookie(exchange, session, SESSION_SECONDS);
                Http.json(exchange, 200, Map.of("message", "ログイン成功", "role", user.getString("role")));
            }
        }
    }

    /** Returns the number of this attempt, or 0 if the account is already locked. */
    private static int countLoginAttempt(Connection db, Object userId) throws SQLException {
        try (PreparedStatement count = db.prepareStatement("""
                UPDATE users SET failed_login_count = failed_login_count + 1
                WHERE id = ? AND failed_login_count < ?
                RETURNING failed_login_count
                """)) {
            count.setObject(1, userId);
            count.setInt(2, MAX_LOGIN_ATTEMPTS);
            try (ResultSet rows = count.executeQuery()) {
                return rows.next() ? rows.getInt(1) : 0;
            }
        }
    }

    private static void resetLoginAttempts(Connection db, Object userId) throws SQLException {
        try (PreparedStatement update = db.prepareStatement("UPDATE users SET failed_login_count = 0 WHERE id = ?")) {
            update.setObject(1, userId);
            update.executeUpdate();
        }
    }

    static void logout(HttpExchange exchange) throws Exception {
        if (!Api.method(exchange, "POST")) return;
        try {
            String session = Http.cookie(exchange, cookieName());
            if (session != null) {
                try (Connection db = Database.connect();
                     PreparedStatement delete = db.prepareStatement("DELETE FROM sessions WHERE session_token = ?")) {
                    delete.setString(1, session);
                    delete.executeUpdate();
                }
            }
        } finally {
            setCookie(exchange, "", 0);
        }
        Http.empty(exchange, 204);
    }

    static void register(HttpExchange exchange) throws Exception {
        register(exchange, Mail::send);
    }

    static void register(HttpExchange exchange, VerificationMailer mailer) throws Exception {
        if (!Api.method(exchange, "POST")) return;
        String reqId = "reg-" + UUID.randomUUID();
        Map<String, Object> input = Http.body(exchange);
        String name = Api.string(input.get("name"));
        String email = Api.string(input.get("email")).trim().toLowerCase(Locale.ROOT);
        String phone = Api.string(input.get("phone"));
        String password = Api.string(input.get("password"));
        if (name.isEmpty() || email.isEmpty() || phone.isEmpty() || password.isEmpty()) {
            Http.json(exchange, 400, Map.of("message", "必須項目が不足しています", "reqId", reqId));
            return;
        }
        String verification = token();
        String hash = BCrypt.with(LongPasswordStrategies.truncate(BCrypt.Version.VERSION_2A))
                .hashToString(10, password.toCharArray());
        try (Connection db = Database.connect();
             PreparedStatement insert = db.prepareStatement("""
                     INSERT INTO users (name, email, phone, password_hash, role, status, verification_token,
                       verification_token_expires_at, created_at, updated_at)
                     VALUES (?, ?, ?, ?, 'user', 'pending', ?, now() + interval '1 hour', now(), now())
                     ON CONFLICT (email) DO NOTHING
                     """)) {
            insert.setString(1, name);
            insert.setString(2, email);
            insert.setString(3, phone);
            insert.setString(4, hash);
            insert.setString(5, verification);
            if (insert.executeUpdate() == 0) {
                Http.json(exchange, 409, Map.of("message", "このメールアドレスは既に登録されています", "reqId", reqId));
                return;
            }
        }
        boolean sent = false;
        try {
            mailer.send(exchange, email, name, verification, "【ngoc-web registration】メールアドレス確認");
            sent = true;
        } catch (IOException e) {
            System.err.println("Registration email failed (" + reqId + "): " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Registration email interrupted (" + reqId + ")");
        }
        Http.json(exchange, 201, Map.of("message", sent ? "仮登録が完了しました。確認メールをご確認ください。"
                : "仮登録が完了しました。確認メールが届かない場合は再送してください。", "emailSent", sent, "reqId", reqId));
    }

    static void verify(HttpExchange exchange) throws Exception {
        if (!Api.method(exchange, "GET")) return;
        String verification = Http.query(exchange, "token");
        if (verification == null || verification.isBlank()) {
            Http.text(exchange, 400, "無効なリンクです");
            return;
        }
        try (Connection db = Database.connect();
             PreparedStatement update = db.prepareStatement("""
                     UPDATE users SET status = 'active', email_verified_at = now(), verification_token = NULL,
                       verification_token_expires_at = NULL, updated_at = now()
                     WHERE verification_token = ? AND status = 'pending' AND verification_token_expires_at >= now()
                     """)) {
            update.setString(1, verification);
            if (update.executeUpdate() == 0) {
                Http.text(exchange, 400, "無効または期限切れのリンクです");
            } else {
                Http.redirect(exchange, "/register-success.html");
            }
        }
    }

    static void resend(HttpExchange exchange) throws Exception {
        resend(exchange, Mail::send, Mail.configured());
    }

    static void resend(HttpExchange exchange, VerificationMailer mailer, boolean configured) throws Exception {
        if (!Api.method(exchange, "POST")) return;
        String reqId = "resend-" + UUID.randomUUID();
        String email = Api.string(Http.body(exchange).get("email")).trim().toLowerCase(Locale.ROOT);
        if (email.isEmpty()) {
            Http.json(exchange, 400, Map.of("message", "メールアドレスが不正です", "reqId", reqId));
            return;
        }
        if (!configured) {
            Http.json(exchange, 500, Map.of("message", "メール送信設定が未完了です（BREVO_API_KEY / MAIL_FROM を確認してください）", "reqId", reqId));
            return;
        }
        try (Connection db = Database.connect()) {
            db.setAutoCommit(false);
            try (PreparedStatement query = db.prepareStatement("""
                    SELECT id, name, status, verification_token, verification_token_expires_at,
                      last_verification_email_sent_at FROM users WHERE email = ? FOR UPDATE
                    """)) {
                query.setString(1, email);
                try (ResultSet user = query.executeQuery()) {
                    if (!user.next() || !"pending".equals(user.getString("status"))) {
                        db.commit();
                        Http.json(exchange, 200, Map.of("message", "OK", "reqId", reqId));
                        return;
                    }
                    var last = user.getTimestamp("last_verification_email_sent_at");
                    long elapsed = last == null ? 60 : (Instant.now().toEpochMilli() - last.toInstant().toEpochMilli()) / 1000;
                    if (elapsed < 60) {
                        db.commit();
                        Http.json(exchange, 200, Map.of("message", "OK", "cooldownRemainingSec", 60 - elapsed, "reqId", reqId));
                        return;
                    }
                    String verification = user.getString("verification_token");
                    Timestamp expires = user.getTimestamp("verification_token_expires_at");
                    if (verification == null || verification.isBlank() || expires == null || !expires.toInstant().isAfter(Instant.now())) {
                        verification = token();
                        expires = Timestamp.from(Instant.now().plusSeconds(3600));
                    }
                    try {
                        mailer.send(exchange, email, user.getString("name"), verification,
                                "【ngoc-web registration再送】メールアドレス確認");
                    } catch (IOException e) {
                        db.rollback();
                        System.err.println("Resend email failed (" + reqId + "): " + e.getMessage());
                        Http.json(exchange, 502, Map.of("message", "メール送信に失敗しました（Brevo）", "reqId", reqId));
                        return;
                    }
                    try (PreparedStatement update = db.prepareStatement(
                            "UPDATE users SET verification_token = ?, verification_token_expires_at = ?, last_verification_email_sent_at = now(), updated_at = now() WHERE id = ?")) {
                        update.setString(1, verification);
                        update.setTimestamp(2, expires);
                        update.setObject(3, user.getObject("id"));
                        update.executeUpdate();
                    }
                    db.commit();
                    Http.json(exchange, 200, Map.of("message", "確認メールを送信しました", "cooldownRemainingSec", 60, "reqId", reqId));
                }
            } catch (Exception e) {
                db.rollback();
                throw e;
            }
        }
    }

    static void me(HttpExchange exchange) throws Exception {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (!Api.method(exchange, "GET, PATCH")) return;
        String session = Http.cookie(exchange, cookieName());
        if (session == null || session.isEmpty()) {
            message(exchange, 401, "ログインしていません");
            return;
        }
        Map<String, Object> input = exchange.getRequestMethod().equals("PATCH") ? Http.body(exchange) : Map.of();
        if (exchange.getRequestMethod().equals("PATCH")) {
            Object name = input.get("name");
            if (!(name instanceof String n) || n.trim().isEmpty() || n.length() > 100) {
                message(exchange, 400, "名前が不正です（1〜100文字）");
                return;
            }
            Object phone = input.get("phone");
            if (input.containsKey("phone") && phone != null && (!(phone instanceof String p) || p.trim().length() > 30)) {
                message(exchange, 400, "電話番号が不正です（最大30文字）");
                return;
            }
        }
        try (Connection db = Database.connect()) {
            db.setAutoCommit(false);
            try {
                Map<String, Object> user = findUser(db, session, true);
                if (user == null) {
                    db.rollback();
                    setCookie(exchange, "", 0);
                    message(exchange, 401, "セッションが無効です");
                    return;
                }
                if (!"active".equals(user.get("status"))) {
                    db.rollback();
                    setCookie(exchange, "", 0);
                    message(exchange, 403, "アカウントが有効ではありません");
                    return;
                }
                if (exchange.getRequestMethod().equals("PATCH")) {
                    boolean hasPhone = input.containsKey("phone");
                    String phone = input.get("phone") instanceof String p ? p.trim() : null;
                    if (phone != null && phone.isEmpty()) phone = null;
                    try (PreparedStatement update = db.prepareStatement(hasPhone
                            ? "UPDATE users SET name = ?, phone = ?, updated_at = now() WHERE id = ?"
                            : "UPDATE users SET name = ?, updated_at = now() WHERE id = ?")) {
                        String name = ((String) input.get("name")).trim();
                        update.setString(1, name);
                        if (hasPhone) update.setString(2, phone);
                        update.setObject(hasPhone ? 3 : 2, user.get("id"));
                        update.executeUpdate();
                        user.put("name", name);
                        if (hasPhone) user.put("phone", phone);
                    }
                }
                try (PreparedStatement refresh = db.prepareStatement(
                        "UPDATE sessions SET expires_at = now() + ? * interval '1 second' WHERE session_token = ?")) {
                    refresh.setInt(1, SESSION_SECONDS);
                    refresh.setString(2, session);
                    refresh.executeUpdate();
                }
                db.commit();
                setCookie(exchange, session, SESSION_SECONDS);
                user.remove("status");
                Http.json(exchange, 200, user);
            } catch (Exception e) {
                db.rollback();
                throw e;
            }
        }
    }

    private static Map<String, Object> findUser(Connection db, String session, boolean lock) throws SQLException {
        try (PreparedStatement query = db.prepareStatement("""
                SELECT u.id, u.name, u.email, u.phone, u.role, u.status
                FROM sessions s JOIN users u ON u.id = s.user_id
                WHERE s.session_token = ? AND s.expires_at > now()
                """ + (lock ? " FOR UPDATE" : ""))) {
            query.setString(1, session);
            try (ResultSet result = query.executeQuery()) {
                if (!result.next()) return null;
                Map<String, Object> user = new LinkedHashMap<>();
                for (String column : new String[] {"id", "name", "email", "phone", "role", "status"}) {
                    user.put(column, result.getObject(column));
                }
                return user;
            }
        }
    }

    static void users(HttpExchange exchange) throws Exception {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (!Api.method(exchange, "GET, DELETE")) return;
        String session = Http.cookie(exchange, cookieName());
        if (session == null || session.isEmpty()) {
            message(exchange, 401, "ログインしていません");
            return;
        }
        boolean deleting = exchange.getRequestMethod().equals("DELETE");
        String id = deleting ? Api.string(Http.body(exchange).get("id")).trim() : "";
        if (deleting && id.isEmpty()) {
            message(exchange, 400, "会員IDが不正です");
            return;
        }
        try (Connection db = Database.connect()) {
            db.setAutoCommit(false);
            try {
                if (deleting) lockAdminChanges(db);
                Map<String, Object> caller = findUser(db, session, deleting);
                if (caller == null) {
                    db.rollback();
                    message(exchange, 401, "セッションが無効です");
                    return;
                }
                if (!"active".equals(caller.get("status")) || !"admin".equals(caller.get("role"))) {
                    db.rollback();
                    message(exchange, 403, "アクセス権限がありません");
                    return;
                }
                if (deleting) {
                    if (caller.get("id").toString().equals(id)) {
                        db.rollback();
                        message(exchange, 409, "自分自身を削除することはできません");
                        return;
                    }
                    try (PreparedStatement removeSessions = db.prepareStatement("DELETE FROM sessions WHERE user_id::text = ?");
                         PreparedStatement removeUser = db.prepareStatement("DELETE FROM users WHERE id::text = ?")) {
                        removeSessions.setString(1, id);
                        removeSessions.executeUpdate();
                        removeUser.setString(1, id);
                        if (removeUser.executeUpdate() == 0) {
                            db.rollback();
                            message(exchange, 404, "会員が見つかりません");
                            return;
                        }
                    }
                    db.commit();
                    message(exchange, 200, "会員を削除しました");
                    return;
                }
                var users = new ArrayList<Map<String, Object>>();
                try (PreparedStatement query = db.prepareStatement(
                        "SELECT id, name, email, phone, role, status, created_at FROM users ORDER BY created_at DESC, email ASC");
                     ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        Map<String, Object> user = new LinkedHashMap<>();
                        for (String column : new String[] {"id", "name", "email", "phone", "role", "status"}) {
                            user.put(column, rows.getObject(column));
                        }
                        Timestamp createdAt = rows.getTimestamp("created_at");
                        user.put("created_at", createdAt == null ? null : createdAt.toInstant().toString());
                        users.add(user);
                    }
                }
                db.commit();
                Http.json(exchange, 200, Map.of("users", users));
            } catch (Exception e) {
                db.rollback();
                throw e;
            }
        }
    }

    private static void lockAdminChanges(Connection db) throws SQLException {
        try (PreparedStatement lock = db.prepareStatement("SELECT pg_advisory_xact_lock(76110426)")) {
            lock.execute();
        }
    }

    static void role(HttpExchange exchange) throws Exception {
        if (!Api.method(exchange, "PATCH")) return;
        String session = Http.cookie(exchange, cookieName());
        if (session == null || session.isEmpty()) {
            Http.empty(exchange, 401);
            return;
        }
        Map<String, Object> input = Http.body(exchange);
        String email = Api.string(input.get("email"));
        String role = Api.string(input.get("role"));
        if (!email.contains("@") || (!role.equals("user") && !role.equals("admin"))) {
            Http.empty(exchange, 400);
            return;
        }
        try (Connection db = Database.connect()) {
            db.setAutoCommit(false);
            try {
                lockAdminChanges(db);
                Map<String, Object> caller = findUser(db, session, true);
                if (caller == null) {
                    db.rollback();
                    setCookie(exchange, "", 0);
                    Http.empty(exchange, 401);
                    return;
                }
                if (!"active".equals(caller.get("status")) || !"admin".equals(caller.get("role"))) {
                    db.rollback();
                    Http.empty(exchange, 403);
                    return;
                }
                try (PreparedStatement query = db.prepareStatement("SELECT id, role FROM users WHERE email = ? FOR UPDATE")) {
                    query.setString(1, email);
                    try (ResultSet target = query.executeQuery()) {
                        if (!target.next()) {
                            db.rollback();
                            Http.empty(exchange, 404);
                            return;
                        }
                        Object id = target.getObject("id");
                        if (id.equals(caller.get("id")) && !role.equals("admin")) {
                            db.rollback();
                            Http.empty(exchange, 409);
                            return;
                        }
                        if ("admin".equals(target.getString("role")) && !role.equals("admin")) {
                            try (PreparedStatement count = db.prepareStatement("SELECT count(*) FROM users WHERE role = 'admin'");
                                 ResultSet rows = count.executeQuery()) {
                                rows.next();
                                if (rows.getInt(1) <= 1) {
                                    db.rollback();
                                    Http.empty(exchange, 409);
                                    return;
                                }
                            }
                        }
                        try (PreparedStatement update = db.prepareStatement("UPDATE users SET role = ?, updated_at = now() WHERE id = ?")) {
                            update.setString(1, role);
                            update.setObject(2, id);
                            update.executeUpdate();
                        }
                    }
                }
                db.commit();
                Http.empty(exchange, 204);
            } catch (Exception e) {
                db.rollback();
                throw e;
            }
        }
    }
}
