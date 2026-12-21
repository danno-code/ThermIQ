#pragma once

#ifdef THERMIQ_ENABLE_RELAY

#include <cstdint>

namespace thermiq {

#ifndef THERMIQ_FW_VERSION
#define THERMIQ_FW_VERSION "0.2.0"
#endif

#ifndef THERMIQ_OTA_PORT
#define THERMIQ_OTA_PORT 8032
#endif

// Start the authenticated HTTP OTA server on the configured TCP port.
// Safe to call once after Wi-Fi connects; returns true if running.
bool startOtaServer(const char* token, const char* mdnsHost,
                    std::uint16_t port = THERMIQ_OTA_PORT);

// Advance first-boot OTA rollback confirmation when running in PENDING_VERIFY.
void pollOtaHealth(bool wifiConnected, bool bleScanning);

// Thread-safe indicator while an HTTP OTA firmware image is being written.
bool isOtaInProgress();

}  // namespace thermiq

#endif
