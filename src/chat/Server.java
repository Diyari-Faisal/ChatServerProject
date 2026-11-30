package chat;

import chat.db.DatabaseManager;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Entry point of the chat server (requirements 1 and 4 of the assignment:
 * TCP-based multi-client chat server with the chat log in a database).
 *
 * Lecture 07 (Chat Server Example - Multi-threaded):
 *   ServerSocket server = new ServerSocket(5000);
 *   while (true) {
 *       Socket client = server.accept();
 *       new Thread(() -> handleClient(client, clients)).start();
 *   }
 * Instead of raw Threads we hand every client to an ExecutorService
 * (Lecture 05: thread pools reuse threads instead of creating a new one
 * per connection) - same thread-per-client behaviour, better resource use.
 *
 * Lecture 04: the shared state of the server (the connected-client set) is
 * protected with synchronized methods; Lecture 05: AtomicInteger counts the
 * connections without locks.
 */
public class Server {

    private static final int DEFAULT_PORT = 5000;

    private final ServerSocket serverSocket;
    private final RoomRegistry rooms = new RoomRegistry();
    private final DatabaseManager db;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    /** All currently connected clients, guarded by 'this' (Lecture 04). */
    private final Set<ClientHandler> clients = new HashSet<>();

    /** Counts accepted connections since start-up (Lecture 05: atomic variable). */
    private final AtomicInteger connectionsAccepted = new AtomicInteger(0);

    public Server(int port, DatabaseManager db) throws IOException {
        this.serverSocket = new ServerSocket(port); // Lecture 07: bind the port
        this.db = db;
        System.out.println("[server] listening on port " + port);
    }

    public static void main(String[] args) {
        int port = DEFAULT_PORT;
        if (args.length > 0) {
            try {
                port = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                System.out.println("[server] invalid port \"" + args[0] + "\", using " + DEFAULT_PORT);
            }
        }
        DatabaseManager db = DatabaseManager.fromEnv();
        db.initSchema();
        try {
            Server server = new Server(port, db);
            // Graceful shutdown on Ctrl+C: stop accepting, finish clients, free the port.
            Thread hook = new Thread(server::shutdown);
            Runtime.getRuntime().addShutdownHook(hook);
            server.acceptLoop();
        } catch (IOException e) {
            System.out.println("[server] could not start: " + e.getMessage());
            System.out.println("[server] hint: is another server already listening on port " + port + "?");
        }
    }

    /** Lecture 07: accept() waits, each new connection runs in its own thread. */
    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket clientSocket = serverSocket.accept(); // blocks until a client connects
                int connectionNumber = connectionsAccepted.incrementAndGet();
                System.out.println("[server] client #" + connectionNumber + " connected from "
                        + clientSocket.getRemoteSocketAddress() + " ("
                        + onlineCount() + " online)");
                pool.submit(new ClientHandler(clientSocket, this, rooms, db));
            } catch (IOException e) {
                if (!serverSocket.isClosed()) {
                    System.out.println("[server] accept failed: " + e.getMessage());
                }
            }
        }
    }

    // ---- shared state management (Lecture 04: synchronized monitor methods) ----

    public synchronized void register(ClientHandler handler) {
        clients.add(handler);
    }

    public synchronized void unregister(ClientHandler handler) {
        clients.remove(handler);
    }

    public synchronized boolean isUsernameOnline(String username) {
        for (ClientHandler c : clients) {
            if (username.equals(c.getUsername())) {
                return true;
            }
        }
        return false;
    }

    public synchronized int onlineCount() {
        return clients.size();
    }

    /** Stops accepting clients and closes all open connections. */
    private void shutdown() {
        System.out.println("[server] shutting down ...");
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(2, TimeUnit.SECONDS)) { // Lecture 05: executor lifecycle
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
        System.out.println("[server] served " + connectionsAccepted.get() + " connections. Goodbye.");
    }
}
