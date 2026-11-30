package chat;

import java.util.HashMap;
import java.util.Map;

/**
 * Creates and remembers the chat rooms of the server.
 *
 * Lecture 04 (synchronization): called from several client threads at once,
 * so the room map is guarded by the monitor of this object.
 */
public class RoomRegistry {

    /** room name (lower-case) -> room. */
    private final Map<String, ChatRoom> roomsByName = new HashMap<>();

    /** Returns the room with that name, creating it on first use. */
    public synchronized ChatRoom getOrCreate(String name) {
        String key = name.trim().toLowerCase();
        ChatRoom room = roomsByName.get(key);
        if (room == null) {
            room = new ChatRoom(key);
            roomsByName.put(key, room);
            System.out.println("[server] new room created: #" + key);
        }
        return room;
    }
}
