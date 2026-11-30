package chat;

import chat.db.DatabaseManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;

/**
 * Serves ONE connected client on its own worker thread.
 *
 * Lecture 07 (Chat Server Concept): the server accepts a client, then
 * "start() - starts a thread for that client". This Runnable is the body of
 * that thread: it reads protocol lines with readLine() and answers with
 * println() over BufferedReader / PrintWriter, exactly the stream setup of
 * the lecture examples.
 *
 * Lifecycle of one session:
 *   connect -> REGISTER / LOGIN (required) -> JOIN <room> -> MSG / HISTORY -> QUIT.
 */
public class ClientHandler implements Runnable {

    private final Socket socket;
    private final Server server;
    private final RoomRegistry rooms;
    private final DatabaseManager db;

    private final Object writerLock = new Object();
    private PrintWriter out;

    private User user;       // null until LOGIN succeeded
    private ChatRoom room;   // null until JOIN

    public ClientHandler(Socket socket, Server server, RoomRegistry rooms, DatabaseManager db) {
        this.socket = socket;
        this.server = server;
        this.rooms = rooms;
        this.db = db;
    }

    public String getUsername() {
        return user == null ? null : user.getUsername();
    }

    /** Thread-safe single-line send: broadcasts arrive from OTHER client threads. */
    public void send(String line) {
        synchronized (writerLock) {
            if (out != null) {
                out.println(line);
            }
        }
    }

    /** Lecture 03 (varargs): send several lines with one call. */
    public void sendLines(String... lines) {
        for (String line : lines) {
            send(line);
        }
    }

    @Override
    public void run() { // Lecture 04: thread body of one client session
        try (BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            out = new PrintWriter(socket.getOutputStream(), true);
            server.register(this);
            sendLines(
                    "OK chat server ready. You are " + socket.getRemoteSocketAddress(),
                    "OK commands: REGISTER <user> <pass> | LOGIN <user> <pass> | JOIN <room> | "
                            + "MSG <room> <text> | HISTORY <room> <n> | QUIT");
            String line;
            while (!socket.isClosed() && (line = in.readLine()) != null) {
                handle(line.trim());
            }
        } catch (IOException e) {
            System.out.println("[server] connection error with "
                    + (getUsername() != null ? getUsername() : socket.getRemoteSocketAddress())
                    + ": " + e.getMessage());
        } finally {
            cleanup();
        }
    }

    /** Parses and executes one protocol line (the state machine of the chat). */
    private void handle(String line) {
        if (line.isEmpty()) {
            return; // ignore empty lines
        }
        String[] parts = line.split("\\s+");
        Command command = Command.fromToken(parts[0]); // Lecture 02: enum + valueOf

        if (command == null) {
            send("ERROR unknown command \"" + parts[0]
                    + "\". Use REGISTER, LOGIN, JOIN, MSG, HISTORY or QUIT");
            return;
        }

        switch (command) { // Lecture 02: enums in switch
            case REGISTER -> handleRegister(parts);
            case LOGIN -> handleLogin(parts);
            case JOIN -> handleJoin(parts);
            case MSG -> handleMsg(line, parts);
            case HISTORY -> handleHistory(parts);
            case QUIT -> handleQuit();
        }
    }

    /** REGISTER <user> <pass> */
    private void handleRegister(String[] parts) {
        if (user != null) {
            send("ERROR you are already logged in as " + getUsername());
            return;
        }
        if (parts.length != 3) {
            send("ERROR usage: REGISTER <user> <pass>");
            return;
        }
        boolean created = db.registerUser(parts[1], parts[2]);
        if (created) {
            send("OK registered " + parts[1] + ". Now LOGIN with your new account");
            System.out.println("[server] account created: " + parts[1]);
        } else {
            send("ERROR username already taken");
        }
    }

    /** LOGIN <user> <pass> */
    private void handleLogin(String[] parts) {
        if (user != null) {
            send("ERROR already logged in as " + getUsername());
            return;
        }
        if (parts.length != 3) {
            send("ERROR usage: LOGIN <user> <pass>");
            return;
        }
        if (server.isUsernameOnline(parts[1])) {
            send("ERROR user " + parts[1] + " is already online");
            return;
        }
        User u = db.authenticate(parts[1], parts[2]);
        if (u == null) {
            send("ERROR wrong username or password");
        } else {
            this.user = u;
            send("OK login successful, welcome " + u.getUsername());
            System.out.println("[server] " + u.getUsername() + " logged in ("
                    + server.onlineCount() + " online)");
        }
    }

    /** JOIN <room> */
    private void handleJoin(String[] parts) {
        if (user == null) {
            send("ERROR you must LOGIN first");
            return;
        }
        if (parts.length != 2) {
            send("ERROR usage: JOIN <room>");
            return;
        }
        String roomName = parts[1];
        if (this.room != null && this.room.getName().equals(roomName)) {
            send("ERROR already in room " + roomName);
            return;
        }
        ChatRoom target = rooms.getOrCreate(roomName);
        if (!target.join(this)) {
            send("ERROR already in room " + roomName);
            return;
        }
        ChatRoom previous = this.room;
        this.room = target;
        send("OK joined room " + roomName);
        if (previous != null) {
            previous.leave(this);
            previous.broadcast("* " + getUsername() + " left #" + previous.getName());
        }
        target.broadcast("* " + getUsername() + " joined #" + roomName);
    }

    /** MSG <room> <text...> - rest of the line after the room name is the text. */
    private void handleMsg(String line, String[] parts) {
        if (user == null) {
            send("ERROR you must LOGIN first");
            return;
        }
        if (parts.length < 3) {
            send("ERROR usage: MSG <room> <text>");
            return;
        }
        String roomName = parts[1];
        if (this.room == null || !this.room.getName().equals(roomName)) {
            send("ERROR join the room first: JOIN " + roomName);
            return;
        }
        String text = line.substring(line.indexOf(roomName) + roomName.length()).trim();
        if (text.isEmpty()) {
            send("ERROR message text is empty");
            return;
        }
        ChatMessage saved = db.saveMessage(user.getId(), getUsername(), roomName, text);
        if (saved == null) {
            send("ERROR message could not be stored, try again");
            return;
        }
        this.room.broadcast(saved.toChatLine()); // sender is a member and sees the own message
    }

    /** HISTORY <room> <n> */
    private void handleHistory(String[] parts) {
        if (user == null) {
            send("ERROR you must LOGIN first");
            return;
        }
        if (parts.length != 3) {
            send("ERROR usage: HISTORY <room> <n>");
            return;
        }
        int n;
        try {
            n = Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            send("ERROR <n> must be a number, e.g. HISTORY " + parts[1] + " 5");
            return;
        }
        if (n < 1) {
            send("ERROR <n> must be at least 1");
            return;
        }
        java.util.List<ChatMessage> history = db.history(parts[1], Math.min(n, 100));
        send("OK HISTORY #" + parts[1] + " (" + history.size() + " message"
                + (history.size() == 1 ? "" : "s") + ", newest last)");
        for (ChatMessage m : history) {
            send(m.toHistoryLine());
        }
    }

    /** QUIT */
    private void handleQuit() {
        send("OK bye" + (user != null ? " " + getUsername() : ""));
        try {
            socket.close(); // readLine() in run() returns null and the loop ends
        } catch (IOException ignored) {
        }
    }

    /** Removes the client from room, online list and server tables. */
    private void cleanup() {
        server.unregister(this);
        if (room != null) {
            room.leave(this);
            room.broadcast("* " + getUsername() + " left #" + room.getName());
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        System.out.println("[server] "
                + (getUsername() != null ? getUsername() + " disconnected"
                                         : socket.getRemoteSocketAddress() + " disconnected"));
    }
}
