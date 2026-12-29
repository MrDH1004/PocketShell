"""Chat model switch check against a running host (PC verification, DESIGN §16, 0.2.210).

Usage: py -3 qa/chat_model_check.py <port> <home-dir> [claude|codex ...]
Claude: a new chat answers with Sonnet; switch to Opus, ask again: the conversation is kept and the CLI ran Opus
(read from Claude's own session transcript). Codex: default, then a listed model (from Codex's rollout file).
Also: a model off the list is refused (400). Test chats are deleted at the end.
"""
import glob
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
    rev, t0 = live["rev"], time.time()
    while live.get("running", False) and time.time() - t0 < wait_s:
        st, live = call("GET", f"/api/chats/{cid}/live?since={rev}")
        rev = live.get("rev", rev)
    return call("GET", f"/api/chats/{cid}")[1]


USER = os.path.expanduser("~")


def last_answer(chat):
    return [m for m in chat["messages"] if m["role"] == "assistant"][-1]


def claude_models_used(session_id):
    """The model of every assistant turn in Claude's transcript of this session."""
    out = []
    for path in glob.glob(os.path.join(USER, ".claude", "projects", "*", session_id + ".jsonl")):
        for line in open(path, encoding="utf-8"):
            try:
                d = json.loads(line)
            except json.JSONDecodeError:
                continue
            m = (d.get("message") or {}).get("model") if d.get("type") == "assistant" else None
            if m and (not out or out[-1] != m):
                out.append(m)
    return out


def codex_models_used(thread_id):
    out = []
    for path in glob.glob(os.path.join(USER, ".codex", "sessions", "**", f"*{thread_id}.jsonl"), recursive=True):
        for line in open(path, encoding="utf-8"):
            try:
                d = json.loads(line)
            except json.JSONDecodeError:
                continue
            m = (d.get("payload") or {}).get("model") if d.get("type") == "turn_context" else None
            if m and (not out or out[-1] != m):
                out.append(m)
    return out


def check(label, ok):
    print(f"  {'OK  ' if ok else 'FAIL'} {label}")
    return ok


all_ok = True
for engine in ENGINES:
    print(f"== {engine}")
    st, chat = call("POST", "/api/chats", {"engine": engine})
    assert st == 200, (st, chat)
    cid = chat["id"]
    try:
        ids = [m["id"] for m in chat["models"]]
        print("  models:", ids, "| current:", repr(chat["model"]))
        if engine == "claude":
            all_ok &= check("default is sonnet", chat["model"] == "sonnet")
            all_ok &= check("off-list model refused", call("PUT", f"/api/chats/{cid}", {"model": "claude-opus-5-6"})[0] == 400)
            first, second = "sonnet", "opus"
        else:
            all_ok &= check("default is '' (기본)", chat["model"] == "" and ids[0] == "")
            all_ok &= check("sonnet refused for codex", call("PUT", f"/api/chats/{cid}", {"model": "sonnet"})[0] == 400)
            first, second = "", ids[1] if len(ids) > 1 else ""
        chat = ask(cid, "Remember the secret word KIWI. Which model are you? One short line.")
        a = last_answer(chat)
        print("  q1:", repr(a["text"][:160]), "| message model:", a.get("model"))
        all_ok &= check(f"q1 stored model = {first or None}", a.get("model") == (first or None))
        st, chat = call("PUT", f"/api/chats/{cid}", {"model": second})
        all_ok &= check(f"switch to {second!r}", st == 200 and chat["model"] == second)
        chat = ask(cid, "What was the secret word? And which model are you now? One short line.")
        a = last_answer(chat)
        print("  q2:", repr(a["text"][:160]), "| message model:", a.get("model"))
        all_ok &= check(f"q2 stored model = {second}", a.get("model") == (second or None))
        all_ok &= check("context kept (KIWI)", "KIWI" in a["text"].upper())
        used = claude_models_used(chat["sessionId"]) if engine == "claude" else codex_models_used(chat["sessionId"])
        print("  CLI ran:", used)
        all_ok &= check("CLI switched model", len(used) >= 2 and used[-1] != used[0] and second in used[-1])
        st, again = call("GET", f"/api/chats/{cid}")
        all_ok &= check("model kept on reload", again["model"] == second)
    finally:
        st, r = call("DELETE", f"/api/chats/{cid}")
        print("  delete:", st, r)

print("ALL OK" if all_ok else "SOME FAILED")
sys.exit(0 if all_ok else 1)
