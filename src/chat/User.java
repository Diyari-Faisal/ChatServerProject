package chat;

/**
 * Simple model class for a registered chat user.
 *
 * Demonstrates Lecture 01 (OOP): encapsulation - the fields are private and
 * only reachable through getters. The password is intentionally NOT kept on
 * the object; only its SHA-256 hash lives in the database (Lecture 06 best
 * practice: never store plain credentials).
 */
public class User {

    private final int id;
    private final String username;

    public User(int id, String username) {
        this.id = id;
        this.username = username;
    }

    public int getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    @Override
    public String toString() {
        return "User{id=" + id + ", username='" + username + "'}";
    }
}
