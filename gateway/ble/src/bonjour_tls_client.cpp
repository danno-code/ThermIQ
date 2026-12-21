#include "bonjour_tls_client.hpp"

#ifdef THERMIQ_ENABLE_RELAY

#include <ESPmDNS.h>
#include <cstdio>

namespace thermiq {

void getRelayId(char* out, std::size_t outSize) {
    if (!out || outSize == 0) return;
    std::snprintf(out, outSize, "%s-%08lx", THERMIQ_MDNS_PREFIX,
                  static_cast<unsigned long>(ESP.getEfuseMac() >> 16));
}

bool ensureMdnsStarted(char* fqdnOut, std::size_t fqdnOutSize) {
    static bool mdnsStarted = false;
    static char relayName[32] = {0};
    if (!relayName[0]) {
        getRelayId(relayName, sizeof(relayName));
    }
    if (fqdnOut && fqdnOutSize > 0) {
        std::snprintf(fqdnOut, fqdnOutSize, "%s.local", relayName);
    }
    if (!mdnsStarted) {
        mdnsStarted = MDNS.begin(relayName);
        if (!mdnsStarted) {
            Serial.println("{\"status\":\"bonjour_init_failed\"}");
            return false;
        }
    }
    return true;
}

void BonjourTlsClient::setLanFallbackMdnsLabel(const char* label) {
    lanFallbackLabel = label ? String(label) : String("");
    lanFallbackLabel.trim();
    if (lanFallbackLabel.endsWith(".local")) {
        lanFallbackLabel = lanFallbackLabel.substring(0, lanFallbackLabel.length() - 6);
    }
    cachedLanAddress = IPAddress(0, 0, 0, 0);
    lanResolvedAt = 0;
}

void BonjourTlsClient::clearResolvedCache() {
    cachedHost.clear();
    cachedAddress = IPAddress(0, 0, 0, 0);
    resolvedAt = 0;
    cachedLanAddress = IPAddress(0, 0, 0, 0);
    lanResolvedAt = 0;
}

int BonjourTlsClient::connect(const char* host, uint16_t port, int32_t timeout) {
    const String original(host);
    String normalized = original;
    normalized.toLowerCase();
    if (!normalized.endsWith(".local")) {
        // Fast path when a prior NAT-hairpin fallback already found the home server on LAN.
        if (!lanFallbackLabel.isEmpty() &&
            cachedLanAddress != IPAddress(0, 0, 0, 0) &&
            millis() - lanResolvedAt < 60000) {
            _timeout = timeout;
            const int lanOk = WiFiClientSecure::connect(
                cachedLanAddress, port, host, _CA_cert, _cert, _private_key);
            if (lanOk) return lanOk;
            cachedLanAddress = IPAddress(0, 0, 0, 0);
        }

        const int directOk = WiFiClientSecure::connect(host, port, timeout);
        if (directOk || lanFallbackLabel.isEmpty()) return directOk;

        // Direct internet failed (e.g. router blocks NAT hairpinning on home LAN).
        // Try resolving the local server via mDNS while keeping full TLS SNI & cert
        // verification against the original public hostname.
        if (!ensureMdnsStarted()) return 0;
        const IPAddress lanIp = MDNS.queryHost(lanFallbackLabel, 1000);
        if (lanIp == IPAddress(0, 0, 0, 0)) return 0;
        _timeout = timeout;
        const int fallbackOk = WiFiClientSecure::connect(
            lanIp, port, host, _CA_cert, _cert, _private_key);
        if (fallbackOk) {
            cachedLanAddress = lanIp;
            lanResolvedAt = millis();
        }
        return fallbackOk;
    }

    const String label = original.substring(0, original.length() - 6);
    if (label.isEmpty() || label.indexOf('.') >= 0) return 0;
    if (!ensureMdnsStarted()) return 0;

    if (cachedHost != normalized || millis() - resolvedAt >= 60000) {
        cachedAddress = MDNS.queryHost(label, 2000);
        if (cachedAddress == IPAddress(0, 0, 0, 0)) {
            cachedHost.clear();
            Serial.println("{\"status\":\"bonjour_lookup_failed\"}");
            return 0;
        }
        resolvedAt = millis();
        cachedHost = normalized;
    }

    _timeout = timeout;
    // The Arduino ESP32 overload connects to the resolved IP but supplies
    // the original hostname to Mbed TLS for SNI and certificate verification.
    const int connected = WiFiClientSecure::connect(cachedAddress, port, host, _CA_cert, _cert, _private_key);
    if (!connected) cachedHost.clear();
    return connected;
}

}  // namespace thermiq

#endif
