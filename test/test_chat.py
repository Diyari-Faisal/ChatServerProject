"""Integration test for the Console Chat Server (Project 2).

Starts the compiled server on a test port, drives the full protocol
(REGISTER / LOGIN / JOIN / MSG / HISTORY / QUIT) with several concurrent
socket clients and verifies persistence across a server restart.

Prerequisites: run ./compile.sh first.
Run:           python3 test/test_chat.py
Requires:      Python 3.8+ (standard library only) and the java command.
"""
import os
import socket
import subprocess
import sys
import time

PROJECT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.environ.get("JAVA_BIN", "java")  # override when java is not on PATH
CP = "out" + os.pathsep + os.path.join("lib", "sqlite-jdbc-3.45.1.0.jar") \
     + os.pathsep + os.path.join("lib", "slf4j-api-2.0.13.jar")
PORT = 5177  # test port, does not clash with the default 5000
DB_PATH = os.path.join(PROJECT, "test_chat.db")

passed = 0
failed = 0


def check(name, condition, detail=""):
    global passed, failed
    if condition:
        passed += 1
        print(f"  PASS  {name}")
    else:
        failed += 1
        print(f"  FAIL  {name}  {detail}")


class Client:
    """One connected chat client with a line buffer and timeouts."""

    def __init__(self, name):
        self.name = name
        self.sock = socket.create_connection(("127.0.0.1", PORT), timeout=5)
        self.sock.settimeout(0.3)

    def send(self, line):
        self.sock.sendall((line + "\n").encode())

    def read_until(self, predicate, timeout=3.0, collect=None):
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                raw = self.sock.recv(4096)
                if not raw:
                    return None
                for text in raw.decode(errors="replace").split("\n"):
                    text = text.rstrip("\r")
                    if text == "":
                        continue
                    if collect is not None:
                        collect.append(text)
                    if predicate(text):
                        return text
            except socket.timeout:
                continue
            except OSError:
                return None
        return None

    def expect(self, prefix, timeout=3.0, collect=None):
        return self.read_until(lambda t: t.startswith(prefix), timeout=timeout, collect=collect)

    def drain(self, seconds=0.5):
        got = []
        self.read_until(lambda t: False, timeout=seconds, collect=got)
        return got

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def start_server(fresh_db):
    if fresh_db and os.path.exists(DB_PATH):
        os.remove(DB_PATH)
    log = open(os.path.join(PROJECT, "test_server.log"), "a" if not fresh_db else "w")
    env = dict(os.environ, CHAT_DB_URL="jdbc:sqlite:test_chat.db")  # Lecture 06: config via env vars
    proc = subprocess.Popen([JAVA, "-cp", CP, "chat.Server", str(PORT)],
                            cwd=PROJECT, stdout=log, stderr=subprocess.STDOUT, env=env)
    for _ in range(50):
        try:
            s = socket.create_connection(("127.0.0.1", PORT), timeout=1)
            s.close()
            return proc
        except OSError:
            time.sleep(0.1)
    raise RuntimeError("server did not start - see test_server.log")


def stop_server(proc):
    proc.terminate()
    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        proc.kill()


def section(title):
    print(f"\n--- {title} ---")


def main():
    if not os.path.isdir(os.path.join(PROJECT, "out")):
        print("Project is not compiled. Run compile.sh / compile.bat first.")
        sys.exit(2)
    proc = start_server(fresh_db=True)
    try:
        section("registration and login")
        c1 = Client("c1")
        banner = c1.expect("OK chat server ready")
        check("server banner on connect", banner is not None)

        c1.send("REGISTER user1 pass1")
        check("REGISTER user1", c1.expect("OK registered user1") is not None)

        c1.send("REGISTER user1 other")
        check("duplicate REGISTER rejected", c1.expect("ERROR username already taken") is not None)

        c1.send("REGISTER user2 pass2")
        check("REGISTER user2", c1.expect("OK registered user2") is not None)

        c1.send("LOGIN user1 wrongpass")
        check("wrong password rejected", c1.expect("ERROR wrong username or password") is not None)

        c1.send("LOGIN nosuchuser pass1")
        check("unknown user rejected", c1.expect("ERROR wrong username or password") is not None)

        c1.send("LOGIN user1 pass1")
        check("LOGIN user1", c1.expect("OK login successful, welcome user1") is not None)

        c1.send("LOGIN user1 pass1")
        check("second LOGIN rejected", c1.expect("ERROR already logged in") is not None)

        c1.send("MSG room1 hello without joining")
        check("MSG before JOIN rejected", c1.expect("ERROR join the room first") is not None)

        c1.send("HISTORY room1 5")
        check("HISTORY of empty room", c1.expect("OK HISTORY #room1 (0 messages") is not None)

        section("rooms and messaging")
        c1.send("JOIN room1")
        check("JOIN room1", c1.expect("OK joined room room1") is not None)

        c1.send("MSG room1 Hello all!")
        check("MSG echo to sender", c1.expect("[#room1] user1: Hello all!") is not None)

        c1.send("MSG room1 second message from user1")
        check("second MSG echo", c1.expect("[#room1] user1: second message from user1") is not None)

        c2 = Client("c2")
        c2.expect("OK chat server ready")
        c2.send("LOGIN user2 pass2")
        c2.expect("OK login successful, welcome user2")
        c2.send("JOIN room1")
        check("JOIN room1 as user2", c2.expect("OK joined room room1") is not None)

        seen_by_c1 = c1.drain(1.0)
        check("user1 sees user2 join event",
              any("* user2 joined #room1" in t for t in seen_by_c1), str(seen_by_c1))

        c2.send("MSG room1 Hi user1, this is user2 speaking")
        check("user2 gets own echo", c2.expect("[#room1] user2: Hi user1") is not None)
        cross = c1.expect("[#room1] user2: Hi user1", timeout=3.0)
        check("user1 receives user2 message", cross is not None)

        c2.send("MSG otherroom should fail")
        check("MSG to a room not joined", c2.expect("ERROR join the room first") is not None)

        c2.send("BOGUS args")
        check("unknown command", c2.expect("ERROR unknown command") is not None)

        c2.send("HISTORY room1 notanumber")
        check("HISTORY with bad count", c2.expect("ERROR <n> must be a number") is not None)

        section("history")
        c2.send("HISTORY room1 5")
        full = c2.drain(1.2)  # header + all history lines in one sweep
        header = next((t for t in full if t.startswith("OK HISTORY")), None)
        check("HISTORY header", header is not None and "3 messages" in header, str(full))
        check("HISTORY contains msg 1", any("user1: Hello all!" in t for t in full), str(full))
        check("HISTORY contains msg 2", any("second message from user1" in t for t in full), str(full))
        check("HISTORY contains msg 3 (user2)",
              any("Hi user1, this is user2 speaking" in t for t in full), str(full))
        check("history lines carry timestamps",
              any(t.startswith("[20") and "user1: Hello all!" in t for t in full), str(full))
        try:
            idx1 = next(i for i, t in enumerate(full) if "Hello all!" in t)
            idx3 = next(i for i, t in enumerate(full) if "user2 speaking" in t)
            check("HISTORY oldest first", idx1 < idx3)
        except StopIteration:
            check("HISTORY oldest first", False, str(full))

        section("same-user-second-session")
        c3 = Client("c3")
        c3.expect("OK chat server ready")
        c3.send("LOGIN user1 pass1")
        check("same user twice rejected", c3.expect("ERROR user user1 is already online") is not None)
        c3.close()

        section("room switching and quit")
        c2.send("JOIN room2")
        check("switch to room2", c2.expect("OK joined room room2") is not None)
        left = c1.drain(1.0)
        check("user1 sees user2 leave room1", any("user2 left #room1" in t for t in left), str(left))
        c2.send("MSG room2 room2 works")
        check("MSG in new room", c2.expect("[#room2] user2: room2 works") is not None)

        c2.send("QUIT")
        check("QUIT reply", c2.expect("OK bye user2") is not None)
        bye = c1.drain(1.0)
        # user1 is NOT in #room2, so the leave event of room2 must not reach them
        check("room isolation: no room2 event for user1",
              bye == [] or not any("left #room2" in t for t in bye), str(bye))
        c2.close()

        section("abrupt disconnect (no QUIT)")
        c4 = Client("c4")
        c4.expect("OK chat server ready")
        c4.send("REGISTER user4 pass4")
        c4.expect("OK registered user4")
        c4.send("LOGIN user4 pass4")
        c4.expect("OK login successful")
        c4.send("JOIN room1")
        c4.expect("OK joined room room1")
        c4.sock.close()  # no QUIT - socket dies
        time.sleep(1.0)
        c1.send("LOGIN user4 pass4")  # must be rejected: we are logged in as user1
        check("server alive after abrupt disconnect", c1.expect("ERROR already logged in") is not None)
        c5 = Client("c5")
        c5.expect("OK chat server ready")
        c5.send("LOGIN user4 pass4")
        check("disconnected user is offline again", c5.expect("OK login successful, welcome user4") is not None)
        c5.send("QUIT")
        c5.expect("OK bye user4")
        c5.close()
        c1.close()

        section("persistence across server restart")
        stop_server(proc)
        proc = start_server(fresh_db=False)  # same test_chat.db file
        cp = Client("persist")
        cp.expect("OK chat server ready")
        cp.send("LOGIN user1 pass1")
        check("account survives restart", cp.expect("OK login successful, welcome user1") is not None)
        cp.send("HISTORY room1 10")
        full = cp.drain(1.2)
        check("messages survive restart", any("Hello all!" in t for t in full), str(full))
        check("message count persisted (>=3)",
              any(t.startswith("OK HISTORY #room1") and ("3 messages" in t or "4 messages" in t)
                  for t in full), str(full))
        cp.send("QUIT")
        cp.expect("OK bye user1")
        cp.close()
        stop_server(proc)
        if os.path.exists(DB_PATH):
            os.remove(DB_PATH)
        if os.path.exists(os.path.join(PROJECT, "test_server.log")):
            os.remove(os.path.join(PROJECT, "test_server.log"))
    finally:
        if proc.poll() is None:
            stop_server(proc)

    print(f"\n===== RESULT: {passed} passed, {failed} failed =====")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
