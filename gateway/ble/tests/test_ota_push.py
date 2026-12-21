import importlib.util
import os
import tempfile
import unittest
from unittest import mock

OTA_PUSH_PATH = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "ota_push.py")
)
_SPEC = importlib.util.spec_from_file_location("ota_push", OTA_PUSH_PATH)
assert _SPEC and _SPEC.loader
ota_push = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(ota_push)


class OtaPushTest(unittest.TestCase):
    def test_extract_token_prefers_ota_token_and_ignores_comments(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg = os.path.join(tmp, "relay_config.hpp")
            with open(cfg, "w", encoding="utf-8") as fh:
                fh.write(
                    'constexpr char RELAY_TOKEN[] = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";\n'
                    '// #define THERMIQ_OTA_TOKEN "commented_out_token_value_12345678"\n'
                )
            self.assertEqual(
                ota_push.extract_token_from_config(cfg),
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            )

            with open(cfg, "a", encoding="utf-8") as fh:
                fh.write('#define THERMIQ_OTA_TOKEN "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"\n')
            self.assertEqual(
                ota_push.extract_token_from_config(cfg),
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            )

    def test_validate_firmware_bytes(self):
        self.assertIsNotNone(ota_push.validate_firmware_bytes(b""))
        self.assertIsNotNone(ota_push.validate_firmware_bytes(b"\x00\x01\x02"))
        self.assertIsNone(ota_push.validate_firmware_bytes(b"\xe9\x00\x02\x20"))

    def test_push_firmware_rejects_oversized_image(self):
        with mock.patch.object(
            ota_push,
            "get_status",
            return_value=(
                {
                    "version": "0.2.0",
                    "running_partition": "app0",
                    "ota_state": "valid",
                    "max_size": 100,
                },
                None,
            ),
        ):
            ok = ota_push.push_firmware(
                "192.0.2.10", 8032, "x" * 32, b"\xe9" + b"\x00" * 200
            )
            self.assertFalse(ok)

    def test_push_firmware_verifies_partition_switch(self):
        statuses = [
            (
                {
                    "version": "0.2.0",
                    "running_partition": "app0",
                    "ota_state": "valid",
                    "max_size": 2031616,
                },
                None,
            ),
            (
                {
                    "version": "0.2.1",
                    "running_partition": "app1",
                    "ota_state": "valid",
                    "max_size": 2031616,
                },
                None,
            ),
        ]
        with (
            mock.patch.object(ota_push, "get_status", side_effect=statuses),
            mock.patch.object(ota_push, "upload_ota", return_value=({"status": "ok"}, None)),
            mock.patch.object(ota_push.time, "sleep", return_value=None),
        ):
            ok = ota_push.push_firmware(
                "192.0.2.10", 8032, "x" * 32, b"\xe9" + b"\x00" * 16, wait_secs=10
            )
            self.assertTrue(ok)

    def test_resolve_token_uses_travel_config_for_travel_env(self):
        args = ota_push.build_parser().parse_args(
            ["--host", "192.0.2.20", "--env", "esp32-s3-travel"]
        )
        with (
            mock.patch.dict(os.environ, {}, clear=True),
            mock.patch.object(
                ota_push, "extract_token_from_config", return_value="t" * 32
            ) as mocked,
        ):
            self.assertEqual(ota_push.resolve_token(args), "t" * 32)
            mocked.assert_called_once_with(ota_push.TRAVEL_CONFIG_HPP)


if __name__ == "__main__":
    unittest.main()
