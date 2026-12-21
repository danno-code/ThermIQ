#pragma once

#ifdef THERMIQ_ENABLE_RELAY

#include <WiFiClientSecure.h>
#include <cstddef>

namespace thermiq {

#ifndef THERMIQ_MDNS_PREFIX
#define THERMIQ_MDNS_PREFIX "thermiq-atom"
#endif

// Deterministic relay ID ("<THERMIQ_MDNS_PREFIX>-<efusemac>").
void getRelayId(char* out, std::size_t outSize);

// Start mDNS once with the deterministic "<THERMIQ_MDNS_PREFIX>-<efusemac>" hostname.
// Writes "<hostname>.local" into fqdnOut when non-null.
bool ensureMdnsStarted(char* fqdnOut = nullptr, std::size_t fqdnOutSize = 0);

// Resolve local names separately while preserving the HTTPS peer identity.
// Optionally accepts a local mDNS label (e.g. "thermiq-home") used only when a
// public DDNS endpoint cannot be reached via NAT hairpinning from the home LAN.
class BonjourTlsClient : public WiFiClientSecure {
public:
    using WiFiClientSecure::connect;
    int connect(const char* host, uint16_t port, int32_t timeout) override;
    void setLanFallbackMdnsLabel(const char* label);
    void clearResolvedCache();

private:
    String cachedHost;
    IPAddress cachedAddress;
    uint32_t resolvedAt = 0;
    String lanFallbackLabel;
    IPAddress cachedLanAddress;
    uint32_t lanResolvedAt = 0;
};

}  // namespace thermiq

#endif
