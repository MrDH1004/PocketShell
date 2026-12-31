"""연결된 기기 check against a running development host (DESIGN §2). Never point it at the installed host.

Usage: py -3 qa/device_list_check.py <port> <home-dir>   (needs the `websockets` package)
Pairs its own devices: who may list and revoke, connected = a real open socket / event poll, revoke cuts both, a share
guest is refused. Its devices stay revoked in the development home.
"""
import json
import os
import ssl
import sys
import threading
import time
import urllib.error
import urllib.request

from websockets.exceptions import ConnectionClosed
from websockets.sync.client import connect

PORT, HOME = int(sys.argv[1]), sys.argv[2]
assert PORT != 7380, "that is the installed host"
with open(os.path.join(HOME, "local.token"), encoding="utf-8") as f:
    LOCAL = f.read().strip()
CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE


def call(method, path, token=LOCAL, body=None, timeout=60, headers=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(f"https://127.0.0.1:{PORT}{path}", data=data, method=method)
    if data:
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, context=CTX, timeout=timeout) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def pair(name):
    code = call("POST", "/api/pair/start", body={})[1]["code"]
    st, j = call("POST", "/api/pair/claim", None, {"code": code, "deviceName": name})
    assert st == 200, (st, j)
    return j["deviceId"], j["token"]


def row(id, token=LOCAL):
    return next(d for d in call("GET", "/api/devices", token)[1]["devices"] if d["id"] == id)


def ok(what, cond, detail=""):
    print(("ok   " if cond else "FAIL ") + what, detail if not cond else "")
    if not cond:
        sys.exit(1)


a, ta = pair("dev-check A")
b, tb = pair("dev-check B")
r = row(a)
ok("never seen: lastSeenAt null, not connected", r["lastSeenAt"] is None and not r["connected"], r)
st, j = call("GET", "/api/devices", ta)
ok("a paired device lists", st == 200 and "now" in j and "token" not in json.dumps(j).lower(), (st, j))
ok("self marks only the caller", [d["id"] for d in j["devices"] if d["self"]] == [a], j)
r = row(a)
ok("a plain request is last seen, not connected", r["lastSeenAt"] and not r["connected"], r)
ok("a phone may revoke (canRevoke)", j["canRevoke"] is True, j)
WEB = {"Origin": f"https://127.0.0.1:{PORT}", "Sec-Fetch-Site": "same-origin"}
ok("a browser is told it may not", call("GET", "/api/devices", ta, headers={"Sec-Fetch-Site": "same-origin"})[1]["canRevoke"] is False)
for h in (WEB, {"Origin": WEB["Origin"]}):
    st, j = call("DELETE", f"/api/devices/{b}", ta, headers=h)
    ok("a browser may not revoke: 403", st == 403 and not row(b)["revoked"], (st, j))
ok("unknown device: 404", call("DELETE", "/api/devices/nope", ta)[0] == 404)
ok("no token: 401", call("GET", "/api/devices", None)[0] == 401 and call("DELETE", f"/api/devices/{b}", None)[0] == 401)

st, s = call("POST", "/api/sessions", body={"shell": "powershell", "title": "dev-check"})
sid = s.get("id") or s["session"]["id"]
seq = call("GET", "/api/events", tb)[1]["seq"]
polled = []
poll = threading.Thread(target=lambda: polled.append((call("GET", f"/api/events?after={seq}&wait=45", tb), time.time())))
with connect(f"wss://127.0.0.1:{PORT}/ws/sessions/{sid}?client=qa", ssl=CTX, additional_headers={"Authorization": "Bearer " + ta}) as ws:
    poll.start()
    time.sleep(1)
    ok("terminal socket = connected", row(a)["connected"])
    ok("event poll = connected", row(b)["connected"])
    t = time.time()
    d, td = pair("dev-check D")
    ok("another phone revokes both", call("DELETE", f"/api/devices/{a}", td)[0] == 204 and call("DELETE", f"/api/devices/{b}", td)[0] == 204)
    try:
        while True:
            ws.recv(timeout=5)
    except ConnectionClosed as e:
        ok("socket cut with 4401", e.rcvd is not None and e.rcvd.code == 4401, e)
    poll.join(5)
    ok("event poll cut at once with 401", polled and polled[0][0][0] == 401 and polled[0][1] - t < 3, polled)
r = row(a)
ok("revoked: not connected, still listed", r["revoked"] and not r["connected"], r)
ok("revoked device: 401", call("GET", "/api/devices", ta)[0] == 401 and call("DELETE", f"/api/devices/{d}", ta)[0] == 401 and not row(d)["revoked"])
ok("again: still 204", call("DELETE", f"/api/devices/{a}", td)[0] == 204)
ok("a phone revokes itself, then 401", call("DELETE", f"/api/devices/{d}", td)[0] == 204 and call("GET", "/api/devices", td)[0] == 401)

c, tc = pair("dev-check C")
with connect(f"wss://127.0.0.1:{PORT}/ws/sessions/{sid}", ssl=CTX, additional_headers={"Authorization": "Bearer " + tc}):
    time.sleep(0.5)
    ok("C connected", row(c)["connected"])
time.sleep(1)
r = row(c)
ok("socket closed: not connected, last seen kept", not r["connected"] and r["lastSeenAt"], r)
ok("the PC revokes", call("DELETE", f"/api/devices/{c}")[0] == 204)

for view in (True, False):
    st, inv = call("POST", f"/api/sessions/{sid}/share", body={"readOnly": view, "hours": 1})
    ok("share", st == 200, inv)
    g = call("POST", "/api/pair/claim", None, {"pin": inv["pin"], "deviceName": "dev-check guest"})[1]
    ok(f"guest (view={view}) GET 403", call("GET", "/api/devices", g["token"])[0] == 403)
    ok(f"guest (view={view}) DELETE 403", call("DELETE", f"/api/devices/{g['deviceId']}", g["token"])[0] == 403)
    ok("guest DELETE of another: 403", call("DELETE", f"/api/devices/{c}", g["token"])[0] == 403)
    ok("guest is marked", row(g["deviceId"])["guest"])
call("DELETE", f"/api/sessions/{sid}")
print("all ok")
