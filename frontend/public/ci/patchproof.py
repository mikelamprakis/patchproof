#!/usr/bin/env python3
"""Helper for the PatchProof integration test workflow. Needs only Python 3 and git.

  checkout               clone every service in PATCHPROOF_SERVICES at its exact commit into services/<name>
  record NAME FILE       note the SHA-256 of the file that is tested for a service
  wait URL...            wait until every URL answers with a 2xx status (WAIT_SECONDS, default 120)
  handshakes             make the requests in PATCHPROOF_HANDSHAKES; each service's address comes from <NAME>_URL

Everything is collected in patchproof-results.json. PatchProof decides whether the answers are right.
"""
import base64
import hashlib
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request

RESULTS = "patchproof-results.json"
MAX_BODY = 256 * 1024


def load():
    if os.path.exists(RESULTS):
        with open(RESULTS, encoding="utf-8") as f:
            return json.load(f)
    return {"services": {}, "handshakes": []}


def save(results):
    with open(RESULTS, "w", encoding="utf-8") as f:
        json.dump(results, f)


def checkout():
    server = os.environ.get("GITHUB_SERVER_URL", "https://github.com").rstrip("/")
    token = os.environ.get("PATCHPROOF_CHECKOUT_TOKEN", "")
    env = dict(os.environ, GIT_TERMINAL_PROMPT="0")
    if token and server.startswith("https://"):
        # Through the environment, so the token is neither stored in the clone nor visible in the process list.
        basic = base64.b64encode(("x-access-token:" + token).encode()).decode()
        env.update(GIT_CONFIG_COUNT="1", GIT_CONFIG_KEY_0="http." + server + "/.extraheader",
                   GIT_CONFIG_VALUE_0="AUTHORIZATION: basic " + basic)
    results = load()
    for s in json.loads(os.environ["PATCHPROOF_SERVICES"]):
        folder = os.path.join("services", s["name"])
        os.makedirs(folder)

        def git(*args):
            return subprocess.run(["git", "-C", folder, *args], env=env, check=True, stdout=subprocess.PIPE, text=True).stdout

        git("init", "-q")
        git("fetch", "-q", "--depth", "1", "%s/%s.git" % (server, s["repository"]), s["commit"])
        git("checkout", "-q", "FETCH_HEAD")
        commit = git("rev-parse", "HEAD").strip()
        results["services"].setdefault(s["name"], {})["commit"] = commit
        print("%s: %s at %s%s" % (s["name"], s["repository"], commit, " (upgraded)" if s.get("upgraded") else ""))
    save(results)


def record(name, path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    results = load()
    results["services"].setdefault(name, {}).update(artifact=os.path.basename(path), sha256=digest.hexdigest())
    save(results)
    print("%s: %s sha256 %s" % (name, path, digest.hexdigest()))


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def send(method, url, headers, body, timeout):
    request = urllib.request.Request(url, None if body is None else body.encode("utf-8"), headers, method=method)
    opener = urllib.request.build_opener(NoRedirect)
    try:
        with opener.open(request, timeout=timeout) as response:
            return response.status, response.read(MAX_BODY).decode("utf-8", "replace")
    except urllib.error.HTTPError as e:   # also an answer: the operator may expect a 404 or a redirect
        return e.code, e.read(MAX_BODY).decode("utf-8", "replace")


def wait(urls):
    deadline = time.time() + int(os.environ.get("WAIT_SECONDS", "120"))
    for url in urls:
        while True:
            try:
                status = send("GET", url, {}, None, 5)[0]
            except OSError as e:
                status = e
            if isinstance(status, int) and 200 <= status < 300:
                print(url, "is ready")
                break
            if time.time() > deadline:
                sys.exit("%s did not become ready: %s" % (url, status))
            time.sleep(1)


def handshakes():
    results = load()
    results["handshakes"] = []
    for h in json.loads(os.environ["PATCHPROOF_HANDSHAKES"]):
        variable = h["service"].upper().replace("-", "_") + "_URL"
        if not os.environ.get(variable):
            sys.exit("Set %s to the address of the service %s." % (variable, h["service"]))
        headers = dict(h.get("headers") or {})
        if h.get("body") is not None and not any(k.lower() == "content-type" for k in headers):
            headers["Content-Type"] = "application/json"
        answer = {"name": h["name"], "status": None, "body": "", "error": None}
        started = time.time()
        try:
            answer["status"], answer["body"] = send(h["method"], os.environ[variable].rstrip("/") + h["path"],
                                                    headers, h.get("body"), 30)
        except (OSError, ValueError) as e:
            answer["error"] = str(e)
        answer["durationMs"] = int((time.time() - started) * 1000)
        results["handshakes"].append(answer)
        # Not the body: workflow logs are easier to reach than the results file.
        print("%s: %s %s%s -> %s" % (h["name"], h["method"], h["service"], h["path"], answer["status"] or answer["error"]))
    save(results)


if __name__ == "__main__":
    command, args = (sys.argv[1] if len(sys.argv) > 1 else ""), sys.argv[2:]
    if command == "checkout" and not args:
        checkout()
    elif command == "record" and len(args) == 2:
        record(*args)
    elif command == "wait" and args:
        wait(args)
    elif command == "handshakes" and not args:
        handshakes()
    else:
        sys.exit(__doc__)
