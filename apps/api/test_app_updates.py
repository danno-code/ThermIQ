import base64
import hashlib
import tempfile
import unittest
from pathlib import Path

from fastapi import FastAPI
from fastapi.testclient import TestClient

from app_updates import (
    UPDATE_APK_PATH,
    UPDATE_CHECK_PATH,
    UPDATE_PUBLISH_PATH,
    app_updates_router,
    compute_get_signature,
    compute_publish_signature,
)

TEST_SECRET = "a" * 64
FAKE_APK = b"PK\x03\x04\x14\x00\x00\x00ThermIQFakeApkPayload"


def _make_app(secret: str, update_dir: Path, now_epoch: int) -> FastAPI:
    app = FastAPI()
    app.include_router(
        app_updates_router(secret=secret, update_dir=update_dir, clock=lambda: now_epoch)
    )
    return app


def _publish_headers(
    secret: str,
    ts: int,
    version_code: int,
    version_name: str,
    payload: bytes,
    notes: str = "",
) -> dict[str, str]:
    sha = hashlib.sha256(payload).hexdigest()
    notes_b64 = base64.urlsafe_b64encode(notes.encode("utf-8")).decode("ascii").rstrip("=") if notes else ""
    sig = compute_publish_signature(secret, str(ts), str(version_code), version_name, sha, notes_b64)
    headers = {
        "X-ThermIQ-Update-Ts": str(ts),
        "X-ThermIQ-Update-Sig": sig,
        "X-ThermIQ-Version-Code": str(version_code),
        "X-ThermIQ-Version-Name": version_name,
        "X-ThermIQ-Sha256": sha,
    }
    if notes_b64:
        headers["X-ThermIQ-Release-Notes"] = notes_b64
    return headers


class AppUpdatesTest(unittest.TestCase):
    def test_unset_secret_hides_get_and_blocks_publish(self):
        with tempfile.TemporaryDirectory() as tmp:
            client = TestClient(_make_app("", Path(tmp), 1_700_000_000))
            self.assertEqual(client.get(UPDATE_CHECK_PATH).status_code, 404)
            self.assertEqual(client.get(UPDATE_APK_PATH).status_code, 404)
            res = client.post(
                UPDATE_PUBLISH_PATH,
                content=FAKE_APK,
                headers=_publish_headers(TEST_SECRET, 1_700_000_000, 2, "0.2.0", FAKE_APK),
            )
            self.assertEqual(res.status_code, 503)

    def test_missing_wrong_and_expired_hmac_return_404_on_get(self):
        now = 1_700_000_000
        with tempfile.TemporaryDirectory() as tmp:
            client = TestClient(_make_app(TEST_SECRET, Path(tmp), now))

            # Missing headers
            self.assertEqual(client.get(UPDATE_CHECK_PATH).status_code, 404)
            self.assertEqual(client.get(UPDATE_APK_PATH).status_code, 404)

            # Wrong signature
            bad_headers = {
                "X-ThermIQ-Update-Ts": str(now),
                "X-ThermIQ-Update-Sig": "0" * 64,
            }
            self.assertEqual(client.get(UPDATE_CHECK_PATH, headers=bad_headers).status_code, 404)

            # Expired timestamp (>300s skew)
            old_ts = str(now - 301)
            old_headers = {
                "X-ThermIQ-Update-Ts": old_ts,
                "X-ThermIQ-Update-Sig": compute_get_signature(TEST_SECRET, UPDATE_CHECK_PATH, old_ts),
            }
            self.assertEqual(client.get(UPDATE_CHECK_PATH, headers=old_headers).status_code, 404)

            # Valid signature for check path must NOT validate APK path
            check_sig_headers = {
                "X-ThermIQ-Update-Ts": str(now),
                "X-ThermIQ-Update-Sig": compute_get_signature(TEST_SECRET, UPDATE_CHECK_PATH, str(now)),
            }
            self.assertEqual(client.get(UPDATE_APK_PATH, headers=check_sig_headers).status_code, 404)

    def test_full_publish_check_download_and_guards(self):
        now = 1_700_000_000
        with tempfile.TemporaryDirectory() as tmp:
            client = TestClient(_make_app(TEST_SECRET, Path(tmp), now))

            check_headers = {
                "X-ThermIQ-Update-Ts": str(now),
                "X-ThermIQ-Update-Sig": compute_get_signature(TEST_SECRET, UPDATE_CHECK_PATH, str(now)),
            }
            apk_headers = {
                "X-ThermIQ-Update-Ts": str(now),
                "X-ThermIQ-Update-Sig": compute_get_signature(TEST_SECRET, UPDATE_APK_PATH, str(now)),
            }

            # Before first publish: 204 for manifest, 404 for apk
            self.assertEqual(client.get(UPDATE_CHECK_PATH, headers=check_headers).status_code, 204)
            self.assertEqual(client.get(UPDATE_APK_PATH, headers=apk_headers).status_code, 404)

            # Wrong HMAC on publish -> 401
            bad_pub = _publish_headers("b" * 64, now, 2, "0.2.0", FAKE_APK)
            self.assertEqual(client.post(UPDATE_PUBLISH_PATH, content=FAKE_APK, headers=bad_pub).status_code, 401)

            # Non-ZIP magic bytes -> 422
            not_zip = b"NOTAZIP123456"
            self.assertEqual(
                client.post(
                    UPDATE_PUBLISH_PATH,
                    content=not_zip,
                    headers=_publish_headers(TEST_SECRET, now, 2, "0.2.0", not_zip),
                ).status_code,
                422,
            )

            # SHA-256 mismatch -> 422
            mismatch_headers = _publish_headers(TEST_SECRET, now, 2, "0.2.0", FAKE_APK)
            corrupted = FAKE_APK + b"X"
            self.assertEqual(
                client.post(UPDATE_PUBLISH_PATH, content=corrupted, headers=mismatch_headers).status_code,
                422,
            )

            # Valid publish v0.2.0 (2)
            pub_res = client.post(
                UPDATE_PUBLISH_PATH,
                content=FAKE_APK,
                headers=_publish_headers(TEST_SECRET, now, 2, "0.2.0", FAKE_APK, notes="Initial OTA release"),
            )
            self.assertEqual(pub_res.status_code, 200)
            body = pub_res.json()
            self.assertEqual(body["version_code"], 2)
            self.assertEqual(body["version_name"], "0.2.0")
            self.assertEqual(body["sha256"], hashlib.sha256(FAKE_APK).hexdigest())
            self.assertEqual(body["release_notes"], "Initial OTA release")

            # Check manifest succeeds
            chk = client.get(UPDATE_CHECK_PATH, headers=check_headers)
            self.assertEqual(chk.status_code, 200)
            self.assertEqual(chk.headers["cache-control"], "no-store")
            self.assertEqual(chk.json()["version_code"], 2)

            # Download APK succeeds with exact bytes
            dl = client.get(UPDATE_APK_PATH, headers=apk_headers)
            self.assertEqual(dl.status_code, 200)
            self.assertEqual(dl.content, FAKE_APK)
            self.assertEqual(dl.headers["content-type"], "application/vnd.android.package-archive")
            self.assertEqual(dl.headers["x-thermiq-sha256"], body["sha256"])

            # Downgrade version_code rejected -> 409
            self.assertEqual(
                client.post(
                    UPDATE_PUBLISH_PATH,
                    content=FAKE_APK,
                    headers=_publish_headers(TEST_SECRET, now, 1, "0.1.0", FAKE_APK),
                ).status_code,
                409,
            )

            # Upgrade version_code succeeds -> 200 and replaces manifest
            v3_apk = FAKE_APK + b"-v3"
            up_res = client.post(
                UPDATE_PUBLISH_PATH,
                content=v3_apk,
                headers=_publish_headers(TEST_SECRET, now, 3, "0.2.1", v3_apk, notes="Patch"),
            )
            self.assertEqual(up_res.status_code, 200)
            self.assertEqual(client.get(UPDATE_CHECK_PATH, headers=check_headers).json()["version_code"], 3)
            self.assertEqual(client.get(UPDATE_APK_PATH, headers=apk_headers).content, v3_apk)

            # No leftover temp files in update dir
            names = sorted(p.name for p in Path(tmp).iterdir())
            self.assertEqual(names, ["latest.apk", "manifest.json"])


if __name__ == "__main__":
    unittest.main()
