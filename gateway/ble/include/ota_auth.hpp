#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

namespace thermiq {

constexpr std::size_t kMinOtaTokenLength = 32;

// Constant-time Bearer token check (fail-closed if expectedToken is null or < 32 chars).
inline bool verifyBearerToken(const char* authHeader, const char* expectedToken) {
    if (!authHeader || !expectedToken) return false;
    const std::size_t expectedLen = std::strlen(expectedToken);
    if (expectedLen < kMinOtaTokenLength) return false;

    static constexpr char kPrefix[] = "Bearer ";
    static constexpr std::size_t kPrefixLen = sizeof(kPrefix) - 1;
    if (std::strncmp(authHeader, kPrefix, kPrefixLen) != 0) return false;

    const char* provided = authHeader + kPrefixLen;
    const std::size_t providedLen = std::strlen(provided);
    if (providedLen != expectedLen) return false;

    volatile std::uint8_t diff = 0;
    for (std::size_t i = 0; i < expectedLen; ++i) {
        diff |= static_cast<std::uint8_t>(expectedToken[i] ^ provided[i]);
    }
    return diff == 0;
}

}  // namespace thermiq
