#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_DIR="$ROOT_DIR/apps/android"
LOCAL_PROPS="$ANDROID_DIR/local.properties"
GRADLE_FILE="$ANDROID_DIR/app/build.gradle.kts"
DEFAULT_APK="$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"

NOTES=""
SERVER_URL=""
APK_PATH=""
SKIP_BUILD=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --notes)
      NOTES="$2"
      shift 2
      ;;
    --server)
      SERVER_URL="$2"
      shift 2
      ;;
    --apk)
      APK_PATH="$2"
      shift 2
      ;;
    --skip-build)
      SKIP_BUILD=1
      shift
      ;;
    -h|--help)
      echo "Usage: $0 [--notes \"Release notes\"] [--server http://<host>:8080] [--apk path] [--skip-build]"
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

if [[ ! -f "$LOCAL_PROPS" ]]; then
  echo "Missing $LOCAL_PROPS. Configure thermiq.updateSecret and release keystore first." >&2
  exit 1
fi

if [[ "$SKIP_BUILD" -eq 0 ]]; then
  echo "Running Android unit tests and building signed release APK..."
  (cd "$ANDROID_DIR" && ./gradlew testDebugUnitTest assembleRelease)
fi

if [[ -z "$APK_PATH" ]]; then
  APK_PATH="$DEFAULT_APK"
fi

if [[ ! -f "$APK_PATH" ]]; then
  echo "APK not found at $APK_PATH" >&2
  exit 1
fi

python3 - "$LOCAL_PROPS" "$GRADLE_FILE" "$APK_PATH" "$SERVER_URL" "$NOTES" <<'PY'
import base64
import hashlib
import hmac
import re
import subprocess
import sys
import time
from pathlib import Path

props_path = Path(sys.argv[1])
gradle_path = Path(sys.argv[2])
apk_path = Path(sys.argv[3])
server_override = sys.argv[4].strip()
notes = sys.argv[5].strip()

props = {}
for line in props_path.read_text(encoding="utf-8").splitlines():
    if "=" in line and not line.strip().startswith("#"):
        k, v = line.split("=", 1)
        props[k.strip()] = v.strip()

secret = props.get("thermiq.updateSecret", "")
if len(secret) < 32:
    raise SystemExit("thermiq.updateSecret missing or < 32 chars in apps/android/local.properties")

if server_override:
    base_url = server_override.rstrip("/")
else:
    hosts = [h.strip() for h in re.split(r"[,;\n]+", props.get("thermiq.internalHosts", "")) if h.strip()]
    if not hosts:
        raise SystemExit("No internal host found in local.properties; pass --server http://<host>:8080")
    first = hosts[0]
    if "://" not in first:
        first = f"http://{first}"
    if not re.search(r":\d+(/|$)", first.split("://", 1)[1]):
        first = f"{first.rstrip('/')}:8080"
    base_url = first.rstrip("/")

gradle_text = gradle_path.read_text(encoding="utf-8")
m_code = re.search(r"\bversionCode\s*=\s*(\d+)", gradle_text)
m_name = re.search(r'\bversionName\s*=\s*"([^"]+)"', gradle_text)
if not m_code or not m_name:
    raise SystemExit("Could not parse versionCode / versionName from app/build.gradle.kts")
version_code = m_code.group(1)
version_name = m_name.group(1)

h = hashlib.sha256()
size_bytes = 0
with apk_path.open("rb") as f:
    for chunk in iter(lambda: f.read(1024 * 1024), b""):
        size_bytes += len(chunk)
        h.update(chunk)
sha256_hex = h.hexdigest()

ts = str(int(time.time()))
notes_b64 = base64.urlsafe_b64encode(notes.encode("utf-8")).decode("ascii").rstrip("=") if notes else ""
canonical = f"POST\n/api/v1/app/update/publish\n{ts}\n{version_code}\n{version_name}\n{sha256_hex}\n{notes_b64}"
sig = hmac.new(secret.encode("utf-8"), canonical.encode("utf-8"), hashlib.sha256).hexdigest()

url = f"{base_url}/api/v1/app/update/publish"
cmd = [
    "curl", "--fail-with-body", "-sS", "-X", "POST",
    "-H", "Content-Type: application/vnd.android.package-archive",
    "-H", f"X-ThermIQ-Update-Ts: {ts}",
    "-H", f"X-ThermIQ-Update-Sig: {sig}",
    "-H", f"X-ThermIQ-Version-Code: {version_code}",
    "-H", f"X-ThermIQ-Version-Name: {version_name}",
    "-H", f"X-ThermIQ-Sha256: {sha256_hex}",
]
if notes_b64:
    cmd += ["-H", f"X-ThermIQ-Release-Notes: {notes_b64}"]
cmd += ["--data-binary", f"@{apk_path}", url]

print(f"Publishing ThermIQ v{version_name} ({version_code}) — {size_bytes} bytes, sha256={sha256_hex[:12]}… -> {url}")
res = subprocess.run(cmd, text=True, capture_output=True)
if res.returncode != 0:
    print(res.stdout, file=sys.stderr)
    print(res.stderr, file=sys.stderr)
    raise SystemExit(res.returncode)
print(res.stdout)
PY
