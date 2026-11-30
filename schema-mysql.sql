-- ============================================================
-- ChatServerProject - database schema (MySQL dialect, Lecture 06)
-- For the optional MySQL profile:
--   1. mysql> CREATE DATABASE chatdb CHARACTER SET utf8mb4;
--   2. mysql -u root -p chatdb < schema-mysql.sql
--   3. start the server with the MySQL connection, e.g.:
--        CHAT_DB_URL="jdbc:mysql://localhost:3306/chatdb" \
--        CHAT_DB_USER=root CHAT_DB_PASS=password \
--        java -cp out:lib/sqlite-jdbc-3.45.1.0.jar:lib/slf4j-api-2.0.13.jar:lib/mysql-connector-j-8.4.0.jar chat.Server
--      (download mysql-connector-j from Maven Central, Lecture 06 step 1)
-- ============================================================

CREATE TABLE IF NOT EXISTS users(
    id       INTEGER      NOT NULL AUTO_INCREMENT,
    username VARCHAR(50)  NOT NULL,
    password VARCHAR(64)  NOT NULL,          -- SHA-256 hex digest
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_username (username)
);

CREATE TABLE IF NOT EXISTS messages(
    id         INTEGER     NOT NULL AUTO_INCREMENT,
    user_id    INTEGER     NOT NULL,
    room       VARCHAR(50) NOT NULL,
    content    TEXT        NOT NULL,
    created_at BIGINT      NOT NULL,           -- Unix epoch milliseconds
    PRIMARY KEY (id),
    KEY idx_messages_room (room)
);
