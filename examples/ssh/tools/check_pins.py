#!/usr/bin/env python3
"""Checks every model file Vox downloads against what its host serves now (sizes and SHA-256, metadata only).

The app pins each file it fetches (VoiceModel.Part: name, URL, size, SHA-256; LiveModel's archive) and refuses one
that does not match. A host that replaces a file (a GitHub release asset re-uploaded) breaks that download for every
new install, silently, until someone notices. This finds it first: run it in CI on a schedule, or by hand.

  python3 -I tools/check_pins.py [--app app/src/main/kotlin/scouterkit/ssh] [--json]

Hugging Face URLs with a commit (resolve/<40 hex>/...) are checked through the API's paths-info (an LFS file's
SHA-256; a small plain file is fetched and hashed, at most 4 MB). GitHub release assets through the releases API
(size and digest; GITHUB_TOKEN or GH_TOKEN raises the rate limit). Exit status 1 when any pin does not match.
"""
import argparse
import hashlib
import json
import os
import re
import sys
import urllib.parse
import urllib.request

UA = {"User-Agent": "vox-check-pins"}


def strings_of(expr):
    """The concatenation of the string literals in a Kotlin expression ("a" + "b")."""
    return "".join(re.findall(r'"((?:[^"\\]|\\.)*)"', expr))


def consts(text, before=None):
    """const val NAME = "..." (+ "..." on the next lines) and const val NAME = 123L in a file; with `before`, each
    name's last definition before that position (one file can hold several objects with an HF of their own)."""
    out = {}
    for m in re.finditer(r'const val (\w+)\s*=\s*((?:"(?:[^"\\]|\\.)*"\s*(?:\+\s*)?)+|\d+L?)', text):
        if before is not None and m.start() > before:
            break
        v = m.group(2).strip()
        out[m.group(1)] = int(v.rstrip("L")) if v[0].isdigit() else strings_of(v)
    return out


def resolve(s, c):
    """$NAME and ${NAME} in a Kotlin string, from the file's constants (repeated: constants made of constants)."""
    for _ in range(4):
        s = re.sub(r'\$\{(\w+)\}|\$(\w+)', lambda m: str(c.get(m.group(1) or m.group(2), m.group(0))), s)
    return s


def pins(app):
    found = []
    for name in sorted(os.listdir(app)):
        if not name.endswith(".kt"):
            continue
        text = open(os.path.join(app, name), encoding="utf-8").read()
        c = consts(text)
        line = lambda pos: text.count("\n", 0, pos) + 1
        # Part("name", "url" or hf(REPO, REV, "file"), size, "sha")
        part = re.compile(r'Part\(\s*"([^"]+)"\s*,\s*(hf\(\s*(\w+)\s*,\s*(\w+)\s*,\s*"([^"]+)"\s*\)|"[^"]*")\s*,\s*(\d+)L?\s*,\s*"([0-9a-f]{64})"')
        for m in part.finditer(text):
            c = consts(text, m.start())
            if m.group(3):
                url = "https://huggingface.co/%s/resolve/%s/%s" % (c.get(m.group(3), m.group(3)), c.get(m.group(4), m.group(4)), m.group(5))
            else:
                url = resolve(strings_of(m.group(2)), c)
            found.append(dict(where="%s:%d" % (name, line(m.start())), name=m.group(1), url=url, size=int(m.group(6)), sha=m.group(7)))
        # A file's own helper: part(NAME or "name", size, "sha") = Part(name, "$HF/$name", ...) (Kokoro's)
        helper = re.search(r'fun part\(name: String, size: Long, sha: String\) = VoiceModel\.Part\(name, "([^"]+)"', text)
        if helper:
            for m in re.finditer(r'\bpart\(\s*("([^"]+)"|(\w+))\s*,\s*(\d+)L?\s*,\s*"([0-9a-f]{64})"', text):
                c = consts(text, m.start())
                n = m.group(2) or str(c.get(m.group(3), m.group(3)))
                url = resolve(helper.group(1).replace("$name", n), c)
                found.append(dict(where="%s:%d" % (name, line(m.start())), name=n, url=url, size=int(m.group(4)), sha=m.group(5)))
        # An archive pinned by constants: URL_, SIZE, SHA256 (LiveModel's)
        c = consts(text)
        if "URL_" in c and "SIZE" in c and "SHA256" in c:
            found.append(dict(where="%s:%d" % (name, line(text.index("URL_"))), name=c.get("NAME", "archive"),
                              url=resolve(c["URL_"], c), size=int(c["SIZE"]), sha=c["SHA256"]))
    return found


def get(url, data=None, headers=None):
    req = urllib.request.Request(url, data=data, headers={**UA, **(headers or {})})
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.read()


def hf_check(group, out):
    # https://huggingface.co/<repo>/resolve/<rev>/<path> (models; datasets/ for datasets)
    for (kind, repo, rev), items in group.items():
        paths = [i["path"] for i in items]
        body = urllib.parse.urlencode([("paths", p) for p in paths] + [("expand", "false")]).encode()
        api = "https://huggingface.co/api/%s/%s/paths-info/%s" % (kind, repo, rev)
        try:
            info = {f["path"]: f for f in json.loads(get(api, body))}
        except Exception as e:
            for i in items:
                out.append((i, "ERROR", "paths-info: %s" % e))
            continue
        for i in items:
            f = info.get(i["path"])
            if f is None:
                out.append((i, "MISSING", "not in %s@%s" % (repo, rev[:8])))
                continue
            size = f.get("size")
            lfs = f.get("lfs") or {}
            sha = lfs.get("oid")
            if sha is None and size is not None and size <= 4 << 20:
                sha = hashlib.sha256(get(i["url"])).hexdigest()
            ok = size == i["size"] and (sha is None or sha == i["sha"])
            out.append((i, "OK" if ok else "MISMATCH", "served %s bytes, sha %s" % (size, (sha or "?")[:16])))


def gh_check(group, out):
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    auth = {"Authorization": "Bearer " + token} if token else {}
    for (owner, repo, tag), items in group.items():
        try:
            rel = json.loads(get("https://api.github.com/repos/%s/%s/releases/tags/%s" % (owner, repo, urllib.parse.quote(tag)),
                                 headers={**auth, "Accept": "application/vnd.github+json"}))
            assets = {a["name"]: a for a in rel.get("assets", [])}
        except Exception as e:
            for i in items:
                out.append((i, "ERROR", "releases API: %s" % e))
            continue
        for i in items:
            a = assets.get(i["asset"])
            if a is None:
                out.append((i, "MISSING", "no asset %s in %s" % (i["asset"], tag)))
                continue
            digest = (a.get("digest") or "").removeprefix("sha256:") or None
            ok = a["size"] == i["size"] and (digest is None or digest == i["sha"])
            out.append((i, "OK" if ok else "MISMATCH", "served %d bytes, sha %s (updated %s)" % (a["size"], (digest or "?")[:16], a.get("updated_at", "?")[:10])))


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    here = os.path.dirname(os.path.abspath(__file__))
    ap.add_argument("--app", default=os.path.join(here, "..", "app", "src", "main", "kotlin", "scouterkit", "ssh"))
    ap.add_argument("--json", action="store_true")
    a = ap.parse_args()
    found = pins(a.app)
    hf, gh, other = {}, {}, []
    for p in found:
        u = urllib.parse.urlparse(p["url"])
        m = re.match(r"^/(datasets/)?([^/]+/[^/]+)/resolve/([0-9a-f]{40})/(.+)$", u.path)
        g = re.match(r"^/([^/]+)/([^/]+)/releases/download/([^/]+)/(.+)$", u.path)
        if u.netloc == "huggingface.co" and m:
            p["path"] = urllib.parse.unquote(m.group(4))
            hf.setdefault(("datasets" if m.group(1) else "models", m.group(2), m.group(3)), []).append(p)
        elif u.netloc == "github.com" and g:
            p["asset"] = urllib.parse.unquote(g.group(4))
            gh.setdefault((g.group(1), g.group(2), urllib.parse.unquote(g.group(3))), []).append(p)
        else:
            other.append(p)
    out = []
    hf_check(hf, out)
    gh_check(gh, out)
    for p in other:
        out.append((p, "UNPINNED", "not a commit-pinned Hugging Face file or a GitHub release asset"))
    bad = [o for o in out if o[1] != "OK"]
    if a.json:
        print(json.dumps([dict(where=i["where"], name=i["name"], url=i["url"], state=s, note=n) for i, s, n in out], indent=1))
    else:
        for i, s, n in sorted(out, key=lambda o: (o[1] == "OK", o[0]["where"])):
            print("%-9s %-24s %-40s %s" % (s, i["where"], i["name"][:40], n))
        print("%d pins, %d not OK" % (len(out), len(bad)))
    sys.exit(1 if any(s in ("MISMATCH", "MISSING") for _, s, _ in out) else 0)


if __name__ == "__main__":
    main()
