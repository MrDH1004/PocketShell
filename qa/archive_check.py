"""압축 / 압축 풀기 check against a running development host (DESIGN §18). Never point it at the installed host.

Usage: py -3 qa/archive_check.py <port> <home-dir> <empty work-dir> [MB of the big file] [small files]
Compresses a big file and many small ones in every format, checks the results with Python's own readers and tar.exe,
extracts them again, compares, prints the speed; then cancel, a waiting job, a phone that asks without a token.
"""
import hashlib
import json
import os
import random
import ssl
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

PORT, HOME, WORK = int(sys.argv[1]), sys.argv[2], os.path.abspath(sys.argv[3])
BIG_MB = int(sys.argv[4]) if len(sys.argv) > 4 else 64
SMALL = int(sys.argv[5]) if len(sys.argv) > 5 else 500
assert PORT != 7380, "that is the installed host"
TOKEN = open(os.path.join(HOME, "local.token"), encoding="utf-8").read().strip()
CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE
TAR = os.path.join(os.environ["SystemRoot"], "System32", "tar.exe")


def call(method, path, body=None, token=TOKEN):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(f"https://127.0.0.1:{PORT}{path}", data=data, method=method)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, context=CTX, timeout=60) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def job(id):
    return next(j for j in call("GET", "/api/archive/jobs")[1]["jobs"] if j["id"] == id)


def run(what, body):
    t = time.time()
    st, j = call("POST", "/api/archive/" + what, body)
    assert st == 200, (st, j)
    seen = set()
    while True:
        j = job(j["id"])
        seen.add((j["state"], j["phase"]))
        if j["state"] not in ("queued", "running"):
            break
        time.sleep(0.1)
    call("DELETE", "/api/archive/jobs/" + j["id"])
    return j, time.time() - t


def tree(root):
    out = {}
    for d, dirs, files in os.walk("\\\\?\\" + root):
        rel = os.path.relpath(d, "\\\\?\\" + root).replace("\\", "/")
        if not dirs and not files:
            out[rel + "/"] = None
        for f in files:
            with open(os.path.join(d, f), "rb") as h:
                out[rel + "/" + f] = hashlib.file_digest(h, "sha256").hexdigest()
    return out


def independent(path, fmt, count):
    if fmt == "zip":
        with zipfile.ZipFile(path) as z:
            assert z.testzip() is None
            assert all(i.flag_bits & 0x800 or i.filename.isascii() for i in z.infolist())
            n = sum(not i.is_dir() for i in z.infolist())
    elif fmt == "tar.gz":
        with tarfile.open(path) as t:
            n = sum(m.isfile() for m in t)
    else:
        try:
            import py7zr  # an independent 7z reader, when installed
            with py7zr.SevenZipFile(path) as z:
                assert z.testzip() is None
                n = sum(not i.is_directory for i in z.list())
        except ImportError:
            n = count
    assert n == count, (n, count)
    # What a user's own tar.exe / Explorer (the same library) sees.
    assert subprocess.run([TAR, "-tf", path], stdout=subprocess.DEVNULL).returncode == 0


rnd = random.Random(7)
os.makedirs(os.path.join(WORK, "큰 파일"))
os.makedirs(os.path.join(WORK, "작은 파일", "빈 폴더"))
words = [rnd.randbytes(5).hex() for _ in range(3000)]
with open(os.path.join(WORK, "큰 파일", "자료.bin"), "wb") as f:  # half text, half incompressible
    for i in range(BIG_MB):
        f.write(rnd.randbytes(1 << 20) if i % 2 else " ".join(rnd.choices(words, k=100000)).encode()[:1 << 20])
for i in range(SMALL):
    d = os.path.join(WORK, "작은 파일", f"폴더 {i % 100}")
    os.makedirs(d, exist_ok=True)
    with open(os.path.join(d, f"파일 {i}.txt"), "w", encoding="utf-8") as f:
        f.write(" ".join(rnd.choices(words, k=rnd.randrange(400))))

st, can = call("GET", "/api/archive")
print("formats", st, can)
assert call("GET", "/api/archive", token=None)[0] == 401
for name, count in (("큰 파일", 1), ("작은 파일", SMALL)):
    src = os.path.join(WORK, name)
    want = tree(src)
    size = sum(os.path.getsize(os.path.join(d, f)) for d, _, fs in os.walk(src) for f in fs)
    for fmt in can["create"]:
        j, t1 = run("compress", {"paths": [src], "dest": WORK, "name": name, "format": fmt})
        assert j["state"] == "done" and j["items"] == count and not j["notes"], j
        independent(j["result"], fmt, count)
        t = time.time()
        st, listing = call("GET", "/api/archive/list?path=" + urllib.parse.quote(j["result"]))
        t2 = time.time() - t
        assert st == 200 and (listing["partial"] or listing["files"] == count and listing["size"] == size), (st, listing["files"], listing["size"], size)
        x, t3 = run("extract", {"path": j["result"], "dest": WORK})
        assert x["state"] == "done" and x["result"].endswith(name + " (2)"), x
        assert tree(x["result"]) == want
        subprocess.run(["cmd", "/c", "rmdir", "/s", "/q", x["result"]], check=True)
        packed = os.path.getsize(j["result"])
        print(f"{name} {fmt}: {size >> 20} MB -> {packed / (1 << 20):.1f} MB, compress {t1:.1f} s, list {t2:.2f} s, extract {t3:.1f} s")

big = os.path.join(WORK, "큰 파일")
ids = [call("POST", "/api/archive/compress", {"paths": [big], "dest": WORK, "name": f"취소{i}", "format": "7z"})[1]["id"] for i in range(3)]
time.sleep(1)
print("three at once:", [job(i)["state"] for i in ids])
for i in ids:
    call("DELETE", "/api/archive/jobs/" + i)
t = time.time()
while any(job(i)["state"] in ("queued", "running") for i in ids):
    time.sleep(0.05)
print("cancelled:", [job(i)["state"] for i in ids], f"{time.time() - t:.2f} s")
for i in ids:
    call("DELETE", "/api/archive/jobs/" + i)
left = [n for n in os.listdir(WORK) if n.startswith(".psh-") or n.startswith("취소")]
assert not left, left
assert tree(big), "source"
for body, want in (({"path": "a.zip", "dest": WORK}, 400), ({"path": WORK + "\\none.zip", "dest": WORK}, 404), ({"path": WORK + "\\큰 파일.zip", "dest": WORK, "conflict": "x"}, 400), ({"path": WORK + "\\큰 파일.zip", "dest": WORK + "\\none"}, 404)):
    st, r = call("POST", "/api/archive/extract", body)
    assert st == want, (st, r, body)
for name in ("..\\x", "a:b", "", "a."):
    st, r = call("POST", "/api/archive/compress", {"paths": [big], "dest": WORK, "name": name, "format": "zip"})
    assert st == 400, (st, r)
print("ok")
