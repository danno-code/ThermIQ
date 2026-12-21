#pragma once

#include <cstdint>

namespace thermiq {

enum class RelayLedState : std::uint8_t {
    OtaFlashing,
    Pairing,
    CriticalError,
    WifiConnecting,
    LinkIssue,
    ReadyStandby,
    ActiveUploading,
};

struct RgbColor {
    std::uint8_t r;
    std::uint8_t g;
    std::uint8_t b;

    bool operator==(const RgbColor& other) const {
        return r == other.r && g == other.g && b == other.b;
    }
    bool operator!=(const RgbColor& other) const { return !(*this == other); }
};

struct RelayStatusInputs {
    bool otaInProgress = false;
    bool pairingActive = false;
    bool configValid = true;
    bool bleScanRunning = true;
    bool wifiConnected = false;
    bool timeSynced = false;
    bool serverHealthy = false;
    bool recentProbeUpload = false;
};

// Pure state selection matching the travel relay status LED priority table.
RelayLedState resolveRelayLedState(const RelayStatusInputs& inputs);

// Pure color + animation evaluator for a given millisecond timestamp.
// ActiveUploading is strictly solid green (no per-upload flash).
RgbColor evaluateRelayLedColor(RelayLedState state, std::uint32_t nowMs,
                               std::uint8_t maxBrightness = 48);

// Debounced long-press detector for the physical pairing button (active-low).
// Fires once when held continuously for holdMs; requires release before firing again.
struct ButtonHoldDetector {
    std::uint32_t holdMs = 3000;
    std::uint32_t debounceMs = 40;
    bool stablePressed = false;
    bool rawPressed = false;
    bool holdFired = false;
    std::uint32_t rawChangedAtMs = 0;
    std::uint32_t pressedSinceMs = 0;

    bool update(bool pressedNow, std::uint32_t nowMs);
};

#ifdef THERMIQ_ENABLE_STATUS_LED
void initStatusLed(std::uint8_t pin);
void updateStatusLed(RelayLedState state, std::uint32_t nowMs);
#endif

}  // namespace thermiq
