-- ============================================================
-- ChatServerProject - database schema (SQLite dialect)
-- Exactly the schema required by the assignment. The server also
-- creates these tables automatically at start-up (IF NOT EXISTS),
-- so running this file manually is optional:
--   sqlite3 chat.db < schema.sql
-- ============================================================

CREATE TABLE IF NOT EXISTS users(
    id       INTEGER PRIMARY KEY AUTOINCREMENT,
    username TEXT,
    password TEXT          -- SHA-256 hex digest of the password
);

CREATE TABLE IF NOT EXISTS messages(
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id    INTEGER,    -- references users.id
    room       TEXT,       -- room name the message was sent to
    content    TEXT,       -- the message text
    created_at INTEGER     -- Unix epoch milliseconds
);
