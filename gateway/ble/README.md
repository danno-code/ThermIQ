# ThermIQ ATOM Lite bench scanner

Target hardware is the M5Stack ATOM Lite C008 with ESP32-PICO-D4. The firmware
listens passively for Chef iQ CQ60 protocol 5.x advertisements and prints
decoded JSON lines over USB serial. The bench scanner works without probe pairing or Wi-Fi credentials. The
separate relay target adds authenticated Wi-Fi delivery.

## Build and flash

Install PlatformIO Core, then plug the ATOM Lite into your computer with a
USB data cable. Run these commands from `gateway/ble`:

```sh
pio run -e m5stack-atom
pio device list
pio run -e m5stack-atom -t upload
pio device monitor -b 115200
```

Use `--upload-port PORT` and `--port PORT` if more than one serial device
is attached. Close the monitor before uploading again. If you miss the
startup message, reopen the monitor and reset the board. Flashing replaces
the currently installed firmware.

## Verify four probes

1. Wake or remove all four probes from the hub. Keep them near the ATOM Lite
   and check for `{"status":"scanning"}`.
2. Count four distinct `probe_id` values. Temporarily return one probe to the
   hub or warm one probe using normal operating conditions to match each ID
   with its physical probe. Verify IDs remain consistent after a board reset.
3. Compare food-core and ambient readings with the Chef iQ app. Shaft channels
   print `null` when the probe explicitly reports missing data. Battery and chip
   temperature may arrive on their own lines. Temperatures are Celsius.
4. Repeat near the smoker with its lid closed and the relay outside the metal
   chamber. Check which probe IDs continue to report and record their RSSI.

The scanner reports USB uptime and RSSI alongside the decoded fields. Its JSON
is diagnostic output for the bench test. ThermIQ ingest will also require a
sample UUID and an absolute measurement timestamp. Use an authorized capture
and redact probe addresses before sharing it outside your own setup.

## Run the host unit tests

From `gateway/ble`:

```sh
c++ -std=c++11 -Wall -Wextra -Werror -I include src/cq60.cpp tests/cq60_test.cpp -o /tmp/cq60-test && /tmp/cq60-test
c++ -std=c++11 -Wall -Wextra -Werror -I include src/cq60.cpp src/relay_payload.cpp tests/relay_payload_test.cpp -o /tmp/relay-payload-test && /tmp/relay-payload-test
c++ -std=c++11 -Wall -Wextra -Werror -I include tests/ota_test.cpp -o /tmp/ota-test && /tmp/ota-test
python3 -m unittest -v tests/test_ota_push.py
```

The tests use synthetic packets based on the published format. Protocol 5
temperature and status layouts come from the pinned [chefiq-ble parser](https://github.com/Invader444/chefiq-ble/blob/ad345a784256dd3636ede7275af6407e25285fd4/src/chefiq_ble/parser.py).
Status packets must contain the matching advertised address. Longer hub
payloads, unknown protocol majors and malformed packets are discarded.

[M5Stack board documentation](https://docs.m5stack.com/en/core/Atom-Lite)

## Send real readings to ThermIQ over Wi-Fi

1. Configure the ThermIQ backend in `ble` mode with a relay token. Make its
   ingest endpoint reachable over HTTPS from the relay's Wi-Fi network. See
   the [server setup](../../docs/BLE_RELAY.md#bonjour-hostname-support) for Mac Bonjour. Use a hostname that
   matches the server certificate and a 2.4 GHz Wi-Fi network.
2. Copy `include/relay_config.example.hpp` to `include/relay_config.hpp`.
   Set the Wi-Fi credentials, HTTPS ingest URL, shared relay token, and
   the CA certificate that signed the server certificate. The config
   header is ignored by Git. Keep the configured firmware image private
   because it contains the credentials.
3. From `gateway/ble`, build and flash the relay target:

   ```sh
   pio run -e m5stack-atom-relay
   pio run -e m5stack-atom-relay -t upload
   pio device monitor -b 115200
   ```

   To also include per-packet BLE signal strength (`rssi_dbm` from
   `NimBLEAdvertisedDevice::getRSSI()`) in relay POST payloads for `--debug storelog`
   diagnostics, build and upload the `m5stack-atom-relay-rssi` environment instead
   (which adds `-DTHERMIQ_RELAY_INCLUDE_RSSI`):

   ```sh
   pio run -e m5stack-atom-relay-rssi -t upload
   ```

4. Reset the board with probes awake. The relay synchronizes its clock with
   NTP before posting. Confirm `"status":"uploaded"` in serial and match
   each probe to the ThermIQ dashboard. For a bench check, the original
   `m5stack-atom` target still prints decoded readings to USB.

The relay rate-limits each probe's temperature and status packets separately.
Up to 256 queued readings are buffered in RAM during an outage. Retries keep
the original sample ID and timestamp and use backoff. If the queue fills, the
relay reports dropped readings and retains the older queued samples. Power
loss or a reset clears the queue. Test Wi-Fi interruption and recovery on the
physical board before relying on it during a cook.

## Wireless OTA updates (port 8032)

The relay targets (`m5stack-atom-relay` and `m5stack-atom-relay-rssi`) use a
custom 4 MB Max-OTA partition table (`partitions_ota_4mb.csv`) that reclaims the
unused 1.4 MB SPIFFS partition to provide two `1,984 KB` OTA slots (`app0` and
`app1`). Flash the board over USB **once** to install this partition table and
enable the authenticated HTTP OTA server on port `8032`.

All future firmware updates can be pushed over Wi-Fi without a USB cable:

```sh
# 1. Rebuild the firmware binary locally
pio run -e m5stack-atom-relay-rssi

# 2. Check current version, active partition, and slot size
python3 ota_push.py --host <relay-ip-or-mdns> --status-only

# 3. Push the new firmware wirelessly and verify the partition switch
python3 ota_push.py --host <relay-ip-or-mdns> --env m5stack-atom-relay-rssi
```

- **Authentication (fail-closed):** Both `GET /ota/status` and `POST /ota`
  require `Authorization: Bearer <token>` verified in constant time. By default
  this uses `RELAY_TOKEN` from `include/relay_config.hpp`; define
  `THERMIQ_OTA_TOKEN` (32+ characters) in `include/relay_config.hpp` to use a
  separate OTA secret. `ota_push.py` reads `THERMIQ_OTA_TOKEN` or
  `THERMIQ_RELAY_TOKEN` from the environment, `--token-file`, or the local
  gitignored `include/relay_config.hpp`.
- **Safe flashing and rollback:** The OTA handler runs on an `8 KB` httpd stack
  with a static `1 KB` receive buffer, pauses BLE scanning during flash writes
  (resuming on error), and verifies ESP32 image magic (`0xE9`) and slot size.
  When booted into `pending_verify`, the first-boot health check confirms the
  image (`esp_ota_mark_app_valid_cancel_rollback`) after Wi-Fi connects and BLE
  scanning starts, or rolls back automatically if unhealthy.
- **Discovery:** On Wi-Fi connect, the relay advertises
  `thermiq-atom-<efuse-id>.local` and `_thermiq-ota._tcp` over mDNS and prints
  `{"status":"ota_ready",...}` once on USB serial.
- **Hardware validation:** Verified on M5Stack ATOM Lite C008 (ESP32-PICO-D4):
  USB flash of `partitions_ota_4mb.csv` + `m5stack-atom-relay-rssi` (`1,984 KB`
  slots, `60.9%` flash used), HTTP `403` on unauthenticated `/ota/status`, and
  live `1,215.7 KB` wireless OTA (`app0` -> `app1`) completing in ~24 seconds
  with `ota_state=valid` confirmation.

## Travel Relay (M5Stack AtomS3 Lite, ESP32-S3FN8)

The `esp32-s3-travel` environment targets the **M5Stack AtomS3 Lite**
(`ESP32-S3FN8`, 8 MB embedded quad flash, front button on `GPIO41`, WS2812B
RGB status LED on `GPIO35`, native USB-Serial/JTAG).

### Setup & Flashing

1. Copy `include/relay_travel_config.example.hpp` to `include/relay_travel_config.hpp`
   (ignored by Git) and fill in your initial 2.4 GHz Wi-Fi credentials, external
   HTTPS readings endpoint (e.g., `https://<your-ddns-host>/api/v1/relay/readings`),
   and shared `RELAY_TOKEN`. The example includes the public Let's Encrypt
   **ISRG Root X1** CA certificate so 90-day renewals work without reflashing.
   Optionally define `THERMIQ_LAN_FALLBACK_MDNS` (e.g., `"thermiq-home"`) if your
   home router blocks NAT hairpinning when testing the travel relay on your home LAN.
2. Flash over USB once to install the 8 MB dual-slot partition table (`partitions_ota_8mb.csv`,
   two `3,584 KB` OTA slots):

   ```sh
   pio run -e esp32-s3-travel -t upload
   ```

3. Push all future updates wirelessly over Wi-Fi:

   ```sh
   pio run -e esp32-s3-travel
   python3 ota_push.py --host thermiq-travel-<efuse-id>.local --env esp32-s3-travel
   ```

### BLE Wi-Fi Provisioning (Physical Button Security)

- **Enter/Exit pairing mode:** Hold the AtomS3 front button (`GPIO41`) for **3 seconds**
  until the LED pulses blue. Pairing mode has **no auto-timeout** and **never**
  auto-enters on Wi-Fi failure (strict physical access security).
- Open the ThermIQ Android app → **Settings → Travel Relay Wi-Fi Setup** to scan
  for `ThermIQ-Travel-Setup` (service UUID `7b4e0001-9f3a-4c6e-8b2d-1a5f9e0c3d11`)
  and write new 2.4 GHz Wi-Fi credentials to NVS flash. The Wi-Fi password
  characteristic is write-only and never printed to serial or logs.
- If NTP (UDP 123) is blocked on a guest network, the relay automatically falls
  back to syncing UTC time from the HTTPS `Date` response header on heartbeats.

### Status LED States (`GPIO35`)

| State | Color & Pattern | Meaning |
| :--- | :--- | :--- |
| **OTA Flashing** | Purple, fast pulse (4 Hz) | Receiving wireless firmware update on port `8032` |
| **BLE Wi-Fi Pairing** | Blue, fast pulse (4 Hz) | Advertising `ThermIQ-Travel-Setup` for Android Wi-Fi setup |
| **Critical Error** | Red, rapid blink (5 Hz) | Invalid config (URL/token) or BLE scan failed |
| **Connecting Wi-Fi** | Cyan, slow blink (1 Hz) | Associating with configured 2.4 GHz Wi-Fi SSID |
| **Link / Auth / Time Issue** | Amber, double-blink | Wi-Fi connected, but clock sync or HTTPS link to server failed |
| **Ready / Standby** | Green, soft slow breath | Connected to Wi-Fi & server; waiting for nearby CQ60 probes |
| **Active & Uploading** | Solid Green | Actively receiving CQ60 readings and uploading (`HTTP 200`) |

### Dual-Relay Priority & External HTTPS Scope

- Expose **only** `POST /api/v1/relay/readings` and `POST /api/v1/relay/heartbeat`
  through your TLS reverse proxy (e.g., Caddy on port `443`).
- Heartbeats verify connectivity without taking priority. Only real probe readings
  from a `relay_role: "travel"` relay promote priority to `travel` (returning
  `HTTP 200 {"stored": false, "standby": true}` to the `home` relay). Once `travel`
  is silent for `> 20s`, the `home` relay resumes automatically.
- **Hardware validation:** Verified on M5Stack AtomS3 Lite (`ESP32-S3FN8`, rev v0.2,
  8 MB flash): USB flash of `partitions_ota_8mb.csv` + `esp32-s3-travel` (`3,584 KB`
  slots, `31.1%` flash used, `17.2%` RAM), live `1,116.6 KB` wireless OTA (`app0` →
  `app1`) verified with `ota_state=valid`, Let's Encrypt HTTPS `POST /api/v1/relay/heartbeat`
  and live CQ60 probe readings (`HTTP 200`), and automatic home→travel failover while
  the home ATOM Lite remained plugged in.
