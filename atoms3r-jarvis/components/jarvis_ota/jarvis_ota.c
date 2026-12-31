#include "jarvis_ota.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_app_desc.h"
#include "esp_app_format.h"
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_ota_ops.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "mbedtls/sha256.h"

#include "jarvis_settings.h"

static const char *TAG = "OTA";

#define OTA_CHUNK           4096
#define OTA_TASK_STACK      6144    // internal RAM: the flash writes need it there
#define OTA_HTTP_TIMEOUT_MS 15000   // no data for this long = give up
#define OTA_DESC_OFFSET     (sizeof(esp_image_header_t) + sizeof(esp_image_segment_header_t))

static volatile jarvis_ota_state_t state = JARVIS_OTA_IDLE;
static volatile bool request_pending = false;
static volatile bool confirmed = false;
static volatile int percent = 0;
static const char *volatile error = "";

static char req_path[96];
static char req_sha256[65];
static int req_size = 0;

const char *jarvis_ota_version(void) {
    return esp_app_get_description()->version;
}

// =============================================================================
// ROLLBACK
// =============================================================================

static void guard_task(void *arg) {
    int64_t deadline = esp_timer_get_time() + (int64_t)JARVIS_OTA_CONFIRM_TIMEOUT_S * 1000000;
    while (!confirmed) {
        if (esp_timer_get_time() > deadline) {
            ESP_LOGE(TAG, "No answer from the server in %d s: back to the previous firmware",
                     JARVIS_OTA_CONFIRM_TIMEOUT_S);
            esp_err_t err = esp_ota_mark_app_invalid_rollback_and_reboot();
            // Only returns on error (no valid app in the other slot): keep running this one
            ESP_LOGE(TAG, "Rollback not possible: %s", esp_err_to_name(err));
            vTaskDelete(NULL);
            return;
        }
        vTaskDelay(pdMS_TO_TICKS(200));
    }
    esp_err_t err = esp_ota_mark_app_valid_cancel_rollback();
    ESP_LOGI(TAG, "Firmware %s confirmed: %s", jarvis_ota_version(), esp_err_to_name(err));
    vTaskDelete(NULL);
}

void jarvis_ota_boot_guard(void) {
    const esp_partition_t *running = esp_ota_get_running_partition();
    esp_ota_img_states_t img = ESP_OTA_IMG_UNDEFINED;
    esp_ota_get_state_partition(running, &img);
    ESP_LOGI(TAG, "Running %s from %s (state %d)", jarvis_ota_version(), running->label, (int)img);
    if (img != ESP_OTA_IMG_PENDING_VERIFY) return;

    ESP_LOGW(TAG, "New firmware, to be confirmed within %d s", JARVIS_OTA_CONFIRM_TIMEOUT_S);
    if (xTaskCreate(guard_task, "ota_guard", 4096, NULL, 4, NULL) != pdPASS) {
        // Still unconfirmed: the next reset goes back to the previous firmware
        ESP_LOGE(TAG, "Guard task not created");
    }
}

void jarvis_ota_confirm(void) {
    confirmed = true;
}

// =============================================================================
// REQUEST
// =============================================================================

bool jarvis_ota_request(const char *path, const char *sha256_hex, int size) {
    if (!path || path[0] != '/' || strlen(path) >= sizeof(req_path)) return false;
    if (!sha256_hex || strlen(sha256_hex) != 64 || size <= 0) return false;
    if (state != JARVIS_OTA_IDLE || request_pending) return false;

    strcpy(req_path, path);
    strcpy(req_sha256, sha256_hex);
    req_size = size;
    request_pending = true;
    return true;
}

bool jarvis_ota_take_request(void) {
    if (!request_pending) return false;
    request_pending = false;
    return true;
}

// =============================================================================
// DOWNLOAD
// =============================================================================

// The image must be ours: a valid ESP image of another project would boot and
// never come back online (the rollback would save it, after 3 minutes)
static bool is_our_app(const uint8_t *data, int len) {
    if (len < (int)(OTA_DESC_OFFSET + sizeof(esp_app_desc_t))) return false;
    esp_app_desc_t desc;
    memcpy(&desc, data + OTA_DESC_OFFSET, sizeof(desc));
    if (desc.magic_word != ESP_APP_DESC_MAGIC_WORD) return false;
    if (strncmp(desc.project_name, esp_app_get_description()->project_name,
                sizeof(desc.project_name)) != 0) return false;
    ESP_LOGI(TAG, "New firmware: %.32s", desc.version);
    return true;
}

// Reads until buf is full or the body ends; <0 on error
static int read_chunk(esp_http_client_handle_t client, uint8_t *buf, int size) {
    int got = 0;
    while (got < size) {
        int n = esp_http_client_read(client, (char *)buf + got, size - got);
        if (n < 0) return n;
        if (n == 0) break;
        got += n;
    }
    return got;
}

// NULL = image written, verified and selected for the next boot
static const char *download_and_write(esp_http_client_handle_t client, uint8_t *buf) {
    const esp_partition_t *target = esp_ota_get_next_update_partition(NULL);
    if (!target) return "no ota slot";
    if (req_size > (int)target->size) return "image too big";

    if (esp_http_client_open(client, 0) != ESP_OK) return "connection failed";
    int64_t length = esp_http_client_fetch_headers(client);
    if (esp_http_client_get_status_code(client) != 200) return "http status";
    if (length != req_size) return "size mismatch";

    int len = read_chunk(client, buf, OTA_CHUNK);
    if (len <= 0) return "download failed";
    if (!is_our_app(buf, len)) return "not an atom firmware";

    esp_ota_handle_t ota = 0;
    if (esp_ota_begin(target, OTA_WITH_SEQUENTIAL_WRITES, &ota) != ESP_OK) return "ota begin";

    const char *err = NULL;
    int written = 0;
    mbedtls_sha256_context sha;
    mbedtls_sha256_init(&sha);
    mbedtls_sha256_starts(&sha, 0);
    while (len > 0) {
        mbedtls_sha256_update(&sha, buf, len);
        if (esp_ota_write(ota, buf, len) != ESP_OK) {
            err = "flash write";
            break;
        }
        written += len;
        percent = (int)((int64_t)written * 100 / req_size);
        len = read_chunk(client, buf, OTA_CHUNK);
    }
    uint8_t digest[32];
    mbedtls_sha256_finish(&sha, digest);
    mbedtls_sha256_free(&sha);

    if (!err && (len < 0 || written != req_size)) err = "download interrupted";
    if (!err) {
        char hex[65];
        for (int i = 0; i < 32; i++) snprintf(hex + i * 2, 3, "%02x", digest[i]);
        if (strcasecmp(hex, req_sha256) != 0) err = "sha256 mismatch";
    }
    if (err) {
        esp_ota_abort(ota);
        return err;
    }
    if (esp_ota_end(ota) != ESP_OK) return "image not valid";
    if (esp_ota_set_boot_partition(target) != ESP_OK) return "boot slot";
    return NULL;
}

static void ota_task(void *arg) {
    const jarvis_settings_t *cfg = jarvis_settings_get();
    wifi_ps_type_t saved_ps = WIFI_PS_MIN_MODEM;
    bool ps_changed = esp_wifi_get_ps(&saved_ps) == ESP_OK && esp_wifi_set_ps(WIFI_PS_NONE) == ESP_OK;

    const char *err = "out of memory";
    uint8_t *buf = malloc(OTA_CHUNK);
    esp_http_client_config_t http = {
        .host = cfg->server_host,
        .port = cfg->server_port,
        .path = req_path,
        .timeout_ms = OTA_HTTP_TIMEOUT_MS,
        .buffer_size = 2048,
    };
    esp_http_client_handle_t client = buf ? esp_http_client_init(&http) : NULL;
    if (client) {
        ESP_LOGI(TAG, "Downloading %s (%d bytes)", req_path, req_size);
        err = download_and_write(client, buf);
        esp_http_client_cleanup(client);
    }
    free(buf);

    if (err) {
        ESP_LOGE(TAG, "Update failed: %s", err);
        if (ps_changed) esp_wifi_set_ps(saved_ps);
        error = err;
        state = JARVIS_OTA_FAILED;
        vTaskDelete(NULL);
        return;
    }

    ESP_LOGI(TAG, "Update written, restarting");
    state = JARVIS_OTA_REBOOTING;
    vTaskDelay(pdMS_TO_TICKS(1500));  // main_task shows it and tells the server
    esp_restart();
}

bool jarvis_ota_start(void) {
    if (state != JARVIS_OTA_IDLE) return false;
    percent = 0;
    error = "";
    state = JARVIS_OTA_RUNNING;
    if (xTaskCreatePinnedToCore(ota_task, "ota", OTA_TASK_STACK, NULL, 4, NULL, 1) != pdPASS) {
        error = "no memory for the task";
        state = JARVIS_OTA_FAILED;
    }
    return true;
}

jarvis_ota_state_t jarvis_ota_state(void) { return state; }
int jarvis_ota_percent(void) { return percent; }
const char *jarvis_ota_error(void) { return error; }

void jarvis_ota_reset(void) {
    if (state == JARVIS_OTA_FAILED) state = JARVIS_OTA_IDLE;
}
