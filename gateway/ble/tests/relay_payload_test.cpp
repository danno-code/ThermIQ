#include "relay_payload.hpp"

#include <cassert>
#include <iostream>

int main() {
    using namespace thermiq;
    const ProbeAddress address{{0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff}};
    const char* uuid = "12345678-1234-4234-9234-123456789abc";
    const char* timestamp = "2026-01-01T12:00:00.123Z";
    ProbePacket packet{};
    packet.type = PacketType::Temperature;
    packet.present = 0x07;
    packet.tenths = {{1200, 624, -1, 0, 0, 0}};
    const auto body = relayPayload(address, packet, uuid, timestamp);
    assert(body.find("\"probe_id\":\"aa:bb:cc:dd:ee:ff\"") != std::string::npos);
    assert(body.find("\"probe_tip_1_temperature\":-0.1") != std::string::npos);
    assert(body.find("\"probe_tip_2_temperature\":null") != std::string::npos);
    assert(body.find("\"rssi_dbm\"") == std::string::npos);
    assert(body.find("\"relay_id\"") == std::string::npos);
    assert(body.find("\"relay_role\"") == std::string::npos);

    const int rssi = -72;
    const auto bodyWithRssi = relayPayload(address, packet, uuid, timestamp, &rssi);
    assert(bodyWithRssi.find("\"rssi_dbm\":-72") != std::string::npos);

    const auto travelBody = relayPayload(
        address, packet, uuid, timestamp, &rssi, "thermiq-travel-1234abcd", "travel");
    assert(travelBody.find("\"relay_id\":\"thermiq-travel-1234abcd\"") != std::string::npos);
    assert(travelBody.find("\"relay_role\":\"travel\"") != std::string::npos);

    const auto hb = relayHeartbeatPayload("thermiq-travel-1234abcd", "travel", "0.3.0", -58, 2, false);
    assert(hb.find("\"relay_id\":\"thermiq-travel-1234abcd\"") != std::string::npos);
    assert(hb.find("\"relay_role\":\"travel\"") != std::string::npos);
    assert(hb.find("\"fw_version\":\"0.3.0\"") != std::string::npos);
    assert(hb.find("\"wifi_rssi_dbm\":-58") != std::string::npos);
    assert(hb.find("\"queue_depth\":2") != std::string::npos);
    assert(hb.find("\"simulated\":false") != std::string::npos);

    assert(deriveHeartbeatUrl("https://thermiq.example.net/api/v1/relay/readings")
           == "https://thermiq.example.net/api/v1/relay/heartbeat");
    assert(deriveHeartbeatUrl("https://thermiq.example.net/api/v1/relay/")
           == "https://thermiq.example.net/api/v1/relay/heartbeat");

    std::int64_t epoch = 0;
    assert(parseHttpDateToEpoch("Mon, 21 Dec 2026 16:00:00 GMT", epoch));
    assert(epoch == 1797868800);
    assert(!parseHttpDateToEpoch("invalid date", epoch));
    assert(!parseHttpDateToEpoch("Mon, 21 Dec 2020 16:00:00 GMT", epoch));

    packet.type = PacketType::Status;
    packet.batteryPercent = 92;
    packet.socCelsius = 33;
    const auto status = relayPayload(address, packet, uuid, timestamp);
    assert(status.find("\"battery_percent\":92") != std::string::npos);
    assert(status.find("ambient_temperature") == std::string::npos);
    assert(retryUpload(-1) && retryUpload(401) && retryUpload(429) && retryUpload(503));
    assert(!retryUpload(200) && !retryUpload(302) && !retryUpload(409) && !retryUpload(422));
    std::cout << body << '\n' << status << '\n';
}
