#include "relay_nvs_config.hpp"

#ifdef THERMIQ_ENABLE_PROVISIONING

#include <Preferences.h>

namespace thermiq {
namespace {
constexpr const char* kNvsNamespace = "thermiq";
}  // namespace

RuntimeRelayConfig loadRelayConfig(const char* defaultSsid,
                                   const char* defaultPassword,
                                   const char* defaultRelayUrl,
                                   const char* defaultRelayToken) {
    RuntimeRelayConfig cfg{};
    cfg.wifiSsid = defaultSsid ? defaultSsid : "";
    cfg.wifiPassword = defaultPassword ? defaultPassword : "";
    cfg.relayUrl = defaultRelayUrl ? defaultRelayUrl : "";
    cfg.relayToken = defaultRelayToken ? defaultRelayToken : "";

    Preferences prefs;
    if (prefs.begin(kNvsNamespace, true)) {
        const String nvsSsid = prefs.getString("ssid", "");
        const String nvsPass = prefs.getString("pass", "");
        const String nvsUrl = prefs.getString("url", "");
        const String nvsToken = prefs.getString("token", "");
        prefs.end();

        if (!nvsSsid.isEmpty()) {
            cfg.wifiSsid = nvsSsid.c_str();
            cfg.wifiPassword = nvsPass.c_str();
        }
        if (nvsUrl.startsWith("https://")) {
            cfg.relayUrl = nvsUrl.c_str();
        }
        if (nvsToken.length() >= 32) {
            cfg.relayToken = nvsToken.c_str();
        }
    }
    return cfg;
}

bool saveWifiCredentials(const std::string& ssid, const std::string& password) {
    if (ssid.empty() || ssid.size() > 32 || password.size() > 64) {
        return false;
    }
    Preferences prefs;
    if (!prefs.begin(kNvsNamespace, false)) return false;
    const bool okSsid = prefs.putString("ssid", ssid.c_str()) > 0;
    const bool okPass = password.empty()
        ? prefs.remove("pass") || prefs.putString("pass", "") == 0
        : prefs.putString("pass", password.c_str()) > 0;
    prefs.end();
    return okSsid && okPass;
}

bool saveRelayUrl(const std::string& relayUrl) {
    if (relayUrl.size() < 12 || relayUrl.size() > 192 ||
        relayUrl.compare(0, 8, "https://") != 0) {
        return false;
    }
    Preferences prefs;
    if (!prefs.begin(kNvsNamespace, false)) return false;
    const bool ok = prefs.putString("url", relayUrl.c_str()) > 0;
    prefs.end();
    return ok;
}

bool clearWifiCredentials() {
    Preferences prefs;
    if (!prefs.begin(kNvsNamespace, false)) return false;
    prefs.remove("ssid");
    prefs.remove("pass");
    prefs.end();
    return true;
}

}  // namespace thermiq

#endif
