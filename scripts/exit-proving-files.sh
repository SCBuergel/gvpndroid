#!/bin/sh
# The proving files an exit needs to collect its payments (exit mode), from the official hoprd image that gnosis_vpn-exit_os
# pins, into app/src/main/assets/gnosis-exit/proving/ (100 MB, gitignored). No docker needed.
# The VPN client's own files (scripts/gnosis-assets.sh) only cover deposits.
set -eu
cd "$(dirname "$0")/.."
OUT=${1:-app/src/main/assets/gnosis-exit/proving}
mkdir -p "$OUT"
python3 -I - "$OUT" <<'PY'
import hashlib, io, json, os, sys, tarfile, urllib.request
HOST, NAME = "europe-west3-docker.pkg.dev", "hoprassociation/docker-images/hoprd"
DIGEST = "sha256:0af2e2f2b4e68d587ef5c93587e316ff3ee852ed9e7d25b54f1874843bbb6749"   # 5.0.8
FILES = {
    "verifyPixMultiOwnerWithdrawalBound_10_30-final.zkey": "497cbdf95eb6a9b28aee527b710ef34b1edbaa7ad63631fbcdb492218db75b16",
    "pix-withdrawal-bound-10-30.signet.zst": "cffbcdfb8131032b77691798d21f4e67f4d5290109cb76f2ae199d4de2077a02",
}
out = sys.argv[1]
sha = lambda b: hashlib.sha256(b).hexdigest()
def have(n):
    p = os.path.join(out, n)
    return os.path.isfile(p) and sha(open(p, "rb").read()) == FILES[n]
if all(map(have, FILES)):
    sys.exit(print("proving files: up to date"))
ACCEPT = {"Accept": "application/vnd.oci.image.manifest.v1+json,application/vnd.docker.distribution.manifest.v2+json,"
                    "application/vnd.oci.image.index.v1+json,application/vnd.docker.distribution.manifest.list.v2+json"}
def get(kind, digest):
    for left in (2, 1, 0):
        try:
            b = urllib.request.urlopen(urllib.request.Request(f"https://{HOST}/v2/{NAME}/{kind}/{digest}", headers=ACCEPT), timeout=120).read()
            break
        except OSError:
            if not left: raise
    if "sha256:" + sha(b) != digest: raise SystemExit(f"checksum mismatch for {digest}")
    return b
m = json.loads(get("manifests", DIGEST))
if "manifests" in m:
    m = json.loads(get("manifests", next(x["digest"] for x in m["manifests"] if x["platform"]["architecture"] == "amd64")))
missing = {n for n in FILES if not have(n)}
for layer in sorted(m["layers"], key=lambda l: -l["size"]):
    if not missing: break
    with tarfile.open(fileobj=io.BytesIO(get("blobs", layer["digest"]))) as t:
        for e in t:
            n = next((n for n in missing if e.isfile() and os.path.basename(e.name).endswith(n)), None)
            if n:
                b = t.extractfile(e).read()
                if sha(b) != FILES[n]: raise SystemExit(f"checksum mismatch for {n}")
                open(os.path.join(out, n), "wb").write(b); missing.discard(n); print(n, len(b))
if missing: raise SystemExit(f"not in the image: {missing}")
PY
