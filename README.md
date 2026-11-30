# Project 2 — Console Chat Server with Accounts

A multi-client chat system in **plain Java** (console-based) with user
registration, login, chat rooms, message history and a database-backed chat
log. Built with the techniques taught in the *Advanced Computer Programming*
course: OOP (L01), generics & enums (L02), inner classes / lambdas / varargs /
annotations (L03), multithreading & synchronization (L04), the executor
framework & atomic variables (L05), JDBC (L06) and TCP socket networking (L07).

---

## 1. How to run

Requirements: **JDK 11 or newer** (tested with OpenJDK 21) and Python 3 only
if you want to run the automated test.

```bash
# 1. compile
./compile.sh                 # Windows: compile.bat

# 2. start the server (terminal 1) - default port 5000
./run-server.sh              # Windows: run-server.bat

# 3. start a client (terminal 2, 3, ... as many as you like)
./run-client.sh              # Windows: run-client.bat
```

Then follow the prompts, for example:

```text
REGISTER user1 pass1
LOGIN user1 pass1
JOIN room1
MSG room1 Hello all!
HISTORY room1 5
QUIT
```

Every message is stored in the embedded SQLite database **chat.db**, which is
created automatically in the project directory — no database setup needed.

### Optional: MySQL instead of SQLite (Lecture 06 profile)

1. Create the database and tables: `mysql -u root -p chatdb < schema-mysql.sql`
2. Download `mysql-connector-j` and add it to the classpath.
3. Start the server with the connection settings (environment variables take
   priority, see `db.properties.example`):

```bash
CHAT_DB_URL="jdbc:mysql://localhost:3306/chatdb" \
CHAT_DB_USER=root CHAT_DB_PASS=password \
java -cp "out:lib/sqlite-jdbc-3.45.1.0.jar:lib/slf4j-api-2.0.13.jar:lib/mysql-connector-j-8.4.0.jar" chat.Server
```

### Automated test

`python3 test/test_chat.py` starts a server on port 5177, connects several
concurrent clients and checks **37 behaviours** (auth errors, broadcasts,
history order, room isolation, duplicate sessions, abrupt disconnects,
persistence across a restart).

---

## 2. The protocol

One command per line, words separated by spaces; the message text after
`MSG <room>` may contain spaces. Replies start with `OK` or `ERROR`; chat
lines and events are broadcast to all members of the affected room.

| Command                  | Reply / effect                                                        |
|--------------------------|-----------------------------------------------------------------------|
| `REGISTER <user> <pass>` | `OK registered <user>` or `ERROR username already taken`              |
| `LOGIN <user> <pass>`    | `OK login successful, welcome <user>` or `ERROR wrong username or password` |
| `JOIN <room>`            | `OK joined room <room>`; members see `* <user> joined #<room>`        |
| `MSG <room> <text>`      | broadcast `[#<room>] <user>: <text>` and stored in the database       |
| `HISTORY <room> <n>`     | `OK HISTORY #<room> (k messages, newest last)` + `[timestamp] <user>: <text>` lines |
| `QUIT`                   | `OK bye <user>`, connection closed                                    |

Session rules: `JOIN`, `MSG` and `HISTORY` require a successful `LOGIN` first;
a `MSG` requires being inside that room (`JOIN`); a username cannot be logged
in from two connections at the same time; `HISTORY` works for any room and
caps `n` at 100. Passwords are stored only as SHA-256 hashes.

---

## 3. Design

```text
                 ┌─────────────────────────────────────────────┐
                 │                  chat.Server                │
   TCP port 5000 │  ServerSocket.accept() loop  (main thread)  │
 ────────────────►  ExecutorService.submit(new ClientHandler) │
                 │  synchronized client set + AtomicInteger    │
                 └───────────────┬─────────────────────────────┘
                                 │ one worker thread per client
                 ┌───────────────▼───────────────┐
                 │        chat.ClientHandler      │
                 │  parses protocol lines,        │
                 │  switches over chat.Command    │
                 └───┬───────────────────────┬───┘
                     │                       │
        ┌────────────▼──────────┐  ┌─────────▼──────────────────┐
        │ chat.RoomRegistry     │  │ chat.db.DatabaseManager     │
        │ chat.ChatRoom         │  │ JDBC: users + messages      │
        │ synchronized members, │  │ PreparedStatement per call, │
        │ broadcast to members  │  │ ReentrantLock, try-with-    │
        └───────────────────────┘  │ resources, SHA-256 hashing  │
                                   └─────────────────────────────┘
```

| Class | Responsibility |
|-------|----------------|
| `chat.Server` | binds `ServerSocket`, accepts clients, hands each one to a thread pool, tracks online users |
| `chat.ClientHandler` | `Runnable` per client; reads lines, validates the protocol state (login → join → msg), writes replies |
| `chat.Command` | enum of the six protocol commands; parses tokens safely (`valueOf` + `null` for unknown) |
| `chat.ChatRoom` | thread-safe membership and broadcast for one room |
| `chat.RoomRegistry` | thread-safe map of rooms, creates rooms on first `JOIN` |
| `chat.User`, `chat.ChatMessage` | immutable model classes |
| `chat.db.DatabaseManager` | all JDBC work: schema creation, register, authenticate, save message, history |
| `client.ChatClient` | console client: main thread sends keyboard input, background thread prints server lines |

## 4. Where each lecture is applied

| Lecture | Topic | Where it appears in the project |
|---------|-------|---------------------------------|
| L01 | OOP: classes, encapsulation | every class; `User`/`ChatMessage` models with private fields + getters |
| L02 | Generics, enums | `Command` enum with `valueOf()`; typed collections (`Map<String, ChatRoom>`, `List<ChatMessage>`) |
| L03 | Inner/anonymous classes, varargs, annotations | lambda reader thread in `ChatClient`; varargs `sendLines(String...)`; `@Override` |
| L04 | Threads, `Runnable`, `synchronized`, `ReentrantLock` | `ClientHandler.run()`; `synchronized` room membership, server client-set and registry; `ReentrantLock` around every DB operation |
| L05 | Executor framework, atomic variables | `Executors.newCachedThreadPool()` for client threads; `AtomicInteger` connection counter |
| L06 | JDBC | `Class.forName`, `DriverManager.getConnection`, `PreparedStatement` with `?` parameters, `ResultSet` processing, `try-with-resources`, env-var credentials, error hints for missing driver / wrong credentials |
| L07 | Sockets, thread-per-client chat | `ServerSocket`/`Socket`, `BufferedReader`/`PrintWriter` with `readLine()`/`println()`, the accept loop + per-client thread broadcast pattern from the lecture's chat example |

## 5. Concurrency notes

- Every client runs in its own worker thread (Lecture 07's chat pattern),
  managed by an `ExecutorService` so threads are reused (Lecture 05).
- Shared mutable state — the set of connected handlers, room membership and
  the room map — is guarded by `synchronized` methods (Lecture 04).
- Each `ClientHandler.send()` is synchronized on a per-client writer lock,
  because broadcasts arrive from *other* clients' threads.
- SQLite does not like concurrent writers, so all database calls are
  serialized with one `ReentrantLock`; each call opens and closes its own
  short-lived `Connection` inside try-with-resources, so a `Connection` is
  never shared between threads.

## 6. Files

```text
ChatServerProject/
├── src/chat/            Server, ClientHandler, Command, ChatRoom,
│                        RoomRegistry, User, ChatMessage
├── src/chat/db/         DatabaseManager (JDBC)
├── src/client/          ChatClient (console client)
├── lib/                 sqlite-jdbc-3.45.1.0.jar, slf4j-api-2.0.13.jar
├── out/                 pre-compiled classes (OpenJDK 21; rebuild with compile.sh on your JDK)
├── test/test_chat.py    automated integration test (37 checks)
├── schema.sql           SQLite schema (as required by the assignment)
├── schema-mysql.sql     MySQL schema for the Lecture 06 profile
├── db.properties.example optional DB configuration
├── compile.sh|.bat  run-server.sh|.bat  run-client.sh|.bat
└── README.md
```
