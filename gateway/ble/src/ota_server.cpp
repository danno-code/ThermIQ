#include "ota_server.hpp"

#ifdef THERMIQ_ENABLE_RELAY

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <WiFi.h>
#include <esp_http_server.h>
#include <esp_ota_ops.h>
#include <esp_partition.h>
#include <esp_system.h>
#include <esp_timer.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

#include <atomic>
#include <cstdio>
#include <cstring>

#include "ota_auth.hpp"
#include "ota_health.hpp"

namespace thermiq {
namespace {

constexpr std::size_t kOtaHttpdStackSize = 8192;
constexpr std::uint8_t kEspImageMagic = 0xE9;

// Static RX buffer so the httpd task stack never holds a 1 KB chunk buffer.
// Safe because esp_http_server handles one request at a time on its single task.
char s_otaRxBuf[1024];

const char* s_otaToken = nullptr;
char s_mdnsHost[48] = {0};
httpd_handle_t s_server = nullptr;
std::atomic<bool> s_otaActive{false};

bool checkRequestAuth(httpd_req_t* req) {
    char authHeader[192] = {0};
    if (httpd_req_get_hdr_value_str(req, "Authorization", authHeader,
                                    sizeof(authHeader)) != ESP_OK) {
        return false;
    }
    return verifyBearerToken(authHeader, s_otaToken);
}

const char* otaStateName(const esp_partition_t* running) {
    esp_ota_img_states_t st{};
    if (!running || esp_ota_get_state_partition(running, &st) != ESP_OK) {
        return "none";
    }
    switch (st) {
        case ESP_OTA_IMG_VALID:          return "valid";
        case ESP_OTA_IMG_PENDING_VERIFY: return "pending_verify";
        case ESP_OTA_IMG_NEW:            return "new";
        case ESP_OTA_IMG_UNDEFINED:      return "undefined";
        case ESP_OTA_IMG_INVALID:        return "invalid";
        case ESP_OTA_IMG_ABORTED:        return "aborted";
        default:                         return "other";
    }
}

esp_err_t otaStatusHandler(httpd_req_t* req) {
    if (!checkRequestAuth(req)) {
        httpd_resp_send_err(req, HTTPD_403_FORBIDDEN,
                            "Authentication required. Use: Authorization: Bearer <token>");
        return ESP_FAIL;
    }

    const esp_partition_t* running = esp_ota_get_running_partition();
    const esp_partition_t* update = esp_ota_get_next_update_partition(nullptr);
    const unsigned long uptimeS = static_cast<unsigned long>(esp_timer_get_time() / 1000000ULL);

    char response[512];
    const int len = std::snprintf(
        response, sizeof(response),
        "{\"version\":\"%s\",\"date\":\"%s\",\"time\":\"%s\","
        "\"running_partition\":\"%s\",\"next_partition\":\"%s\","
        "\"ota_state\":\"%s\",\"max_size\":%lu,"
        "\"mdns_host\":\"%s\",\"rssi_dbm\":%d,\"uptime_s\":%lu}",
        THERMIQ_FW_VERSION, __DATE__, __TIME__,
        running ? running->label : "unknown",
        update ? update->label : "none",
        otaStateName(running),
        static_cast<unsigned long>(update ? update->size : 0),
        s_mdnsHost,
        static_cast<int>(WiFi.RSSI()),
        uptimeS);

    httpd_resp_set_type(req, "application/json");
    httpd_resp_send(req, response, len);
    return ESP_OK;
}

void resumeBleScan() {
    auto* scan = NimBLEDevice::getScan();
    if (scan) {
        scan->start(0, nullptr, false);
    }
}

esp_err_t otaUploadReceive(httpd_req_t* req) {
    if (!checkRequestAuth(req)) {
        Serial.println("{\"status\":\"ota_rejected\",\"reason\":\"auth_failed\"}");
        httpd_resp_send_err(req, HTTPD_403_FORBIDDEN,
                            "Authentication required. Use: Authorization: Bearer <token>");
        return ESP_FAIL;
    }

    const esp_partition_t* update = esp_ota_get_next_update_partition(nullptr);
    if (!update) {
        httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR,
                            "No OTA partition available");
        return ESP_FAIL;
    }

    if (req->content_len <= 0 || static_cast<std::size_t>(req->content_len) > update->size) {
        Serial.printf("{\"status\":\"ota_rejected\",\"reason\":\"size\",\"bytes\":%d,\"max\":%lu}\n",
                      req->content_len, static_cast<unsigned long>(update->size));
        httpd_resp_send_err(req, HTTPD_400_BAD_REQUEST,
                            "Invalid firmware size for OTA partition");
        return ESP_FAIL;
    }

    Serial.printf("{\"status\":\"ota_started\",\"bytes\":%d,\"target\":\"%s\"}\n",
                  req->content_len, update->label);
    s_otaActive.store(true);

    // Pause BLE scanning during flash writes to avoid radio/cache contention.
    if (auto* scan = NimBLEDevice::getScan()) {
        scan->stop();
    }

    esp_ota_handle_t handle = 0;
    esp_err_t err = esp_ota_begin(update, OTA_WITH_SEQUENTIAL_WRITES, &handle);
    if (err != ESP_OK) {
        Serial.printf("{\"status\":\"ota_failed\",\"stage\":\"begin\",\"err\":%d}\n", int(err));
        s_otaActive.store(false);
        resumeBleScan();
        httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR, "OTA begin failed");
        return ESP_FAIL;
    }

    int total = 0;
    bool checkedMagic = false;
    while (total < req->content_len) {
        const int received = httpd_req_recv(req, s_otaRxBuf, sizeof(s_otaRxBuf));
        if (received <= 0) {
            if (received == HTTPD_SOCK_ERR_TIMEOUT) {
                continue;
            }
            Serial.printf("{\"status\":\"ota_failed\",\"stage\":\"recv\",\"bytes\":%d}\n", total);
            esp_ota_abort(handle);
            s_otaActive.store(false);
            resumeBleScan();
            httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR, "Receive error");
            return ESP_FAIL;
        }

        if (!checkedMagic) {
            checkedMagic = true;
            if (static_cast<std::uint8_t>(s_otaRxBuf[0]) != kEspImageMagic) {
                Serial.println("{\"status\":\"ota_rejected\",\"reason\":\"bad_magic\"}");
                esp_ota_abort(handle);
                s_otaActive.store(false);
                resumeBleScan();
                httpd_resp_send_err(req, HTTPD_400_BAD_REQUEST,
                                    "Invalid ESP32 image magic (expected 0xE9)");
                return ESP_FAIL;
            }
        }

        err = esp_ota_write(handle, s_otaRxBuf, static_cast<std::size_t>(received));
        if (err != ESP_OK) {
            Serial.printf("{\"status\":\"ota_failed\",\"stage\":\"write\",\"bytes\":%d,\"err\":%d}\n",
                          total, int(err));
            esp_ota_abort(handle);
            s_otaActive.store(false);
            resumeBleScan();
            httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR, "OTA write failed");
            return ESP_FAIL;
        }
        total += received;
    }

    err = esp_ota_end(handle);
    if (err != ESP_OK) {
        Serial.printf("{\"status\":\"ota_failed\",\"stage\":\"end\",\"err\":%d}\n", int(err));
        s_otaActive.store(false);
        resumeBleScan();
        httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR, "OTA validation failed");
        return ESP_FAIL;
    }

    err = esp_ota_set_boot_partition(update);
    if (err != ESP_OK) {
        Serial.printf("{\"status\":\"ota_failed\",\"stage\":\"set_boot\",\"err\":%d}\n", int(err));
        s_otaActive.store(false);
        resumeBleScan();
        httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR, "Set boot partition failed");
        return ESP_FAIL;
    }

    Serial.printf("{\"status\":\"ota_complete\",\"target\":\"%s\",\"bytes\":%d}\n",
                  update->label, total);

    char resp[160];
    const int respLen = std::snprintf(
        resp, sizeof(resp),
        "{\"status\":\"ok\",\"message\":\"OTA update successful. Rebooting...\",\"next_partition\":\"%s\"}",
        update->label);
    httpd_resp_set_type(req, "application/json");
    httpd_resp_send(req, resp, respLen);
    return ESP_OK;
}

esp_err_t otaUploadHandler(httpd_req_t* req) {
    const esp_err_t ret = otaUploadReceive(req);
    if (ret == ESP_OK) {
        vTaskDelay(pdMS_TO_TICKS(1000));
        esp_restart();
    }
    return ret;
}

}  // namespace

bool startOtaServer(const char* token, const char* mdnsHost, std::uint16_t port) {
    if (s_server) return true;
    s_otaToken = token;
    if (mdnsHost) {
        std::snprintf(s_mdnsHost, sizeof(s_mdnsHost), "%s", mdnsHost);
    }

    httpd_config_t config = HTTPD_DEFAULT_CONFIG();
    config.server_port = port;
    config.stack_size = kOtaHttpdStackSize;
    config.recv_wait_timeout = 30;

    const esp_err_t err = httpd_start(&s_server, &config);
    if (err != ESP_OK) {
        Serial.printf("{\"status\":\"ota_server_failed\",\"port\":%u,\"err\":%d}\n",
                      unsigned(port), int(err));
        s_server = nullptr;
        return false;
    }

    const httpd_uri_t statusUri = {
        .uri = "/ota/status",
        .method = HTTP_GET,
        .handler = otaStatusHandler,
        .user_ctx = nullptr,
    };
    const httpd_uri_t uploadUri = {
        .uri = "/ota",
        .method = HTTP_POST,
        .handler = otaUploadHandler,
        .user_ctx = nullptr,
    };
    httpd_register_uri_handler(s_server, &statusUri);
    httpd_register_uri_handler(s_server, &uploadUri);
    return true;
}

void pollOtaHealth(bool wifiConnected, bool bleScanning) {
    static bool initialized = false;
    static bool active = false;
    static OtaHealthState state{};
    static const OtaHealthConfig cfg{};

    if (!initialized) {
        initialized = true;
        const esp_partition_t* running = esp_ota_get_running_partition();
        esp_ota_img_states_t imgState{};
        if (running && esp_ota_get_state_partition(running, &imgState) == ESP_OK &&
            imgState == ESP_OTA_IMG_PENDING_VERIFY) {
            active = true;
            Serial.printf("{\"status\":\"ota_pending_verify\",\"partition\":\"%s\"}\n",
                          running->label);
        }
    }
    if (!active) return;

    const auto verdict = stepOtaHealth(state, cfg, wifiConnected, bleScanning, millis());
    if (verdict == OtaHealthVerdict::MarkValid) {
        active = false;
        const esp_err_t err = esp_ota_mark_app_valid_cancel_rollback();
        Serial.printf("{\"status\":\"%s\",\"reason\":\"%s\",\"err\":%d}\n",
                      err == ESP_OK ? "ota_confirmed" : "ota_confirm_failed",
                      state.reason, int(err));
    } else if (verdict == OtaHealthVerdict::Rollback) {
        active = false;
        Serial.printf("{\"status\":\"ota_rollback\",\"reason\":\"%s\"}\n", state.reason);
        esp_ota_mark_app_invalid_rollback_and_reboot();
    }
}

bool isOtaInProgress() {
    return s_otaActive.load();
}

}  // namespace thermiq

#endif
