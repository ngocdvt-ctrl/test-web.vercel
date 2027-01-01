-- Consecutive failed logins. The account is locked once the count reaches 5.
-- Unlock: UPDATE users SET failed_login_count = 0 WHERE email = 'user@example.com';
-- Safe to run on an existing database.
ALTER TABLE users ADD COLUMN IF NOT EXISTS failed_login_count INTEGER NOT NULL DEFAULT 0;
