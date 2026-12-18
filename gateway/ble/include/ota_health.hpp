#pragma once

#include <cstdint>

namespace thermiq {

enum class OtaHealthVerdict : std::uint8_t {
    Wait = 0,
    MarkValid,
    Rollback,
};

struct OtaHealthConfig {
    std::uint32_t timeoutMs = 60000;
    std::uint32_t minUptimeMs = 15000;
    bool forceFail = false;
};

struct OtaHealthState {
    bool wifiConnected = false;
    bool bleScanning = false;
    OtaHealthVerdict verdict = OtaHealthVerdict::Wait;
    const char* reason = "waiting";
};

// Pure first-boot health state machine for OTA rollback confirmation.
// Latches wifiConnected and bleScanning; once verdict leaves Wait it is terminal.
inline OtaHealthVerdict stepOtaHealth(OtaHealthState& state,
                                      const OtaHealthConfig& cfg,
                                      bool wifiConnected,
                                      bool bleScanning,
                                      std::uint32_t nowMs) {
    if (state.verdict != OtaHealthVerdict::Wait) {
        return state.verdict;
    }

    state.wifiConnected = state.wifiConnected || wifiConnected;
    state.bleScanning = state.bleScanning || bleScanning;

    const std::uint32_t minUp = cfg.minUptimeMs < cfg.timeoutMs
                                    ? cfg.minUptimeMs
                                    : cfg.timeoutMs;

    if (state.wifiConnected && state.bleScanning && nowMs >= minUp) {
        if (cfg.forceFail) {
            state.verdict = OtaHealthVerdict::Rollback;
            state.reason = "forced failure";
        } else {
            state.verdict = OtaHealthVerdict::MarkValid;
            state.reason = "Wi-Fi connected and BLE scanning";
        }
        return state.verdict;
    }

    if (nowMs >= cfg.timeoutMs) {
        state.verdict = OtaHealthVerdict::Rollback;
        if (!state.wifiConnected && !state.bleScanning) {
            state.reason = "timeout: no Wi-Fi and BLE scan not started";
        } else if (!state.wifiConnected) {
            state.reason = "timeout: no Wi-Fi";
        } else {
            state.reason = "timeout: BLE scan not started";
        }
        return state.verdict;
    }

    return OtaHealthVerdict::Wait;
}

}  // namespace thermiq
