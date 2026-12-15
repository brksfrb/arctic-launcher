"""Fetch what run.py needs from Mojang: the vanilla 1.7.10 client (jar, libraries, natives, assets without
sounds) and the 1.7.10 and 1.8.9 server jars.

    python3 setup1710.py <work dir>
"""
import json, os, sys, urllib.request, zipfile, hashlib, concurrent.futures
W = sys.argv[1]
V = os.path.join(W, "mc1710")
MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
os.makedirs(V, exist_ok=True)
manifest = json.loads(urllib.request.urlopen(MANIFEST, timeout=60).read())
def version(name):
    url = [v["url"] for v in manifest["versions"] if v["id"] == name][0]
    return json.loads(urllib.request.urlopen(url, timeout=60).read())
j = version("1.7.10")
def get(url, dst, sha=None):
    if os.path.isfile(dst) and (sha is None or hashlib.sha1(open(dst,'rb').read()).hexdigest() == sha):
        return
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    req = urllib.request.Request(url, headers={"User-Agent": "mc-fetch"})
    data = urllib.request.urlopen(req, timeout=60).read()
    if sha and hashlib.sha1(data).hexdigest() != sha:
        raise SystemExit("sha mismatch " + url)
    open(dst, "wb").write(data)
def allowed(lib):
    rules = lib.get("rules")
    if not rules: return True
    ok = False
    for r in rules:
        osn = r.get("os", {}).get("name")
        if osn is None or osn == "linux":
            ok = r["action"] == "allow"
    return ok
cp = []
nat = os.path.join(V, "natives"); os.makedirs(nat, exist_ok=True)
for lib in j["libraries"]:
    if not allowed(lib): continue
    d = lib.get("downloads", {})
    a = d.get("artifact")
    if a:
        dst = os.path.join(V, "libraries", a["path"]); get(a["url"], dst, a["sha1"]); cp.append(dst)
    key = lib.get("natives", {}).get("linux")
    if key:
        c = d["classifiers"][key.replace("${arch}", "64")]
        dst = os.path.join(V, "libraries", c["path"]); get(c["url"], dst, c["sha1"])
        with zipfile.ZipFile(dst) as z:
            for n in z.namelist():
                if n.endswith(".so"): open(os.path.join(nat, os.path.basename(n)), "wb").write(z.read(n))
get(j["downloads"]["client"]["url"], os.path.join(V, "client.jar"), j["downloads"]["client"]["sha1"])
cp.append(os.path.join(V, "client.jar"))
open(os.path.join(V, "classpath.txt"), "w").write(":".join(cp))
ai = j["assetIndex"]
idx = os.path.join(V, "assets", "indexes", ai["id"] + ".json"); get(ai["url"], idx, ai["sha1"])
objs = json.load(open(idx))["objects"]
todo = [(n, o["hash"]) for n, o in objs.items() if not n.endswith(".ogg")]
def one(t):
    n, h = t
    get("https://resources.download.minecraft.net/%s/%s" % (h[:2], h), os.path.join(V, "assets", "objects", h[:2], h), h)
with concurrent.futures.ThreadPoolExecutor(8) as p: list(p.map(one, todo))
print("assets", len(todo), "of", len(objs), "libs", len(cp))
get(j["downloads"]["server"]["url"], os.path.join(W, "srv", "1.7.10", "server.jar"), j["downloads"]["server"]["sha1"])
j8 = version("1.8.9")
get(j8["downloads"]["server"]["url"], os.path.join(W, "srv", "1.8.9", "server.jar"), j8["downloads"]["server"]["sha1"])
print("ok")
