package chat.db;

import chat.ChatMessage;
import chat.User;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.locks.ReentrantLock;

/**
 * All database access of the chat server (Lecture 06: JDBC).
 *
 * Workflow taught in the lecture, applied here:
 *   Load driver -> Connect -> Prepare statement -> Execute -> Process ResultSet -> Close.
 *
 * Lecture 06 best practices that are implemented:
 *   - PreparedStatement with ? parameters everywhere (prevents SQL injection);
 *   - try-with-resources so Connection / Statement / ResultSet are always closed;
 *   - credentials come from environment variables / a properties file,
 *     never from hard-coded strings;
 *   - meaningful error messages for the classic failure cases
 *     (missing driver jar, wrong credentials, database not running).
 *
 * Lecture 04 (thread safety): client threads arrive here concurrently, and
 * SQLite works best with serialized writers, so every public method runs
 * inside a ReentrantLock (the explicit lock from Lecture 04). Every method
 * opens its own short-lived connection and closes it again, so no Connection
 * object is ever shared between two threads.
 */
public class DatabaseManager {

    /** Default: embedded SQLite database file "chat.db" in the working directory. */
    private static final String DEFAULT_URL = "jdbc:sqlite:chat.db";
    private static final String SQLITE_DRIVER = "org.sqlite.JDBC";
    private static final String MYSQL_DRIVER = "com.mysql.cj.jdbc.Driver";

    /** Schema exactly as required by the assignment (SQLite dialect). */
    private static final String[] SQLITE_SCHEMA = {
            "CREATE TABLE IF NOT EXISTS users (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "username TEXT, " +
                    "password TEXT)",
            "CREATE TABLE IF NOT EXISTS messages (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "user_id INTEGER, " +
                    "room TEXT, " +
                    "content TEXT, " +
                    "created_at INTEGER)"
    };

    /** Same schema in MySQL dialect for the jdbc:mysql profile of Lecture 06. */
    private static final String[] MYSQL_SCHEMA = {
            "CREATE TABLE IF NOT EXISTS users (" +
                    "id INTEGER PRIMARY KEY AUTO_INCREMENT, " +
                    "username VARCHAR(50) NOT NULL UNIQUE, " +
                    "password VARCHAR(64) NOT NULL)",
            "CREATE TABLE IF NOT EXISTS messages (" +
                    "id INTEGER PRIMARY KEY AUTO_INCREMENT, " +
                    "user_id INTEGER NOT NULL, " +
                    "room VARCHAR(50) NOT NULL, " +
                    "content TEXT NOT NULL, " +
                    "created_at BIGINT NOT NULL, " +
                    "INDEX idx_messages_room (room))"
    };

    private final String url;
    private final String user;
    private final String password;

    /** Guards every database operation (Lecture 04: ReentrantLock). */
    private final ReentrantLock lock = new ReentrantLock();

    private DatabaseManager(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    /**
     * Builds the manager from configuration. Priority:
     *   1. environment variables CHAT_DB_URL / CHAT_DB_USER / CHAT_DB_PASS
     *   2. an optional db.properties file next to the jar (keys: db.url, db.user, db.password)
     *   3. the embedded SQLite default
     */
    public static DatabaseManager fromEnv() {
        Properties props = new Properties();
        File propFile = new File("db.properties");
        if (propFile.exists()) {
            try (InputStream in = new FileInputStream(propFile)) {
                props.load(in);
                System.out.println("[db] loaded configuration from db.properties");
            } catch (Exception e) {
                System.out.println("[db] could not read db.properties: " + e.getMessage());
            }
        }
        String url = firstNonBlank(System.getenv("CHAT_DB_URL"), props.getProperty("db.url"), DEFAULT_URL);
        String dbUser = firstNonBlank(System.getenv("CHAT_DB_USER"), props.getProperty("db.user"), "");
        String dbPass = firstNonBlank(System.getenv("CHAT_DB_PASS"), props.getProperty("db.password"), "");
        return new DatabaseManager(url, dbUser, dbPass);
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return "";
    }

    /**
     * Step 1 of the lecture workflow: load the JDBC driver class.
     * (Modern JDBC auto-loads drivers, but we keep the explicit
     * Class.forName() call from Lecture 06 and turn a missing driver into a
     * readable error message instead of a stack trace.)
     */
    private String driverClassFor(String jdbcUrl) {
        return jdbcUrl.startsWith("jdbc:mysql:") ? MYSQL_DRIVER : SQLITE_DRIVER;
    }

    /** Opens a new connection (step 2 of the lecture workflow). */
    private Connection openConnection() throws SQLException {
        try {
            Class.forName(driverClassFor(url)); // Lecture 06: load the JDBC driver
        } catch (ClassNotFoundException e) {
            throw new SQLException("JDBC driver not found. Put the driver jar on the classpath "
                    + "(for SQLite: lib/sqlite-jdbc-3.45.1.0.jar; for MySQL: mysql-connector-j.jar).", e);
        }
        if (user.isBlank()) {
            return DriverManager.getConnection(url); // embedded databases need no credentials
        }
        return DriverManager.getConnection(url, user, password); // Lecture 06: establish a connection
    }

    /** Creates the tables at server start-up (idempotent thanks to IF NOT EXISTS). */
    public void initSchema() {
        boolean mysql = url.startsWith("jdbc:mysql:");
        String[] schema = mysql ? MYSQL_SCHEMA : SQLITE_SCHEMA;
        lock.lock();
        try (Connection con = openConnection()) {
            for (String ddl : schema) {
                try (Statement stmt = con.createStatement()) {
                    stmt.executeUpdate(ddl);
                }
            }
            System.out.println("[db] schema ready (" + (mysql ? "MySQL" : "SQLite") + "): tables users, messages");
        } catch (SQLException e) {
            System.out.println("[db] ERROR while creating the schema: " + e.getMessage());
            if (mysql) {
                System.out.println("[db] hint: is MySQL running and does the user have rights on the database?");
            }
            throw new RuntimeException("database initialisation failed", e);
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------
    // Accounts (authentication requirement of the assignment)
    // ------------------------------------------------------------------

    /**
     * Registers a new user. Returns false when the username is already taken.
     * The password is stored only as a SHA-256 hash (Lecture 06: security).
     */
    public boolean registerUser(String username, String plainPassword) {
        lock.lock();
        try (Connection con = openConnection()) {
            // 1. Is the name free?
            try (PreparedStatement check = con.prepareStatement(
                    "SELECT id FROM users WHERE username = ?")) {
                check.setString(1, username);
                try (ResultSet rs = check.executeQuery()) {
                    if (rs.next()) {
                        return false; // username already taken
                    }
                }
            }
            // 2. Insert the new account.
            try (PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO users (username, password) VALUES (?, ?)")) {
                ps.setString(1, username);
                ps.setString(2, hash(plainPassword));
                ps.executeUpdate(); // Lecture 06: INSERT -> executeUpdate()
                return true;
            }
        } catch (SQLException e) {
            System.out.println("[db] registerUser failed: " + e.getMessage());
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** Returns the User when username + password match, otherwise null. */
    public User authenticate(String username, String plainPassword) {
        lock.lock();
        try (Connection con = openConnection()) {
            try (PreparedStatement ps = con.prepareStatement(
                    "SELECT id, username, password FROM users WHERE username = ?")) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getString("password").equals(hash(plainPassword))) {
                        return new User(rs.getInt("id"), rs.getString("username"));
                    }
                    return null; // wrong username or wrong password
                }
            }
        } catch (SQLException e) {
            System.out.println("[db] authenticate failed: " + e.getMessage());
            return null;
        } finally {
            lock.unlock();
        }
    }

    /** SHA-256 hex digest of a password (Lecture 06 best practice). */
    private static String hash(String plain) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 unavailable", e);
        }
    }

    // ------------------------------------------------------------------
    // Chat log (the "store chat logs in database" requirement)
    // ------------------------------------------------------------------

    /**
     * Stores one message and returns it with its generated id and timestamp,
     * ready for broadcasting.
     */
    public ChatMessage saveMessage(int userId, String author, String room, String content) {
        long createdAt = System.currentTimeMillis();
        lock.lock();
        try (Connection con = openConnection()) {
            try (PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO messages (user_id, room, content, created_at) VALUES (?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setInt(1, userId);
                ps.setString(2, room);
                ps.setString(3, content);
                ps.setLong(4, createdAt);
                ps.executeUpdate();
                int id = 0;
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (keys.next()) {
                        id = keys.getInt(1);
                    }
                }
                return new ChatMessage(id, room, author, content, createdAt);
            }
        } catch (SQLException e) {
            System.out.println("[db] saveMessage failed: " + e.getMessage());
            return null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The n newest messages of a room, returned oldest-first, joined with the
     * users table to resolve the author names.
     */
    public List<ChatMessage> history(String room, int limit) {
        List<ChatMessage> newestFirst = new ArrayList<>();
        lock.lock();
        try (Connection con = openConnection()) {
            try (PreparedStatement ps = con.prepareStatement(
                    "SELECT m.id, m.room, m.content, m.created_at, u.username " +
                            "FROM messages m JOIN users u ON m.user_id = u.id " +
                            "WHERE m.room = ? ORDER BY m.id DESC LIMIT ?")) {
                ps.setString(1, room);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) { // Lecture 06: process the ResultSet
                    while (rs.next()) {
                        newestFirst.add(new ChatMessage(
                                rs.getInt("id"),
                                rs.getString("room"),
                                rs.getString("username"),
                                rs.getString("content"),
                                rs.getLong("created_at")));
                    }
                }
            }
        } catch (SQLException e) {
            System.out.println("[db] history failed: " + e.getMessage());
        } finally {
            lock.unlock();
        }
        // Reverse into chronological order for display.
        List<ChatMessage> oldestFirst = new ArrayList<>();
        for (int i = newestFirst.size() - 1; i >= 0; i--) {
            oldestFirst.add(newestFirst.get(i));
        }
        return oldestFirst;
    }
}
