#pragma once

#include <cstdint>
#include <string>

#include "cq60.hpp"

namespace thermiq {

std::string probeId(const ProbeAddress& address);
std::string relayPayload(const ProbeAddress& address, const ProbePacket& packet,
                         const char* uuid, const char* measuredAt,
                         const int* rssiDbm = nullptr,
                         const char* relayId = nullptr,
                         const char* relayRole = nullptr);
std::string relayHeartbeatPayload(const char* relayId, const char* relayRole,
                                  const char* fwVersion, int wifiRssiDbm,
                                  unsigned queueDepth, bool simulated = false);
std::string deriveHeartbeatUrl(const std::string& readingsUrl);
bool parseHttpDateToEpoch(const char* dateHeader, std::int64_t& epochSecondsOut);
bool retryUpload(int status);

}  // namespace thermiq
