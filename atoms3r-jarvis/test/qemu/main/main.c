// Ogni mezzo secondo chiede al finto server cosa fare (vedi run.py):
//   "confirm" | "crash" | "reboot" | "ota <path> <sha256> <size>" | "wait"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_eth.h"
#include "esp_event.h"
#include "esp_http_client.h"
#include "esp_netif.h"
#include "esp_system.h"
#include "nvs_flash.h"
#include "jarvis_ota.h"
#include "jarvis_settings.h"

static void eth_up(void) {
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    esp_netif_config_t cfg = ESP_NETIF_DEFAULT_ETH();
    esp_netif_t *netif = esp_netif_new(&cfg);
    eth_mac_config_t mac_cfg = ETH_MAC_DEFAULT_CONFIG();
    eth_phy_config_t phy_cfg = ETH_PHY_DEFAULT_CONFIG();
    phy_cfg.autonego_timeout_ms = 100;
    esp_eth_config_t eth_cfg = ETH_DEFAULT_CONFIG(esp_eth_mac_new_openeth(&mac_cfg),
                                                  esp_eth_phy_new_dp83848(&phy_cfg));
    esp_eth_handle_t eth = NULL;
    ESP_ERROR_CHECK(esp_eth_driver_install(&eth_cfg, &eth));
    ESP_ERROR_CHECK(esp_netif_attach(netif, esp_eth_new_netif_glue(eth)));
    ESP_ERROR_CHECK(esp_eth_start(eth));
}

static int ask(char *out, int size) {
    const jarvis_settings_t *s = jarvis_settings_get();
    char path[128];
    snprintf(path, sizeof(path), "/hello?v=%s&state=%d&err=%s", jarvis_ota_version(),
             (int)jarvis_ota_state(), jarvis_ota_error());
    for (char *c = path; *c; c++) if (*c == ' ') *c = '_';
    esp_http_client_config_t cfg = { .host = s->server_host, .port = s->server_port, .path = path, .timeout_ms = 3000 };
    esp_http_client_handle_t c = esp_http_client_init(&cfg);
    int n = -1;
    if (esp_http_client_open(c, 0) == ESP_OK && esp_http_client_fetch_headers(c) >= 0) {
        n = esp_http_client_read_response(c, out, size - 1);
    }
    esp_http_client_cleanup(c);
    out[n > 0 ? n : 0] = '\0';
    return n;
}

void app_main(void) {
    jarvis_ota_boot_guard();
    ESP_ERROR_CHECK(nvs_flash_init());
    if (!jarvis_settings_load()) {
        printf("NO SETTINGS\n");
        return;
    }
    eth_up();
    while (1) {
        char cmd[256], path[96], sha[65];
        int size;
        vTaskDelay(pdMS_TO_TICKS(500));
        if (ask(cmd, sizeof(cmd)) <= 0) continue;
        if (jarvis_ota_state() == JARVIS_OTA_FAILED) jarvis_ota_reset();
        if (strcmp(cmd, "confirm") == 0) jarvis_ota_confirm();
        else if (strcmp(cmd, "crash") == 0) abort();
        else if (strcmp(cmd, "reboot") == 0) esp_restart();
        else if (sscanf(cmd, "ota %95s %64s %d", path, sha, &size) == 3 &&
                 jarvis_ota_request(path, sha, size) && jarvis_ota_take_request()) jarvis_ota_start();
    }
}
