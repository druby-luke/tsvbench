#!/usr/bin/env python3
"""Host-side peer for the TsvBench `net` scene. Started by run-tsvbench.sh while the scene runs.

  netserver.py <port>
TCP <port>: one request per connection, first line decides:
  "GET /dl ..."   streams incompressible data until the client closes (download test)
  "POST /ul ..."  reads and discards until the client closes (upload test)
  anything else   answers "ok" and closes (connect-latency probes)
UDP <port>: echoes every datagram back (round-trip time, jitter, loss).
Stops after 15 minutes on its own. Logs nothing about the client.
"""
import os, socket, socketserver, sys, threading, time

BLOCK = os.urandom(64 * 1024)

class Tcp(socketserver.BaseRequestHandler):
    def handle(self):
        s = self.request
        s.settimeout(30)
        try:
            line = b''
            while not line.endswith(b'\n') and len(line) < 4096:
                c = s.recv(1)
                if not c: return
                line += c
            if line.startswith(b'GET /dl'):
                s.sendall(b'HTTP/1.0 200 OK\r\nContent-Type: application/octet-stream\r\n\r\n')
                while True: s.sendall(BLOCK)
            elif line.startswith(b'POST /ul'):
                while s.recv(65536): pass
            else:
                s.sendall(b'HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\nok')
        except OSError:
            pass

class TS(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

def udp(port):
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.bind(('', port))
    while True:
        d, a = u.recvfrom(2048)
        u.sendto(d, a)

if __name__ == '__main__':
    port = int(sys.argv[1])
    threading.Thread(target=udp, args=(port,), daemon=True).start()
    srv = TS(('', port), Tcp)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    print(f'netserver ready on port {port}', flush=True)
    time.sleep(900)
