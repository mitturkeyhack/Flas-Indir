import os
import socket
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

FILE = sys.argv[1]
CUT = int(sys.argv[2])
SIZE = os.path.getsize(FILE)
state = {"cut_done": False}


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        rng = self.headers.get("Range")
        start = 0
        if rng and rng.startswith("bytes="):
            start = int(rng[6:].split("-")[0])
        print("REQUEST range_start=%d" % start, flush=True)
        if start >= SIZE:
            self.send_response(416)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_response(206 if rng else 200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(SIZE - start))
        self.send_header("Accept-Ranges", "bytes")
        if rng:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, SIZE - 1, SIZE))
        self.end_headers()
        sent = 0
        with open(FILE, "rb") as f:
            f.seek(start)
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                if not state["cut_done"] and sent + len(chunk) > CUT:
                    state["cut_done"] = True
                    self.wfile.write(chunk[: CUT - sent])
                    self.wfile.flush()
                    print("CUT after %d bytes" % CUT, flush=True)
                    self.close_connection = True
                    try:
                        self.connection.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    return
                self.wfile.write(chunk)
                sent += len(chunk)


ThreadingHTTPServer(("0.0.0.0", 8000), H).serve_forever()
