"""Stand-ins for GitHub and S3, to try hosted sites without an account (docs/SITES.md, "Testing").

  python3 sites_backends.py 18090 18091      GitHub on 18090, S3 on 18091

Start the server with -Dscaleguard.sites.githubUrl=http://localhost:18090 -Dscaleguard.sites.githubApi=http://localhost:18090
Test controls: POST /_push {"repo","files":{path:text},"message"}  POST /_build {"status","conclusion","files"}  GET /_state
S3 keys: AKTEST / secret (bucket "sites", region us-east-1); every request's signature is checked.
"""
import base64, hashlib, hmac, io, json, subprocess, sys, zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from urllib.parse import parse_qs, urlparse

PEM = subprocess.run(["openssl", "genrsa", "-traditional", "2048"], capture_output=True, text=True).stdout
GH, S3 = int(sys.argv[1]), int(sys.argv[2])
repos = {"me/plain": {"files": {"index.html": "<h1>v1</h1>", ".env": "SECRET=1", "README.md": "hi"}, "message": "first"},
         "me/app": {"files": {"package.json": json.dumps({"scripts": {"build": "vite build"}, "devDependencies": {"vite": "7"}}), "package-lock.json": "{}"}, "message": "app"}}
run = {}          # the newest workflow run of me/app
log, objects = [], {}
sha = lambda r: hashlib.sha1(json.dumps(repos[r], sort_keys=True).encode()).hexdigest()


def zipped(files, top=""):
    b = io.BytesIO()
    with zipfile.ZipFile(b, "w", zipfile.ZIP_DEFLATED) as z:
        for k, v in files.items():
            z.writestr(top + k, v)
    return b.getvalue()


class Base(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def body(self):
        return self.rfile.read(int(self.headers.get("Content-Length") or 0))

    def send(self, code, data=b"", headers=None):
        if not isinstance(data, bytes):
            data = json.dumps(data).encode()
        self.send_response(code)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)


class GitHub(Base):
    def handle_any(self):
        u, b = urlparse(self.path), self.body()
        p, q, m = u.path, parse_qs(u.query), self.command
        j = json.loads(b) if b[:1] == b"{" else {}
        auth = self.headers.get("Authorization", "")
        if not p.startswith("/_"):
            log.append(f"{m} {p}")
        if p == "/_state":
            return self.send(200, {"log": log, "objects": sorted(objects), "files": {r: sorted(repos[r]["files"]) for r in repos}, "app": repos["me/app"]["files"]})
        if p == "/_push":
            repos[j["repo"]] = {"files": j["files"], "message": j.get("message", "push")}
            return self.send(200, {})
        if p == "/_build":
            if j.get("new"):
                run.update(id=run.get("id", 100) + 1)
            run.update(status=j["status"], conclusion=j.get("conclusion"), files=j.get("files", {}))
            return self.send(200, {})
        if p.startswith("/_zip/"):
            if auth:
                return self.send(400, {"message": "the token was sent to the download host"})
            return self.send(200, zipped(repos["me/plain"]["files"], "me-plain-abc/") if p.endswith("plain") else zipped(run["files"]))
        if p.startswith("/app-manifests/"):
            return self.send(201, {"id": 7, "owner": {"login": "me"}, "html_url": f"http://localhost:{GH}/apps/sg", "pem": PEM, "webhook_secret": "hook", "events": ["push"]})
        if not auth.startswith("Bearer "):
            return self.send(401, {"message": "Bad credentials"})
        if p == "/app/installations":
            return self.send(200, [{"id": 1}])
        if p.endswith("/access_tokens"):
            return self.send(201, {"token": "tok"})
        if p == "/installation/repositories":
            return self.send(200, {"repositories": [{"full_name": r, "default_branch": "main", "private": True, "pushed_at": "2026"} for r in repos]})
        _, _, owner, name, rest = (p + "/").split("/", 4)
        r, rest = f"{owner}/{name}", rest.strip("/")
        if r not in repos:
            return self.send(404, {"message": "Not Found"})
        files = repos[r]["files"]
        if rest == "installation":
            return self.send(200, {"id": 1})
        if rest.startswith("commits/"):
            return self.send(200, {"sha": sha(r), "commit": {"message": repos[r]["message"]}}) if rest == "commits/main" else self.send(422, {"message": "No commit found for SHA"})
        if rest.startswith("zipball/"):
            return self.send(302, b"", {"Location": f"http://localhost:{GH}/_zip/plain"})
        if rest.startswith("contents"):
            f = rest[9:]
            if m == "PUT":
                files[f] = base64.b64decode(j["content"]).decode()
                return self.send(201, {})
            if m == "DELETE":
                files.pop(f)
                return self.send(200, {})
            if not f:
                return self.send(200, [{"name": k.split("/")[0]} for k in files])
            return self.send(200, {"sha": "s", "content": base64.encodebytes(files[f].encode()).decode()}) if f in files else self.send(404, {"message": "Not Found"})
        if rest.endswith("/dispatches"):
            return self.send(204)
        if rest.endswith("/runs"):
            wr = [{"id": run["id"], "run_attempt": 1, "status": run["status"], "conclusion": run["conclusion"], "head_sha": "a" * 40, "html_url": "http://x/run", "head_commit": {"message": "app commit"}}] if run else []
            return self.send(200, {"workflow_runs": wr})
        if rest.endswith("/artifacts"):
            wf = next(k for k in files if k.startswith(".github/workflows/scaleguard-"))
            return self.send(200, {"artifacts": [{"id": 5, "name": wf.split("/")[-1][:-4]}]})
        if rest.endswith("/zip"):
            return self.send(302, b"", {"Location": f"http://localhost:{GH}/_zip/app"})
        self.send(404, {"message": "Not Found"})

    do_GET = do_POST = do_PUT = do_DELETE = handle_any


class Bucket(Base):
    def handle_any(self):
        b, h = self.body(), self.headers
        mac = lambda k, d: hmac.new(k, d.encode(), hashlib.sha256).digest()
        day, k = h["x-amz-date"][:8], b"AWS4secret"
        for part in (day, "us-east-1", "s3", "aws4_request"):
            k = mac(k, part)
        names = "host;x-amz-content-sha256;x-amz-date"
        req = "\n".join([self.command, self.path, "", *[f"{n}:{h[n]}" for n in names.split(";")], "", names, h["x-amz-content-sha256"]])
        want = mac(k, "\n".join(["AWS4-HMAC-SHA256", h["x-amz-date"], f"{day}/us-east-1/s3/aws4_request", hashlib.sha256(req.encode()).hexdigest()])).hex()
        if want not in h["Authorization"] or "AKTEST" not in h["Authorization"] or hashlib.sha256(b).hexdigest() != h["x-amz-content-sha256"]:
            return self.send(403, b"<Error><Code>SignatureDoesNotMatch</Code><Message>bad key</Message></Error>")
        if not self.path.startswith("/sites/"):
            return self.send(404, b"<Error><Code>NoSuchBucket</Code></Error>")
        if self.command == "PUT":
            objects[self.path] = b
            return self.send(200)
        if self.command == "DELETE":
            objects.pop(self.path, None)
            return self.send(204)
        return self.send(200, objects[self.path]) if self.path in objects else self.send(404, b"<Error><Code>NoSuchKey</Code></Error>")

    do_GET = do_PUT = do_DELETE = handle_any


Thread(target=ThreadingHTTPServer(("127.0.0.1", S3), Bucket).serve_forever, daemon=True).start()
ThreadingHTTPServer(("127.0.0.1", GH), GitHub).serve_forever()
