package client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;

/**
 * Console chat client.
 *
 * Lecture 07 (Chat Client Example): the main thread reads keyboard input and
 * sends it to the server, while a second thread prints everything the server
 * sends. The reader is created with a lambda (Lecture 03: anonymous
 * implementations) and runs as a daemon thread so the program exits cleanly
 * after QUIT.
 *
 * Usage: java client.ChatClient [host] [port]   (defaults: localhost 5000)
 */
public class ChatClient {

    public static void main(String[] args) {
        String host = args.length > 0 ? args[0] : "localhost";
        int port = 5000;
        if (args.length > 1) {
            try {
                port = Integer.parseInt(args[1]);
            } catch (NumberFormatException e) {
                System.out.println("Invalid port \"" + args[1] + "\", using 5000.");
            }
        }

        try (Socket socket = new Socket(host, port)) { // Lecture 07: connect to the server
            BufferedReader serverIn = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            PrintWriter out = new PrintWriter(socket.getOutputStream(), true); // auto-flush

            Thread reader = new Thread(() -> { // prints server lines in the background
                try {
                    String line;
                    while ((line = serverIn.readLine()) != null) {
                        System.out.println(line);
                    }
                    System.out.println("[connection closed by server]");
                } catch (IOException ignored) {
                    // socket closed (QUIT or server shutdown)
                }
            });
            reader.setDaemon(true);
            reader.start();

            System.out.println("Connected to " + host + ":" + port);
            System.out.println("Commands: REGISTER <user> <pass> | LOGIN <user> <pass> | JOIN <room> | "
                    + "MSG <room> <text> | HISTORY <room> <n> | QUIT");

            BufferedReader keyboard = new BufferedReader(new InputStreamReader(System.in));
            String line;
            while ((line = keyboard.readLine()) != null) {
                out.println(line); // Lecture 07: send with println
                if ("QUIT".equalsIgnoreCase(line.trim())) {
                    try {
                        Thread.sleep(300); // give the server reply ("OK bye") time to arrive
                    } catch (InterruptedException ignored) {
                    }
                    break;
                }
            }
            socket.close();
            System.out.println("Disconnected.");
        } catch (IOException e) {
            System.out.println("Could not connect to " + host + ":" + port + " - " + e.getMessage());
            System.out.println("Hint: is the server running?  (see run-server.sh / run-server.bat)");
        }
    }
}
