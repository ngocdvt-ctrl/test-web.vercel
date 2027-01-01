# Building_Web_In_Cloud
ngoc-web – ProductionレベルのフルスタックWebアプリ

ngoc-web は、デモ用途ではなく実運用（production）を前提に設計・開発したフルスタックWebアプリケーションです。<br>
バックエンド・フロントエンド・セキュリティ・クラウドの理解力を総合的に示すことを目的としています。<br>

**🔧 技術スタック**<br>
Frontend: HTML / CSS / Vanilla JavaScript<br>
Backend: Java 21（JDK HTTP server、フレームワークなし）<br>
Database: PostgreSQL（Neon）<br>
メール送信: Brevo Transactional Email API<br>
認証: セッション方式（HTTP-only Cookie）<br>
Storage: Google Cloud Storage（Private + Signed URL v4）<br>
Deploy: Vercel<br>

## Chạy và triển khai

Backend dùng Java 21, Maven và JDK HTTP server, không dùng framework web. Các thư viện
PostgreSQL JDBC, bcrypt, Jackson và Google Cloud Storage xử lý tích hợp tương ứng.
Frontend vẫn ở `public`; toàn bộ HTTP được phục vụ từ cùng một container.

Để học code: `Main.java` khởi động HTTP server và phục vụ frontend; `Api.java`
định tuyến; `AuthApi.java` xử lý tài khoản và session; `PostsApi.java` xử lý bài
viết và tệp; `Database.java` kết nối PostgreSQL; `Mail.java` gửi email.

1. Kết nối repository với Vercel như hiện tại. Vercel sẽ build `Dockerfile.vercel` sau
   mỗi lần push. Container Runtime là **beta**; nếu project đã chọn một framework khác,
   chọn **Container** trong Vercel Project Settings. Runtime này dùng Fluid Compute.
2. Trong Vercel Project Settings → Environment Variables, cấu hình các biến sau cho
   từng môi trường cần dùng và redeploy khi thay đổi:
   - `DATABASE_URL`: URL PostgreSQL hiện có, ví dụ
     `postgresql://USER:PASSWORD@HOST/DB?sslmode=require`. Giữ cùng database để dùng
     tài khoản, session, bài viết và tệp hiện có.
   - `APP_BASE_URL`: URL HTTPS chính xác của ứng dụng, để tạo link xác nhận email.
   - `BREVO_API_KEY`, `MAIL_FROM`: gửi email xác nhận qua Brevo. `MAIL_FROM` phải
     là địa chỉ người gửi đã được xác minh trong Brevo. Cấu hình trong cả Preview
     và Production nếu cần; không commit khóa vào repository.
   - `GCS_BUCKET`, `GCS_SERVICE_ACCOUNT_JSON_B64`: bucket và JSON service account
     được mã hóa base64, dùng để tạo signed URL tải tệp.
   - `COOKIE_NAME`: tùy chọn, mặc định `session`; giữ giống cấu hình cũ.
   - `CRON_SECRET`: chuỗi ngẫu nhiên dài ít nhất 16 ký tự chữ và số, cấu hình cho
     Production để Vercel xác thực job dọn session. Không commit giá trị này.
   - `PORT`: tùy chọn; container mặc định dùng `80`. Nếu đặt biến này trên Vercel,
     cổng Java và cổng Vercel sẽ dùng giá trị đó.
3. Kiểm tra một Preview Deployment trước khi đưa lên production: đăng nhập bằng tài
   khoản cũ, đăng ký/xác nhận và gửi lại email, quản lý thành viên, xem bài viết và tải tệp. Dữ liệu production không
   tự được thay đổi schema khi deploy.

Session mới có hạn 3 giờ; mỗi lần `GET` hoặc `PATCH /api/me` thành công sẽ gia hạn
cả database và cookie thêm 3 giờ. Các session cũ giữ hạn hiện tại cho đến khi được
gia hạn hoặc hết hạn.

Vercel Cron gọi `/api/cron/cleanup-sessions` mỗi ngày lúc 03:00 UTC để xóa các
session đã hết hạn. Gói Hobby có thể chạy bất kỳ lúc nào trong khoảng 03:00–03:59 UTC.
Job chỉ chạy trên production; cần cấu hình `CRON_SECRET` **trước khi deploy**, rồi
kiểm tra Cron Jobs và log trên Vercel. Nếu thiếu secret, endpoint trả 503; nếu job
thất bại, Vercel không tự thử lại. Session hết hạn vẫn bị từ chối ngay cả khi chưa
được dọn. Job định kỳ có thể đánh thức Neon và phát sinh chi phí.

Các script trong `db` dành cho **database trống**, chạy theo thứ tự số. Chúng không
phải migration cho database đang sử dụng; không chạy lại trên production. Ngoại lệ:
`004_add_failed_login_count.sql` phải chạy một lần trên database đang dùng **trước khi
deploy**, nếu không đăng nhập sẽ lỗi. Tài khoản sai mật khẩu 5 lần bị khóa cho đến khi
chạy `UPDATE users SET failed_login_count = 0 WHERE email = '...';`. Các phiên bản
SQL cũ trong repository chưa đầy đủ so với API, vì vậy hãy đối chiếu schema database
hiện tại trước khi chuyển production, đặc biệt các cột `role`, `updated_at`,
`verification_token_expires_at`, `last_verification_email_sent_at` và bảng
`posts`, `attachments`.

Chạy thử với Docker (dùng database thử nghiệm riêng; không đưa secrets vào lệnh hoặc
Git):

```powershell
docker build --target build -f Dockerfile.vercel -t ngoc-web-migration-test-build:local .
docker build -f Dockerfile.vercel -t ngoc-web-migration-test:local .
python src\test\integration.py
```

Kiểm thử tạo PostgreSQL và ứng dụng trong container tạm rồi xóa chúng; URL GCS được
kiểm thử bằng khóa giả tạo tại chỗ và Brevo được giả lập cục bộ; không gửi yêu cầu
tới Google Cloud hoặc Brevo. Không cần
cung cấp thông tin database production. Muốn chạy ứng dụng cục bộ với database riêng,
truyền `DATABASE_URL` qua biến môi trường và đặt `NODE_ENV=development`; dùng
`PORT` tương ứng nếu không sử dụng cổng 80. Không commit `.env.local`.

[Tài liệu Container Runtime](https://vercel.com/docs/functions/runtimes/container) ·
[Hạn mức và giá Vercel Functions](https://vercel.com/docs/functions/usage-and-pricing)

**🔐 主な機能**<br>
ユーザー登録＋メール認証<br>
セキュアなログイン／ログアウト（bcrypt＋DBセッション）<br>
ロールベース認可（user / admin）<br>
管理者専用の会員一覧と他の会員の削除（本人の削除不可）<br>
Last Admin Guard を含む管理者フロー（production設計）<br>
ユーザー情報CRUD（CRU実装済み）<br>
ログイン必須のファイルダウンロード（Signed URL・非公開）<br>

**⭐ アピールポイント**<br>
Tokenではなく実運用向けセッション認証<br>
セキュリティ・クラウドストレージ・REST API・DB設計を理解<br>
Race condition を考慮した実装<br>
実際に本番環境で動作可能（デモ可）
