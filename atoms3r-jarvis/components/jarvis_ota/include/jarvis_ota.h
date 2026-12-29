/**
 * Aggiornamento del firmware via WiFi.
 *
 * Il wakeword-server manda {"type":"ota_update","path","sha256","size"} sul WebSocket;
 * il device scarica l'immagine dallo STESSO server (host:port delle impostazioni, mai un
 * URL arbitrario), la scrive nello slot libero, la verifica e riavvia.
 *
 * Rollback: al primo avvio il nuovo firmware e' "da confermare". Se entro
 * JARVIS_OTA_CONFIRM_TIMEOUT_S il server non risponde al suo hello, oppure se si
 * riavvia prima (crash), il bootloader torna alla versione precedente.
 */
#ifndef JARVIS_OTA_H
#define JARVIS_OTA_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#ifndef JARVIS_OTA_CONFIRM_TIMEOUT_S   // shorter in test/qemu
#define JARVIS_OTA_CONFIRM_TIMEOUT_S 180
#endif

typedef enum {
    JARVIS_OTA_IDLE = 0,
    JARVIS_OTA_RUNNING,
    JARVIS_OTA_REBOOTING,   // written and verified, about to restart
    JARVIS_OTA_FAILED,      // jarvis_ota_error() says why; the running firmware is untouched
} jarvis_ota_state_t;

/** Versione del firmware in esecuzione (PROJECT_VER in CMakeLists.txt). */
const char *jarvis_ota_version(void);

/** Da chiamare all'inizio di app_main: arma il rollback se l'immagine e' da confermare. */
void jarvis_ota_boot_guard(void);

/** Il server ha risposto: il firmware funziona. Leggera, da qualsiasi task. */
void jarvis_ota_confirm(void);

/**
 * Richiesta arrivata dal server (handler WS): la salva soltanto.
 * @return false se i campi non sono validi o un aggiornamento e' gia' in corso
 */
bool jarvis_ota_request(const char *path, const char *sha256_hex, int size);

/** main_task: c'e' una richiesta da avviare? (la consuma) */
bool jarvis_ota_take_request(void);

/** main_task: avvia il download in un task dedicato. */
bool jarvis_ota_start(void);

jarvis_ota_state_t jarvis_ota_state(void);
int jarvis_ota_percent(void);
const char *jarvis_ota_error(void);

/** Dopo JARVIS_OTA_FAILED: torna pronto per un'altra richiesta. */
void jarvis_ota_reset(void);

#ifdef __cplusplus
}
#endif

#endif // JARVIS_OTA_H
