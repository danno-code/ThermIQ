#include "relay_payload.hpp"

#include <cstdio>
#include <cstring>

namespace thermiq {
namespace {

int monthFromAbbrev(const char* mon) {
    static const char* const kMonths[12] = {
        "Jan", "Feb", "Mar", "Apr", "May", "Jun",
        "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    };
    for (int i = 0; i < 12; ++i) {
        if (std::strncmp(mon, kMonths[i], 3) == 0) return i + 1;
    }
    return 0;
}

// Howard Hinnant's civil-from-epoch-days algorithm (UTC, leap-year exact).
std::int64_t daysFromCivil(int y, unsigned m, unsigned d) {
    y -= m <= 2;
    const int era = (y >= 0 ? y : y - 399) / 400;
    const unsigned yoe = static_cast<unsigned>(y - era * 400);
    const unsigned doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
    const unsigned doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return std::int64_t(era) * 146097 + std::int64_t(doe) - 719468;
}

}  // namespace

std::string probeId(const ProbeAddress& address) {
    char id[18];
    std::snprintf(id, sizeof(id), "%02x:%02x:%02x:%02x:%02x:%02x",
                  unsigned(address[0]), unsigned(address[1]), unsigned(address[2]),
                  unsigned(address[3]), unsigned(address[4]), unsigned(address[5]));
    return id;
}

std::string relayPayload(const ProbeAddress& address, const ProbePacket& packet,
                         const char* uuid, const char* measuredAt,
                         const int* rssiDbm,
                         const char* relayId,
                         const char* relayRole) {
    std::string json = "{\"sample_id\":\"" + std::string(uuid)
        + "\",\"probe_id\":\"" + probeId(address)
        + "\",\"measured_at\":\"" + measuredAt + "\"";
    if (rssiDbm != nullptr) {
        json += ",\"rssi_dbm\":" + std::to_string(*rssiDbm);
    }
    if (relayId != nullptr && relayId[0] != '\0') {
        json += ",\"relay_id\":\"" + std::string(relayId) + "\"";
    }
    if (relayRole != nullptr && relayRole[0] != '\0') {
        json += ",\"relay_role\":\"" + std::string(relayRole) + "\"";
    }
    json += ",\"values\":{";
    if (packet.type == PacketType::Temperature) {
        static const char* const channels[] = {
            "ambient_temperature", "food_temperature", "probe_tip_1_temperature",
            "probe_tip_2_temperature", "probe_tip_3_temperature", "probe_tip_4_temperature",
        };
        for (std::size_t i = 0; i < packet.tenths.size(); ++i) {
            if (i) json += ',';
            json += std::string("\"") + channels[i] + "\":";
            if (!(packet.present & (1u << i))) {
                json += "null";
                continue;
            }
            const int value = packet.tenths[i];
            const int magnitude = value < 0 ? -value : value;
            if (value < 0) json += '-';
            json += std::to_string(magnitude / 10) + "." + std::to_string(magnitude % 10);
        }
    } else {
        json += "\"battery_percent\":";
        json += packet.batteryPercent < 0 ? "null" : std::to_string(packet.batteryPercent);
        json += ",\"soc_temperature\":" + std::to_string(packet.socCelsius);
    }
    return json + "}}";
}

std::string relayHeartbeatPayload(const char* relayId, const char* relayRole,
                                  const char* fwVersion, int wifiRssiDbm,
                                  unsigned queueDepth, bool simulated) {
    std::string json = "{\"relay_id\":\"";
    json += (relayId && relayId[0]) ? relayId : "thermiq-relay";
    json += "\",\"relay_role\":\"";
    json += (relayRole && relayRole[0]) ? relayRole : "travel";
    json += "\"";
    if (fwVersion && fwVersion[0]) {
        json += ",\"fw_version\":\"";
        json += fwVersion;
        json += "\"";
    }
    if (wifiRssiDbm >= -127 && wifiRssiDbm <= 20) {
        json += ",\"wifi_rssi_dbm\":" + std::to_string(wifiRssiDbm);
    }
    json += ",\"queue_depth\":" + std::to_string(queueDepth);
    json += ",\"simulated\":";
    json += simulated ? "true" : "false";
    json += "}";
    return json;
}

std::string deriveHeartbeatUrl(const std::string& readingsUrl) {
    static const std::string kReadingsSuffix = "/readings";
    if (readingsUrl.size() >= kReadingsSuffix.size() &&
        readingsUrl.compare(readingsUrl.size() - kReadingsSuffix.size(),
                            kReadingsSuffix.size(), kReadingsSuffix) == 0) {
        return readingsUrl.substr(0, readingsUrl.size() - kReadingsSuffix.size()) + "/heartbeat";
    }
    if (!readingsUrl.empty() && readingsUrl.back() == '/') {
        return readingsUrl + "heartbeat";
    }
    return readingsUrl + "/heartbeat";
}

bool parseHttpDateToEpoch(const char* dateHeader, std::int64_t& epochSecondsOut) {
    if (!dateHeader) return false;
    // RFC 7231 IMF-fixdate: "Mon, 21 Dec 2026 16:04:05 GMT"
    char dayName[8]{};
    char monName[8]{};
    char tz[8]{};
    int day = 0, year = 0, hour = 0, minute = 0, second = 0;
    if (std::sscanf(dateHeader, "%7[^,], %d %3s %d %d:%d:%d %7s",
                    dayName, &day, monName, &year, &hour, &minute, &second, tz) != 8) {
        return false;
    }
    if (std::strcmp(tz, "GMT") != 0 && std::strcmp(tz, "UTC") != 0) return false;
    const int month = monthFromAbbrev(monName);
    if (month < 1 || month > 12) return false;
    if (year < 2024 || year > 2100) return false;
    if (day < 1 || day > 31 || hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 60) {
        return false;
    }
    const std::int64_t days = daysFromCivil(year, static_cast<unsigned>(month), static_cast<unsigned>(day));
    epochSecondsOut = days * 86400 + std::int64_t(hour) * 3600 + std::int64_t(minute) * 60 + second;
    return epochSecondsOut >= 1700000000;
}

bool retryUpload(int status) {
    return status <= 0 || status == 401 || status == 403 || status == 408
        || status == 425 || status == 429 || status >= 500;
}

}  // namespace thermiq
