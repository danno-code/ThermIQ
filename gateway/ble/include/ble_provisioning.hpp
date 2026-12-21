#pragma once

#ifdef THERMIQ_ENABLE_PROVISIONING

#include <cstdint>
#include <string>

#include "relay_nvs_config.hpp"

namespace thermiq {

// GATT Service and Characteristic UUIDs for ThermIQ Travel Relay BLE provisioning.
constexpr const char* kProvisioningDeviceName = "ThermIQ-Travel-Setup";
constexpr const char* kProvisioningServiceUuid = "7b4e0001-9f3a-4c6e-8b2d-1a5f9e0c3d11";
constexpr const char* kCharWifiSsidUuid        = "7b4e0002-9f3a-4c6e-8b2d-1a5f9e0c3d11";
constexpr const char* kCharWifiPassUuid        = "7b4e0003-9f3a-4c6e-8b2d-1a5f9e0c3d11";
constexpr const char* kCharRelayUrlUuid        = "7b4e0004-9f3a-4c6e-8b2d-1a5f9e0c3d11";
constexpr const char* kCharStatusUuid          = "7b4e0005-9f3a-4c6e-8b2d-1a5f9e0c3d11";
constexpr const char* kCharCommandUuid         = "7b4e0006-9f3a-4c6e-8b2d-1a5f9e0c3d11";

// Initialize GATT service once (does not start advertising until startProvisioning is called).
void initBleProvisioning(RuntimeRelayConfig* activeConfig);

// Enter BLE Wi-Fi pairing mode (physical button only, no auto-timeout).
// Stops CQ60 BLE scan and starts GATT advertising.
void startBleProvisioning();

// Exit BLE Wi-Fi pairing mode, stop GATT advertising, and resume CQ60 BLE scan.
void stopBleProvisioning();

// True while BLE Wi-Fi pairing mode is active.
bool isBleProvisioningActive();

// Drive queued GATT commands and Wi-Fi connection status notifications from loop().
// Returns true if runtime Wi-Fi or relay URL config changed and Wi-Fi was reconnected.
bool pollBleProvisioning(std::uint32_t nowMs, int lastHttpStatus,
                         const char* defaultSsid, const char* defaultPassword);

}  // namespace thermiq

#endif
