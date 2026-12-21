#pragma once

#ifdef THERMIQ_ENABLE_PROVISIONING

#include <string>

namespace thermiq {

struct RuntimeRelayConfig {
    std::string wifiSsid;
    std::string wifiPassword;
    std::string relayUrl;
    std::string relayToken;
};

// Load active config from NVS ("thermiq" namespace), falling back to compile-time defaults.
RuntimeRelayConfig loadRelayConfig(const char* defaultSsid,
                                   const char* defaultPassword,
                                   const char* defaultRelayUrl,
                                   const char* defaultRelayToken);

// Validate and persist updated Wi-Fi credentials to NVS. Returns true on success.
bool saveWifiCredentials(const std::string& ssid, const std::string& password);

// Validate (must start with https://) and persist a custom relay readings URL to NVS.
bool saveRelayUrl(const std::string& relayUrl);

// Clear saved Wi-Fi SSID/password from NVS so defaults apply on next load.
bool clearWifiCredentials();

}  // namespace thermiq

#endif
