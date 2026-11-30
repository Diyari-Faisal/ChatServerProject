package chat;

/**
 * The commands of the chat protocol (Lecture 02: enumerations).
 *
 * A client sends one command per line, for example: "LOGIN user1 pass1".
 * The first word of the line is the command token; valueOf() (Lecture 02)
 * converts it to the enum constant, and unknown tokens give null instead of
 * crashing the server.
 */
public enum Command {

    REGISTER,   // REGISTER <username> <password> - create a new account
    LOGIN,      // LOGIN <username> <password>   - authenticate
    JOIN,       // JOIN <room>                   - enter a chat room
    MSG,        // MSG <room> <text...>          - send a message to the room
    HISTORY,    // HISTORY <room> <n>            - read the last n messages
    QUIT;       // QUIT                          - close the connection

    /**
     * Parses the first word of a client line into a Command.
     * Returns null when the token is not a known command.
     */
    public static Command fromToken(String token) {
        if (token == null) {
            return null;
        }
        try {
            return valueOf(token.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
