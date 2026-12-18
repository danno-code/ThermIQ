#include "ota_auth.hpp"
#include "ota_health.hpp"

#include <cassert>
#include <iostream>

int main() {
    using namespace thermiq;

    // Bearer auth tests (fail-closed, constant-time)
    const char* validToken = "0123456789abcdef0123456789abcdef";
    const char* shortToken = "too-short-token";
    assert(!verifyBearerToken(nullptr, validToken));
    assert(!verifyBearerToken("Bearer 0123456789abcdef0123456789abcdef", nullptr));
    assert(!verifyBearerToken("Bearer ", ""));
    assert(!verifyBearerToken("Bearer too-short-token", shortToken));
    assert(!verifyBearerToken("Basic 0123456789abcdef0123456789abcdef", validToken));
    assert(!verifyBearerToken("0123456789abcdef0123456789abcdef", validToken));
    assert(!verifyBearerToken("Bearer 0123456789abcdef0123456789abcde0", validToken));
    assert(!verifyBearerToken("Bearer 0123456789abcdef0123456789abcdefX", validToken));
    assert(verifyBearerToken("Bearer 0123456789abcdef0123456789abcdef", validToken));

    // OTA health state machine: happy path waits for min uptime and latches signals
    {
        OtaHealthState st{};
        OtaHealthConfig cfg{};
        cfg.timeoutMs = 60000;
        cfg.minUptimeMs = 15000;
        assert(stepOtaHealth(st, cfg, false, true, 1000) == OtaHealthVerdict::Wait);
        assert(stepOtaHealth(st, cfg, true, false, 5000) == OtaHealthVerdict::Wait);
        // Even if Wi-Fi drops later, latched signals still confirm after minUptimeMs.
        assert(stepOtaHealth(st, cfg, false, false, 15000) == OtaHealthVerdict::MarkValid);
        // Terminal verdict stays unchanged on subsequent calls.
        assert(stepOtaHealth(st, cfg, false, false, 90000) == OtaHealthVerdict::MarkValid);
    }

    // Timeout without Wi-Fi rolls back
    {
        OtaHealthState st{};
        OtaHealthConfig cfg{};
        cfg.timeoutMs = 60000;
        cfg.minUptimeMs = 15000;
        assert(stepOtaHealth(st, cfg, false, true, 59999) == OtaHealthVerdict::Wait);
        assert(stepOtaHealth(st, cfg, false, true, 60000) == OtaHealthVerdict::Rollback);
        assert(stepOtaHealth(st, cfg, true, true, 61000) == OtaHealthVerdict::Rollback);
    }

    // Timeout without BLE scan rolls back
    {
        OtaHealthState st{};
        OtaHealthConfig cfg{};
        cfg.timeoutMs = 30000;
        cfg.minUptimeMs = 10000;
        assert(stepOtaHealth(st, cfg, true, false, 30000) == OtaHealthVerdict::Rollback);
    }

    // minUptimeMs > timeoutMs is clamped to timeoutMs
    {
        OtaHealthState st{};
        OtaHealthConfig cfg{};
        cfg.timeoutMs = 20000;
        cfg.minUptimeMs = 50000;
        assert(stepOtaHealth(st, cfg, true, true, 19999) == OtaHealthVerdict::Wait);
        assert(stepOtaHealth(st, cfg, true, true, 20000) == OtaHealthVerdict::MarkValid);
    }

    // forceFail hook forces rollback when healthy
    {
        OtaHealthState st{};
        OtaHealthConfig cfg{};
        cfg.timeoutMs = 60000;
        cfg.minUptimeMs = 10000;
        cfg.forceFail = true;
        assert(stepOtaHealth(st, cfg, true, true, 10000) == OtaHealthVerdict::Rollback);
    }

    std::cout << "ota_test passed\n";
    return 0;
}
