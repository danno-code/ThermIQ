#include "status_led.hpp"

#include <cassert>
#include <iostream>

int main() {
    using namespace thermiq;

    // Priority order: OTA > Pairing > CriticalError > WifiConnecting > LinkIssue > ActiveUploading > ReadyStandby
    {
        RelayStatusInputs in{};
        in.otaInProgress = true;
        in.pairingActive = true;
        assert(resolveRelayLedState(in) == RelayLedState::OtaFlashing);

        in.otaInProgress = false;
        assert(resolveRelayLedState(in) == RelayLedState::Pairing);

        in.pairingActive = false;
        in.configValid = false;
        assert(resolveRelayLedState(in) == RelayLedState::CriticalError);

        in.configValid = true;
        in.bleScanRunning = false;
        assert(resolveRelayLedState(in) == RelayLedState::CriticalError);

        in.bleScanRunning = true;
        in.wifiConnected = false;
        assert(resolveRelayLedState(in) == RelayLedState::WifiConnecting);

        in.wifiConnected = true;
        in.timeSynced = false;
        in.serverHealthy = true;
        assert(resolveRelayLedState(in) == RelayLedState::LinkIssue);

        in.timeSynced = true;
        in.serverHealthy = false;
        assert(resolveRelayLedState(in) == RelayLedState::LinkIssue);

        in.serverHealthy = true;
        in.recentProbeUpload = false;
        assert(resolveRelayLedState(in) == RelayLedState::ReadyStandby);

        in.recentProbeUpload = true;
        assert(resolveRelayLedState(in) == RelayLedState::ActiveUploading);
    }

    // ActiveUploading must be strictly Solid Green (no per-upload flash or blinking)
    {
        const RgbColor t0 = evaluateRelayLedColor(RelayLedState::ActiveUploading, 0);
        const RgbColor t1 = evaluateRelayLedColor(RelayLedState::ActiveUploading, 137);
        const RgbColor t2 = evaluateRelayLedColor(RelayLedState::ActiveUploading, 12345);
        assert(t0 == t1 && t1 == t2);
        assert(t0.g > t0.r && t0.g > t0.b && t0.g > 0);
    }

    // ReadyStandby breathes green (never turns completely off, varies smoothly)
    {
        const RgbColor low = evaluateRelayLedColor(RelayLedState::ReadyStandby, 0);
        const RgbColor high = evaluateRelayLedColor(RelayLedState::ReadyStandby, 1500);
        assert(low.g > 0 && high.g > low.g && high.r == 0);
    }

    // Pairing pulses blue at 4 Hz (250 ms period)
    {
        const RgbColor on = evaluateRelayLedColor(RelayLedState::Pairing, 50);
        const RgbColor off = evaluateRelayLedColor(RelayLedState::Pairing, 150);
        assert(on.b > 0 && on.r == 0);
        assert(off.r == 0 && off.g == 0 && off.b == 0);
    }

    // ButtonHoldDetector: requires 3000 ms continuous hold, fires once, requires release to re-arm
    {
        ButtonHoldDetector btn{};
        assert(!btn.update(false, 0));
        // Short press (200 ms) does not fire
        assert(!btn.update(true, 100));
        assert(!btn.update(true, 150));
        assert(!btn.update(true, 300));
        assert(!btn.update(false, 350));
        assert(!btn.update(false, 400));

        // 3-second hold fires once after debounce + 3000 ms
        assert(!btn.update(true, 1000));
        assert(!btn.update(true, 1040));  // stablePressed latched at 1040 ms
        assert(!btn.update(true, 4039));
        assert(btn.update(true, 4040));   // fires!
        // Holding longer must not re-fire
        assert(!btn.update(true, 8000));
        // Releasing re-arms
        assert(!btn.update(false, 8100));
        assert(!btn.update(false, 8150));
        // Second 3s hold fires again (toggle off)
        assert(!btn.update(true, 9000));
        assert(!btn.update(true, 9040));
        assert(btn.update(true, 12040));
    }

    std::cout << "status_led_test passed\n";
    return 0;
}
