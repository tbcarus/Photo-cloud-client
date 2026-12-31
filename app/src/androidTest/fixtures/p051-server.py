"""Изолированная HTTP-фикстура П05.1; не заменяет проверку настоящего Server."""
import argparse
import base64
import hashlib
import json
import threading
import time
from email.parser import BytesParser
from email.policy import default
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

parser = argparse.ArgumentParser()
parser.add_argument("--output-dir", required=True)
parser.add_argument("--port", type=int, default=0)
args = parser.parse_args()
assert args.port != 8080
output = Path(args.output_dir)
output.mkdir(parents=True, exist_ok=True)
folders = [dict(id=1, parentId=None, name="Root", folderType="ROOT")]
files = []
events = []
gate = threading.Lock()
ready = threading.Event()
payload = base64.urlsafe_b64encode(json.dumps(dict(sub="p051@test.local", exp=int(time.time()) + 86400)).encode()).decode().rstrip("=")
token = "eyJhbGciOiJub25lIn0." + payload + ".fixture"


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def reply(self, value, code=200):
        data = json.dumps(value).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        url = urlparse(self.path)
        if url.path.endswith("/root"):
            self.reply(folders[0])
        elif url.path.endswith("/children"):
            parent = int(url.path.split("/")[-2])
            self.reply([f for f in folders if f["parentId"] == parent])
        elif url.path.endswith("/files"):
            parent = int(parse_qs(url.query).get("folderId", ["1"])[0])
            self.reply(dict(items=[f for f in files if f["folderId"] == parent], hasNext=False))
        elif url.path == "/fixture":
            self.reply(dict(folders=folders, files=files, events=events))
        else:
            self.reply({})

    def do_POST(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            chunks = []
            while True:
                length = int(self.rfile.readline().split(b";", 1)[0], 16)
                if length == 0:
                    while self.rfile.readline() != b"\r\n":
                        pass
                    break
                chunks.append(self.rfile.read(length))
                self.rfile.read(2)
            body = b"".join(chunks)
        else:
            body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path.endswith("/login"):
            self.reply(dict(accessToken=token, refreshToken="p051-fixture"))
            return
        if self.path.endswith("/folders"):
            value = json.loads(body)
            if value["name"] == "p051":
                ready.wait(10)
            with gate:
                existing = next((f for f in folders if f["parentId"] == value["parentId"] and f["name"].lower() == value["name"].lower()), None)
                if existing:
                    self.reply(dict(message="Already exists"), 409)
                    return
                receipt = dict(id=len(folders) + 1, parentId=value["parentId"], name=value["name"], folderType="USER")
                folders.append(receipt)
                events.append("folder:" + value["name"])
        elif self.path.endswith("/files/upload"):
            message = BytesParser(policy=default).parsebytes(("Content-Type: " + self.headers["Content-Type"] + "\r\nMIME-Version: 1.0\r\n\r\n").encode() + body)
            parts = {p.get_param("name", header="content-disposition"): p for p in message.iter_parts()}
            data = parts["file"].get_payload(decode=True)
            with gate:
                receipt = dict(id=100 + len(files), folderId=int(parts["folderId"].get_payload(decode=True)),
                    originalFilename=parts["file"].get_filename(), size=len(data), checksum=hashlib.sha256(data).hexdigest())
                files.append(receipt)
                events.append("upload:" + receipt["originalFilename"])
                if receipt["originalFilename"] == "ready.jpg":
                    ready.set()
        else:
            self.reply({})
            return
        with gate:
            (output / "state.json").write_text(json.dumps(dict(folders=folders, files=files, events=events), indent=2), encoding="utf-8")
        self.reply(receipt)

    def log_message(self, fmt, *values):
        with (output / "requests.log").open("a", encoding="utf-8") as log:
            log.write((fmt % values) + "\n")


server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
(output / "port.txt").write_text(str(server.server_port))
server.serve_forever()
