"""Изолированный каталог UI-04. Только loopback и случайный порт, без рабочего Server."""
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from pathlib import Path
from urllib.parse import urlparse, parse_qs
import argparse
import base64
import hashlib
import json
import time
from email.parser import BytesParser
from email.policy import default

parser = argparse.ArgumentParser()
parser.add_argument("--output-dir", default="build/ui04")
parser.add_argument("--gallery", action="store_true")
parser.add_argument("--port", type=int, default=0)
args = parser.parse_args()
output = Path(args.output_dir)
output.mkdir(parents=True, exist_ok=True)
sample = Path(__file__).parents[2] / "test/resources/thumbnail/sample.jpg"
image = sample.read_bytes()
payload = base64.urlsafe_b64encode(json.dumps({"sub": "ui03a@example.test", "exp": int(time.time()) + 86400}).encode()).decode().rstrip("=")
token = "eyJhbGciOiJub25lIn0." + payload + ".test"

def folder(id, name, parent=1, kind="USER"):
    return dict(id=id, name=name, parentId=parent, folderType=kind)

folders = [folder(2, "Camera", kind="CAMERA"), folder(3, "Документы"), folder(4, "Поездка"), folder(5, "Пустая папка")]

def file(id, name, mime, kind, size=2048):
    return dict(id=id, folderId=4, originalFilename=name, mimeType=mime, fileType=kind,
                checksum=hashlib.sha256(image if id == 10 else str(id).encode()).hexdigest(), size=size)

files = [file(10, "Фото.jpg", "image/jpeg", "IMAGE", len(image)),
         file(11, "Видео.mp4", "video/mp4", "VIDEO"),
         file(12, "Билеты.pdf", "application/pdf", "DOCUMENT"),
         file(13, "Без миниатюры.jpg", "image/jpeg", "IMAGE")]

uploaded = []

def page(items):
    return dict(items=items, page=0, size=50, totalElements=len(items), totalPages=1, hasNext=False, hasPrevious=False)

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def reply(self, data, status=200, mime="application/json"):
        body = data if isinstance(data, bytes) else json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        url = urlparse(self.path)
        path = url.path
        if path.endswith("/root"):
            self.reply(folder(1, "root", None, "ROOT"))
        elif path.endswith("/children"):
            self.reply(folders if path.endswith("/1/children") else [folder(6, "Вложенная папка", 4)] if args.gallery and path.endswith("/4/children") else [])
        elif path.endswith("/files"):
            query = parse_qs(url.query)
            if args.gallery and query.get("folderId") == ["2"]:
                number = int(query.get("page", ["0"])[0])
                size = int(query.get("size", ["50"])[0])
                items = [dict(file(1000+i, f"Фото {i:05}.jpg", "image/jpeg", "IMAGE", len(image)), folderId=2) for i in range(number*size, min((number+1)*size, 20000))]
                self.reply(dict(items=items, page=number, size=size, totalElements=20000, totalPages=(20000+size-1)//size, hasNext=(number+1)*size < 20000, hasPrevious=number > 0))
            else:
                self.reply(page((files if query.get("folderId") == ["4"] else []) + [f for f in uploaded if str(f["folderId"]) == query.get("folderId", [""])[0]]))
        elif path.endswith("/10/thumbnail") or path.endswith("/10/download") or (args.gallery and path.endswith("/thumbnail") and int(path.split("/")[-2]) >= 1000):
            self.reply(image, mime="image/jpeg")
        elif path.endswith("/thumbnail") or path.endswith("/download"):
            self.reply({"message": "Fixture: content unavailable"}, 404)
        elif path.endswith("unread-count"):
            self.reply({"unreadCount": 0})
        elif any(path.endswith(s) for s in ["shared-with-me", "/shares", "/links", "/notifications"]):
            self.reply(page([]))
        elif path.endswith("/test") or path.endswith("/auth"):
            self.reply({"message": "OK"})
        else:
            self.reply({"message": "Unknown fixture route"}, 404)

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
            self.reply({"accessToken": token, "refreshToken": "ui03a-test-refresh"})
        elif self.path.endswith("/files/upload"):
            message = BytesParser(policy=default).parsebytes(("Content-Type: " + self.headers["Content-Type"] + "\r\nMIME-Version: 1.0\r\n\r\n").encode() + body)
            parts = {part.get_param("name", header="content-disposition"): part for part in message.iter_parts()}
            data = parts["file"].get_payload(decode=True)
            receipt = dict(id=10000+len(uploaded), folderId=int(parts["folderId"].get_payload(decode=True)), originalFilename=parts["file"].get_filename(), size=len(data), checksum=hashlib.sha256(data).hexdigest(), mimeType=parts["file"].get_content_type())
            uploaded.append(receipt)
            (output / "uploaded.json").write_text(json.dumps(uploaded, ensure_ascii=False), encoding="utf-8")
            self.reply(receipt)
        elif self.path.endswith("/folders"):
            value = json.loads(body)
            created = folder(100 + len(folders), value["name"], value["parentId"])
            folders.append(created)
            self.reply(created)
        else:
            self.reply({"message": "OK"})

    def log_message(self, fmt, *args):
        with (output / "requests.log").open("a", encoding="utf-8") as log:
            log.write((fmt % args) + "\n")

assert args.port != 8080
server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
(output / "port.txt").write_text(str(server.server_port))
server.serve_forever()
