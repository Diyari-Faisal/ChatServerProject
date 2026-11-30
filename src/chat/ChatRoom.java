package chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One chat room: keeps its members and broadcasts messages to them.
 *
 * Lecture 04 (synchronization): several client threads can join/leave and
 * broadcast at the same time, so every access to the member map is guarded
 * by synchronized methods - exactly the "one thread at a time in the
 * critical section" pattern from the lecture.
 */
public class ChatRoom {

    private final String name;

    /** username -> handler of the clients currently inside this room. */
    private final Map<String, ClientHandler> members = new LinkedHashMap<>();

    public ChatRoom(String name) {
        this.name = name;
    }

    public String getName() {
        return name;
    }

    /** Adds a member. Returns false if the user is already in the room. */
    public synchronized boolean join(ClientHandler handler) {
        return members.putIfAbsent(handler.getUsername(), handler) == null;
    }

    /** Removes a member (no-op if the user is not in the room). */
    public synchronized void leave(ClientHandler handler) {
        members.remove(handler.getUsername());
    }

    public synchronized boolean isMember(String username) {
        return members.containsKey(username);
    }

    /**
     * Sends one line to every member of the room.
     * Each handler's send() is synchronized per client, so a slow client
     * never blocks writes to the other clients.
     */
    public synchronized void broadcast(String line) {
        // Snapshot under the room lock so the map cannot change mid-loop.
        List<ClientHandler> snapshot = new ArrayList<>(members.values());
        for (ClientHandler member : snapshot) {
            member.send(line);
        }
    }
}
