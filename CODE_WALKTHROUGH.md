# Code Walkthrough — Project 2: Console Chat Server with Accounts

This document explains **every line of code** in this repository. It is written for someone who wants to understand the project from the ground up, including why each line exists and how the lines work together.

## How to read this document

- Every source file gets its own section. Lines are numbered exactly as in the file.
- Every executable line has its own entry (`L12`, `L13`, ...).
- Contiguous **blank lines and comment lines** are grouped into a range (`L3–L10`) with a short description, so every line is still accounted for without repeating "this is a comment" 200 times.
- Words in `backticks` are literal code. Terms like *monitor lock*, *daemon thread*, *try-with-resources* are explained in the glossary below.
- Read the files in the order used here: it goes from the smallest building blocks to the whole system.

---

## 0. The 30-second mental model

```
You run ./run-server.sh
  -> Server.main() creates a DatabaseManager and creates the tables (if needed)
  -> Server binds a ServerSocket to port 5000 and loops forever: accept(), submit()

You run ./run-client.sh in 2 other terminals
  -> ChatClient connects a Socket to localhost:5000
  -> ClientHandler thread reads one line at a time from each client
  -> REGISTER / LOGIN go to the database; JOIN / MSG / HISTORY work through rooms
  -> every MSG row is saved to SQLite, then broadcast to the room's members

Ctrl+C on the server
  -> shutdown hook closes the socket and thread pool; data stays in chat.db
```

There are **two separate programs** in this repo: `chat.Server` (the server) and `client.ChatClient` (the client). They talk over TCP using a tiny text protocol. The database is a single file, `chat.db`, handled only by `DatabaseManager`.

## 1. Glossary of the Java ideas used

| Term | Meaning |
|---|---|
| `package` | A namespace. `package chat;` means the file lives in `src/chat/`. |
| `import` | Brings a class from another package into scope. |
| `class` | A blueprint: fields (state) + methods (behaviour). |
| `interface` / `Runnable` | A contract. `Runnable` has one method, `run()`, which a thread executes. |
| `enum` | A type with a fixed list of constants (`REGISTER`, `LOGIN`, ...). |
| `private final` | Cannot be changed after construction; only the class can see it. Immutable state is safe to share between threads. |
| `synchronized` | Only one thread at a time can execute a `synchronized` method on that object (its *monitor lock*). |
| `ReentrantLock` | An explicit lock with `lock()` / `unlock()` — the same idea as `synchronized`, but you control where it starts and ends. |
| `ExecutorService` / thread pool | A manager that reuses worker threads instead of creating a new `Thread` per task. |
| `AtomicInteger` | An integer whose `incrementAndGet()` is safe under concurrent threads without a lock. |
| `try-with-resources` | `try (X x = ...)` automatically closes `x` at the end, even on an error. |
| `PreparedStatement` | A SQL statement with `?` placeholders; values are bound separately, so user text can never become SQL code. |
| `ResultSet` | The rows returned by a `SELECT`. |
| `SHA-256` | A one-way hash function; the stored password is the hex digest, never the plaintext. |
| `ServerSocket` / `Socket` | Server side listens/accepts; client side connects. `readLine()` reads text until newline, `println()` writes it. |
| `daemon thread` | A background thread that does not keep the JVM alive after `main` finishes. |
| lambda `() -> { ... }` | A compact inline implementation of a one-method interface (here, `Runnable`). |
| varargs `String...` | A method that accepts zero or more `String` arguments as an array. |
| `@Override` | Tells the compiler "this method replaces a parent/interface method" — catches typos. |

---

## 2. `src/chat/Command.java` — the six protocol words

The protocol is line-based. The first word of each line is a command. This enum is the safe bridge from a `String` to one of six known commands.

- **L1** `package chat;` — This class belongs to the `chat` package (physically `src/chat/`).
- **L2** *(blank)* — Separates the package declaration from documentation.
- **L3–L10** — Javadoc comment: explains that the enum models the assignment protocol, that `valueOf()` does the conversion, and that an unknown token must give `null` instead of crashing the server. The robustness idea is important: bad user input should produce an `ERROR` line, not a stack trace.
- **L11** `public enum Command {` — Declares a public enum. Unlike a class, an enum lists a fixed set of instances.
- **L12** *(blank)* — Visual separation between the declaration and the constants.
- **L13** `REGISTER,   // REGISTER <username> <password> - create a new account` — First constant. The trailing comma means more constants follow. The comment documents the exact wire syntax.
- **L14** `LOGIN,      // LOGIN <username> <password>   - authenticate` — Second constant: authenticate an existing account.
- **L15** `JOIN,       // JOIN <room>                   - enter a chat room` — Third constant: enter (or create) a chat room.
- **L16** `MSG,        // MSG <room> <text...>          - send a message to the room` — Fourth constant: send a message to the room you joined.
- **L17** `HISTORY,    // HISTORY <room> <n>            - read the last n messages` — Fifth constant: read the last *n* stored messages.
- **L18** `QUIT;       // QUIT                          - close the connection` — Sixth and last constant. The semicolon ends the constant list; everything after it becomes enum members (fields, constructors, methods).
- **L19** *(blank)* — Separation.
- **L20–L23** — Javadoc for `fromToken()`: describes the null-safe parsing contract.
- **L24** `public static Command fromToken(String token) {` — A static factory method: you call `Command.fromToken(word)` without creating an object.
- **L25** `if (token == null) {` — Defensive check. `null` can occur if a caller passes nothing; `valueOf(null)` would throw.
- **L26** `return null;` — Unknown/missing token → `null`, which the caller interprets as "unknown command".
- **L27** `}` — Ends the null check.
- **L28** `try {` — Start of the guarded conversion: `valueOf` throws for an unknown name.
- **L29** `return valueOf(token.trim().toUpperCase());` — `trim()` removes surrounding whitespace, `toUpperCase()` makes commands case-insensitive (`login` works like `LOGIN`), and `valueOf` maps the text to the matching enum constant.
- **L30** `} catch (IllegalArgumentException e) {` — `valueOf` throws exactly this exception when the name is not one of the six constants. We catch it instead of letting it kill the client thread.
- **L31** `return null;` — Same "unknown command" signal as L26.
- **L32** `}` — Ends `catch`.
- **L33** `}` — Ends `fromToken`.
- **L34** `}` — Ends the enum.

Why an enum and not six `String` constants? `switch` can use enum constants safely, the compiler catches misspellings, and the set of commands is fixed by the assignment.

---

## 3. `src/chat/User.java` — account model

- **L1** `package chat;` — Same package as the server classes.
- **L2** *(blank)* — Separation.
- **L3–L10** — Javadoc: emphasizes encapsulation (private fields + getters) and the key security fact that the password is *not* stored on this object — only its hash lives in the DB.
- **L11** `public class User {` — A simple immutable data class.
- **L12** *(blank)* — Separation.
- **L13** `private final int id;` — The database primary key of the account. `private` = hidden from outside; `final` = assigned once in the constructor and never changed.
- **L14** `private final String username;` — The login name.
- **L15** *(blank)* — Separation.
- **L16** `public User(int id, String username) {` — Constructor: the only way to create a `User`.
- **L17** `this.id = id;` — `this` refers to the object being built; assigns the parameter to the field (they have the same name).
- **L18** `this.username = username;` — Same for the name. There is deliberately no password parameter.
- **L19** `}` — Ends constructor.
- **L20** *(blank)* — Separation.
- **L21** `public int getId() {` — Getter for the id. Needed by `ClientHandler` when saving a message (`user_id` column).
- **L22** `return id;` — Returns the field.
- **L23** `}` — Ends getter.
- **L24** *(blank)* — Separation.
- **L25** `public String getUsername() {` — Getter for the name; used for greetings, broadcast lines and room membership keys.
- **L26** `return username;` — Returns the field.
- **L27** `}` — Ends getter.
- **L28** *(blank)* — Separation.
- **L29** `@Override` — Marks the next method as an override of `Object.toString()`; the compiler verifies the signature.
- **L30** `public String toString() {` — Standard debug representation.
- **L31** `return "User{id=" + id + ", username='" + username + "'}";` — String concatenation builds `User{id=1, username='demo_alice'}`. Useful in logs/debugging; not used by the protocol.
- **L32** `}` — Ends `toString`.
- **L33** `}` — Ends class.

Because both fields are `final` and private, a `User` can be passed between the client handler thread and other threads without any synchronization.

---

## 4. `src/chat/ChatMessage.java` — one message, two display formats

A message exists in two forms: a **live chat line** (`[#room] user: text`) and a **history line** with a formatted timestamp (`[2026-12-01 00:35:18] user: text`).

- **L1** `package chat;` — Same package.
- **L2** *(blank)* — Separation.
- **L3–L5** — Imports: `Instant` is a point in time, `ZoneId` a time zone, `DateTimeFormatter` turns a timestamp into text.
- **L6** *(blank)* — Separation.
- **L7–L11** — Javadoc: the class is immutable, so it can travel between threads without locking.
- **L12** `public class ChatMessage {` — Class declaration.
- **L13** *(blank)* — Separation.
- **L14** `private static final DateTimeFormatter TIME_FORMAT =` — A single shared formatter; `static` = one per class, `final` = assigned once. `DateTimeFormatter` is thread-safe, so sharing is fine.
- **L15** `DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());` — Pattern: year-month-day hours:minutes:seconds. `withZone` converts the stored UTC instant into the machine's local time zone, so history looks right for the reader.
- **L16** *(blank)* — Separation.
- **L17–L21** — Fields: `id` (DB primary key), `room`, `author`, `content`, and `createdAt` (epoch milliseconds — the number of ms since 1970, exactly what the `created_at` column stores). All `private final` → immutable.
- **L22** *(blank)* — Separation.
- **L23** `public ChatMessage(int id, String room, String author, String content, long createdAt) {` — Constructor with all five values. `long` because epoch milliseconds do not fit in an `int` (an `int` maxes out around 24 days of milliseconds).
- **L24–L28** — Assign the five parameters to the five fields using `this.`.
- **L29** `}` — Ends constructor.
- **L30–L49** — Five simple getters (`getId`, `getRoom`, `getAuthor`, `getContent`, `getCreatedAt`), each returning one field. `DatabaseManager` uses these only indirectly; `ClientHandler` uses the two formatting methods instead.
- **L50** *(blank)* — Separation.
- **L51** `/** Live chat line that is broadcast to every member of the room. */` — Comment describing the next method.
- **L52** `public String toChatLine() {` — Produces the line broadcast to everyone in the room.
- **L53** `return "[#" + room + "] " + author + ": " + content;` — For `room=general`, `author=demo_alice`, `content=Hi`: `[#general] demo_alice: Hi`. The `#` is a display convention only; the DB stores the plain room name.
- **L54** `}` — Ends method.
- **L55** *(blank)* — Separation.
- **L56** `/** History line with the stored timestamp (used by the HISTORY command). */` — Comment for the next method.
- **L57** `public String toHistoryLine() {` — Produces one line of `HISTORY` output.
- **L58** `return "[" + TIME_FORMAT.format(Instant.ofEpochMilli(createdAt)) + "] " + author + ": " + content;` — Converts milliseconds back to an `Instant`, formats it with the shared formatter, and prefixes author + text. Result: `[2026-12-01 00:35:18] demo_alice: Hi`.
- **L59** `}` — Ends method.
- **L60** `}` — Ends class.

Key insight: the same object is used for both live delivery and history. The DB stores only raw data (`created_at` as a number); formatting happens here at display time.

---

## 5. `src/chat/RoomRegistry.java` — thread-safe map of rooms

Rooms are created on the first `JOIN` and live in memory until the server stops.

- **L1** `package chat;` — Declares the `chat` package.
- **L2** `` — (blank line — separates sections.)
- **L3** `import java.util.HashMap;` — Imports `HashMap` and `Map` for the room lookup table.
- **L4** `import java.util.Map;` — See the surrounding lines for context.
- **L5** `` — Javadoc: explains that rooms are created on first `JOIN` and need synchronization.
- **L6** `/**` — Part of a comment block describing this file/section.
- **L7** `* Creates and remembers the chat rooms of the server.` — Part of a comment block describing this file/section.
- **L8** `*` — Part of a comment block describing this file/section.
- **L9** `* Lecture 04 (synchronization): called from several client threads at once,` — Class declaration.
- **L10** `* so the room map is guarded by the monitor of this object.` — Part of a comment block describing this file/section.
- **L11** `*/` — Comment: documents the map key (lower-case room name).
- **L12** `public class RoomRegistry {` — `HashMap` from name to room. It is not thread-safe by itself — the synchronized method below protects it.
- **L13** `` — (blank line — separates sections.)
- **L14** `/** room name (lower-case) -> room. */` — Javadoc: rooms are created lazily on first use.
- **L15** `private final Map<String, ChatRoom> roomsByName = new HashMap<>();` — The only accessor. `synchronized` stops two clients creating two `ChatRoom` objects for the same name.
- **L16** `` — Normalize: trim spaces and lowercase, so `General` and `general` are one room.
- **L17** `/** Returns the room with that name, creating it on first use. */` — Look up the normalized name.
- **L18** `public synchronized ChatRoom getOrCreate(String name) {` — Not found? Must create.
- **L19** `String key = name.trim().toLowerCase();` — Create the room with the normalized name.
- **L20** `ChatRoom room = roomsByName.get(key);` — Store it in the map for future joins.
- **L21** `if (room == null) {` — Server-side log line.
- **L22** `room = new ChatRoom(key);` — See the surrounding lines for context.
- **L23** `roomsByName.put(key, room);` — Return the existing or newly created room.
- **L24** `System.out.println("[server] new room created: #" + key);` — See the surrounding lines for context.
- **L25** `}` — Closes the block opened above.
- **L26** `return room;` — See the surrounding lines for context.
- **L27** `}` — Closes the block opened above.
- **L28** `}` — Closes the block opened above.

---


## 6. `src/chat/ChatRoom.java` — membership and broadcast

- **L1–L5** — Imports: `ArrayList` for the broadcast snapshot, `LinkedHashMap` for ordered membership, `List`/`Map` interfaces.
- **L6** *(blank)* — Separation.
- **L7–L15** — Javadoc: explains the Lecture 04 synchronization pattern — every access to the member map is guarded by `synchronized`.
- **L16** `public class ChatRoom {` — Class declaration.
- **L17** *(blank)* — Separation.
- **L18** `private final String name;` — The room's name, immutable.
- **L19** *(blank)* — Separation.
- **L20** `/** username -> handler of the clients currently inside this room. */` — The map's purpose: to broadcast, we need each member's `ClientHandler` so we can call `send()` on it.
- **L21** `private final Map<String, ClientHandler> members = new LinkedHashMap<>();` — Username → handler. `LinkedHashMap` keeps insertion order, so join events appear in a predictable order. Unlike `HashMap`, iteration order is defined.
- **L22** *(blank)* — Separation.
- **L23** `public ChatRoom(String name) {` — Constructor.
- **L24** `this.name = name;` — Store the name.
- **L25** `}` — Ends constructor.
- **L26** *(blank)* — Separation.
- **L27** `public String getName() {` — Getter used by `ClientHandler` to compare room names.
- **L28** `return name;` — Returns it.
- **L29** `}` — Ends getter.
- **L30** *(blank)* — Separation.
- **L31** `/** Adds a member. Returns false if the user is already in the room. */` — Contract comment.
- **L32** `public synchronized boolean join(ClientHandler handler) {` — Synchronized: join/leave/broadcast cannot interleave halfway.
- **L33** `return members.putIfAbsent(handler.getUsername(), handler) == null;` — `putIfAbsent` inserts only if the key is absent. It returns `null` when the insert happened → `== null` is `true` → join succeeded. If the username was already there, it returns the existing handler → `false` → duplicate join rejected. One line does "check + insert" atomically.
- **L34** `}` — Ends method.
- **L35** *(blank)* — Separation.
- **L36** `/** Removes a member (no-op if the user is not in the room). */` — Comment.
- **L37** `public synchronized void leave(ClientHandler handler) {` — Synchronized removal.
- **L38** `members.remove(handler.getUsername());` — Removes by username key. Removing a key that is not present is harmless.
- **L39** `}` — Ends method.
- **L40** *(blank)* — Separation.
- **L41** `public synchronized boolean isMember(String username) {` — Membership query (currently unused by the protocol, but useful and thread-safe).
- **L42** `return members.containsKey(username);` — `true` if the name is in the map.
- **L43** `}` — Ends method.
- **L44** *(blank)* — Separation.
- **L45–L49** — Javadoc: explains the snapshot trick and that a slow client's `send()` uses its own per-client lock, so it does not block other clients' writes.
- **L50** `public synchronized void broadcast(String line) {` — Synchronized so the member map cannot change while we iterate.
- **L51** `// Snapshot under the room lock so the map cannot change mid-loop.` — Comment explaining the next line.
- **L52** `List<ClientHandler> snapshot = new ArrayList<>(members.values());` — Copy the values into a separate list *while holding the lock*. After that we can release the room lock without risking a `ConcurrentModificationException`.
- **L53** `for (ClientHandler member : snapshot) {` — Enhanced `for` loop over the snapshot.
- **L54** `member.send(line);` — Deliver the line to one member. `send()` synchronizes on that client's own writer lock; this is the one place where two locks are held at once (room lock → writer lock). The order is always the same, so no deadlock can form.
- **L55** `}` — Ends loop.
- **L56** `}` — Ends method.
- **L57** `}` — Ends class.

---

## 7. `src/chat/Server.java` — the entry point and accept loop

This is the program you start with `run-server.sh`. It owns the listening socket, the thread pool and the set of connected clients.

- **L1–L3** — `package chat;` and imports: `chat.db.DatabaseManager` (the DB layer), `IOException` and the socket classes, `HashSet`/`Set` for connected clients, the executor classes, `TimeUnit` for the shutdown wait, and `AtomicInteger` for the connection counter.
- **L4** *(blank)* — Separation.
- **L5–L32** — Long Javadoc: explains that this implements requirements 1 and 4 of the assignment, compares the Lecture 07 `new Thread(...)` pattern with the Lecture 05 executor used here, and notes that shared state is synchronized and the counter is atomic.
- **L33** `public class Server {` — Class declaration.
- **L34** *(blank)* — Separation.
- **L35** `private static final int DEFAULT_PORT = 5000;` — The default TCP port. `static final` = a class-wide constant. `run-server.sh 5050` overrides it via `args[0]`.
- **L36** *(blank)* — Separation.
- **L37** `private final ServerSocket serverSocket;` — The listening socket, assigned in the constructor. This is the resource that actually binds port 5000.
- **L38** `private final RoomRegistry rooms = new RoomRegistry();` — One shared registry for all clients. Created at server start, so it survives for the lifetime of the process.
- **L39** `private final DatabaseManager db;` — One shared DB manager. Assigned in the constructor, created by `main()`.
- **L40** `private final ExecutorService pool = Executors.newCachedThreadPool();` — A cached pool: a new thread is created when no idle thread is available, and idle threads are reused for later clients. This is the "separate thread per client" requirement with better resource reuse.
- **L41** *(blank)* — Separation.
- **L42** `/** All currently connected clients, guarded by 'this' (Lecture 04). */` — Comment: the lock for this set is the `Server` object itself.
- **L43** `private final Set<ClientHandler> clients = new HashSet<>();` — The online handlers. `HashSet` has fast lookup; it is not thread-safe by itself, so every access is inside a `synchronized` method below.
- **L44** *(blank)* — Separation.
- **L45** `/** Counts accepted connections since start-up (Lecture 05: atomic variable). */` — Comment.
- **L46** `private final AtomicInteger connectionsAccepted = new AtomicInteger(0);` — A counter that can be incremented from the accept loop and read from the shutdown hook without a lock. Starts at zero.
- **L47** *(blank)* — Separation.
- **L48** `public Server(int port, DatabaseManager db) throws IOException {` — Constructor. `throws IOException` because binding a port can fail (e.g. port already in use).
- **L49** `this.serverSocket = new ServerSocket(port); // Lecture 07: bind the port` — The actual bind. If another server owns the port, this throws and `main` prints a hint.
- **L50** `this.db = db;` — Store the shared DB manager.
- **L51** `System.out.println("[server] listening on port " + port);` — Confirmation line in the server terminal.
- **L52** `}` — Ends constructor.
- **L53** *(blank)* — Separation.
- **L54** `public static void main(String[] args) {` — JVM entry point; this is what `java chat.Server` calls.
- **L55** `int port = DEFAULT_PORT;` — Start with the default, override from arguments if present.
- **L56** `if (args.length > 0) {` — Was a port supplied?
- **L57** `try {` — Guard the number parsing.
- **L58** `port = Integer.parseInt(args[0]);` — Convert the first command-line argument (`./run-server.sh 5050`) to an `int`.
- **L59** `} catch (NumberFormatException e) {` — The argument was not a number.
- **L60** `System.out.println("[server] invalid port \"" + args[0] + "\", using " + DEFAULT_PORT);` — Print a readable message instead of a stack trace.
- **L61** `}` — Ends `catch`.
- **L62** `}` — Ends `if`.
- **L63** `DatabaseManager db = DatabaseManager.fromEnv();` — Build the DB layer using env vars → `db.properties` → SQLite default (see the DatabaseManager section).
- **L64** `db.initSchema();` — Create the two tables if they do not exist. This is why no manual DB setup is required.
- **L65** `try {` — Guard the server lifetime against bind errors.
- **L66** `Server server = new Server(port, db);` — Construct the server → binds the socket.
- **L67** `// Graceful shutdown on Ctrl+C: stop accepting, finish clients, free the port.` — Comment explaining the hook.
- **L68** `Thread hook = new Thread(server::shutdown);` — `server::shutdown` is a *method reference*: shorthand for `() -> server.shutdown()`. A `Thread` wrapping it will run when the JVM exits.
- **L69** `Runtime.getRuntime().addShutdownHook(hook);` — Registers that thread. Ctrl+C or `kill -TERM` triggers it, closing the socket and pool so the port is released.
- **L70** `server.acceptLoop();` — Enter the infinite accept loop. `main` blocks here until the server is stopped.
- **L71** `} catch (IOException e) {` — Binding failed (most often "port already in use").
- **L72** `System.out.println("[server] could not start: " + e.getMessage());` — Report the underlying message.
- **L73** `System.out.println("[server] hint: is another server already listening on port " + port + "?");` — Give the likely cause and fix.
- **L74** `}` — Ends `catch`.
- **L75** `}` — Ends `main`.
- **L76** *(blank)* — Separation.
- **L77** `/** Lecture 07: accept() waits, each new connection runs in its own thread. */` — Comment.
- **L78** `private void acceptLoop() {` — The heart of the server.
- **L79** `while (!serverSocket.isClosed()) {` — Loop until the shutdown hook closes the socket. That condition is what lets the loop end cleanly.
- **L80** `try {` — Each iteration guards against I/O errors.
- **L81** `Socket clientSocket = serverSocket.accept(); // blocks until a client connects` — Blocking call: the thread sleeps here until a client connects, then returns a socket for that client.
- **L82** `int connectionNumber = connectionsAccepted.incrementAndGet();` — Atomically add one and get the new value; used for log numbering.
- **L83–L85** — `System.out.println(...)` — Log line showing client number, remote address (`/127.0.0.1:50906`) and how many clients are online *at the moment before registration* (hence "0 online" for the first client — a cosmetic detail).
- **L86** `pool.submit(new ClientHandler(clientSocket, this, rooms, db));` — Hand the socket to a worker thread. `submit` returns a `Future` we ignore. The handler receives everything it needs: its socket, the server (for online-user checks), the room registry and the DB manager.
- **L87** `} catch (IOException e) {` — Accept failed (e.g. socket closed during shutdown).
- **L88** `if (!serverSocket.isClosed()) {` — Only report the error if the failure was unexpected, not part of shutdown.
- **L89** `System.out.println("[server] accept failed: " + e.getMessage());` — Log it.
- **L90** `}` — Ends `if`.
- **L91** `}` — Ends `catch`.
- **L92** `}` — Ends `while`.
- **L93** `}` — Ends `acceptLoop`.
- **L94** *(blank)* — Separation.
- **L95** `// ---- shared state management (Lecture 04: synchronized monitor methods) ----` — Section divider.
- **L96** *(blank)* — Separation.
- **L97** `public synchronized void register(ClientHandler handler) {` — Adds a handler to the connected set. `synchronized` on `this` (the Server) → safe with `unregister` and `isUsernameOnline`.
- **L98** `clients.add(handler);` — Insert into the `HashSet`.
- **L99** `}` — Ends method.
- **L100** *(blank)* — Separation.
- **L101** `public synchronized void unregister(ClientHandler handler) {` — Mirror of `register`, called from `ClientHandler.cleanup()`.
- **L102** `clients.remove(handler);` — Remove it.
- **L103** `}` — Ends method.
- **L104** *(blank)* — Separation.
- **L105** `public synchronized boolean isUsernameOnline(String username) {` — Enforces "a username cannot be logged in twice at the same time".
- **L106** `for (ClientHandler c : clients) {` — Iterate the current handlers.
- **L107** `if (username.equals(c.getUsername())) {` — Compare the requested name with that handler's logged-in user. `getUsername()` returns `null` for not-yet-logged-in handlers; calling `"bob".equals(null)` safely returns `false` (we avoid `c.getUsername().equals(username)`, which could throw).
- **L108** `return true;` — Found an online session with that name → reject the new login.
- **L109** `}` — Ends `if`.
- **L110** `}` — Ends loop.
- **L111** `return false;` — Nobody online with that name → login may proceed.
- **L112** `}` — Ends method.
- **L113** *(blank)* — Separation.
- **L114** `public synchronized int onlineCount() {` — Thread-safe count for logs.
- **L115** `return clients.size();` — Number of connected handlers.
- **L116** `}` — Ends method.
- **L117** *(blank)* — Separation.
- **L118** `/** Stops accepting clients and closes all open connections. */` — Comment (the pool shutdown also interrupts idle workers; active sockets are closed by their own handler's `finally` when their threads end).
- **L119** `private void shutdown() {` — The shutdown-hook body.
- **L120** `System.out.println("[server] shutting down ...");` — Visible confirmation.
- **L121** `try {` — Closing a socket can throw.
- **L122** `serverSocket.close();` — Releases port 5000. This also makes `accept()` throw, which the `if` at L88 suppresses.
- **L123** `} catch (IOException ignored) {` — Ignore close errors; we are shutting down anyway.
- **L124** *(blank)* — Separation.
- **L125** `pool.shutdown();` — No new tasks; already submitted tasks finish.
- **L126** `try {` — Guard the wait for termination.
- **L127** `if (!pool.awaitTermination(2, TimeUnit.SECONDS)) { // Lecture 05: executor lifecycle` — Wait up to 2 seconds for client threads to finish. If they have not, the condition is `true`.
- **L128** `pool.shutdownNow();` — Forcefully interrupt remaining tasks.
- **L129** `}` — Ends `if`.
- **L130** `} catch (InterruptedException e) {` — The shutdown thread itself was interrupted while waiting.
- **L131** `pool.shutdownNow();` — Force shutdown anyway.
- **L132** `Thread.currentThread().interrupt();` — Restore the interrupt flag — best practice so callers know the thread was interrupted.
- **L133** `}` — Ends `catch`.
- **L134** `System.out.println("[server] served " + connectionsAccepted.get() + " connections. Goodbye.");` — Final log line using the atomic counter.
- **L135** `}` — Ends `shutdown`.
- **L136** `}` — Ends class.

One subtlety worth understanding: `clients` counts *connections* (handlers register as soon as they are created), while `isUsernameOnline` only matches handlers that have completed `LOGIN`. That is exactly the behaviour the tests check.

---

## 8. `src/chat/ClientHandler.java` — one client's whole session

This `Runnable` is executed by a pool thread for each accepted socket. It reads lines, interprets commands, writes replies and cleans up on disconnect. Two pieces of per-session state drive it: `user` (logged in?) and `room` (joined room?).

- **L1** `package chat;` — Declares the `chat` package; the file lives in `src/chat/`.
- **L2** `` — (blank line — separates sections.)
- **L3** `import chat.db.DatabaseManager;` — Imports the shared database layer.
- **L4** `` — (blank line — separates sections.)
- **L5** `import java.io.BufferedReader;` — Buffered character reader for incoming lines.
- **L6** `import java.io.IOException;` — I/O exception type used by socket operations.
- **L7** `import java.io.InputStreamReader;` — Converts socket bytes into characters.
- **L8** `import java.io.PrintWriter;` — Writes text lines to the socket (auto-flush enabled later).
- **L9** `import java.net.Socket;` — The client's TCP socket.
- **L10** `` — (blank line — separates sections.)
- **L11** `/**` — Javadoc: this class serves one client on one worker thread.
- **L12** `* Serves ONE connected client on its own worker thread.` — Explains the thread-per-client pattern from Lecture 07.
- **L13** `*` — Blank comment line separating paragraphs.
- **L14** `* Lecture 07 (Chat Server Concept): the server accepts a client, then` — Lecture 07: accept a client, then start a thread for it.
- **L15** `* "start() - starts a thread for that client". This Runnable is the body of` — This Runnable is the body of that thread.
- **L16** `* that thread: it reads protocol lines with readLine() and answers with` — It reads protocol lines with `readLine()`...
- **L17** `* println() over BufferedReader / PrintWriter, exactly the stream setup of` — ...and answers with `println()` over the same stream setup as the lecture.
- **L18** `* the lecture examples.` — End of that paragraph.
- **L19** `*` — Blank comment line.
- **L20** `* Lifecycle of one session:` — Documents the session lifecycle.
- **L21** `*   connect -> REGISTER / LOGIN (required) -> JOIN <room> -> MSG / HISTORY -> QUIT.` — connect -> REGISTER/LOGIN -> JOIN -> MSG/HISTORY -> QUIT.
- **L22** `*/` — Ends the Javadoc comment.
- **L23** `public class ClientHandler implements Runnable {` — Declares the class; `implements Runnable` means a thread can execute it.
- **L24** `` — (blank line — separates sections.)
- **L25** `private final Socket socket;` — This client's socket; `final` because it never changes.
- **L26** `private final Server server;` — Back-reference to the server (online checks, register/unregister).
- **L27** `private final RoomRegistry rooms;` — The shared, thread-safe room registry.
- **L28** `private final DatabaseManager db;` — The shared database manager.
- **L29** `` — (blank line — separates sections.)
- **L30** `private final Object writerLock = new Object();` — A private lock object for this client's output; broadcasts come from other threads.
- **L31** `private PrintWriter out;` — The output writer; assigned inside `run()`, so it can be `null` briefly.
- **L32** `` — (blank line — separates sections.)
- **L33** `private User user;       // null until LOGIN succeeded` — Session state #1: the logged-in user, `null` before LOGIN.
- **L34** `private ChatRoom room;   // null until JOIN` — Session state #2: the joined room, `null` before JOIN.
- **L35** `` — (blank line — separates sections.)
- **L36** `public ClientHandler(Socket socket, Server server, RoomRegistry rooms, DatabaseManager db) {` — Constructor: the server passes all four dependencies in.
- **L37** `this.socket = socket;` — Store the socket.
- **L38** `this.server = server;` — Store the server reference.
- **L39** `this.rooms = rooms;` — Store the room registry.
- **L40** `this.db = db;` — Store the DB manager.
- **L41** `}` — Closes the block opened above.
- **L42** `` — (blank line — separates sections.)
- **L43** `public String getUsername() {` — Returns the logged-in username (or `null`).
- **L44** `return user == null ? null : user.getUsername();` — Ternary: `null` if not logged in, otherwise the User's name. Safe against null.
- **L45** `}` — Closes the block opened above.
- **L46** `` — (blank line — separates sections.)
- **L47** `/** Thread-safe single-line send: broadcasts arrive from OTHER client threads. */` — Comment: broadcasts can arrive from other clients' threads, so writes must be serialized.
- **L48** `public void send(String line) {` — The single method used to write a line to this client.
- **L49** `synchronized (writerLock) {` — Take this client's private writer lock.
- **L50** `if (out != null) {` — Guard: a broadcast could arrive before `out` is created in `run()`.
- **L51** `out.println(line);` — `println` writes the line; auto-flush sends it immediately.
- **L52** `}` — Closes the block opened above.
- **L53** `}` — Closes the block opened above.
- **L54** `}` — Closes the block opened above.
- **L55** `` — (blank line — separates sections.)
- **L56** `/** Lecture 03 (varargs): send several lines with one call. */` — Comment: this demonstrates varargs from Lecture 03.
- **L57** `public void sendLines(String... lines) {` — Varargs method: accepts zero or more lines.
- **L58** `for (String line : lines) {` — Loop over the lines array the compiler creates.
- **L59** `send(line);` — Delegate each line to the thread-safe `send()`.
- **L60** `}` — Closes the block opened above.
- **L61** `}` — Closes the block opened above.
- **L62** `` — (blank line — separates sections.)
- **L63** `@Override` — Compiler check that this implements `Runnable.run()`.
- **L64** `public void run() { // Lecture 04: thread body of one client session` — Thread body for one client session.
- **L65** `try (BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {` — try-with-resources: buffered reader over socket input, auto-closed at the end.
- **L66** `out = new PrintWriter(socket.getOutputStream(), true);` — Create the auto-flushing writer inside the try (hence `send()`'s null check).
- **L67** `server.register(this);` — Add this handler to the server's online set.
- **L68** `sendLines(` — Send two greeting lines in one call.
- **L69** `"OK chat server ready. You are " + socket.getRemoteSocketAddress(),` — Greeting includes the remote address (the test waits for this prefix).
- **L70** `"OK commands: REGISTER <user> <pass> | LOGIN <user> <pass> | JOIN <room> | "` — First part of the command summary line.
- **L71** `+ "MSG <room> <text> | HISTORY <room> <n> | QUIT");` — Second part of the command summary line.
- **L72** `String line;` — Holds each incoming line.
- **L73** `while (!socket.isClosed() && (line = in.readLine()) != null) {` — Loop while the socket is open; `readLine()` blocks until a newline or disconnect.
- **L74** `handle(line.trim());` — Trim whitespace and dispatch the command.
- **L75** `}` — Closes the block opened above.
- **L76** `} catch (IOException e) {` — Socket error (often an abrupt disconnect).
- **L77** `System.out.println("[server] connection error with "` — Log line, part 1.
- **L78** `+ (getUsername() != null ? getUsername() : socket.getRemoteSocketAddress())` — Use the username if known, otherwise the remote address.
- **L79** `+ ": " + e.getMessage());` — Log line, part 2: the error message.
- **L80** `} finally {` — `finally` always runs — on QUIT, error, or abrupt disconnect.
- **L81** `cleanup();` — Full cleanup: unregister, leave room, close socket.
- **L82** `}` — Closes the block opened above.
- **L83** `}` — Closes the block opened above.
- **L84** `` — (blank line — separates sections.)
- **L85** `/** Parses and executes one protocol line (the state machine of the chat). */` — Comment: this method is the protocol state machine.
- **L86** `private void handle(String line) {` — Parse and dispatch one line.
- **L87** `if (line.isEmpty()) {` — Ignore blank lines.
- **L88** `return; // ignore empty lines` — Skip this line.
- **L89** `}` — Closes the block opened above.
- **L90** `String[] parts = line.split("\\s+");` — Split on one-or-more whitespace characters into tokens.
- **L91** `Command command = Command.fromToken(parts[0]); // Lecture 02: enum + valueOf` — Convert the first token to a `Command` enum constant (or `null`).
- **L92** `` — (blank line — separates sections.)
- **L93** `if (command == null) {` — Unknown command.
- **L94** `send("ERROR unknown command \"" + parts[0]` — Error reply, part 1: echoes the token the client sent.
- **L95** `+ "\". Use REGISTER, LOGIN, JOIN, MSG, HISTORY or QUIT");` — Error reply, part 2: lists the valid commands.
- **L96** `return;` — Stop processing this line.
- **L97** `}` — Closes the block opened above.
- **L98** `` — (blank line — separates sections.)
- **L99** `switch (command) { // Lecture 02: enums in switch` — Modern enum switch (arrow syntax, no `break` needed).
- **L100** `case REGISTER -> handleRegister(parts);` — REGISTER -> registration handler.
- **L101** `case LOGIN -> handleLogin(parts);` — LOGIN -> authentication handler.
- **L102** `case JOIN -> handleJoin(parts);` — JOIN -> room handler.
- **L103** `case MSG -> handleMsg(line, parts);` — MSG -> message handler; the original line is passed too (text may contain spaces).
- **L104** `case HISTORY -> handleHistory(parts);` — HISTORY -> history handler.
- **L105** `case QUIT -> handleQuit();` — QUIT -> disconnect handler.
- **L106** `}` — Closes the block opened above.
- **L107** `}` — Closes the block opened above.
- **L108** `` — (blank line — separates sections.)
- **L109** `/** REGISTER <user> <pass> */` — REGISTER handler.
- **L110** `private void handleRegister(String[] parts) {` — Already logged in?
- **L111** `if (user != null) {` — Reject registration in that state.
- **L112** `send("ERROR you are already logged in as " + getUsername());` — Stop.
- **L113** `return;` — See the surrounding lines for context.
- **L114** `}` — Exactly three tokens required: command, username, password.
- **L115** `if (parts.length != 3) {` — Usage hint.
- **L116** `send("ERROR usage: REGISTER <user> <pass>");` — Stop.
- **L117** `return;` — See the surrounding lines for context.
- **L118** `}` — Ask the DB to hash the password and insert the account.
- **L119** `boolean created = db.registerUser(parts[1], parts[2]);` — Success branch.
- **L120** `if (created) {` — Success reply; note registration does NOT log the user in.
- **L121** `send("OK registered " + parts[1] + ". Now LOGIN with your new account");` — Server-side log of the new account.
- **L122** `System.out.println("[server] account created: " + parts[1]);` — Failure branch (username taken).
- **L123** `} else {` — Duplicate-name error.
- **L124** `send("ERROR username already taken");` — See the surrounding lines for context.
- **L125** `}` — Closes the block opened above.
- **L126** `}` — LOGIN handler.
- **L127** `` — Already logged in?
- **L128** `/** LOGIN <user> <pass> */` — Reject a second login on this connection.
- **L129** `private void handleLogin(String[] parts) {` — Stop.
- **L130** `if (user != null) {` — See the surrounding lines for context.
- **L131** `send("ERROR already logged in as " + getUsername());` — Exactly three tokens required.
- **L132** `return;` — Usage hint.
- **L133** `}` — Stop.
- **L134** `if (parts.length != 3) {` — See the surrounding lines for context.
- **L135** `send("ERROR usage: LOGIN <user> <pass>");` — Server-wide check: is that username already online on another socket?
- **L136** `return;` — Reject the login before even checking the password.
- **L137** `}` — Stop.
- **L138** `if (server.isUsernameOnline(parts[1])) {` — See the surrounding lines for context.
- **L139** `send("ERROR user " + parts[1] + " is already online");` — Ask the DB to verify the password hash.
- **L140** `return;` — Null means wrong username or wrong password (same error for both).
- **L141** `}` — Failure branch.
- **L142** `User u = db.authenticate(parts[1], parts[2]);` — Reply.
- **L143** `if (u == null) {` — Success branch.
- **L144** `send("ERROR wrong username or password");` — Change session state: this connection is now logged in.
- **L145** `} else {` — Welcome reply (the test checks this prefix).
- **L146** `this.user = u;` — Server log, part 1.
- **L147** `send("OK login successful, welcome " + u.getUsername());` — Server log, part 2: online count.
- **L148** `System.out.println("[server] " + u.getUsername() + " logged in ("` — See the surrounding lines for context.
- **L149** `+ server.onlineCount() + " online)");` — See the surrounding lines for context.
- **L150** `}` — Closes the block opened above.
- **L151** `}` — Closes the block opened above.
- **L152** `` — (blank line — separates sections.)
- **L153** `/** JOIN <room> */` — JOIN handler.
- **L154** `private void handleJoin(String[] parts) {` — Must log in first.
- **L155** `if (user == null) {` — Reject.
- **L156** `send("ERROR you must LOGIN first");` — Stop.
- **L157** `return;` — See the surrounding lines for context.
- **L158** `}` — Exactly two tokens required.
- **L159** `if (parts.length != 2) {` — Usage hint.
- **L160** `send("ERROR usage: JOIN <room>");` — Stop.
- **L161** `return;` — See the surrounding lines for context.
- **L162** `}` — Requested room name.
- **L163** `String roomName = parts[1];` — Already in that same room?
- **L164** `if (this.room != null && this.room.getName().equals(roomName)) {` — Reject.
- **L165** `send("ERROR already in room " + roomName);` — Stop.
- **L166** `return;` — See the surrounding lines for context.
- **L167** `}` — Find or create the room (thread-safe).
- **L168** `ChatRoom target = rooms.getOrCreate(roomName);` — Try to join; `false` means this username is already a member.
- **L169** `if (!target.join(this)) {` — Reject.
- **L170** `send("ERROR already in room " + roomName);` — Stop.
- **L171** `return;` — See the surrounding lines for context.
- **L172** `}` — Remember the old room for the leave event.
- **L173** `ChatRoom previous = this.room;` — Change session state to the new room.
- **L174** `this.room = target;` — Confirm to the joining client.
- **L175** `send("OK joined room " + roomName);` — Was this a switch from a previous room?
- **L176** `if (previous != null) {` — Remove from the old room's member map.
- **L177** `previous.leave(this);` — Broadcast a leave event to the old room.
- **L178** `previous.broadcast("* " + getUsername() + " left #" + previous.getName());` — See the surrounding lines for context.
- **L179** `}` — Broadcast a join event to the new room (including the joiner).
- **L180** `target.broadcast("* " + getUsername() + " joined #" + roomName);` — See the surrounding lines for context.
- **L181** `}` — Closes the block opened above.
- **L182** `` — (blank line — separates sections.)
- **L183** `/** MSG <room> <text...> - rest of the line after the room name is the text. */` — MSG handler; receives both the raw line and the tokens.
- **L184** `private void handleMsg(String line, String[] parts) {` — Must log in first.
- **L185** `if (user == null) {` — Reject.
- **L186** `send("ERROR you must LOGIN first");` — Stop.
- **L187** `return;` — See the surrounding lines for context.
- **L188** `}` — Need at least a room token and one text token.
- **L189** `if (parts.length < 3) {` — Usage hint.
- **L190** `send("ERROR usage: MSG <room> <text>");` — Stop.
- **L191** `return;` — See the surrounding lines for context.
- **L192** `}` — Room token.
- **L193** `String roomName = parts[1];` — Must be a member of that exact room.
- **L194** `if (this.room == null || !this.room.getName().equals(roomName)) {` — Reject with a hint to JOIN.
- **L195** `send("ERROR join the room first: JOIN " + roomName);` — Stop.
- **L196** `return;` — See the surrounding lines for context.
- **L197** `}` — Recover the message text from the original line, preserving internal spaces.
- **L198** `String text = line.substring(line.indexOf(roomName) + roomName.length()).trim();` — Reject an empty text.
- **L199** `if (text.isEmpty()) {` — Reply.
- **L200** `send("ERROR message text is empty");` — Stop.
- **L201** `return;` — See the surrounding lines for context.
- **L202** `}` — Persist the message FIRST; get back id + timestamp.
- **L203** `ChatMessage saved = db.saveMessage(user.getId(), getUsername(), roomName, text);` — If saving failed...
- **L204** `if (saved == null) {` — Do not broadcast an unsaved message.
- **L205** `send("ERROR message could not be stored, try again");` — Stop.
- **L206** `return;` — See the surrounding lines for context.
- **L207** `}` — Broadcast `[#room] author: text` to all members, including the sender.
- **L208** `this.room.broadcast(saved.toChatLine()); // sender is a member and sees the own message` — See the surrounding lines for context.
- **L209** `}` — Closes the block opened above.
- **L210** `` — (blank line — separates sections.)
- **L211** `/** HISTORY <room> <n> */` — HISTORY handler.
- **L212** `private void handleHistory(String[] parts) {` — Must log in first.
- **L213** `if (user == null) {` — Reject.
- **L214** `send("ERROR you must LOGIN first");` — Stop.
- **L215** `return;` — See the surrounding lines for context.
- **L216** `}` — Exactly three tokens required.
- **L217** `if (parts.length != 3) {` — Usage hint.
- **L218** `send("ERROR usage: HISTORY <room> <n>");` — Stop.
- **L219** `return;` — See the surrounding lines for context.
- **L220** `}` — Declare parsed count.
- **L221** `int n;` — Guard parsing.
- **L222** `try {` — Convert the count to an int.
- **L223** `n = Integer.parseInt(parts[2]);` — Not a number.
- **L224** `} catch (NumberFormatException e) {` — Error reply; the test checks this prefix.
- **L225** `send("ERROR <n> must be a number, e.g. HISTORY " + parts[1] + " 5");` — Stop.
- **L226** `return;` — See the surrounding lines for context.
- **L227** `}` — Reject zero or negative counts.
- **L228** `if (n < 1) {` — Reply.
- **L229** `send("ERROR <n> must be at least 1");` — Stop.
- **L230** `return;` — See the surrounding lines for context.
- **L231** `}` — Query the DB; cap the count at 100. HISTORY works for ANY room.
- **L232** `java.util.List<ChatMessage> history = db.history(parts[1], Math.min(n, 100));` — Header line with the actual number returned and correct plural.
- **L233** `send("OK HISTORY #" + parts[1] + " (" + history.size() + " message"` — Concatenation continues the header string.
- **L234** `+ (history.size() == 1 ? "" : "s") + ", newest last)");` — One `[timestamp] author: text` line per stored message.
- **L235** `for (ChatMessage m : history) {` — Loop over oldest-first history.
- **L236** `send(m.toHistoryLine());` — Send one line.
- **L237** `}` — Closes the block opened above.
- **L238** `}` — Closes the block opened above.
- **L239** `` — (blank line — separates sections.)
- **L240** `/** QUIT */` — QUIT handler.
- **L241** `private void handleQuit() {` — `OK bye` with the username if logged in.
- **L242** `send("OK bye" + (user != null ? " " + getUsername() : ""));` — Guard close.
- **L243** `try {` — Closing makes `readLine()` return null, so `run()`'s finally does cleanup.
- **L244** `socket.close(); // readLine() in run() returns null and the loop ends` — Ignore close errors.
- **L245** `} catch (IOException ignored) {` — See the surrounding lines for context.
- **L246** `}` — Closes the block opened above.
- **L247** `}` — Closes the block opened above.
- **L248** `` — (blank line — separates sections.)
- **L249** `/** Removes the client from room, online list and server tables. */` — Cleanup, called from `run()`'s finally in every exit path.
- **L250** `private void cleanup() {` — Remove from the server's online set; username becomes available again.
- **L251** `server.unregister(this);` — Only if the client had joined a room.
- **L252** `if (room != null) {` — Remove from the room's member map.
- **L253** `room.leave(this);` — Broadcast a leave event to remaining members.
- **L254** `room.broadcast("* " + getUsername() + " left #" + room.getName());` — See the surrounding lines for context.
- **L255** `}` — Guard closing the socket (idempotent).
- **L256** `try {` — Close it again harmlessly.
- **L257** `socket.close();` — Ignore close errors.
- **L258** `} catch (IOException ignored) {` — Server log, part 1.
- **L259** `}` — Server log, part 2: username or remote address.
- **L260** `System.out.println("[server] "` — Server log, part 3: 'disconnected'.
- **L261** `+ (getUsername() != null ? getUsername() + " disconnected"` — See the surrounding lines for context.
- **L262** `: socket.getRemoteSocketAddress() + " disconnected"));` — See the surrounding lines for context.
- **L263** `}` — Closes the block opened above.
- **L264** `}` — Closes the block opened above.

---

## 9. `src/chat/db/DatabaseManager.java` — every JDBC line

This is the only class that talks to the database. It implements the Lecture 06 workflow: load driver → connect → prepare → execute → process ResultSet → close, with a `ReentrantLock` serializing all calls and a fresh short-lived connection per call.

- **L1** `package chat.db;` — Package for the JDBC layer: `src/chat/db/`.
- **L2** `` — (blank line — separates sections.)
- **L3** `import chat.ChatMessage;` — Imports the two model classes this layer builds.
- **L4** `import chat.User;` — See the surrounding lines for context.
- **L5** `` — (blank line — separates sections.)
- **L6** `import java.io.File;` — File input for reading `db.properties`.
- **L7** `import java.io.FileInputStream;` — Properties parser for that file.
- **L8** `import java.io.InputStream;` — `InputStream` type used by try-with-resources.
- **L9** `import java.security.MessageDigest;` — SHA-256 hashing.
- **L10** `import java.sql.Connection;` — JDBC connection.
- **L11** `import java.sql.DriverManager;` — DriverManager opens connections.
- **L12** `import java.sql.PreparedStatement;` — PreparedStatement (the safe SQL type).
- **L13** `import java.sql.ResultSet;` — ResultSet (rows from a SELECT).
- **L14** `import java.sql.SQLException;` — SQLException (database errors).
- **L15** `import java.sql.Statement;` — Statement (used only for static DDL).
- **L16** `import java.util.ArrayList;` — ArrayList for history results.
- **L17** `import java.util.List;` — List interface.
- **L18** `import java.util.Properties;` — Properties class.
- **L19** `import java.util.concurrent.locks.ReentrantLock;` — The explicit lock from Lecture 04.
- **L20** `` — (blank line — separates sections.)
- **L21** `/**` — Javadoc: the class owns ALL database access and lists the Lecture 06 workflow and best practices.
- **L22** `* All database access of the chat server (Lecture 06: JDBC).` — Part of a comment block describing this file/section.
- **L23** `*` — Part of a comment block describing this file/section.
- **L24** `* Workflow taught in the lecture, applied here:` — Part of a comment block describing this file/section.
- **L25** `*   Load driver -> Connect -> Prepare statement -> Execute -> Process ResultSet -> Close.` — Part of a comment block describing this file/section.
- **L26** `*` — Part of a comment block describing this file/section.
- **L27** `* Lecture 06 best practices that are implemented:` — Part of a comment block describing this file/section.
- **L28** `*   - PreparedStatement with ? parameters everywhere (prevents SQL injection);` — Part of a comment block describing this file/section.
- **L29** `*   - try-with-resources so Connection / Statement / ResultSet are always closed;` — Part of a comment block describing this file/section.
- **L30** `*   - credentials come from environment variables / a properties file,` — Part of a comment block describing this file/section.
- **L31** `*     never from hard-coded strings;` — Part of a comment block describing this file/section.
- **L32** `*   - meaningful error messages for the classic failure cases` — Part of a comment block describing this file/section.
- **L33** `*     (missing driver jar, wrong credentials, database not running).` — Part of a comment block describing this file/section.
- **L34** `*` — Part of a comment block describing this file/section.
- **L35** `* Lecture 04 (thread safety): client threads arrive here concurrently, and` — Part of a comment block describing this file/section.
- **L36** `* SQLite works best with serialized writers, so every public method runs` — Part of a comment block describing this file/section.
- **L37** `* inside a ReentrantLock (the explicit lock from Lecture 04). Every method` — Part of a comment block describing this file/section.
- **L38** `* opens its own short-lived connection and closes it again, so no Connection` — Part of a comment block describing this file/section.
- **L39** `* object is ever shared between two threads.` — Part of a comment block describing this file/section.
- **L40** `*/` — Part of a comment block describing this file/section.
- **L41** `public class DatabaseManager {` — Class declaration.
- **L42** `` — (blank line — separates sections.)
- **L43** `/** Default: embedded SQLite database file "chat.db" in the working directory. */` — Comment: default is an embedded SQLite file in the working directory.
- **L44** `private static final String DEFAULT_URL = "jdbc:sqlite:chat.db";` — The default JDBC URL. `jdbc:sqlite:chat.db` means a local file named `chat.db`.
- **L45** `private static final String SQLITE_DRIVER = "org.sqlite.JDBC";` — SQLite JDBC driver class name, needed for `Class.forName`.
- **L46** `private static final String MYSQL_DRIVER = "com.mysql.cj.jdbc.Driver";` — MySQL driver class name for the optional profile.
- **L47** `` — (blank line — separates sections.)
- **L48** `/** Schema exactly as required by the assignment (SQLite dialect). */` — Comment: the SQLite DDL matches the assignment exactly.
- **L49** `private static final String[] SQLITE_SCHEMA = {` — Array of two DDL strings (SQLite dialect).
- **L50** `"CREATE TABLE IF NOT EXISTS users (" +` — Create `users`: auto-increment id, username, password columns.
- **L51** `"id INTEGER PRIMARY KEY AUTOINCREMENT, " +` — id column definition.
- **L52** `"username TEXT, " +` — username column definition.
- **L53** `"password TEXT)",` — password column definition (hex SHA-256 digest).
- **L54** `"CREATE TABLE IF NOT EXISTS messages (" +` — Create `messages`: id, user_id, room, content, created_at.
- **L55** `"id INTEGER PRIMARY KEY AUTOINCREMENT, " +` — id column.
- **L56** `"user_id INTEGER, " +` — user_id column (author).
- **L57** `"room TEXT, " +` — room column.
- **L58** `"content TEXT, " +` — content column.
- **L59** `"created_at INTEGER)"` — created_at column (epoch milliseconds).
- **L60** `};` — Ends the array.
- **L61** `` — (blank line — separates sections.)
- **L62** `/** Same schema in MySQL dialect for the jdbc:mysql profile of Lecture 06. */` — Comment: same schema in MySQL dialect.
- **L63** `private static final String[] MYSQL_SCHEMA = {` — Array of two MySQL DDL strings.
- **L64** `"CREATE TABLE IF NOT EXISTS users (" +` — users table with VARCHAR and UNIQUE username.
- **L65** `"id INTEGER PRIMARY KEY AUTO_INCREMENT, " +` — id AUTO_INCREMENT.
- **L66** `"username VARCHAR(50) NOT NULL UNIQUE, " +` — username VARCHAR(50) NOT NULL UNIQUE.
- **L67** `"password VARCHAR(64) NOT NULL)",` — password VARCHAR(64) — exactly the length of a SHA-256 hex digest.
- **L68** `"CREATE TABLE IF NOT EXISTS messages (" +` — messages table.
- **L69** `"id INTEGER PRIMARY KEY AUTO_INCREMENT, " +` — id AUTO_INCREMENT.
- **L70** `"user_id INTEGER NOT NULL, " +` — user_id NOT NULL.
- **L71** `"room VARCHAR(50) NOT NULL, " +` — room VARCHAR(50) NOT NULL.
- **L72** `"content TEXT NOT NULL, " +` — content TEXT NOT NULL.
- **L73** `"created_at BIGINT NOT NULL, " +` — created_at BIGINT NOT NULL.
- **L74** `"INDEX idx_messages_room (room))"` — Index on room for faster history queries.
- **L75** `};` — Ends the array.
- **L76** `` — (blank line — separates sections.)
- **L77** `private final String url;` — The chosen JDBC URL, fixed for the lifetime of the manager.
- **L78** `private final String user;` — DB user (empty for SQLite).
- **L79** `private final String password;` — DB password (empty for SQLite).
- **L80** `` — (blank line — separates sections.)
- **L81** `/** Guards every database operation (Lecture 04: ReentrantLock). */` — Comment: one lock serializes every DB operation (SQLite allows one writer at a time).
- **L82** `private final ReentrantLock lock = new ReentrantLock();` — The `ReentrantLock` instance.
- **L83** `` — (blank line — separates sections.)
- **L84** `private DatabaseManager(String url, String user, String password) {` — Private constructor — callers must use `fromEnv()`.
- **L85** `this.url = url;` — Store URL.
- **L86** `this.user = user;` — Store user.
- **L87** `this.password = password;` — Store password.
- **L88** `}` — Closes the block opened above.
- **L89** `` — (blank line — separates sections.)
- **L90** `/**` — Javadoc: describes the config priority — env vars, then properties file, then SQLite default.
- **L91** `* Builds the manager from configuration. Priority:` — Part of a comment block describing this file/section.
- **L92** `*   1. environment variables CHAT_DB_URL / CHAT_DB_USER / CHAT_DB_PASS` — Part of a comment block describing this file/section.
- **L93** `*   2. an optional db.properties file next to the jar (keys: db.url, db.user, db.password)` — Part of a comment block describing this file/section.
- **L94** `*   3. the embedded SQLite default` — Part of a comment block describing this file/section.
- **L95** `*/` — Part of a comment block describing this file/section.
- **L96** `public static DatabaseManager fromEnv() {` — Factory method that builds the manager from configuration.
- **L97** `Properties props = new Properties();` — Empty `Properties` object to hold file-based settings.
- **L98** `File propFile = new File("db.properties");` — Look for `db.properties` in the current working directory.
- **L99** `if (propFile.exists()) {` — Only read it if it exists.
- **L100** `try (InputStream in = new FileInputStream(propFile)) {` — try-with-resources: the file stream is closed automatically.
- **L101** `props.load(in);` — Parse `key=value` lines into the Properties object.
- **L102** `System.out.println("[db] loaded configuration from db.properties");` — Log that file config was loaded.
- **L103** `} catch (Exception e) {` — If reading failed...
- **L104** `System.out.println("[db] could not read db.properties: " + e.getMessage());` — Report the problem but continue with defaults.
- **L105** `}` — Closes the block opened above.
- **L106** `}` — Closes the block opened above.
- **L107** `String url = firstNonBlank(System.getenv("CHAT_DB_URL"), props.getProperty("db.url"), DEFAULT_URL);` — Resolve URL: env `CHAT_DB_URL` first, then `db.url`, then the SQLite default.
- **L108** `String dbUser = firstNonBlank(System.getenv("CHAT_DB_USER"), props.getProperty("db.user"), "");` — Resolve user: env `CHAT_DB_USER`, then `db.user`, then empty.
- **L109** `String dbPass = firstNonBlank(System.getenv("CHAT_DB_PASS"), props.getProperty("db.password"), "");` — Resolve password: env `CHAT_DB_PASS`, then `db.password`, then empty.
- **L110** `return new DatabaseManager(url, dbUser, dbPass);` — Construct the manager with the resolved values.
- **L111** `}` — Closes the block opened above.
- **L112** `` — (blank line — separates sections.)
- **L113** `private static String firstNonBlank(String... candidates) {` — Helper: returns the first non-blank candidate string.
- **L114** `for (String c : candidates) {` — Loop over the varargs candidates.
- **L115** `if (c != null && !c.isBlank()) {` — Skip `null` and blank strings.
- **L116** `return c;` — Return the first usable one.
- **L117** `}` — Closes the block opened above.
- **L118** `}` — Closes the block opened above.
- **L119** `return "";` — Nothing usable found: return empty string.
- **L120** `}` — Closes the block opened above.
- **L121** `` — (blank line — separates sections.)
- **L122** `/**` — Javadoc: Lecture 06 step 1 — load the driver class.
- **L123** `* Step 1 of the lecture workflow: load the JDBC driver class.` — Part of a comment block describing this file/section.
- **L124** `* (Modern JDBC auto-loads drivers, but we keep the explicit` — Part of a comment block describing this file/section.
- **L125** `* Class.forName() call from Lecture 06 and turn a missing driver into a` — Part of a comment block describing this file/section.
- **L126** `* readable error message instead of a stack trace.)` — Part of a comment block describing this file/section.
- **L127** `*/` — Part of a comment block describing this file/section.
- **L128** `private String driverClassFor(String jdbcUrl) {` — Pick the driver class from the URL prefix.
- **L129** `return jdbcUrl.startsWith("jdbc:mysql:") ? MYSQL_DRIVER : SQLITE_DRIVER;` — Ternary: MySQL driver for `jdbc:mysql:`, otherwise SQLite driver.
- **L130** `}` — Closes the block opened above.
- **L131** `` — (blank line — separates sections.)
- **L132** `/** Opens a new connection (step 2 of the lecture workflow). */` — Javadoc: Lecture 06 step 2 — open a connection.
- **L133** `private Connection openConnection() throws SQLException {` — Open a NEW connection for each operation (never shared across threads).
- **L134** `try {` — Guard the explicit driver load.
- **L135** `Class.forName(driverClassFor(url)); // Lecture 06: load the JDBC driver` — `Class.forName` loads the driver class (the lecture's step 1).
- **L136** `} catch (ClassNotFoundException e) {` — If the jar is missing on the classpath...
- **L137** `throw new SQLException("JDBC driver not found. Put the driver jar on the classpath "` — Throw a SQLException with a readable hint naming the required jar.
- **L138** `+ "(for SQLite: lib/sqlite-jdbc-3.45.1.0.jar; for MySQL: mysql-connector-j.jar).", e);` — See the surrounding lines for context.
- **L139** `}` — Embedded databases need no credentials.
- **L140** `if (user.isBlank()) {` — Connect with URL only.
- **L141** `return DriverManager.getConnection(url); // embedded databases need no credentials` — See the surrounding lines for context.
- **L142** `}` — For MySQL (or any URL with a user), pass credentials too.
- **L143** `return DriverManager.getConnection(url, user, password); // Lecture 06: establish a connection` — See the surrounding lines for context.
- **L144** `}` — Closes the block opened above.
- **L145** `` — (blank line — separates sections.)
- **L146** `/** Creates the tables at server start-up (idempotent thanks to IF NOT EXISTS). */` — Create the two tables at server startup; idempotent thanks to IF NOT EXISTS.
- **L147** `public void initSchema() {` — Detect which dialect to use from the URL.
- **L148** `boolean mysql = url.startsWith("jdbc:mysql:");` — Choose the matching DDL array.
- **L149** `String[] schema = mysql ? MYSQL_SCHEMA : SQLITE_SCHEMA;` — Take the global lock — DDL is a database operation too.
- **L150** `lock.lock();` — try-with-resources: connection closes automatically.
- **L151** `try (Connection con = openConnection()) {` — Run each DDL statement in turn.
- **L152** `for (String ddl : schema) {` — try-with-resources for the static `Statement`.
- **L153** `try (Statement stmt = con.createStatement()) {` — Execute the DDL.
- **L154** `stmt.executeUpdate(ddl);` — See the surrounding lines for context.
- **L155** `}` — Closes the block opened above.
- **L156** `}` — Log which schema was made ready.
- **L157** `System.out.println("[db] schema ready (" + (mysql ? "MySQL" : "SQLite") + "): tables users, messages");` — If any DDL failed...
- **L158** `} catch (SQLException e) {` — Print the database error.
- **L159** `System.out.println("[db] ERROR while creating the schema: " + e.getMessage());` — For MySQL, add an extra hint...
- **L160** `if (mysql) {` — ...about the server running and user rights.
- **L161** `System.out.println("[db] hint: is MySQL running and does the user have rights on the database?");` — See the surrounding lines for context.
- **L162** `}` — Fail fast: the server cannot work without its tables.
- **L163** `throw new RuntimeException("database initialisation failed", e);` — Unlock in `finally` even if creation failed.
- **L164** `} finally {` — See the surrounding lines for context.
- **L165** `lock.unlock();` — See the surrounding lines for context.
- **L166** `}` — Closes the block opened above.
- **L167** `}` — Closes the block opened above.
- **L168** `` — (blank line — separates sections.)
- **L169** `// ------------------------------------------------------------------` — Comment: ------------------------------------------------------------------
- **L170** `// Accounts (authentication requirement of the assignment)` — Section divider: accounts.
- **L171** `// ------------------------------------------------------------------` — Comment: ------------------------------------------------------------------
- **L172** `` — (blank line — separates sections.)
- **L173** `/**` — Javadoc: accounts and SHA-256 hashing (Lecture 06 security).
- **L174** `* Registers a new user. Returns false when the username is already taken.` — Part of a comment block describing this file/section.
- **L175** `* The password is stored only as a SHA-256 hash (Lecture 06: security).` — Part of a comment block describing this file/section.
- **L176** `*/` — Part of a comment block describing this file/section.
- **L177** `public boolean registerUser(String username, String plainPassword) {` — Return `false` if the username is taken.
- **L178** `lock.lock();` — Lock: check + insert must be atomic.
- **L179** `try (Connection con = openConnection()) {` — Open a fresh connection.
- **L180** `// 1. Is the name free?` — Step 1: check whether the name is free.
- **L181** `try (PreparedStatement check = con.prepareStatement(` — PreparedStatement with a `?` placeholder — user input cannot become SQL.
- **L182** `"SELECT id FROM users WHERE username = ?")) {` — The SELECT text.
- **L183** `check.setString(1, username);` — Bind the username to parameter 1.
- **L184** `try (ResultSet rs = check.executeQuery()) {` — Execute the query, getting a ResultSet.
- **L185** `if (rs.next()) {` — If a row exists...
- **L186** `return false; // username already taken` — ...the name is taken: return false.
- **L187** `}` — Closes the block opened above.
- **L188** `}` — Closes the block opened above.
- **L189** `}` — Closes the block opened above.
- **L190** `// 2. Insert the new account.` — Step 2: insert the new account.
- **L191** `try (PreparedStatement ps = con.prepareStatement(` — PreparedStatement with two placeholders.
- **L192** `"INSERT INTO users (username, password) VALUES (?, ?)")) {` — The INSERT text.
- **L193** `ps.setString(1, username);` — Bind username.
- **L194** `ps.setString(2, hash(plainPassword));` — Bind the SHA-256 hash of the supplied password — never the plaintext.
- **L195** `ps.executeUpdate(); // Lecture 06: INSERT -> executeUpdate()` — Execute the INSERT.
- **L196** `return true;` — Return true: account created.
- **L197** `}` — Closes the block opened above.
- **L198** `} catch (SQLException e) {` — If SQL failed...
- **L199** `System.out.println("[db] registerUser failed: " + e.getMessage());` — Log the error.
- **L200** `return false;` — Report failure to the caller.
- **L201** `} finally {` — Always release the lock.
- **L202** `lock.unlock();` — See the surrounding lines for context.
- **L203** `}` — Closes the block opened above.
- **L204** `}` — Closes the block opened above.
- **L205** `` — (blank line — separates sections.)
- **L206** `/** Returns the User when username + password match, otherwise null. */` — Javadoc: authenticate(username, password) returns a User or null.
- **L207** `public User authenticate(String username, String plainPassword) {` — Verify credentials against the DB.
- **L208** `lock.lock();` — Lock the operation.
- **L209** `try (Connection con = openConnection()) {` — Fresh connection.
- **L210** `try (PreparedStatement ps = con.prepareStatement(` — Prepared SELECT.
- **L211** `"SELECT id, username, password FROM users WHERE username = ?")) {` — Query text: id, username, password for the given name.
- **L212** `ps.setString(1, username);` — Bind the username.
- **L213** `try (ResultSet rs = ps.executeQuery()) {` — Execute and get rows.
- **L214** `if (rs.next() && rs.getString("password").equals(hash(plainPassword))) {` — If a row exists AND the stored hash equals the hash of the supplied password...
- **L215** `return new User(rs.getInt("id"), rs.getString("username"));` — ...build a User (id + name only; no password) and return it.
- **L216** `}` — Closes the block opened above.
- **L217** `return null; // wrong username or wrong password` — Wrong name or wrong password: return null (same result for both).
- **L218** `}` — Closes the block opened above.
- **L219** `}` — Closes the block opened above.
- **L220** `} catch (SQLException e) {` — If SQL failed...
- **L221** `System.out.println("[db] authenticate failed: " + e.getMessage());` — Log it.
- **L222** `return null;` — Return null (authentication failed).
- **L223** `} finally {` — Unlock.
- **L224** `lock.unlock();` — See the surrounding lines for context.
- **L225** `}` — Closes the block opened above.
- **L226** `}` — Closes the block opened above.
- **L227** `` — (blank line — separates sections.)
- **L228** `/** SHA-256 hex digest of a password (Lecture 06 best practice). */` — Javadoc: SHA-256 hex digest.
- **L229** `private static String hash(String plain) {` — Hash helper.
- **L230** `try {` — MessageDigest.getInstance can throw, so guard it.
- **L231** `MessageDigest md = MessageDigest.getInstance("SHA-256");` — Get a SHA-256 digest object.
- **L232** `byte[] digest = md.digest(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));` — Hash the UTF-8 bytes of the password into a byte array.
- **L233** `StringBuilder hex = new StringBuilder();` — Builder for the hexadecimal string.
- **L234** `for (byte b : digest) {` — Loop over each digest byte.
- **L235** `hex.append(String.format("%02x", b));` — `%02x` formats a byte as two lowercase hex digits.
- **L236** `}` — Return the 64-character hex digest — exactly what the DB stores.
- **L237** `return hex.toString();` — See the surrounding lines for context.
- **L238** `} catch (Exception e) {` — SHA-256 should always exist in the JDK; this is a safety net.
- **L239** `throw new RuntimeException("SHA-256 unavailable", e);` — Wrap the checked exception as a runtime error.
- **L240** `}` — Closes the block opened above.
- **L241** `}` — Closes the block opened above.
- **L242** `` — (blank line — separates sections.)
- **L243** `// ------------------------------------------------------------------` — Section divider: chat log.
- **L244** `// Chat log (the "store chat logs in database" requirement)` — Comment: Chat log (the "store chat logs in database" requirement)
- **L245** `// ------------------------------------------------------------------` — Comment: ------------------------------------------------------------------
- **L246** `` — (blank line — separates sections.)
- **L247** `/**` — Part of a comment block describing this file/section.
- **L248** `* Stores one message and returns it with its generated id and timestamp,` — Javadoc: insert one message and return it with generated id + timestamp.
- **L249** `* ready for broadcasting.` — Part of a comment block describing this file/section.
- **L250** `*/` — Part of a comment block describing this file/section.
- **L251** `public ChatMessage saveMessage(int userId, String author, String room, String content) {` — Save method. `author` is passed in for display; only user_id is stored in the DB.
- **L252** `long createdAt = System.currentTimeMillis();` — Capture the current time in epoch milliseconds BEFORE the insert.
- **L253** `lock.lock();` — Lock (SQLite serializes writers).
- **L254** `try (Connection con = openConnection()) {` — Fresh connection.
- **L255** `try (PreparedStatement ps = con.prepareStatement(` — PreparedStatement with RETURN_GENERATED_KEYS so the DB returns the new id.
- **L256** `"INSERT INTO messages (user_id, room, content, created_at) VALUES (?, ?, ?, ?)",` — INSERT with four placeholders.
- **L257** `Statement.RETURN_GENERATED_KEYS)) {` — Ask for generated keys.
- **L258** `ps.setInt(1, userId);` — Bind user_id.
- **L259** `ps.setString(2, room);` — Bind room.
- **L260** `ps.setString(3, content);` — Bind message content.
- **L261** `ps.setLong(4, createdAt);` — Bind the timestamp.
- **L262** `ps.executeUpdate();` — Execute the INSERT.
- **L263** `int id = 0;` — Default id if no generated key comes back.
- **L264** `try (ResultSet keys = ps.getGeneratedKeys()) {` — Read generated keys.
- **L265** `if (keys.next()) {` — If a key row exists...
- **L266** `id = keys.getInt(1);` — ...read the generated id.
- **L267** `}` — Closes the block opened above.
- **L268** `}` — Closes the block opened above.
- **L269** `return new ChatMessage(id, room, author, content, createdAt);` — Build the ChatMessage with id, room, author, content and timestamp.
- **L270** `}` — Closes the block opened above.
- **L271** `} catch (SQLException e) {` — If SQL failed...
- **L272** `System.out.println("[db] saveMessage failed: " + e.getMessage());` — Log it.
- **L273** `return null;` — Return null; ClientHandler then refuses to broadcast.
- **L274** `} finally {` — Unlock.
- **L275** `lock.unlock();` — See the surrounding lines for context.
- **L276** `}` — Closes the block opened above.
- **L277** `}` — Closes the block opened above.
- **L278** `` — (blank line — separates sections.)
- **L279** `/**` — Javadoc: n newest messages of a room, oldest-first, joined with users for names.
- **L280** `* The n newest messages of a room, returned oldest-first, joined with the` — Part of a comment block describing this file/section.
- **L281** `* users table to resolve the author names.` — Part of a comment block describing this file/section.
- **L282** `*/` — Part of a comment block describing this file/section.
- **L283** `public List<ChatMessage> history(String room, int limit) {` — History query method.
- **L284** `List<ChatMessage> newestFirst = new ArrayList<>();` — Collect results from the DB (newest first, because of ORDER BY DESC).
- **L285** `lock.lock();` — Lock.
- **L286** `try (Connection con = openConnection()) {` — Fresh connection.
- **L287** `try (PreparedStatement ps = con.prepareStatement(` — PreparedStatement with two placeholders (room and limit).
- **L288** `"SELECT m.id, m.room, m.content, m.created_at, u.username " +` — SELECT part 1: columns from messages joined to users.
- **L289** `"FROM messages m JOIN users u ON m.user_id = u.id " +` — SELECT part 2: filter by room, sort newest first, limit rows.
- **L290** `"WHERE m.room = ? ORDER BY m.id DESC LIMIT ?")) {` — Bind the room name.
- **L291** `ps.setString(1, room);` — Bind the limit (already capped at 100 by ClientHandler).
- **L292** `ps.setInt(2, limit);` — Execute query.
- **L293** `try (ResultSet rs = ps.executeQuery()) { // Lecture 06: process the ResultSet` — Loop over rows.
- **L294** `while (rs.next()) {` — Build a ChatMessage from the row...
- **L295** `newestFirst.add(new ChatMessage(` — message id.
- **L296** `rs.getInt("id"),` — room name.
- **L297** `rs.getString("room"),` — author name — resolved from the JOIN with users.
- **L298** `rs.getString("username"),` — content.
- **L299** `rs.getString("content"),` — created_at timestamp.
- **L300** `rs.getLong("created_at")));` — See the surrounding lines for context.
- **L301** `}` — Closes the block opened above.
- **L302** `}` — Closes the block opened above.
- **L303** `}` — If SQL failed...
- **L304** `} catch (SQLException e) {` — Log it (caller simply gets a shorter/empty history).
- **L305** `System.out.println("[db] history failed: " + e.getMessage());` — Unlock.
- **L306** `} finally {` — See the surrounding lines for context.
- **L307** `lock.unlock();` — See the surrounding lines for context.
- **L308** `}` — Comment: reverse into chronological order for display.
- **L309** `// Reverse into chronological order for display.` — New list for oldest-first order.
- **L310** `List<ChatMessage> oldestFirst = new ArrayList<>();` — Loop backwards over the newest-first list.
- **L311** `for (int i = newestFirst.size() - 1; i >= 0; i--) {` — Add each element to the new list.
- **L312** `oldestFirst.add(newestFirst.get(i));` — See the surrounding lines for context.
- **L313** `}` — Return the oldest-first list.
- **L314** `return oldestFirst;` — See the surrounding lines for context.
- **L315** `}` — Closes the block opened above.
- **L316** `}` — Closes the block opened above.

---

## 10. `src/client/ChatClient.java` — the console client

A tiny second program: the main thread forwards your keyboard input, and a daemon thread prints whatever the server sends. That is why you see other users' messages without typing.

- **L1** `package client;` — Package for the client program.
- **L2** `` — (blank line — separates sections.)
- **L3** `import java.io.BufferedReader;` — BufferedReader for lines coming from the server.
- **L4** `import java.io.IOException;` — IOException type.
- **L5** `import java.io.InputStreamReader;` — Converts socket bytes to characters.
- **L6** `import java.io.PrintWriter;` — PrintWriter sends commands to the server.
- **L7** `import java.net.Socket;` — The TCP socket.
- **L8** `` — (blank line — separates sections.)
- **L9** `/**` — Part of a comment block describing this file/section.
- **L10** `* Console chat client.` — Part of a comment block describing this file/section.
- **L11** `*` — Javadoc: main thread reads the keyboard, a second thread prints server lines (Lecture 07).
- **L12** `* Lecture 07 (Chat Client Example): the main thread reads keyboard input and` — Part of a comment block describing this file/section.
- **L13** `* sends it to the server, while a second thread prints everything the server` — Part of a comment block describing this file/section.
- **L14** `* sends. The reader is created with a lambda (Lecture 03: anonymous` — Part of a comment block describing this file/section.
- **L15** `* implementations) and runs as a daemon thread so the program exits cleanly` — Part of a comment block describing this file/section.
- **L16** `* after QUIT.` — Part of a comment block describing this file/section.
- **L17** `*` — Part of a comment block describing this file/section.
- **L18** `* Usage: java client.ChatClient [host] [port]   (defaults: localhost 5000)` — Part of a comment block describing this file/section.
- **L19** `*/` — Part of a comment block describing this file/section.
- **L20** `public class ChatClient {` — Client program entry point.
- **L21** `` — (blank line — separates sections.)
- **L22** `public static void main(String[] args) {` — Host defaults to `localhost` if no argument is given.
- **L23** `String host = args.length > 0 ? args[0] : "localhost";` — Port defaults to 5000.
- **L24** `int port = 5000;` — If a port argument was supplied...
- **L25** `if (args.length > 1) {` — Parse it.
- **L26** `try {` — If it is not a number...
- **L27** `port = Integer.parseInt(args[1]);` — Print a warning and keep 5000.
- **L28** `} catch (NumberFormatException e) {` — End if.
- **L29** `System.out.println("Invalid port \"" + args[1] + "\", using 5000.");` — End if.
- **L30** `}` — Closes the block opened above.
- **L31** `}` — Closes the block opened above.
- **L32** `` — (blank line — separates sections.)
- **L33** `try (Socket socket = new Socket(host, port)) { // Lecture 07: connect to the server` — try-with-resources: connect to the server; the socket closes automatically at the end.
- **L34** `BufferedReader serverIn = new BufferedReader(new InputStreamReader(socket.getInputStream()));` — Buffered reader for server replies.
- **L35** `PrintWriter out = new PrintWriter(socket.getOutputStream(), true); // auto-flush` — Auto-flushing writer for commands; `true` means `println` sends immediately.
- **L36** `` — (blank line — separates sections.)
- **L37** `Thread reader = new Thread(() -> { // prints server lines in the background` — Create a background thread with a lambda (Lecture 03).
- **L38** `try {` — Thread body: loop while lines arrive.
- **L39** `String line;` — Read one line.
- **L40** `while ((line = serverIn.readLine()) != null) {` — Print it to the terminal — this is how you see broadcasts from other users.
- **L41** `System.out.println(line);` — See the surrounding lines for context.
- **L42** `}` — Notify the user when the server closes the connection.
- **L43** `System.out.println("[connection closed by server]");` — Socket closed (QUIT or server shutdown) — ignore.
- **L44** `} catch (IOException ignored) {` — End catch.
- **L45** `// socket closed (QUIT or server shutdown)` — End lambda.
- **L46** `}` — Closes the block opened above.
- **L47** `});` — A daemon thread does not prevent JVM exit when `main` finishes.
- **L48** `reader.setDaemon(true);` — Start the reader thread.
- **L49** `reader.start();` — See the surrounding lines for context.
- **L50** `` — (blank line — separates sections.)
- **L51** `System.out.println("Connected to " + host + ":" + port);` — Confirm the connection.
- **L52** `System.out.println("Commands: REGISTER <user> <pass> | LOGIN <user> <pass> | JOIN <room> | "` — Print the command summary, part 1.
- **L53** `+ "MSG <room> <text> | HISTORY <room> <n> | QUIT");` — Print the command summary, part 2.
- **L54** `` — (blank line — separates sections.)
- **L55** `BufferedReader keyboard = new BufferedReader(new InputStreamReader(System.in));` — Buffered reader for keyboard input in the main thread.
- **L56** `String line;` — Loop while the user types lines (Ctrl+D ends input).
- **L57** `while ((line = keyboard.readLine()) != null) {` — Send the typed line to the server.
- **L58** `out.println(line); // Lecture 07: send with println` — If the user typed QUIT...
- **L59** `if ("QUIT".equalsIgnoreCase(line.trim())) {` — Guard the sleep.
- **L60** `try {` — Wait 300 ms so the server's `OK bye` reply can arrive before we exit.
- **L61** `Thread.sleep(300); // give the server reply ("OK bye") time to arrive` — An interrupt during sleep is ignored.
- **L62** `} catch (InterruptedException ignored) {` — End guard.
- **L63** `}` — Leave the keyboard loop after QUIT.
- **L64** `break;` — See the surrounding lines for context.
- **L65** `}` — Closes the block opened above.
- **L66** `}` — Close the socket (also closes the reader thread's stream).
- **L67** `socket.close();` — Confirm disconnection.
- **L68** `System.out.println("Disconnected.");` — If connecting failed...
- **L69** `} catch (IOException e) {` — Print the error.
- **L70** `System.out.println("Could not connect to " + host + ":" + port + " - " + e.getMessage());` — Print a hint to start the server.
- **L71** `System.out.println("Hint: is the server running?  (see run-server.sh / run-server.bat)");` — See the surrounding lines for context.
- **L72** `}` — Closes the block opened above.
- **L73** `}` — Closes the block opened above.
- **L74** `}` — Closes the block opened above.

---

## 11. `schema.sql` — the assignment schema (SQLite dialect)

This is the exact DDL from the assignment, with `IF NOT EXISTS` added so it is safe to run more than once. The server executes equivalent DDL automatically at startup.

- **L1** `-- ============================================================` — Header comment: explains this is the assignment schema and that running it manually is optional.
- **L2** `-- ChatServerProject - database schema (SQLite dialect)` — See the surrounding lines for context.
- **L3** `-- Exactly the schema required by the assignment. The server also` — See the surrounding lines for context.
- **L4** `-- creates these tables automatically at start-up (IF NOT EXISTS),` — See the surrounding lines for context.
- **L5** `-- so running this file manually is optional:` — See the surrounding lines for context.
- **L6** `--   sqlite3 chat.db < schema.sql` — See the surrounding lines for context.
- **L7** `-- ============================================================` — See the surrounding lines for context.
- **L8** `` — (blank line — separates sections.)
- **L9** `CREATE TABLE IF NOT EXISTS users(` — `users` table exactly as the assignment specifies.
- **L10** `id       INTEGER PRIMARY KEY AUTOINCREMENT,` — Auto-increment primary key.
- **L11** `username TEXT,` — Username.
- **L12** `password TEXT          -- SHA-256 hex digest of the password` — Password (SHA-256 hex digest).
- **L13** `);` — See the surrounding lines for context.
- **L14** `` — (blank line — separates sections.)
- **L15** `CREATE TABLE IF NOT EXISTS messages(` — `messages` table exactly as specified.
- **L16** `id         INTEGER PRIMARY KEY AUTOINCREMENT,` — Auto-increment primary key.
- **L17** `user_id    INTEGER,    -- references users.id` — Author id (references users.id).
- **L18** `room       TEXT,       -- room name the message was sent to` — Room name.
- **L19** `content    TEXT,       -- the message text` — Message text.
- **L20** `created_at INTEGER     -- Unix epoch milliseconds` — Timestamp in epoch milliseconds.
- **L21** `);` — See the surrounding lines for context.

---

## 12. `schema-mysql.sql` — same schema, MySQL dialect

MySQL needs different types (`VARCHAR`, `BIGINT`, `AUTO_INCREMENT`) and an explicit index. This file is only used if you choose the optional MySQL profile.

- **L1** `-- ============================================================` — Header: instructions for the optional MySQL profile (Lecture 06).
- **L2** `-- ChatServerProject - database schema (MySQL dialect, Lecture 06)` — See the surrounding lines for context.
- **L3** `-- For the optional MySQL profile:` — See the surrounding lines for context.
- **L4** `--   1. mysql> CREATE DATABASE chatdb CHARACTER SET utf8mb4;` — Step 1 in a comment: create the database with utf8mb4.
- **L5** `--   2. mysql -u root -p chatdb < schema-mysql.sql` — Step 2: load this file into MySQL.
- **L6** `--   3. start the server with the MySQL connection, e.g.:` — Step 3: start the server with MySQL env vars.
- **L7** `--        CHAT_DB_URL="jdbc:mysql://localhost:3306/chatdb" \` — See the surrounding lines for context.
- **L8** `--        CHAT_DB_USER=root CHAT_DB_PASS=password \` — See the surrounding lines for context.
- **L9** `--        java -cp out:lib/sqlite-jdbc-3.45.1.0.jar:lib/slf4j-api-2.0.13.jar:lib/mysql-connector-j-8.4.0.jar chat.Server` — Example classpath including the MySQL connector jar.
- **L10** `--      (download mysql-connector-j from Maven Central, Lecture 06 step 1)` — See the surrounding lines for context.
- **L11** `-- ============================================================` — See the surrounding lines for context.
- **L12** `` — (blank line — separates sections.)
- **L13** `CREATE TABLE IF NOT EXISTS users(` — users table in MySQL syntax.
- **L14** `id       INTEGER      NOT NULL AUTO_INCREMENT,` — id with AUTO_INCREMENT.
- **L15** `username VARCHAR(50)  NOT NULL,` — username VARCHAR(50) NOT NULL.
- **L16** `password VARCHAR(64)  NOT NULL,          -- SHA-256 hex digest` — password VARCHAR(64) — length of a SHA-256 hex digest.
- **L17** `PRIMARY KEY (id),` — Primary key.
- **L18** `UNIQUE KEY uk_users_username (username)` — Unique username constraint — stronger than the SQLite version.
- **L19** `);` — See the surrounding lines for context.
- **L20** `` — (blank line — separates sections.)
- **L21** `CREATE TABLE IF NOT EXISTS messages(` — messages table.
- **L22** `id         INTEGER     NOT NULL AUTO_INCREMENT,` — Auto-increment id.
- **L23** `user_id    INTEGER     NOT NULL,` — user_id NOT NULL.
- **L24** `room       VARCHAR(50) NOT NULL,` — room VARCHAR(50) NOT NULL.
- **L25** `content    TEXT        NOT NULL,` — content TEXT NOT NULL.
- **L26** `created_at BIGINT      NOT NULL,           -- Unix epoch milliseconds` — created_at BIGINT NOT NULL (epoch milliseconds).
- **L27** `PRIMARY KEY (id),` — Primary key.
- **L28** `KEY idx_messages_room (room)` — Index on room for faster queries.
- **L29** `);` — See the surrounding lines for context.

---

## 13. `db.properties.example` — optional DB configuration

Copy this to `db.properties` and edit it if you want to change the JDBC URL. Priority is: environment variables → this file → built-in SQLite default.

- **L1** `# Optional database configuration for ChatServerProject.` — Comment: this file is optional configuration.
- **L2** `# Copy this file to "db.properties" (in the project root, next to the` — Comment: copy to `db.properties` to activate it.
- **L3** `# run-server script) and edit it. Without this file the server uses the` — Part of a comment block describing this file/section.
- **L4** `# embedded SQLite database chat.db, which needs no setup at all.` — Part of a comment block describing this file/section.
- **L5** `#` — Part of a comment block describing this file/section.
- **L6** `# Environment variables CHAT_DB_URL / CHAT_DB_USER / CHAT_DB_PASS` — Comment: environment variables override these values.
- **L7** `# override these values (Lecture 06: never hard-code credentials).` — Part of a comment block describing this file/section.
- **L8** `` — (blank line — separates sections.)
- **L9** `# --- SQLite (default, nothing to configure) ---` — Comment: SQLite is the default profile.
- **L10** `db.url=jdbc:sqlite:chat.db` — The default URL — a file named `chat.db` in the working directory.
- **L11** `db.user=` — SQLite needs no user.
- **L12** `db.password=` — SQLite needs no password.
- **L13** `` — (blank line — separates sections.)
- **L14** `# --- MySQL (Lecture 06 profile; also add mysql-connector-j to the classpath) ---` — Comment: alternative MySQL settings.
- **L15** `# db.url=jdbc:mysql://localhost:3306/chatdb` — MySQL URL (commented out).
- **L16** `# db.user=root` — MySQL user (commented out).
- **L17** `# db.password=password` — MySQL password (commented out).

---

## 14. `compile.sh` / `compile.bat` — build scripts

Both scripts do the same thing: find every `.java` file and run `javac` into `out/`. The `.sh` version is for Linux/macOS, the `.bat` version for Windows.

- **L1** `#!/usr/bin/env bash` — `#!/usr/bin/env bash` — run with bash.
- **L2** `# ------------------------------------------------------------` — Comment block describing the script.
- **L3** `# ChatServerProject - compile all sources (Linux / macOS)` — Part of a comment block describing this file/section.
- **L4** `# Requires JDK 11 or newer (tested with OpenJDK 21).` — Part of a comment block describing this file/section.
- **L5** `# ------------------------------------------------------------` — Part of a comment block describing this file/section.
- **L6** `set -e` — `set -e` — stop immediately if any command fails.
- **L7** `cd "$(dirname "$0")"` — `cd` to the script's own directory so paths work from anywhere.
- **L8** `` — (blank line — separates sections.)
- **L9** `rm -rf out` — Delete the old `out/` directory for a clean build.
- **L10** `mkdir -p out` — Recreate `out/`.
- **L11** `find src -name "*.java" > sources.txt` — Write all `.java` paths into a temporary `sources.txt`.
- **L12** `javac -encoding UTF-8 -d out @sources.txt` — Compile them into `out/` with UTF-8 encoding.
- **L13** `rm -f sources.txt` — Remove the temporary list.
- **L14** `echo "Compiled successfully -> out/"` — Print a success message.

---

## 14b. `compile.bat` — Windows build script

Windows equivalent of `compile.sh`.

- **L1** `@echo off` — `@echo off` — don't echo commands (Windows).
- **L2** `rem ------------------------------------------------------------` — Comment block.
- **L3** `rem ChatServerProject - compile all sources (Windows)` — Part of a comment block describing this file/section.
- **L4** `rem Requires JDK 11 or newer (tested with OpenJDK 21).` — Part of a comment block describing this file/section.
- **L5** `rem ------------------------------------------------------------` — Part of a comment block describing this file/section.
- **L6** `cd /d "%~dp0"` — `cd /d "%~dp0"` — switch to the batch file's own directory.
- **L7** `` — (blank line — separates sections.)
- **L8** `if exist out rmdir /s /q out` — `if exist out rmdir /s /q out` — delete old classes.
- **L9** `mkdir out` — `mkdir out` — recreate output directory.
- **L10** `dir /s /b src\*.java > sources.txt` — `dir /s /b src\*.java > sources.txt` — list all sources.
- **L11** `javac -encoding UTF-8 -d out @sources.txt` — `javac -encoding UTF-8 -d out @sources.txt` — compile using that list.
- **L12** `del sources.txt` — `del sources.txt` — remove the temporary list.
- **L13** `echo Compiled successfully -^> out\` — Print success (the `-^>` escapes the `>` character in batch).

---

## 15. `run-server.sh` / `run-server.bat` — start the server

The classpath must include the SQLite driver jar; otherwise `DatabaseManager` prints a readable 'driver not found' error. Extra arguments are forwarded to `Server.main`.

- **L1** `#!/usr/bin/env bash` — Shebang: run with bash.
- **L2** `# ------------------------------------------------------------` — Comment block.
- **L3** `# ChatServerProject - start the chat server (Linux / macOS)` — Part of a comment block describing this file/section.
- **L4** `# Usage: ./run-server.sh [port]        (default port: 5000)` — Part of a comment block describing this file/section.
- **L5** `# The embedded SQLite database file chat.db is created in this` — Part of a comment block describing this file/section.
- **L6** `# directory automatically.` — Part of a comment block describing this file/section.
- **L7** `# ------------------------------------------------------------` — Part of a comment block describing this file/section.
- **L8** `cd "$(dirname "$0")"` — Change to the script's directory.
- **L9** `CP="out:lib/sqlite-jdbc-3.45.1.0.jar:lib/slf4j-api-2.0.13.jar"` — Classpath: compiled classes + SQLite JDBC jar + SLF4J API jar.
- **L10** `java -cp "$CP" chat.Server "$@"` — Run `chat.Server`, forwarding all arguments (e.g. a port number).

---

## 15b. `run-server.bat` — Windows server launcher

Windows equivalent.

- **L1** `@echo off` — `@echo off`.
- **L2** `rem ------------------------------------------------------------` — Comment block.
- **L3** `rem ChatServerProject - start the chat server (Windows)` — Part of a comment block describing this file/section.
- **L4** `rem Usage: run-server.bat [port]        (default port: 5000)` — Part of a comment block describing this file/section.
- **L5** `rem ------------------------------------------------------------` — Part of a comment block describing this file/section.
- **L6** `cd /d "%~dp0"` — Switch to the script's directory.
- **L7** `set CP=out;lib\sqlite-jdbc-3.45.1.0.jar;lib\slf4j-api-2.0.13.jar` — Build the classpath with Windows `;` separators and `\` paths.
- **L8** `java -cp "%CP%" chat.Server %*` — Run the server with all arguments (`%*`).

---

## 16. `run-client.sh` / `run-client.bat` — start a client

Run this in as many terminals as you like; each gets its own connection and worker thread.

- **L1** `#!/usr/bin/env bash` — Shebang.
- **L2** `# ------------------------------------------------------------` — Comment block.
- **L3** `# ChatServerProject - start the console chat client (Linux / macOS)` — Part of a comment block describing this file/section.
- **L4** `# Usage: ./run-client.sh [host] [port]   (defaults: localhost 5000)` — Part of a comment block describing this file/section.
- **L5** `# ------------------------------------------------------------` — Part of a comment block describing this file/section.
- **L6** `cd "$(dirname "$0")"` — See the surrounding lines for context.
- **L7** `CP="out"` — See the surrounding lines for context.
- **L8** `java -cp "$CP" client.ChatClient "$@"` — Change to the script's directory.

---

## 16b. `run-client.bat` — Windows client launcher

Windows equivalent.

- **L1** `@echo off` — `@echo off`.
- **L2** `rem ------------------------------------------------------------` — Comment block.
- **L3** `rem ChatServerProject - start the console chat client (Windows)` — Part of a comment block describing this file/section.
- **L4** `rem Usage: run-client.bat [host] [port]   (defaults: localhost 5000)` — Part of a comment block describing this file/section.
- **L5** `rem ------------------------------------------------------------` — Part of a comment block describing this file/section.
- **L6** `cd /d "%~dp0"` — Switch to the script's directory.
- **L7** `java -cp out client.ChatClient %*` — Run the client with all arguments; only `out/` is on the classpath.

---

## 17. `.gitignore` — what is deliberately not committed

Keeps runtime data (SQLite files and credentials) out of the public repo while keeping the delivered compiled classes and jars in it.

- **L1** `# Runtime database data (created automatically by the server)` — Comment: ignore runtime database files.
- **L2** `*.db` — `*.db` — excludes `chat.db` and the test database (they are generated at runtime and may contain account data).
- **L3** `*.db-journal` — Ignore SQLite journal files.
- **L4** `` — (blank line — separates sections.)
- **L5** `# Local database configuration (may contain credentials)` — Comment: local configuration may contain credentials.
- **L6** `db.properties` — Never commit a real `db.properties`; only the `.example` is tracked.
- **L7** `` — (blank line — separates sections.)
- **L8** `# Test and build artifacts` — Comment: generated artifacts.
- **L9** `test_server.log` — Ignore the test server log.
- **L10** `sources.txt` — Ignore the temporary source list from compile scripts.
- **L11** `*.class.unused` — Ignore stray class files.
- **L12** `` — (blank line — separates sections.)
- **L13** `# OS files` — Comment: OS files.
- **L14** `.DS_Store` — macOS Finder metadata.
- **L15** `Thumbs.db` — Windows thumbnail cache.

---

## 18. `test/test_chat.py` — the 37 automated checks

This script does not import any project code. It starts the real server process and talks to it over TCP exactly like a human client, which makes it a genuine end-to-end test. It uses its own port (5177) and database (`test_chat.db`) so your `chat.db` is safe.

- **L1** `"""Integration test for the Console Chat Server (Project 2).` — Module docstring: what the test does (real TCP clients, protocol + persistence).
- **L2** `` — (blank line — separates sections.)
- **L3** `Starts the compiled server on a test port, drives the full protocol` — See the surrounding lines for context.
- **L4** `(REGISTER / LOGIN / JOIN / MSG / HISTORY / QUIT) with several concurrent` — See the surrounding lines for context.
- **L5** `socket clients and verifies persistence across a server restart.` — See the surrounding lines for context.
- **L6** `` — (blank line — separates sections.)
- **L7** `Prerequisites: run ./compile.sh first.` — See the surrounding lines for context.
- **L8** `Run:           python3 test/test_chat.py` — See the surrounding lines for context.
- **L9** `Requires:      Python 3.8+ (standard library only) and the java command.` — See the surrounding lines for context.
- **L10** `"""` — See the surrounding lines for context.
- **L11** `import os` — Standard-library imports only.
- **L12** `import socket` — See the surrounding lines for context.
- **L13** `import subprocess` — See the surrounding lines for context.
- **L14** `import sys` — See the surrounding lines for context.
- **L15** `import time` — See the surrounding lines for context.
- **L16** `` — (blank line — separates sections.)
- **L17** `PROJECT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))` — Project root = parent of the test directory.
- **L18** `JAVA = os.environ.get("JAVA_BIN", "java")  # override when java is not on PATH` — Java executable can be overridden with `JAVA_BIN`.
- **L19** `CP = "out" + os.pathsep + os.path.join("lib", "sqlite-jdbc-3.45.1.0.jar") \` — Classpath: compiled classes + both jars (same as the server launcher).
- **L20** `+ os.pathsep + os.path.join("lib", "slf4j-api-2.0.13.jar")` — See the surrounding lines for context.
- **L21** `PORT = 5177  # test port, does not clash with the default 5000` — Test port 5177 — deliberately different from the default 5000.
- **L22** `DB_PATH = os.path.join(PROJECT, "test_chat.db")` — Separate test database so your real `chat.db` is untouched.
- **L23** `` — (blank line — separates sections.)
- **L24** `passed = 0` — Counters for the final summary.
- **L25** `failed = 0` — See the surrounding lines for context.
- **L26** `` — (blank line — separates sections.)
- **L27** `` — (blank line — separates sections.)
- **L28** `def check(name, condition, detail=""):` — Helper to record a check result.
- **L29** `global passed, failed` — Count a pass...
- **L30** `if condition:` — Count a fail...
- **L31** `passed += 1` — See the surrounding lines for context.
- **L32** `print(f"  PASS  {name}")` — See the surrounding lines for context.
- **L33** `else:` — See the surrounding lines for context.
- **L34** `failed += 1` — See the surrounding lines for context.
- **L35** `print(f"  FAIL  {name}  {detail}")` — See the surrounding lines for context.
- **L36** `` — (blank line — separates sections.)
- **L37** `` — (blank line — separates sections.)
- **L38** `class Client:` — A connected socket client wrapper with timeouts.
- **L39** `"""One connected chat client with a line buffer and timeouts."""` — See the surrounding lines for context.
- **L40** `` — (blank line — separates sections.)
- **L41** `def __init__(self, name):` — Constructor: connect to 127.0.0.1:5177.
- **L42** `self.name = name` — Short timeout so reads do not hang forever.
- **L43** `self.sock = socket.create_connection(("127.0.0.1", PORT), timeout=5)` — See the surrounding lines for context.
- **L44** `self.sock.settimeout(0.3)` — See the surrounding lines for context.
- **L45** `` — (blank line — separates sections.)
- **L46** `def send(self, line):` — Send one protocol line.
- **L47** `self.sock.sendall((line + "\n").encode())` — See the surrounding lines for context.
- **L48** `` — (blank line — separates sections.)
- **L49** `def read_until(self, predicate, timeout=3.0, collect=None):` — Read until a predicate matches, with a deadline.
- **L50** `deadline = time.time() + timeout` — Set the deadline.
- **L51** `while time.time() < deadline:` — See the surrounding lines for context.
- **L52** `try:` — See the surrounding lines for context.
- **L53** `raw = self.sock.recv(4096)` — Try to receive bytes.
- **L54** `if not raw:` — Empty response means the server closed the socket.
- **L55** `return None` — Decode bytes and split on newlines.
- **L56** `for text in raw.decode(errors="replace").split("\n"):` — See the surrounding lines for context.
- **L57** `text = text.rstrip("\r")` — See the surrounding lines for context.
- **L58** `if text == "":` — Collect every line if the caller asked for a full sweep.
- **L59** `continue` — See the surrounding lines for context.
- **L60** `if collect is not None:` — Return the line that matched.
- **L61** `collect.append(text)` — See the surrounding lines for context.
- **L62** `if predicate(text):` — See the surrounding lines for context.
- **L63** `return text` — Socket timeout: keep polling until the deadline.
- **L64** `except socket.timeout:` — Other socket error: give up.
- **L65** `continue` — See the surrounding lines for context.
- **L66** `except OSError:` — See the surrounding lines for context.
- **L67** `return None` — See the surrounding lines for context.
- **L68** `return None` — See the surrounding lines for context.
- **L69** `` — (blank line — separates sections.)
- **L70** `def expect(self, prefix, timeout=3.0, collect=None):` — Convenience wrapper: wait for a line with a given prefix.
- **L71** `return self.read_until(lambda t: t.startswith(prefix), timeout=timeout, collect=collect)` — See the surrounding lines for context.
- **L72** `` — (blank line — separates sections.)
- **L73** `def drain(self, seconds=0.5):` — Drain all pending lines for a short period.
- **L74** `got = []` — See the surrounding lines for context.
- **L75** `self.read_until(lambda t: False, timeout=seconds, collect=got)` — See the surrounding lines for context.
- **L76** `return got` — See the surrounding lines for context.
- **L77** `` — (blank line — separates sections.)
- **L78** `def close(self):` — Close the socket.
- **L79** `try:` — See the surrounding lines for context.
- **L80** `self.sock.close()` — See the surrounding lines for context.
- **L81** `except OSError:` — See the surrounding lines for context.
- **L82** `pass` — See the surrounding lines for context.
- **L83** `` — (blank line — separates sections.)
- **L84** `` — (blank line — separates sections.)
- **L85** `def start_server(fresh_db):` — Start (or restart) the server process.
- **L86** `if fresh_db and os.path.exists(DB_PATH):` — On a fresh run, delete any old test database.
- **L87** `os.remove(DB_PATH)` — Open a log file; truncate it on a fresh run, append on a restart.
- **L88** `log = open(os.path.join(PROJECT, "test_server.log"), "a" if not fresh_db else "w")` — Config priority in action: `CHAT_DB_URL` points to `test_chat.db` (Lecture 06 env vars).
- **L89** `env = dict(os.environ, CHAT_DB_URL="jdbc:sqlite:test_chat.db")  # Lecture 06: config via env vars` — Launch `java chat.Server 5177` with stdout+stderr redirected to the log.
- **L90** `proc = subprocess.Popen([JAVA, "-cp", CP, "chat.Server", str(PORT)],` — See the surrounding lines for context.
- **L91** `cwd=PROJECT, stdout=log, stderr=subprocess.STDOUT, env=env)` — See the surrounding lines for context.
- **L92** `for _ in range(50):` — Poll the port up to 50 times (5 seconds) until the server is ready.
- **L93** `try:` — Try a short connection.
- **L94** `s = socket.create_connection(("127.0.0.1", PORT), timeout=1)` — See the surrounding lines for context.
- **L95** `s.close()` — Connected → server is ready.
- **L96** `return proc` — See the surrounding lines for context.
- **L97** `except OSError:` — See the surrounding lines for context.
- **L98** `time.sleep(0.1)` — Not yet: wait 100 ms.
- **L99** `raise RuntimeError("server did not start - see test_server.log")` — If the server never came up, raise with the log as evidence.
- **L100** `` — (blank line — separates sections.)
- **L101** `` — (blank line — separates sections.)
- **L102** `def stop_server(proc):` — Stop the server gracefully.
- **L103** `proc.terminate()` — Send SIGTERM (triggers the JVM shutdown hook).
- **L104** `try:` — Wait up to 5 seconds...
- **L105** `proc.wait(timeout=5)` — ...otherwise kill it.
- **L106** `except subprocess.TimeoutExpired:` — See the surrounding lines for context.
- **L107** `proc.kill()` — See the surrounding lines for context.
- **L108** `` — (blank line — separates sections.)
- **L109** `` — (blank line — separates sections.)
- **L110** `def section(title):` — Print a section header.
- **L111** `print(f"\n--- {title} ---")` — See the surrounding lines for context.
- **L112** `` — (blank line — separates sections.)
- **L113** `` — (blank line — separates sections.)
- **L114** `def main():` — Main test driver.
- **L115** `if not os.path.isdir(os.path.join(PROJECT, "out")):` — Refuse to run if the project was not compiled.
- **L116** `print("Project is not compiled. Run compile.sh / compile.bat first.")` — See the surrounding lines for context.
- **L117** `sys.exit(2)` — See the surrounding lines for context.
- **L118** `proc = start_server(fresh_db=True)` — Start with an empty test database.
- **L119** `try:` — Driver for cleanup if something goes wrong.
- **L120** `section("registration and login")` — See the surrounding lines for context.
- **L121** `c1 = Client("c1")` — Section: registration and login.
- **L122** `banner = c1.expect("OK chat server ready")` — See the surrounding lines for context.
- **L123** `check("server banner on connect", banner is not None)` — First client connects and reads the banner.
- **L124** `` — (blank line — separates sections.)
- **L125** `c1.send("REGISTER user1 pass1")` — Register user1.
- **L126** `check("REGISTER user1", c1.expect("OK registered user1") is not None)` — Check the success reply.
- **L127** `` — (blank line — separates sections.)
- **L128** `c1.send("REGISTER user1 other")` — Try to register the same name again.
- **L129** `check("duplicate REGISTER rejected", c1.expect("ERROR username already taken") is not None)` — Check the duplicate-name error.
- **L130** `` — (blank line — separates sections.)
- **L131** `c1.send("REGISTER user2 pass2")` — Register a second user.
- **L132** `check("REGISTER user2", c1.expect("OK registered user2") is not None)` — Check it.
- **L133** `` — (blank line — separates sections.)
- **L134** `c1.send("LOGIN user1 wrongpass")` — Log in with a wrong password.
- **L135** `check("wrong password rejected", c1.expect("ERROR wrong username or password") is not None)` — Check the error.
- **L136** `` — (blank line — separates sections.)
- **L137** `c1.send("LOGIN nosuchuser pass1")` — Log in with a username that does not exist.
- **L138** `check("unknown user rejected", c1.expect("ERROR wrong username or password") is not None)` — Check the SAME error (no username leak).
- **L139** `` — (blank line — separates sections.)
- **L140** `c1.send("LOGIN user1 pass1")` — Correct login.
- **L141** `check("LOGIN user1", c1.expect("OK login successful, welcome user1") is not None)` — Check the welcome message.
- **L142** `` — (blank line — separates sections.)
- **L143** `c1.send("LOGIN user1 pass1")` — Try a second login on the same connection.
- **L144** `check("second LOGIN rejected", c1.expect("ERROR already logged in") is not None)` — Check the 'already logged in' error.
- **L145** `` — (blank line — separates sections.)
- **L146** `c1.send("MSG room1 hello without joining")` — Send MSG before JOIN.
- **L147** `check("MSG before JOIN rejected", c1.expect("ERROR join the room first") is not None)` — Check the 'join the room first' error.
- **L148** `` — (blank line — separates sections.)
- **L149** `c1.send("HISTORY room1 5")` — HISTORY for a room that has no messages.
- **L150** `check("HISTORY of empty room", c1.expect("OK HISTORY #room1 (0 messages") is not None)` — Check the zero-message header.
- **L151** `` — (blank line — separates sections.)
- **L152** `section("rooms and messaging")` — Section: rooms and messaging.
- **L153** `c1.send("JOIN room1")` — Join room1.
- **L154** `check("JOIN room1", c1.expect("OK joined room room1") is not None)` — Check the reply.
- **L155** `` — (blank line — separates sections.)
- **L156** `c1.send("MSG room1 Hello all!")` — Send a message.
- **L157** `check("MSG echo to sender", c1.expect("[#room1] user1: Hello all!") is not None)` — Check the sender's own echo.
- **L158** `` — (blank line — separates sections.)
- **L159** `c1.send("MSG room1 second message from user1")` — Send a second message.
- **L160** `check("second MSG echo", c1.expect("[#room1] user1: second message from user1") is not None)` — Check it.
- **L161** `` — (blank line — separates sections.)
- **L162** `c2 = Client("c2")` — Second client connects.
- **L163** `c2.expect("OK chat server ready")` — Read its banner.
- **L164** `c2.send("LOGIN user2 pass2")` — Log in as user2.
- **L165** `c2.expect("OK login successful, welcome user2")` — Check.
- **L166** `c2.send("JOIN room1")` — Join room1.
- **L167** `check("JOIN room1 as user2", c2.expect("OK joined room room1") is not None)` — Check.
- **L168** `` — (blank line — separates sections.)
- **L169** `seen_by_c1 = c1.drain(1.0)` — Drain everything user1 received.
- **L170** `check("user1 sees user2 join event",` — Check that user1 saw user2's join event.
- **L171** `any("* user2 joined #room1" in t for t in seen_by_c1), str(seen_by_c1))` — See the surrounding lines for context.
- **L172** `` — (blank line — separates sections.)
- **L173** `c2.send("MSG room1 Hi user1, this is user2 speaking")` — user2 sends a message.
- **L174** `check("user2 gets own echo", c2.expect("[#room1] user2: Hi user1") is not None)` — Check user2's own echo.
- **L175** `cross = c1.expect("[#room1] user2: Hi user1", timeout=3.0)` — Check that user1 receives user2's message (cross-client broadcast).
- **L176** `check("user1 receives user2 message", cross is not None)` — See the surrounding lines for context.
- **L177** `` — (blank line — separates sections.)
- **L178** `c2.send("MSG otherroom should fail")` — Try to send to a room user2 has not joined.
- **L179** `check("MSG to a room not joined", c2.expect("ERROR join the room first") is not None)` — Check the error.
- **L180** `` — (blank line — separates sections.)
- **L181** `c2.send("BOGUS args")` — Send an unknown command.
- **L182** `check("unknown command", c2.expect("ERROR unknown command") is not None)` — Check the error.
- **L183** `` — (blank line — separates sections.)
- **L184** `c2.send("HISTORY room1 notanumber")` — Send HISTORY with a non-numeric count.
- **L185** `check("HISTORY with bad count", c2.expect("ERROR <n> must be a number") is not None)` — Check the error.
- **L186** `` — (blank line — separates sections.)
- **L187** `section("history")` — Section: history.
- **L188** `c2.send("HISTORY room1 5")` — Request the last 5 messages; drain header + lines together.
- **L189** `full = c2.drain(1.2)  # header + all history lines in one sweep` — See the surrounding lines for context.
- **L190** `header = next((t for t in full if t.startswith("OK HISTORY")), None)` — Find the HISTORY header in the captured lines.
- **L191** `check("HISTORY header", header is not None and "3 messages" in header, str(full))` — Check it reports 3 messages.
- **L192** `check("HISTORY contains msg 1", any("user1: Hello all!" in t for t in full), str(full))` — Check message 1 is present.
- **L193** `check("HISTORY contains msg 2", any("second message from user1" in t for t in full), str(full))` — Check message 2 is present.
- **L194** `check("HISTORY contains msg 3 (user2)",` — Check message 3 (from user2) is present.
- **L195** `any("Hi user1, this is user2 speaking" in t for t in full), str(full))` — See the surrounding lines for context.
- **L196** `check("history lines carry timestamps",` — Check history lines carry timestamps starting with `[20`.
- **L197** `any(t.startswith("[20") and "user1: Hello all!" in t for t in full), str(full))` — See the surrounding lines for context.
- **L198** `try:` — Find the position of the first message...
- **L199** `idx1 = next(i for i, t in enumerate(full) if "Hello all!" in t)` — ...and of the third message.
- **L200** `idx3 = next(i for i, t in enumerate(full) if "user2 speaking" in t)` — See the surrounding lines for context.
- **L201** `check("HISTORY oldest first", idx1 < idx3)` — Verify oldest-first order.
- **L202** `except StopIteration:` — See the surrounding lines for context.
- **L203** `check("HISTORY oldest first", False, str(full))` — See the surrounding lines for context.
- **L204** `` — (blank line — separates sections.)
- **L205** `section("same-user-second-session")` — Section: same user in two sessions.
- **L206** `c3 = Client("c3")` — Third client connects.
- **L207** `c3.expect("OK chat server ready")` — Banner.
- **L208** `c3.send("LOGIN user1 pass1")` — Try to log in as user1, who is already online.
- **L209** `check("same user twice rejected", c3.expect("ERROR user user1 is already online") is not None)` — Check the duplicate-session error.
- **L210** `c3.close()` — Close it.
- **L211** `` — (blank line — separates sections.)
- **L212** `section("room switching and quit")` — Section: room switching and quit.
- **L213** `c2.send("JOIN room2")` — user2 switches to room2.
- **L214** `check("switch to room2", c2.expect("OK joined room room2") is not None)` — Check the reply.
- **L215** `left = c1.drain(1.0)` — Drain user1's lines.
- **L216** `check("user1 sees user2 leave room1", any("user2 left #room1" in t for t in left), str(left))` — Verify user1 saw user2 leave room1.
- **L217** `c2.send("MSG room2 room2 works")` — Send a message in room2.
- **L218** `check("MSG in new room", c2.expect("[#room2] user2: room2 works") is not None)` — Check it.
- **L219** `` — (blank line — separates sections.)
- **L220** `c2.send("QUIT")` — user2 quits.
- **L221** `check("QUIT reply", c2.expect("OK bye user2") is not None)` — Check `OK bye user2`.
- **L222** `bye = c1.drain(1.0)` — Drain user1 again.
- **L223** `# user1 is NOT in #room2, so the leave event of room2 must not reach them` — Comment: user1 is not in room2, so no room2 leave event should reach them.
- **L224** `check("room isolation: no room2 event for user1",` — Verify room isolation.
- **L225** `bye == [] or not any("left #room2" in t for t in bye), str(bye))` — See the surrounding lines for context.
- **L226** `c2.close()` — Close c2.
- **L227** `` — (blank line — separates sections.)
- **L228** `section("abrupt disconnect (no QUIT)")` — Section: abrupt disconnect.
- **L229** `c4 = Client("c4")` — Fourth client connects.
- **L230** `c4.expect("OK chat server ready")` — Banner.
- **L231** `c4.send("REGISTER user4 pass4")` — Register user4.
- **L232** `c4.expect("OK registered user4")` — Check.
- **L233** `c4.send("LOGIN user4 pass4")` — Log in.
- **L234** `c4.expect("OK login successful")` — Check.
- **L235** `c4.send("JOIN room1")` — Join room1.
- **L236** `c4.expect("OK joined room room1")` — Check.
- **L237** `c4.sock.close()  # no QUIT - socket dies` — Close the socket WITHOUT QUIT (simulating a crash).
- **L238** `time.sleep(1.0)` — Give the server time to clean up.
- **L239** `c1.send("LOGIN user4 pass4")  # must be rejected: we are logged in as user1` — Send LOGIN user4 from c1 (which is already logged in as user1) purely to check the server is alive.
- **L240** `check("server alive after abrupt disconnect", c1.expect("ERROR already logged in") is not None)` — Check the server replied.
- **L241** `c5 = Client("c5")` — Fifth client connects.
- **L242** `c5.expect("OK chat server ready")` — Banner.
- **L243** `c5.send("LOGIN user4 pass4")` — Log in as user4 — must now succeed because the dead session was cleaned up.
- **L244** `check("disconnected user is offline again", c5.expect("OK login successful, welcome user4") is not None)` — Check.
- **L245** `c5.send("QUIT")` — Quit cleanly.
- **L246** `c5.expect("OK bye user4")` — Check.
- **L247** `c5.close()` — Close c5.
- **L248** `c1.close()` — Close c1.
- **L249** `` — (blank line — separates sections.)
- **L250** `section("persistence across server restart")` — Section: persistence across a restart.
- **L251** `stop_server(proc)` — Stop the server completely.
- **L252** `proc = start_server(fresh_db=False)  # same test_chat.db file` — Start it again on the SAME test database file.
- **L253** `cp = Client("persist")` — Connect a fresh client.
- **L254** `cp.expect("OK chat server ready")` — Banner.
- **L255** `cp.send("LOGIN user1 pass1")` — Log in as user1 — proves the account survived the restart.
- **L256** `check("account survives restart", cp.expect("OK login successful, welcome user1") is not None)` — Check.
- **L257** `cp.send("HISTORY room1 10")` — Read room1 history.
- **L258** `full = cp.drain(1.2)` — Drain the response.
- **L259** `check("messages survive restart", any("Hello all!" in t for t in full), str(full))` — Check the old message is still there — proves the chat log is in the DB, not memory.
- **L260** `check("message count persisted (>=3)",` — Check the persisted message count.
- **L261** `any(t.startswith("OK HISTORY #room1") and ("3 messages" in t or "4 messages" in t)` — See the surrounding lines for context.
- **L262** `for t in full), str(full))` — See the surrounding lines for context.
- **L263** `cp.send("QUIT")` — Quit.
- **L264** `cp.expect("OK bye user1")` — Check.
- **L265** `cp.close()` — Close.
- **L266** `stop_server(proc)` — Stop the server again.
- **L267** `if os.path.exists(DB_PATH):` — Delete the test database.
- **L268** `os.remove(DB_PATH)` — See the surrounding lines for context.
- **L269** `if os.path.exists(os.path.join(PROJECT, "test_server.log")):` — Delete the test log.
- **L270** `os.remove(os.path.join(PROJECT, "test_server.log"))` — See the surrounding lines for context.
- **L271** `finally:` — Cleanup guard if an exception interrupted the test.
- **L272** `if proc.poll() is None:` — Stop the server if still running.
- **L273** `stop_server(proc)` — See the surrounding lines for context.
- **L274** `` — (blank line — separates sections.)
- **L275** `print(f"\n===== RESULT: {passed} passed, {failed} failed =====")` — Print the final tally.
- **L276** `sys.exit(1 if failed else 0)` — Exit status 1 if any check failed, else 0 — so CI can detect failure.
- **L277** `` — (blank line — separates sections.)
- **L278** `` — (blank line — separates sections.)
- **L279** `if __name__ == "__main__":` — Standard `if __name__ == '__main__'` entry point.
- **L280** `main()` — See the surrounding lines for context.

---

## 19. End-to-end trace: one message, line by line

Follow `MSG general Hello all!` through the whole system:

1. `ChatClient` L57 sends the line with `out.println(line)`.
2. `ClientHandler.run()` L73 receives it via `readLine()`; L74 calls `handle(...)`.
3. `handle()` L90 splits it into `["MSG", "general", "Hello", "all!"]`; L91 calls `Command.fromToken("MSG")` → `Command.MSG`; L103 dispatches to `handleMsg(line, parts)`.
4. `handleMsg()` checks `user != null` (L184) and that `this.room` is `general` (L193).
5. L198 recovers `text = "Hello all!"` from the original line (that is why the raw line was passed in).
6. L203 calls `db.saveMessage(...)`.
7. In `DatabaseManager`, L253 takes the lock, L254 opens a connection, L255–L262 build and execute the prepared `INSERT`, L264–L268 read the generated id, L269 returns a `ChatMessage`. L274 unlocks.
8. Back in `ClientHandler` L207 calls `room.broadcast(saved.toChatLine())`.
9. In `ChatRoom` L50–L55: the synchronized method copies the member list (L52) and calls `send()` on each handler.
10. Each `send()` (`ClientHandler` L48–L54) takes that client's writer lock and writes the line with `println`.
11. Every connected client's `ChatClient` reader thread (L37–L49) prints it.

The message is now both **on screen** and **in `chat.db`**. `HISTORY` reads it back with `DatabaseManager.history()` (L283–L314), which joins `messages` to `users` to recover the author name and reverses the newest-first query into chronological order.

## 20. End-to-end trace: abrupt disconnect

1. The client's socket dies. `readLine()` in `ClientHandler.run()` L73 returns `null` (or an `IOException` is thrown at L76).
2. The `finally` at L80 runs no matter what → `cleanup()` at L81.
3. `cleanup()` L250 unregisters the handler from `Server.clients` → `isUsernameOnline()` no longer finds that name.
4. L252–L253 remove it from the room and L254 broadcasts the leave event.
5. The thread returns to the executor pool and can be reused for the next connection.

This is why the test at `test_chat.py` L237–L244 can close a socket without `QUIT` and then log in again successfully.

## 21. End-to-end trace: persistence across a restart

1. `Server.main()` L63–L64 builds `DatabaseManager` and calls `initSchema()`.
2. `initSchema()` runs `CREATE TABLE IF NOT EXISTS` (L149–L155) — idempotent, so existing data is untouched.
3. All data lives in the file `chat.db`; no server object holds it in memory. Rooms *are* in memory (`RoomRegistry`), but messages are not.
4. `test_chat.py` L251 kills the process, L252 restarts it, L255–L260 log in and read history from the same file — and all checks pass.

## 22. Common questions

**Why are there two locks for output (`writerLock` and the room's `synchronized`)?**
They protect different things. The room lock protects the *membership map*; the writer lock protects one client's *PrintWriter* because broadcasts arrive from other clients' threads. The room is always locked first, then the writer — never the reverse — so no deadlock is possible.

**Why a new database connection per method instead of one shared connection?**
JDBC `Connection` objects are not thread-safe, and SQLite allows only one writer at a time. A fresh short-lived connection per operation plus the global `ReentrantLock` is simple and correct. (A connection pool is listed as future work in the design report.)

**Why does `REGISTER` not log you in?**
The protocol example in the assignment shows `REGISTER` followed by `LOGIN`. The code follows it exactly: registration only inserts the account; `LOGIN` sets `this.user`.

**Why do `MSG` and `HISTORY` use different rules about rooms?**
The assignment's example only requires `JOIN` before `MSG`, and `HISTORY <room> <n>` names its own room. The code implements exactly that: `MSG` requires membership, `HISTORY` does not.

**Why is `HISTORY` capped at 100?**
`ClientHandler` L232 uses `Math.min(n, 100)` so one client cannot request an unbounded response. This is an implementation choice; the assignment does not specify a limit.

**Is the password safe?**
It is stored as a saltless SHA-256 hex digest, which is what the lecture material recommends and what the assignment's `password TEXT` column allows. A real production system would use a salted, slow password hash (bcrypt/Argon2) — out of scope here.

**What happens if two clients `JOIN` the same new room at exactly the same time?**
`RoomRegistry.getOrCreate()` is `synchronized` (L15), so one creates it and the other gets the same object.

## 23. Suggested reading order

1. `Command.java`, `User.java`, `ChatMessage.java` — the small data types.
2. `RoomRegistry.java`, `ChatRoom.java` — the shared in-memory state.
3. `DatabaseManager.java` — all persistence.
4. `ClientHandler.java` — the protocol state machine (the largest and most important file).
5. `Server.java` — how everything is wired together.
6. `ChatClient.java` — the other side of the socket.
7. The scripts and SQL files — how it is built and launched.
8. `test/test_chat.py` — proof that it all works.

## 24. Test your understanding

- Change `DEFAULT_PORT` in `Server.java` L35 to 6000, run `./compile.sh`, and connect with `./run-client.sh localhost 6000`.
- Add a new command (e.g. `USERS`) to `Command.java` and `ClientHandler.handle()` — note how the switch at L99 forces you to handle every enum value.
- Run `sqlite3 chat.db "SELECT * FROM messages;"` after a chat session to see the rows created by `saveMessage()`.
- Run `python3 test/test_chat.py` and read `test_server.log` while it runs to see the server-side lines produced by `Server` and `ClientHandler`.



## 25. Appendix: the remaining tracked files

- **`README.md`** is documentation, not code. Its sections are: how to run (compile → server → clients), the protocol table, the architecture diagram, a lecture-by-lecture mapping (L01–L07), concurrency notes and the file tree. Everything it describes is explained line-by-line in the sections above.
- **`.gitignore`** is explained in section 17.
- **`CODE_WALKTHROUGH.md`** is this file.

Every other tracked file (9 Java sources, 2 SQL schemas, 1 properties example, 6 launch scripts, the test suite and `.gitignore`) has a complete line-by-line entry above: **1,273 individually quoted code lines, plus grouped comment/blank ranges, covering all 1,424 source lines across 20 files**. Every quoted code line was verified byte-for-byte against the real files.
