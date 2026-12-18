#pragma once

#ifdef THERMIQ_ENABLE_RELAY

#include <WiFiClientSecure.h>
#include <cstddef>

namespace thermiq {

// Start mDNS once with the deterministic "thermiq-atom-<efusemac>" hostname.
// Writes "<hostname>.local" into fqdnOut when non-null.
bool ensureMdnsStarted(char* fqdnOut = nullptr, std::size_t fqdnOutSize = 0);

// Resolve local names separately while preserving the HTTPS peer identity.
class BonjourTlsClient : public WiFiClientSecure {
public:
    using WiFiClientSecure::connect;
    int connect(const char* host, uint16_t port, int32_t timeout) override;

private:
    String cachedHost;
    IPAddress cachedAddress;
    uint32_t resolvedAt = 0;
};

}  // namespace thermiq

#endif
