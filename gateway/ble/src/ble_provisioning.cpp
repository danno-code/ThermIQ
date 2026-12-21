#include "ble_provisioning.hpp"

#ifdef THERMIQ_ENABLE_PROVISIONING

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <WiFi.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>

#include <cstdio>
#include <cstring>

namespace thermiq {
namespace {

constexpr std::uint32_t kWifiConnectTimeoutMs = 20000;
constexpr std::uint32_t kConnectedExitDelayMs = 1500;

RuntimeRelayConfig* s_config = nullptr;
SemaphoreHandle_t s_mutex = nullptr;
NimBLEServer* s_server = nullptr;
NimBLECharacteristic* s_urlChar = nullptr;
NimBLECharacteristic* s_statusChar = nullptr;

bool s_initialized = false;
bool s_active = false;
bool s_connecting = false;
bool s_exitScheduled = false;
std::uint32_t s_connectStartedMs = 0;
std::uint32_t s_exitScheduledAtMs = 0;

// Staged fields written by the BLE client (protected by s_mutex).
std::string s_stagedSsid;
std::string s_stagedPass;
bool s_hasStagedPass = false;
std::string s_stagedUrl;
bool s_hasStagedUrl = false;
std::string s_pendingCommand;

std::string jsonEscape(const std::string& raw) {
    std::string out;
    out.reserve(raw.size() + 4);
    for (char c : raw) {
        if (c == '"' || c == '\\') out.push_back('\\');
        if (static_cast<unsigned char>(c) >= 0x20) out.push_back(c);
    }
    return out;
}

void publishStatus(const char* state, const std::string& ssid,
                   const char* ip, int lastHttp, const char* error) {
    if (!s_statusChar) return;
    char buf[256];
    const std::string safeSsid = jsonEscape(ssid);
    std::snprintf(
        buf, sizeof(buf),
        "{\"state\":\"%s\",\"ssid\":\"%s\",\"ip\":\"%s\",\"last_http\":%d,\"error\":\"%s\"}",
        state ? state : "unknown",
        safeSsid.c_str(),
        ip ? ip : "",
        lastHttp,
        error ? error : "");
    s_statusChar->setValue(reinterpret_cast<const uint8_t*>(buf), std::strlen(buf));
    if (s_server && s_server->getConnectedCount() > 0) {
        s_statusChar->notify();
    }
}

class ProvisioningServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* /*pServer*/) override {
        Serial.println("{\"status\":\"ble_provisioning_client_connected\"}");
    }

    void onDisconnect(NimBLEServer* /*pServer*/) override {
        Serial.println("{\"status\":\"ble_provisioning_client_disconnected\"}");
        if (s_active) {
            NimBLEDevice::startAdvertising();
        }
    }
};

class ProvisioningCharCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* characteristic) override {
        if (!s_mutex || !characteristic) return;
        const std::string uuid = characteristic->getUUID().toString();
        const std::string val = characteristic->getValue();
        if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(100)) != pdTRUE) return;

        if (uuid == kCharWifiSsidUuid) {
            s_stagedSsid = val;
        } else if (uuid == kCharWifiPassUuid) {
            s_stagedPass = val;
            s_hasStagedPass = true;
            // Clear characteristic buffer immediately so password is never readable.
            characteristic->setValue("");
        } else if (uuid == kCharRelayUrlUuid) {
            s_stagedUrl = val;
            s_hasStagedUrl = true;
        } else if (uuid == kCharCommandUuid) {
            s_pendingCommand = val;
        }
        xSemaphoreGive(s_mutex);
    }
};

ProvisioningServerCallbacks s_serverCallbacks;
ProvisioningCharCallbacks s_charCallbacks;

}  // namespace

void initBleProvisioning(RuntimeRelayConfig* activeConfig) {
    if (s_initialized) return;
    s_config = activeConfig;
    s_mutex = xSemaphoreCreateMutex();

    s_server = NimBLEDevice::createServer();
    s_server->setCallbacks(&s_serverCallbacks);

    NimBLEService* service = s_server->createService(kProvisioningServiceUuid);

    auto* ssidChar = service->createCharacteristic(kCharWifiSsidUuid, NIMBLE_PROPERTY::WRITE);
    ssidChar->setCallbacks(&s_charCallbacks);

    // Password is strictly write-only; never exposed for read.
    auto* passChar = service->createCharacteristic(kCharWifiPassUuid, NIMBLE_PROPERTY::WRITE);
    passChar->setCallbacks(&s_charCallbacks);

    s_urlChar = service->createCharacteristic(
        kCharRelayUrlUuid, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE);
    s_urlChar->setCallbacks(&s_charCallbacks);
    if (s_config) {
        s_urlChar->setValue(s_config->relayUrl);
    }

    s_statusChar = service->createCharacteristic(
        kCharStatusUuid, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);

    auto* cmdChar = service->createCharacteristic(kCharCommandUuid, NIMBLE_PROPERTY::WRITE);
    cmdChar->setCallbacks(&s_charCallbacks);

    service->start();

    NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
    adv->addServiceUUID(kProvisioningServiceUuid);
    adv->setScanResponse(true);

    s_initialized = true;
}

void startBleProvisioning() {
    if (!s_initialized || s_active) return;

    if (auto* scan = NimBLEDevice::getScan()) {
        scan->stop();
    }

    if (s_mutex && xSemaphoreTake(s_mutex, pdMS_TO_TICKS(100)) == pdTRUE) {
        s_stagedSsid.clear();
        s_stagedPass.clear();
        s_hasStagedPass = false;
        s_stagedUrl.clear();
        s_hasStagedUrl = false;
        s_pendingCommand.clear();
        xSemaphoreGive(s_mutex);
    }

    s_connecting = false;
    s_exitScheduled = false;
    s_active = true;

    if (s_config && s_urlChar) {
        s_urlChar->setValue(s_config->relayUrl);
    }
    const std::string currentSsid = s_config ? s_config->wifiSsid : "";
    const String ipStr = WiFi.status() == WL_CONNECTED ? WiFi.localIP().toString() : String("");
    publishStatus("pairing", currentSsid, ipStr.c_str(), 0, "");

    NimBLEDevice::startAdvertising();
    Serial.println("{\"status\":\"ble_provisioning_started\"}");
}

void stopBleProvisioning() {
    if (!s_initialized || !s_active) return;
    s_active = false;
    s_connecting = false;
    s_exitScheduled = false;

    NimBLEDevice::stopAdvertising();
    if (s_server) {
        const auto peers = s_server->getPeerDevices();
        for (uint16_t handle : peers) {
            s_server->disconnect(handle);
        }
    }

    if (auto* scan = NimBLEDevice::getScan()) {
        scan->start(0, nullptr, false);
    }
    Serial.println("{\"status\":\"ble_provisioning_stopped\"}");
}

bool isBleProvisioningActive() {
    return s_active;
}

bool pollBleProvisioning(std::uint32_t nowMs, int lastHttpStatus,
                         const char* defaultSsid, const char* defaultPassword) {
    if (!s_active || !s_config) return false;

    bool configChanged = false;
    std::string cmd;
    std::string ssid;
    std::string pass;
    bool hasPass = false;
    std::string url;
    bool hasUrl = false;

    if (s_mutex && xSemaphoreTake(s_mutex, pdMS_TO_TICKS(20)) == pdTRUE) {
        if (!s_pendingCommand.empty()) {
            cmd.swap(s_pendingCommand);
            ssid = s_stagedSsid;
            pass = s_stagedPass;
            hasPass = s_hasStagedPass;
            url = s_stagedUrl;
            hasUrl = s_hasStagedUrl;
            // Wipe staged secret immediately after copying out.
            std::fill(s_stagedPass.begin(), s_stagedPass.end(), '\0');
            s_stagedPass.clear();
            s_hasStagedPass = false;
        }
        xSemaphoreGive(s_mutex);
    }

    if (cmd == "exit_pairing") {
        stopBleProvisioning();
        return false;
    }

    if (cmd == "factory_reset_wifi") {
        clearWifiCredentials();
        s_config->wifiSsid = defaultSsid ? defaultSsid : "";
        s_config->wifiPassword = defaultPassword ? defaultPassword : "";
        WiFi.disconnect(false, false);
        if (!s_config->wifiSsid.empty()) {
            WiFi.begin(s_config->wifiSsid.c_str(), s_config->wifiPassword.c_str());
        }
        publishStatus("pairing", s_config->wifiSsid, "", lastHttpStatus, "wifi_reset");
        Serial.println("{\"status\":\"ble_provisioning_wifi_reset\"}");
        return true;
    }

    if (cmd == "apply_and_connect") {
        if (hasUrl && !url.empty()) {
            if (!saveRelayUrl(url)) {
                publishStatus("error", s_config->wifiSsid, "", lastHttpStatus, "invalid_relay_url");
                return false;
            }
            s_config->relayUrl = url;
            if (s_urlChar) s_urlChar->setValue(url);
            configChanged = true;
        }
        if (!ssid.empty()) {
            const std::string effectivePass = hasPass ? pass : "";
            if (!saveWifiCredentials(ssid, effectivePass)) {
                publishStatus("error", ssid, "", lastHttpStatus, "invalid_wifi_credentials");
                return false;
            }
            s_config->wifiSsid = ssid;
            s_config->wifiPassword = effectivePass;
            configChanged = true;
        }
        // Wipe local password copy.
        std::fill(pass.begin(), pass.end(), '\0');

        if (s_config->wifiSsid.empty()) {
            publishStatus("error", "", "", lastHttpStatus, "missing_ssid");
            return false;
        }

        Serial.println("{\"status\":\"ble_provisioning_connecting_wifi\"}");
        publishStatus("connecting", s_config->wifiSsid, "", lastHttpStatus, "");
        WiFi.disconnect(false, false);
        WiFi.begin(s_config->wifiSsid.c_str(), s_config->wifiPassword.c_str());
        s_connecting = true;
        s_exitScheduled = false;
        s_connectStartedMs = nowMs;
        return configChanged;
    }

    if (s_connecting) {
        if (WiFi.status() == WL_CONNECTED) {
            s_connecting = false;
            s_exitScheduled = true;
            s_exitScheduledAtMs = nowMs;
            const String ipStr = WiFi.localIP().toString();
            publishStatus("connected", s_config->wifiSsid, ipStr.c_str(), lastHttpStatus, "");
            Serial.printf("{\"status\":\"ble_provisioning_wifi_connected\",\"ip\":\"%s\"}\n",
                          ipStr.c_str());
        } else if (nowMs - s_connectStartedMs >= kWifiConnectTimeoutMs) {
            s_connecting = false;
            publishStatus("error", s_config->wifiSsid, "", lastHttpStatus, "wifi_connect_failed");
            Serial.println("{\"status\":\"ble_provisioning_wifi_failed\"}");
        }
    }

    if (s_exitScheduled && (nowMs - s_exitScheduledAtMs >= kConnectedExitDelayMs)) {
        stopBleProvisioning();
    }

    return configChanged;
}

}  // namespace thermiq

#endif
