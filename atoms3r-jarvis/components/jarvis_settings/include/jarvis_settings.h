/**
 * Impostazioni della casa (WiFi, wakeword-server, token), lette dalla partizione
 * NVS "jcfg". La partizione si scrive solo via USB (tools/build.sh la genera da
 * houses/<casa>.env): il firmware non contiene credenziali, quindi lo stesso
 * binario OTA va bene per tutte le case.
 */
#ifndef JARVIS_SETTINGS_H
#define JARVIS_SETTINGS_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    char wifi_ssid[33];
    char wifi_password[65];
    char server_host[64];
    uint16_t server_port;
    char api_token[96];     // vuoto = nessun header Authorization
} jarvis_settings_t;

/** Legge la partizione. false = manca o e' incompleta (serve un flash USB). */
bool jarvis_settings_load(void);

/** Impostazioni caricate (stringhe vuote prima di jarvis_settings_load). */
const jarvis_settings_t *jarvis_settings_get(void);

#ifdef __cplusplus
}
#endif

#endif // JARVIS_SETTINGS_H
