from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from pathlib import Path
import json,base64,time,threading
import argparse
parser=argparse.ArgumentParser(description="Loopback-only fixture for ServerAddressAndLogoutTest")
parser.add_argument("--output-dir", default="build/ui021-smoke")
root=Path(parser.parse_args().output_dir)
root.mkdir(parents=True, exist_ok=True)
payload=base64.urlsafe_b64encode(json.dumps({"sub":"ui02@example.test","exp":int(time.time())+86400}).encode()).decode().rstrip("=")
token="eyJhbGciOiJub25lIn0."+payload+".test"
class Handler(BaseHTTPRequestHandler):
 protocol_version = "HTTP/1.1"
 def do_POST(self):
  self.rfile.read(int(self.headers.get("Content-Length",0)))
  self.reply({"accessToken":token,"refreshToken":"ui02-test-refresh"} if self.path.endswith("login") else {"message":"OK"})
 def do_GET(self):
  path=self.path.split("?")[0]
  if path.endswith("/root"): data={"id":1,"parentId":None,"name":"root","folderType":"ROOT"}
  elif path.endswith("/1/children"): data=[{"id":2,"parentId":1,"name":"Smoke folder","folderType":"USER"}]
  elif path.endswith("/children"): data=[]
  elif path.endswith("unread-count"): data={"unreadCount":0}
  elif path.endswith("/files") or path.endswith("/notifications") or path.endswith("shared-with-me"): data={"items":[],"page":0,"size":50,"totalElements":0,"totalPages":0,"hasNext":False,"hasPrevious":False}
  else: data={"message":"OK"}
  self.reply(data)
 def reply(self,data):
  body=json.dumps(data).encode();self.send_response(200);self.send_header("Content-Type","application/json");self.send_header("Content-Length",str(len(body)));self.end_headers();self.wfile.write(body)
 def log_message(self,fmt,*args):
  with (root/"requests.log").open("a") as f:f.write((fmt%args)+"\n")
server=ThreadingHTTPServer(("127.0.0.1",0),Handler)
second=ThreadingHTTPServer(("127.0.0.1",0),Handler)
(root/"ports.txt").write_text(str(server.server_port)+"\n"+str(second.server_port))
threading.Thread(target=second.serve_forever,daemon=True).start()
server.serve_forever()
