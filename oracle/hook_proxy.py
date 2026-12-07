"""Bolt proxy that runs foreign-session statements at a fixed point of a tool run (Memgraph side only).

Usage: hook_proxy.py <listen port> <memgraph port> <hook json> <event log>
Prints READY when it listens. Reads client-to-server bytes only; the hook fires once:
  after_commit_of: <text>  arm on a client packet that contains <text>; fire before the first client packet
                           after the next COMMIT. The tool then has no open transaction.
  before: <text>           fire before the first client packet that contains <text>.
  hold_tx_from: <text>     before that packet, open a read transaction in another session and keep it open;
                           commit it before the first later RUN that does not contain <text>.
Fire = run the hook's `run` statements in auto-commit on a direct connection (retried while Memgraph has no
storage access). Each event is one line in the event log: fired, held, released, error.
"""
import json
import socket
import sys
import threading
import time

import neo4j
from neo4j.exceptions import TransientError

COMMIT = b"\xb0\x12"
RUN = b"\xb3\x10"


class Hook:
    def __init__(self, spec, memgraph_port, log_path):
        self.spec = spec
        self.driver = neo4j.GraphDatabase.driver(f"bolt://localhost:{memgraph_port}", auth=None,
                                                 notifications_min_severity="OFF")
        self.log_path = log_path
        self.lock = threading.Lock()
        self.state = "idle"  # idle -> armed -> committed -> done (after_commit_of); idle -> holding -> done
        self.hold_session = None
        self.hold_tx = None

    def event(self, text):
        with open(self.log_path, "a") as f:
            f.write(text + "\n")

    def fire(self):
        for statement in self.spec.get("run", []):
            deadline = time.monotonic() + 30
            while True:
                try:
                    with self.driver.session() as session:
                        session.run(statement).consume()
                    break
                except TransientError as ex:
                    if "access to the storage" not in str(ex) or time.monotonic() > deadline:
                        self.event(f"error {statement}: {ex}")
                        raise
                    time.sleep(0.1)
        self.event("fired")

    def on_client_packet(self, data):
        """Called before a client packet is forwarded."""
        with self.lock:
            if self.state == "done":
                return
            spec = self.spec
            if "after_commit_of" in spec:
                if self.state == "committed":
                    self.state = "done"
                    self.fire()
                elif self.state == "armed" and COMMIT in data:
                    self.state = "committed"
                elif self.state == "idle" and spec["after_commit_of"].encode() in data:
                    self.state = "armed"
            elif "before" in spec:
                if spec["before"].encode() in data:
                    self.state = "done"
                    self.fire()
            elif "hold_tx_from" in spec:
                text = spec["hold_tx_from"].encode()
                if self.state == "idle" and text in data:
                    self.hold_session = self.driver.session()
                    self.hold_tx = self.hold_session.begin_transaction()
                    self.hold_tx.run("MATCH (n) RETURN count(n)").consume()
                    self.state = "holding"
                    self.event("held")
                elif self.state == "holding" and RUN in data and text not in data:
                    self.hold_tx.commit()
                    self.hold_session.close()
                    self.state = "done"
                    self.event("released")


def pump(src, dst, hook=None):
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            if hook is not None:
                hook.on_client_packet(data)
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def main():
    listen_port, memgraph_port, spec, log_path = int(sys.argv[1]), int(sys.argv[2]), json.loads(sys.argv[3]), sys.argv[4]
    hook = Hook(spec, memgraph_port, log_path)
    server = socket.socket()
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("localhost", listen_port))
    server.listen()
    print("READY", flush=True)
    while True:
        client, _ = server.accept()
        upstream = socket.create_connection(("localhost", memgraph_port))
        threading.Thread(target=pump, args=(client, upstream, hook), daemon=True).start()
        threading.Thread(target=pump, args=(upstream, client), daemon=True).start()


if __name__ == "__main__":
    main()
