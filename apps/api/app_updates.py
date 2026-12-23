import base64
import hashlib
import hmac
import os
import re
import time
from datetime import UTC, datetime
from pathlib import Path
from typing import Annotated

from fastapi import APIRouter, Header, HTTPException, Request, Response
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field, ValidationError

MIN_SECRET_LEN = 32
MAX_CLOCK_SKEW_SECONDS = 300
MAX_APK_BYTES = 64 * 1024 * 1024
APK_MAGIC = b"PK\x03\x04"
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
VERSION_NAME_RE = re.compile(r"^[A-Za-z0-9._+-]{1,64}$")

UPDATE_CHECK_PATH = "/api/v1/app/update"
UPDATE_APK_PATH = "/api/v1/app/update/apk"
UPDATE_PUBLISH_PATH = "/api/v1/app/update/publish"

MANIFEST_FILENAME = "manifest.json"
APK_FILENAME = "latest.apk"


class AppUpdateManifest(BaseModel):
    version_code: int = Field(ge=1)
    version_name: str = Field(min_length=1, max_length=64)
    sha256: str = Field(pattern=SHA256_RE.pattern)
    size_bytes: int = Field(ge=1, le=MAX_APK_BYTES)
    published_at: datetime
    release_notes: str = ""


def compute_get_signature(secret: str, path: str, ts_str: str) -> str:
    canonical = f"GET\n{path}\n{ts_str}\n".encode("utf-8")
    return hmac.new(secret.encode("utf-8"), canonical, hashlib.sha256).hexdigest()


def compute_publish_signature(
    secret: str,
    ts_str: str,
    version_code_str: str,
    version_name: str,
    sha256_lower: str,
    notes_b64: str,
) -> str:
    canonical = (
        f"POST\n{UPDATE_PUBLISH_PATH}\n{ts_str}\n{version_code_str}\n{version_name}\n{sha256_lower}\n{notes_b64}"
    ).encode("utf-8")
    return hmac.new(secret.encode("utf-8"), canonical, hashlib.sha256).hexdigest()


def _parse_and_check_timestamp(ts_header: str | None, now_epoch: int) -> str | None:
    if ts_header is None:
        return None
    ts_str = ts_header.strip()
    if not ts_str.isdigit():
        return None
    ts_val = int(ts_str)
    if abs(now_epoch - ts_val) > MAX_CLOCK_SKEW_SECONDS:
        return None
    return ts_str


def _verify_get_hmac(
    path: str,
    ts_header: str | None,
    sig_header: str | None,
    secret: str,
    now_epoch: int,
) -> None:
    # Return 404 on every failure so unauthenticated probes on :8081 cannot fingerprint the route.
    if len(secret) < MIN_SECRET_LEN:
        raise HTTPException(status_code=404, detail="Not found")
    ts_str = _parse_and_check_timestamp(ts_header, now_epoch)
    if ts_str is None or not sig_header:
        raise HTTPException(status_code=404, detail="Not found")
    sig_clean = sig_header.strip().lower()
    if not SHA256_RE.match(sig_clean):
        raise HTTPException(status_code=404, detail="Not found")
    expected = compute_get_signature(secret, path, ts_str)
    if not hmac.compare_digest(expected, sig_clean):
        raise HTTPException(status_code=404, detail="Not found")


def _load_manifest(update_dir: Path) -> AppUpdateManifest | None:
    manifest_path = update_dir / MANIFEST_FILENAME
    apk_path = update_dir / APK_FILENAME
    if not manifest_path.is_file() or not apk_path.is_file():
        return None
    try:
        return AppUpdateManifest.model_validate_json(manifest_path.read_text(encoding="utf-8"))
    except (OSError, ValidationError):
        return None


def _decode_release_notes(notes_b64: str) -> str:
    if not notes_b64:
        return ""
    if len(notes_b64) > 8192:
        raise HTTPException(status_code=422, detail="Release notes too long")
    padded = notes_b64 + ("=" * ((4 - len(notes_b64) % 4) % 4))
    try:
        raw = base64.urlsafe_b64decode(padded.encode("ascii"))
        text = raw.decode("utf-8").strip()
    except Exception as error:
        raise HTTPException(status_code=422, detail="Invalid release notes encoding") from error
    return text[:2000]


def app_updates_router(
    *,
    secret: str | None = None,
    update_dir: str | Path | None = None,
    clock=None,
) -> APIRouter:
    router = APIRouter()
    resolved_dir = Path(update_dir or os.getenv("THERMIQ_UPDATE_DIR", "/data/app_updates"))

    def get_secret() -> str:
        if secret is not None:
            return secret
        return os.getenv("THERMIQ_UPDATE_SECRET", "")

    def get_now_epoch() -> int:
        if clock is not None:
            return int(clock())
        return int(time.time())

    @router.get(UPDATE_CHECK_PATH)
    async def check_update(
        x_thermiq_update_ts: Annotated[str | None, Header()] = None,
        x_thermiq_update_sig: Annotated[str | None, Header()] = None,
    ):
        _verify_get_hmac(
            UPDATE_CHECK_PATH,
            x_thermiq_update_ts,
            x_thermiq_update_sig,
            get_secret(),
            get_now_epoch(),
        )
        manifest = _load_manifest(resolved_dir)
        if manifest is None:
            return Response(status_code=204, headers={"Cache-Control": "no-store"})
        return Response(
            content=manifest.model_dump_json(),
            media_type="application/json",
            headers={"Cache-Control": "no-store"},
        )

    @router.get(UPDATE_APK_PATH)
    async def download_update_apk(
        x_thermiq_update_ts: Annotated[str | None, Header()] = None,
        x_thermiq_update_sig: Annotated[str | None, Header()] = None,
    ):
        _verify_get_hmac(
            UPDATE_APK_PATH,
            x_thermiq_update_ts,
            x_thermiq_update_sig,
            get_secret(),
            get_now_epoch(),
        )
        manifest = _load_manifest(resolved_dir)
        apk_path = resolved_dir / APK_FILENAME
        if manifest is None or not apk_path.is_file():
            raise HTTPException(status_code=404, detail="No update published")
        safe_version = re.sub(r"[^A-Za-z0-9._-]", "_", manifest.version_name)
        return FileResponse(
            path=apk_path,
            media_type="application/vnd.android.package-archive",
            filename=f"thermiq-{safe_version}.apk",
            headers={
                "Cache-Control": "no-store",
                "X-ThermIQ-Sha256": manifest.sha256,
            },
        )

    @router.post(UPDATE_PUBLISH_PATH)
    async def publish_update_apk(
        request: Request,
        x_thermiq_update_ts: Annotated[str | None, Header()] = None,
        x_thermiq_update_sig: Annotated[str | None, Header()] = None,
        x_thermiq_version_code: Annotated[str | None, Header()] = None,
        x_thermiq_version_name: Annotated[str | None, Header()] = None,
        x_thermiq_sha256: Annotated[str | None, Header()] = None,
        x_thermiq_release_notes: Annotated[str | None, Header()] = None,
    ) -> AppUpdateManifest:
        active_secret = get_secret()
        if len(active_secret) < MIN_SECRET_LEN:
            raise HTTPException(status_code=503, detail="App update server not configured")

        ts_str = _parse_and_check_timestamp(x_thermiq_update_ts, get_now_epoch())
        if ts_str is None or not x_thermiq_update_sig:
            raise HTTPException(status_code=401, detail="Invalid update signature")

        version_code_str = (x_thermiq_version_code or "").strip()
        version_name = (x_thermiq_version_name or "").strip()
        sha256_lower = (x_thermiq_sha256 or "").strip().lower()
        notes_b64 = (x_thermiq_release_notes or "").strip()
        sig_clean = x_thermiq_update_sig.strip().lower()

        if not version_code_str.isdigit() or int(version_code_str) < 1:
            raise HTTPException(status_code=422, detail="Invalid version code")
        if not VERSION_NAME_RE.match(version_name):
            raise HTTPException(status_code=422, detail="Invalid version name")
        if not SHA256_RE.match(sha256_lower):
            raise HTTPException(status_code=422, detail="Invalid SHA-256 header")
        if not SHA256_RE.match(sig_clean):
            raise HTTPException(status_code=401, detail="Invalid update signature")

        expected_sig = compute_publish_signature(
            active_secret,
            ts_str,
            version_code_str,
            version_name,
            sha256_lower,
            notes_b64,
        )
        if not hmac.compare_digest(expected_sig, sig_clean):
            raise HTTPException(status_code=401, detail="Invalid update signature")

        release_notes = _decode_release_notes(notes_b64)
        version_code = int(version_code_str)

        existing = _load_manifest(resolved_dir)
        if existing is not None and version_code < existing.version_code:
            raise HTTPException(
                status_code=409,
                detail="Version code must be greater than or equal to current published version",
            )

        resolved_dir.mkdir(parents=True, exist_ok=True)
        tmp_apk = resolved_dir / f"{APK_FILENAME}.tmp.{os.getpid()}.{time.time_ns()}"
        tmp_manifest = resolved_dir / f"{MANIFEST_FILENAME}.tmp.{os.getpid()}.{time.time_ns()}"
        hasher = hashlib.sha256()
        total_bytes = 0
        magic = bytearray()
        try:
            with tmp_apk.open("wb") as out:
                async for chunk in request.stream():
                    if not chunk:
                        continue
                    total_bytes += len(chunk)
                    if total_bytes > MAX_APK_BYTES:
                        raise HTTPException(status_code=413, detail="APK exceeds 64 MB limit")
                    if len(magic) < 4:
                        magic.extend(chunk[: 4 - len(magic)])
                    hasher.update(chunk)
                    out.write(chunk)
            if total_bytes < 4 or bytes(magic) != APK_MAGIC:
                raise HTTPException(status_code=422, detail="Uploaded file is not a valid APK archive")
            actual_sha256 = hasher.hexdigest()
            if not hmac.compare_digest(actual_sha256, sha256_lower):
                raise HTTPException(status_code=422, detail="SHA-256 checksum mismatch")

            manifest = AppUpdateManifest(
                version_code=version_code,
                version_name=version_name,
                sha256=actual_sha256,
                size_bytes=total_bytes,
                published_at=datetime.now(UTC),
                release_notes=release_notes,
            )
            tmp_manifest.write_text(manifest.model_dump_json(), encoding="utf-8")
            os.replace(tmp_apk, resolved_dir / APK_FILENAME)
            os.replace(tmp_manifest, resolved_dir / MANIFEST_FILENAME)
            return manifest
        except Exception:
            for leftover in (tmp_apk, tmp_manifest):
                try:
                    if leftover.exists():
                        leftover.unlink()
                except OSError:
                    pass
            raise

    return router
