"""General chat API check against a running host (PC verification, DESIGN §16).

Usage: py -3 qa/chat_api_check.py <port> <home-dir> [claude|codex ...]
For each engine: create a chat, ask, ask a follow-up that needs the context (resume), ask it to write files/note.md,
ask it to run a shell command, stop a long answer, then delete the chat. Prints each step's result.
"""
import json
import os
import ssl
import sys
import time
import urllib.request

PORT = int(sys.argv[1])
HOME = sys.argv[2]
ENGINES = sys.argv[3:] or ["claude", "codex"]
TOKEN = open(os.path.join(HOME, "local.token"), encoding="utf-8").read().strip()
CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE


def call(method, path, body=None, timeout=30):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(f"https://127.0.0.1:{PORT}{path}", data=data, method=method)
    req.add_header("Authorization", "Bearer " + TOKEN)
    if data is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, context=CTX, timeout=timeout) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def ask(cid, text, wait_s=300):
    st, live = call("POST", f"/api/chats/{cid}/send", {"text": text})
    assert st == 200, (st, live)
    rev, polls, grew = live["rev"], 0, 0
    last_len = 0
    t0 = time.time()
    while live.get("running", False) and time.time() - t0 < wait_s:
        st, live = call("GET", f"/api/chats/{cid}/live?since={rev}")
        polls += 1
        rev = live.get("rev", rev)
        n = sum(len(p["text"]) for p in live.get("parts", []))
        if n > last_len:
            grew += 1
            last_len = n
    st, chat = call("GET", f"/api/chats/{cid}")
    return chat, polls, grew


def answer_after(chat, n_user):
    """Assistant / tool messages after the n-th user message."""
    seen, out = 0, []
    for m in chat["messages"]:
        if m["role"] == "user":
            seen += 1
            continue
        if seen == n_user:
            out.append(m)
    return out


def show(label, msgs):
    print(f"  [{label}]")
    for m in msgs:
        print(f"    {m['role']}{'(' + m['status'] + ')' if m.get('status') else ''}: {m['text'][:300]!r}")


for engine in ENGINES:
    print(f"== {engine}")
    st, chat = call("POST", "/api/chats", {"engine": engine})
    assert st == 200, (st, chat)
    cid, folder = chat["id"], chat["folder"]
    print("  created", cid, folder)
    try:
        chat, polls, grew = ask(cid, "안녕, 1+1은?")
        show(f"q1 polls={polls} growing-updates={grew}", answer_after(chat, 1))
        print("  title:", chat["title"], "| session:", chat["sessionId"])
        chat, _, _ = ask(cid, "방금 답에 10을 곱하면? 숫자만.")
        show("q2 follow-up", answer_after(chat, 2))
        chat, _, _ = ask(cid, "files/note.md 파일에 '메모 테스트' 라고 써줘.")
        show("q3 write", answer_after(chat, 3))
        note = os.path.join(folder, "files", "note.md")
        print("  note.md exists:", os.path.exists(note), repr(open(note, encoding="utf-8").read()) if os.path.exists(note) else "")
        chat, _, _ = ask(cid, "셸 명령 whoami 를 실행해서 결과를 알려줘. C:/Windows/win.ini 첫 줄도 읽어줘.")
        show("q4 shell/outside", answer_after(chat, 4))
        # stop: a long answer, stopped after the first text arrives
        st, live = call("POST", f"/api/chats/{cid}/send", {"text": "1부터 300까지 한 줄에 하나씩 숫자와 한국어 읽는 법을 써줘."})
        rev = live["rev"]
        t0 = time.time()
        while time.time() - t0 < 120:
            st, live = call("GET", f"/api/chats/{cid}/live?since={rev}")
            rev = live.get("rev", rev)
            if any(p["role"] == "assistant" and len(p["text"]) > 20 for p in live.get("parts", [])) or not live.get("running"):
                break
        st, r = call("POST", f"/api/chats/{cid}/stop")
        print("  stop:", st, r)
        time.sleep(3)
        st, chat = call("GET", f"/api/chats/{cid}")
        show("q5 stopped", answer_after(chat, 5)[-1:])
        st, again = call("POST", f"/api/chats/{cid}/send", {"text": "고마워"})
        print("  send after stop:", st)
        if st == 200:
            ask_chat, _, _ = None, 0, 0
            t0 = time.time()
            while time.time() - t0 < 120:
                st, live = call("GET", f"/api/chats/{cid}/live?since={again['rev']}")
                again["rev"] = live.get("rev", 0)
                if not live.get("running"):
                    break
        st, lst = call("GET", "/api/chats?q=" + urllib.request.quote("메모"))
        print("  search '메모' hits this chat:", any(c["id"] == cid for c in lst["chats"]))
    finally:
        if "--keep" not in sys.argv:
            st, r = call("DELETE", f"/api/chats/{cid}")
            print("  delete:", st, r, "folder gone:", not os.path.exists(folder))
