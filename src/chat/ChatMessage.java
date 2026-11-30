package chat;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Model class for one chat message (Lecture 01: encapsulation).
 * Immutable once created, so it can safely travel between threads
 * (Lecture 04: immutable state needs no synchronization).
 */
public class ChatMessage {

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final int id;
    private final String room;
    private final String author;
    private final String content;
    private final long createdAt; // epoch milliseconds, stored in the DB column created_at

    public ChatMessage(int id, String room, String author, String content, long createdAt) {
        this.id = id;
        this.room = room;
        this.author = author;
        this.content = content;
        this.createdAt = createdAt;
    }

    public int getId() {
        return id;
    }

    public String getRoom() {
        return room;
    }

    public String getAuthor() {
        return author;
    }

    public String getContent() {
        return content;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    /** Live chat line that is broadcast to every member of the room. */
    public String toChatLine() {
        return "[#" + room + "] " + author + ": " + content;
    }

    /** History line with the stored timestamp (used by the HISTORY command). */
    public String toHistoryLine() {
        return "[" + TIME_FORMAT.format(Instant.ofEpochMilli(createdAt)) + "] " + author + ": " + content;
    }
}
