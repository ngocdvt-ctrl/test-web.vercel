# Kiến trúc chương trình ngoc-web (Java backend)

## 1. Tổng quan

Một chương trình Java 21 duy nhất, chạy trong một container, vừa phục vụ trang web tĩnh
(`public/`) vừa phục vụ API (`/api/...`). Không dùng web framework (không có Spring).

```mermaid
flowchart LR
    B[Trình duyệt] -->|HTTPS| V[Vercel Container]
    subgraph V[Vercel Container]
        M[Main.java] -->|đường dẫn khác| S[(public/ HTML, CSS, JS)]
        M -->|/api/...| A[Api.java]
        A --> AU[AuthApi.java]
        A --> P[PostsApi.java]
    end
    AU --> DB[(PostgreSQL - Neon)]
    P --> DB
    AU --> ML[Mail.java] --> BR[Brevo API]
    P --> GCS[Google Cloud Storage]
```

Luồng triển khai: `git push` → GitHub → Vercel đọc `Dockerfile.vercel` → Maven build ra
file `.jar` → chạy container.

## 2. Cây thư mục

```
JV_Backend/
├─ src/
│  ├─ main/java/ngocweb/       ← mã nguồn backend
│  └─ test/                    ← kiểm thử
├─ public/                     ← giao diện (frontend)
├─ db/                         ← script tạo bảng cho database trống
├─ pom.xml                     ← Khai báo thư viện cần có và quy tắc để Maven build ra file .jar
├─ Dockerfile.vercel           ← Chỉ dẫn dựng môi trường, lấy file .jar cùng các phần đi kèm (như public/ chứa HTML/CSS/JS) đặt cùng vào trong một container/image rồi khởi chạy trên Vercel.
├─ .dockerignore / .gitignore  ← file không đưa vào image / Git
├─ README.md                   ← hướng dẫn chạy, triển khai, biến môi trường
└─ ARCHITECTURE.md             ← tài liệu này
```

`target/`, `.env.local`, `.vercel/`, `.github/` chỉ có ở máy local, Git bỏ qua.

## 3. Backend: file nào làm gì

| File | Nhiệm vụ | So với Spring Boot |
|---|---|---|
| [Main.java](src/main/java/ngocweb/Main.java) | Điểm khởi động. Mở HTTP server (mỗi request một virtual thread), trả file tĩnh, chặn path traversal, bắt lỗi chung (500) | Tomcat + `@ControllerAdvice` |
| [Api.java](src/main/java/ngocweb/Api.java) | Định tuyến URL sang hàm xử lý, kiểm tra HTTP method (405), lỗi 400/404 | `DispatcherServlet`, `@RequestMapping` |
| [AuthApi.java](src/main/java/ngocweb/AuthApi.java) | Đăng ký, xác nhận email, gửi lại, đăng nhập, đăng xuất, thông tin cá nhân, quản trị thành viên | Controller + Service + Spring Security |
| [PostsApi.java](src/main/java/ngocweb/PostsApi.java) | Xem bài viết, danh sách tệp đính kèm, tạo signed URL để tải tệp | Controller + Service |
| [Database.java](src/main/java/ngocweb/Database.java) | Đổi `DATABASE_URL` sang dạng JDBC và cho mượn kết nối từ connection pool (HikariCP, tối đa 10) | `DataSource` |
| [Http.java](src/main/java/ngocweb/Http.java) | Tiện ích: đọc/ghi JSON, cookie, query string, redirect; giới hạn body 1 MB | `@RequestBody`, `ResponseEntity` |
| [Mail.java](src/main/java/ngocweb/Mail.java) | Soạn và gửi email xác nhận qua Brevo | `JavaMailSender` |

SQL được viết trực tiếp bằng JDBC `PreparedStatement` trong `AuthApi` và `PostsApi`
(không có lớp Repository hay ORM riêng).

## 4. Danh sách API

| Method | URL | Chức năng | Quyền |
|---|---|---|---|
| POST | `/api/register` | Tạo tài khoản `pending`, gửi email xác nhận | Ai cũng được |
| GET | `/api/verify?token=` | Kích hoạt tài khoản | Ai có link |
| POST | `/api/resend` | Gửi lại email (chờ 60 giây giữa 2 lần) | Ai cũng được |
| POST | `/api/login` | Đăng nhập, cấp cookie session; sai 5 lần thì khóa tài khoản (423) | Tài khoản `active` |
| POST | `/api/logout` | Xóa session và cookie | Không bắt buộc |
| GET / PATCH | `/api/me` | Xem / sửa tên, số điện thoại; gia hạn session | Đăng nhập |
| GET / DELETE | `/api/admin/users` | Xem danh sách / xóa thành viên | Admin |
| PATCH | `/api/admin/users/role` | Đổi role| Admin |
| GET | `/api/posts/{id}` | Xem bài viết đã publish | Ai cũng được |
| GET | `/api/posts/{id}/attachments` | Danh sách tệp | Đăng nhập |
| GET | `/api/attachments/{id}/download` | Chuyển hướng tới signed URL (hạn 5 phút) | Đăng nhập |

## 5. Frontend (`public/`)

| File | Nhiệm vụ |
|---|---|
| `index.html` + `script.js` | Trang chủ, nút đăng nhập/đăng xuất theo trạng thái (`post.html` dùng chung nút này) |
| `register.html` | Form đăng ký và bước xác nhận (cùng một trang), gọi `/api/register`; mật khẩu không lưu vào trình duyệt |
| `register-pending.html` | Chờ xác nhận email, nút gửi lại |
| `register-success.html` | Trang hiện ra sau khi xác nhận thành công |
| `login.html` | Đăng nhập, quay lại trang trong `?next=` (chỉ đường dẫn nội bộ) |
| `dashboard.html` + `auth.js` | Trang cá nhân; admin có thêm phần quản lý thành viên |
| `post.html` | Xem bài viết và tải tệp |
| `base.css`, `style.css`, `auth.css` | Giao diện (chung, trang chủ, các trang tài khoản) |

## 6. Database

```mermaid
erDiagram
    users ||--o{ sessions : "có"
    posts ||--o{ attachments : "có"
    users {
        uuid id
        text email
        text password_hash
        varchar role
        varchar status
    }
    sessions {
        uuid user_id
        text session_token
        timestamp expires_at
    }
    posts {
        uuid id
        text title
        boolean published
    }
    attachments {
        uuid post_id
        text filename
        text storage_key
    }
```

Script trong `db/` (`001` users, `002` sessions, `003` posts + attachments) chỉ dành cho database trống, không tự chạy khi deploy.
Riêng `004` (cột `users.failed_login_count`: số lần đăng nhập sai liên tiếp) phải chạy một lần trên database đang dùng.
Mở khóa: `UPDATE users SET failed_login_count = 0 WHERE email = '...';`

## 7. Hai luồng quan trọng

### Đăng ký

```mermaid
sequenceDiagram
    participant B as Trình duyệt
    participant J as AuthApi
    participant D as PostgreSQL
    participant M as Brevo
    B->>J: POST /api/register
    J->>D: INSERT user (pending, token hạn 1 giờ)
    J->>M: Gửi email chứa link
    J-->>B: 201
    B->>J: GET /api/verify?token=...
    J->>D: UPDATE status = active
    J-->>B: 302 register-success.html
```

### Đăng nhập

```mermaid
sequenceDiagram
    participant B as Trình duyệt
    participant J as AuthApi
    participant D as PostgreSQL
    B->>J: POST /api/login
    J->>D: SELECT user theo email (đã đổi thành chữ thường)
    J->>D: tăng users.failed_login_count (đủ 5 thì trả 423)
    J->>J: kiểm tra status và bcrypt
    J->>D: đúng mật khẩu: xóa bộ đếm, INSERT session (3 giờ)
    J-->>B: Set-Cookie (HttpOnly, SameSite=Lax)
    B->>J: GET /api/me (kèm cookie)
    J->>D: JOIN sessions và users, gia hạn session thêm 3 giờ
    J-->>B: thông tin + role, Set-Cookie mới (3 giờ)
```

## 8. Thư viện, biến môi trường, kiểm thử

| Thư viện | Dùng để |
|---|---|
| `postgresql` | JDBC driver |
| `HikariCP` + `slf4j-simple` | Connection pool và log của nó |
| `jackson-databind` | JSON |
| `bcrypt` (at.favre.lib) | Hash mật khẩu |
| `google-cloud-storage` | Signed URL |

Biến môi trường: `DATABASE_URL`, `APP_BASE_URL`, `BREVO_API_KEY`, `MAIL_FROM`,
`GCS_BUCKET`, `GCS_SERVICE_ACCOUNT_JSON_B64`, `COOKIE_NAME`, `CRON_SECRET`, `PORT`
(chi tiết trong [README.md](README.md)).

Kiểm thử: [integration.py](src/test/integration.py) dựng PostgreSQL và ứng dụng trong container tạm rồi gọi API; [TestMailServer.java](src/test/java/ngocweb/TestMailServer.java)
giả lập Brevo.

## 9. Câu hỏi phỏng vấn có thể gặp

**Điểm mạnh nên nói:**
- `PreparedStatement` chống SQL injection.
- bcrypt hash một chiều, không lưu mật khẩu gốc trong database.
- Session lưu ở database nên thu hồi được ngay; cookie `HttpOnly` chống JS đọc trộm.
- Transaction, `FOR UPDATE` và advisory lock tránh race condition.
- Chống dò mật khẩu: sai 5 lần liên tiếp thì khóa tài khoản. Bộ đếm được tăng bằng một câu
  `UPDATE ... WHERE failed_login_count < 5 RETURNING` trước khi kiểm tra mật khẩu, nên gửi nhiều
  request song song cũng không vượt được giới hạn.
- Bộ đếm lưu ở database chứ không ở RAM, nên vẫn đúng khi container khởi động lại hoặc chạy nhiều bản.
- Email được đổi thành chữ thường khi đăng ký và đăng nhập, thống nhất một quy tắc.
- Connection pool (HikariCP): dùng lại kết nối thay vì mở mới cho mỗi request; không giữ kết nối
  rảnh lâu để Neon có thể tạm ngủ.
- Mật khẩu không lưu vào `sessionStorage`: bước xác nhận đăng ký nằm trong cùng trang, mật khẩu chỉ
  ở trong bộ nhớ của trang, giảm rủi ro bị đọc trộm nếu có XSS.
- Chống Open Redirect: sau khi đăng nhập thành công, `?next=` chỉ được dùng nếu là đường dẫn nội bộ
  (bắt đầu bằng `/`, không phải `//`, và cùng origin).

**Câu hỏi hay gặp và ý trả lời:**

| Câu hỏi | Ý trả lời |
|---|---|
| Vì sao không đếm số lần sai trong RAM? | Vercel có thể chạy nhiều container và tắt khi rảnh, bộ đếm sẽ lệch hoặc mất |
| Vì sao tăng bộ đếm trước khi kiểm tra mật khẩu? | Nếu kiểm tra trước, nhiều request song song cùng thấy "chưa đủ 5 lần" (race condition) |
| Connection pool giải quyết gì? | Mở kết nối mới tốn thời gian (TCP, TLS, xác thực) và database giới hạn số kết nối |
| `/\evil.example` nguy hiểm ở đâu? | Trình duyệt coi `\` như `/`, nên phải so sánh origin sau khi phân tích URL |

**Hạn chế nên biết (có thể cải tiến để luyện tập):**
- Chưa tách lớp Controller / Service / Repository; `AuthApi.java` đang làm quá nhiều việc.
- Khóa vĩnh viễn: người khác biết email có thể cố tình nhập sai để khóa tài khoản (DoS). Có thể
  khóa tạm thời, giới hạn theo IP hoặc mở khóa qua email.
- Chưa có nút mở khóa cho admin hay chức năng đặt lại mật khẩu; hiện phải mở khóa bằng SQL.
- Thông báo "còn N lần", 403, 423 và lỗi 409 khi đăng ký cho biết email nào đã tồn tại.
- Session hết hạn được Vercel Cron dọn mỗi ngày; nếu job thất bại, bản ghi vẫn còn
  đến lần chạy thành công tiếp theo, nhưng session đã hết hạn không thể xác thực.

Thứ tự đọc code gợi ý: `Main` → `Api` → `Http` → `Database` → `AuthApi.login` →
`AuthApi.register` → `PostsApi` → `Mail`.
