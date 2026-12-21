#include "status_led.hpp"

#ifdef THERMIQ_ENABLE_STATUS_LED
#include <Arduino.h>
#endif

namespace thermiq {
namespace {

std::uint8_t scaleChannel(std::uint8_t value, std::uint8_t scale255) {
    return static_cast<std::uint8_t>((unsigned(value) * unsigned(scale255)) / 255u);
}

RgbColor scaled(std::uint8_t r, std::uint8_t g, std::uint8_t b, std::uint8_t brightness) {
    return RgbColor{
        scaleChannel(r, brightness),
        scaleChannel(g, brightness),
        scaleChannel(b, brightness),
    };
}

}  // namespace

RelayLedState resolveRelayLedState(const RelayStatusInputs& inputs) {
    if (inputs.otaInProgress) return RelayLedState::OtaFlashing;
    if (inputs.pairingActive) return RelayLedState::Pairing;
    if (!inputs.configValid || !inputs.bleScanRunning) return RelayLedState::CriticalError;
    if (!inputs.wifiConnected) return RelayLedState::WifiConnecting;
    if (!inputs.timeSynced || !inputs.serverHealthy) return RelayLedState::LinkIssue;
    if (inputs.recentProbeUpload) return RelayLedState::ActiveUploading;
    return RelayLedState::ReadyStandby;
}

RgbColor evaluateRelayLedColor(RelayLedState state, std::uint32_t nowMs, std::uint8_t maxBrightness) {
    switch (state) {
        case RelayLedState::OtaFlashing: {
            // Purple, fast pulse (4 Hz = 250 ms period)
            const bool on = (nowMs % 250u) < 125u;
            return on ? scaled(160, 0, 220, maxBrightness) : RgbColor{0, 0, 0};
        }
        case RelayLedState::Pairing: {
            // Blue, fast pulse (4 Hz = 250 ms period)
            const bool on = (nowMs % 250u) < 125u;
            return on ? scaled(0, 80, 255, maxBrightness) : RgbColor{0, 0, 0};
        }
        case RelayLedState::CriticalError: {
            // Red, rapid blink (5 Hz = 200 ms period)
            const bool on = (nowMs % 200u) < 100u;
            return on ? scaled(255, 0, 0, maxBrightness) : RgbColor{0, 0, 0};
        }
        case RelayLedState::WifiConnecting: {
            // Cyan, slow blink (1 Hz = 1000 ms period)
            const bool on = (nowMs % 1000u) < 500u;
            return on ? scaled(0, 200, 220, maxBrightness) : RgbColor{0, 0, 0};
        }
        case RelayLedState::LinkIssue: {
            // Amber, double-blink inside 1600 ms cycle
            const std::uint32_t phase = nowMs % 1600u;
            const bool on = (phase < 140u) || (phase >= 280u && phase < 420u);
            return on ? scaled(255, 110, 0, maxBrightness) : RgbColor{0, 0, 0};
        }
        case RelayLedState::ReadyStandby: {
            // Green, soft slow breath (3000 ms period, 15%..100% brightness)
            const std::uint32_t phase = nowMs % 3000u;
            const std::uint32_t half = phase < 1500u ? phase : (3000u - phase);
            const std::uint32_t level = 38u + (half * 217u) / 1500u;  // 38..255
            const auto b = scaleChannel(maxBrightness, static_cast<std::uint8_t>(level));
            return scaled(0, 220, 40, b);
        }
        case RelayLedState::ActiveUploading: {
            // Solid Green ONLY (no per-upload flash)
            return scaled(0, 220, 40, maxBrightness);
        }
    }
    return RgbColor{0, 0, 0};
}

bool ButtonHoldDetector::update(bool pressedNow, std::uint32_t nowMs) {
    if (pressedNow != rawPressed) {
        rawPressed = pressedNow;
        rawChangedAtMs = nowMs;
    }
    if (nowMs - rawChangedAtMs >= debounceMs && stablePressed != rawPressed) {
        stablePressed = rawPressed;
        if (stablePressed) {
            pressedSinceMs = nowMs;
            holdFired = false;
        } else {
            holdFired = false;
        }
    }
    if (stablePressed && !holdFired && (nowMs - pressedSinceMs >= holdMs)) {
        holdFired = true;
        return true;
    }
    return false;
}

#ifdef THERMIQ_ENABLE_STATUS_LED
namespace {
std::uint8_t s_ledPin = 35;
RgbColor s_lastColor{255, 255, 255};
bool s_ledInitialized = false;
}  // namespace

void initStatusLed(std::uint8_t pin) {
    s_ledPin = pin;
    s_ledInitialized = true;
    s_lastColor = RgbColor{0, 0, 0};
    neopixelWrite(s_ledPin, 0, 0, 0);
}

void updateStatusLed(RelayLedState state, std::uint32_t nowMs) {
    if (!s_ledInitialized) return;
    const RgbColor color = evaluateRelayLedColor(state, nowMs);
    if (color != s_lastColor) {
        s_lastColor = color;
        neopixelWrite(s_ledPin, color.r, color.g, color.b);
    }
}
#endif

}  // namespace thermiq
