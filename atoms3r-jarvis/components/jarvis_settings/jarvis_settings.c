#include "jarvis_settings.h"

#include "esp_log.h"
#include "nvs.h"
#include "nvs_flash.h"

#define SETTINGS_PARTITION  "jcfg"
#define SETTINGS_NAMESPACE  "house"

static const char *TAG = "SETTINGS";

static jarvis_settings_t settings;

static bool read_str(nvs_handle_t h, const char *key, char *out, size_t size, bool required) {
    size_t len = size;
    esp_err_t err = nvs_get_str(h, key, out, &len);
    if (err != ESP_OK) {
        out[0] = '\0';
        if (required) ESP_LOGE(TAG, "Missing '%s': %s", key, esp_err_to_name(err));
    }
    return !required || out[0] != '\0';
}

bool jarvis_settings_load(void) {
    // Never erased here on errors: only the USB flash can write these values back
    esp_err_t err = nvs_flash_init_partition(SETTINGS_PARTITION);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Partition '%s' not readable: %s", SETTINGS_PARTITION, esp_err_to_name(err));
        return false;
    }

    nvs_handle_t h;
    err = nvs_open_from_partition(SETTINGS_PARTITION, SETTINGS_NAMESPACE, NVS_READONLY, &h);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "No house settings: %s", esp_err_to_name(err));
        return false;
    }

    bool ok = read_str(h, "ssid", settings.wifi_ssid, sizeof(settings.wifi_ssid), true);
    ok &= read_str(h, "password", settings.wifi_password, sizeof(settings.wifi_password), true);
    ok &= read_str(h, "host", settings.server_host, sizeof(settings.server_host), true);
    read_str(h, "token", settings.api_token, sizeof(settings.api_token), false);
    if (nvs_get_u16(h, "port", &settings.server_port) != ESP_OK) settings.server_port = 8200;
    nvs_close(h);

    if (ok) {
        ESP_LOGI(TAG, "House settings: ssid=%s server=%s:%u", settings.wifi_ssid,
                 settings.server_host, (unsigned)settings.server_port);
    }
    return ok;
}

const jarvis_settings_t *jarvis_settings_get(void) {
    return &settings;
}
