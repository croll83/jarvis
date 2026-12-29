/**
 * =============================================================================
 * JARVIS AtomS3R - Main Application (ESP-IDF C++)
 * =============================================================================
 *
 * Firmware per AtomS3R che:
 * - Legge MAC address come device_id
 * - Recupera configurazione dal server (friendly_name, location)
 * - Mantiene WebSocket persistente verso il server (audio + controllo)
 * - Ascolta wake word "Jarvis" (microWakeWord TFLite)
 * - Audio streaming via Opus su WebSocket persistente
 * - Supporta trigger_listen dal server (multi-turn, enrollment)
 * - Mostra stato su display TFT 128x128
 * - Gestisce DND mode con click sul display
 *
 * Hardware: M5Stack AtomS3R (ESP32-S3-PICO-1-N8R8)
 * - ESP32-S3 + 8MB PSRAM OPI
 * - Display TFT 128x128 (ST7789)
 * - Atomic Echo Base: ES8311 codec + NS4150B amp
 * - Bottone (GPIO41)
 */

#include <cstdio>
#include <cstring>
#include <ctime>

extern "C" {
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/event_groups.h"
#include "esp_system.h"
#include "esp_wifi.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_sntp.h"
#include "nvs_flash.h"
#include "driver/gpio.h"

#include "jarvis_config.h"
#include "jarvis_display.h"
#include "jarvis_codec.h"
#include "jarvis_audio.h"
#include "jarvis_network.h"
#include "jarvis_speaker.h"
#include "jarvis_ws_audio.h"
#include "jarvis_duplex_policy.h"
#include "jarvis_live_wake_policy.h"
#include "jarvis_ota.h"
#include "jarvis_settings.h"
}

static const char *TAG = "JARVIS";

// =============================================================================
// GLOBAL STATE
// =============================================================================

static device_state_t current_state = STATE_IDLE;
static bool dnd_mode = false;

// NVS helpers for persistence across reboots
#define NVS_NAMESPACE "jarvis"
#define NVS_KEY_DND      "dnd_mode"
#define NVS_KEY_ROTATION "rotation"

static void save_dnd_to_nvs(bool enabled) {
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_u8(h, NVS_KEY_DND, enabled ? 1 : 0);
        nvs_commit(h);
        nvs_close(h);
    }
}

static bool load_dnd_from_nvs(void) {
    nvs_handle_t h;
    uint8_t val = 0;
    if (nvs_open(NVS_NAMESPACE, NVS_READONLY, &h) == ESP_OK) {
        nvs_get_u8(h, NVS_KEY_DND, &val);
        nvs_close(h);
    }
    return val != 0;
}

static void save_rotation_to_nvs(bool rotated) {
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_u8(h, NVS_KEY_ROTATION, rotated ? 1 : 0);
        nvs_commit(h);
        nvs_close(h);
    }
}

static bool load_rotation_from_nvs(void) {
    nvs_handle_t h;
    uint8_t val = 0;
    if (nvs_open(NVS_NAMESPACE, NVS_READONLY, &h) == ESP_OK) {
        nvs_get_u8(h, NVS_KEY_ROTATION, &val);
        nvs_close(h);
    }
    return val != 0;
}

// Device configuration (from server)
static device_config_t device_config = {};
static bool config_loaded = false;

// Timing
static int64_t last_display_update = 0;
static int64_t last_temp_fetch = 0;
// busy_state_start removed — no more HTTP polling, state comes via WS

// Cached data
static float cached_temperature = -99.0f;
static int current_hour = 0;
static int current_minute = 0;

// Error state auto-clear
static int64_t error_clear_time = 0;

// Screensaver
static int64_t last_activity_time = 0;
static bool screensaver_active = false;
static int64_t screensaver_start_time = 0;

// Deferred display update flag (avoids SPI race between ws_audio task and main task)
static volatile bool display_state_dirty = false;
static volatile device_state_t display_state_value = STATE_IDLE;

// Deferred wake word flag (wake callback runs in afe_detect_task, must not block it)
static volatile bool wake_word_pending = false;

// Deferred server-side wake detected flag (from wakeword-server via WS)
static volatile bool server_wake_pending = false;

// Deferred remote-trigger listen flag (set by WS control callback, processed in main_task)
static volatile bool remote_trigger_pending = false;
static volatile bool remote_trigger_silent = true;

// Deferred tts_done flag (set by WS tts_done callback, processed in main_task)
static volatile bool tts_done_pending = false;

// Deferred config_update flag (set by WS config_update callback, processed in main_task)
static volatile bool config_update_pending = false;
static volatile float config_new_sensitivity = 0.82f;

// Live session display tracking (synced from jarvis_ws_audio in main_task)
static bool live_session_display_active = false;

// Full-duplex live session (Voice Live Hub) tracking, synced like the above
static bool duplex_display_active = false;
static int64_t last_duplex_frame = 0;

// Live request pending (wake word or tap -> Gemini Live): "connecting" view
static bool connecting_display_active = false;
static int64_t last_connecting_frame = 0;
#define CONNECTING_DISPLAY_FRAME_MS  50   // ~20 FPS spinner

// Forward declarations
static void on_wake_word_detected(void);
static void activate_listening(bool silent);
static void handle_short_press(void);
static void handle_double_tap(void);
static void handle_long_press(void);
static void handle_triple_tap(void);
static void on_session_done(bool success);
static void on_remote_trigger(bool silent);
static void on_tts_done(void);
static void on_config_update_ws(float wake_word_sensitivity);
static void on_server_wake_detected(void);
static void reset_activity_timer(void);
static void sync_duplex_mode(void);
static bool handle_live_pending_gesture(live_gesture_t gesture);
static bool try_live_tap(void);

// Helper: update state and notify server
static void set_state(device_state_t new_state) {
    reset_activity_timer();
    current_state = new_state;
    jarvis_display_set_state(new_state);

    // Notify server via persistent WS
    const char *state_str = "unknown";
    switch (new_state) {
        case STATE_IDLE:       state_str = "idle"; break;
        case STATE_LISTENING:  state_str = "listening"; break;
        case STATE_PROCESSING: state_str = "processing"; break;
        case STATE_BUSY:       state_str = "busy"; break;
        case STATE_DND:        state_str = "dnd"; break;
        case STATE_ERROR:      state_str = "error"; break;
    }
    jarvis_ws_audio_send_state(state_str);
}

// Helper: reset inactivity timer (exits screensaver if active)
static void reset_activity_timer(void) {
    last_activity_time = esp_timer_get_time() / 1000;
    if (screensaver_active) {
        screensaver_active = false;
        jarvis_display_screensaver_stop();
        jarvis_display_update();  // Restore IDLE display
        ESP_LOGI(TAG, "Screensaver exited (activity)");
    }
}

// DND state, mirrored to the WS module (it acks wake_detected{live} with "dnd")
static void set_dnd(bool enabled) {
    dnd_mode = enabled;
    jarvis_ws_audio_set_dnd(enabled);
}

// =============================================================================
// SNTP TIME SYNC
// =============================================================================

static bool sntp_initialized = false;

static void init_sntp(void) {
    ESP_LOGI(TAG, "Initializing SNTP...");
    setenv("TZ", "CET-1CEST,M3.5.0,M10.5.0/3", 1);
    tzset();
    esp_sntp_setoperatingmode(ESP_SNTP_OPMODE_POLL);
    esp_sntp_setservername(0, "pool.ntp.org");
    esp_sntp_setservername(1, "time.google.com");
    esp_sntp_init();
    sntp_initialized = true;
    ESP_LOGI(TAG, "SNTP initialized");
}

static void update_local_time(void) {
    time_t now;
    struct tm timeinfo;
    time(&now);
    localtime_r(&now, &timeinfo);
    if (timeinfo.tm_year > (2024 - 1900)) {
        current_hour = timeinfo.tm_hour;
        current_minute = timeinfo.tm_min;
    }
}

// =============================================================================
// BUTTON HANDLER (single tap, double tap, triple-tap, long press)
// =============================================================================
//
// State machine:
//   button_down → start hold timer
//   button_held > 800ms → LONG PRESS (DND toggle), consume gesture
//   button_up (< 800ms) → tap_count++
//     tap_count == 3 within 600ms → TRIPLE TAP (rotate display)
//     no more taps within 300ms:
//       tap_count == 2 → DOUBLE TAP (speaker stop)
//       tap_count == 1 → SINGLE TAP (activate/stop listening)
//   During a full-duplex live session: single tap silences Jarvis, double tap
//   ends the session, long press ends it and then toggles DND, triple tap unchanged.
//   Single tap in idle (fw 5.3): asks for the live session (live_start, tap), the
//   classic activation stays as its fallback (jarvis_live_wake_policy.h).
//   While a live request is pending ("connecting"): single tap = classic activation,
//   double tap = cancel + speaker stop, long press = cancel + DND, triple tap unchanged.
//

#define LONG_PRESS_MS       800
#define MULTI_TAP_WINDOW_MS 300   // Max ms between consecutive taps
#define TRIPLE_TAP_COUNT    3
#define TAP_DEBOUNCE_MS     50    // Ignore taps shorter than this

static bool button_was_pressed = false;
static int64_t button_press_start = 0;
static bool long_press_handled = false;

// Multi-tap state
static int tap_count = 0;
static int64_t first_tap_time = 0;
static int64_t last_tap_time = 0;

// Deferred tap flag (processed in main_task after MULTI_TAP_WINDOW_MS)
static volatile bool tap_pending = false;
static int64_t tap_deadline = 0;

static void handle_button_down(void) {
    reset_activity_timer();
    if (!button_was_pressed) {
        button_was_pressed = true;
        button_press_start = esp_timer_get_time() / 1000;
        long_press_handled = false;
    }
    if (!long_press_handled) {
        int64_t held_ms = (esp_timer_get_time() / 1000) - button_press_start;
        if (held_ms >= LONG_PRESS_MS) {
            long_press_handled = true;
            // Long press cancels any pending tap sequence
            tap_count = 0;
            tap_pending = false;
            handle_long_press();
        }
    }
}

static void handle_button_up(void) {
    if (!button_was_pressed) return;
    int64_t held_ms = (esp_timer_get_time() / 1000) - button_press_start;
    button_was_pressed = false;
    if (long_press_handled) return;
    if (held_ms < TAP_DEBOUNCE_MS) return;

    int64_t now = esp_timer_get_time() / 1000;

    // Check if this tap is within the multi-tap window
    if (tap_count > 0 && (now - last_tap_time) > MULTI_TAP_WINDOW_MS) {
        // Previous tap sequence expired — that was a single tap we missed
        // (shouldn't happen because main_task processes the deadline, but safety)
        tap_count = 0;
    }

    tap_count++;
    last_tap_time = now;
    if (tap_count == 1) {
        first_tap_time = now;
    }

    if (tap_count >= TRIPLE_TAP_COUNT) {
        // Triple tap detected!
        ESP_LOGI(TAG, ">>> TRIPLE TAP DETECTED! <<< (rotate display)");
        tap_count = 0;
        tap_pending = false;
        handle_triple_tap();
        return;
    }

    // Set deadline for single/double-tap (wait for more taps)
    tap_pending = true;
    tap_deadline = now + MULTI_TAP_WINDOW_MS;
}

// Minimum time (ms) to wait after activation before allowing button-stop.
static int64_t activation_time = 0;
#define MIN_SESSION_LIFETIME_MS  1000

// Full-duplex live session: single tap silences Jarvis, double tap ends the
// session, long press ends it and then toggles DND as today (jarvis_duplex_policy.h).
// Returns true if the gesture is fully handled.
static bool handle_duplex_gesture(duplex_gesture_t gesture) {
    duplex_button_action_t action = duplex_button_action(gesture, jarvis_ws_audio_is_duplex());
    if (action == DUPLEX_BTN_AS_TODAY) return false;
    if (action == DUPLEX_BTN_INTERRUPT) {
        jarvis_ws_audio_interrupt_duplex();
        return true;
    }

    ESP_LOGI(TAG, "Button (gesture=%d) during duplex live session - ending session", (int)gesture);
    jarvis_ws_audio_end_duplex("button");
    sync_duplex_mode();  // Leave the duplex view now, before any state change below
    return action == DUPLEX_BTN_END;
}

static void handle_short_press(void) {
    ESP_LOGI(TAG, "Short press detected!");

    // Full-duplex live session: single tap silences Jarvis (no listening toggle)
    if (handle_duplex_gesture(DUPLEX_GESTURE_SINGLE_TAP)) return;

    // Live request pending: the tap is the classic activation of today
    if (handle_live_pending_gesture(LIVE_GESTURE_SINGLE_TAP)) return;

    // If WS audio session is active, stop it (but only after minimum lifetime)
    if (jarvis_ws_audio_is_active()) {
        int64_t now = esp_timer_get_time() / 1000;
        int64_t elapsed = now - activation_time;
        if (elapsed < MIN_SESSION_LIFETIME_MS) {
            ESP_LOGW(TAG, "Button ignored - WS session in progress (%lldms < %dms)",
                     elapsed, MIN_SESSION_LIFETIME_MS);
            return;
        }
        ESP_LOGI(TAG, "Button during WS session - stopping");
        jarvis_ws_audio_stop_session();
        return;
    }

    // If in DND, exit DND first then activate
    if (dnd_mode) {
        set_dnd(false);
        save_dnd_to_nvs(false);
        ESP_LOGI(TAG, "DND mode DISABLED (via button activate)");
        jarvis_audio_start_listening();
        jarvis_network_notify_dnd(device_config.device_id, false);
    }

    // If idle/busy/dnd/error/listening(stuck) -> manual activation
    if (current_state == STATE_IDLE || current_state == STATE_DND ||
        current_state == STATE_BUSY || current_state == STATE_ERROR ||
        (current_state == STATE_LISTENING && !jarvis_ws_audio_is_active())) {
        // Live session straight away when the server side has it on; otherwise
        // (older server, live off, WS down) the classic activation of today
        if (try_live_tap()) return;
        ESP_LOGI(TAG, ">>> MANUAL ACTIVATION (button) <<< (from state=%d)", current_state);
        activate_listening(false);  // Button press = not silent (play wake sound)
    }
}

static void handle_long_press(void) {
    ESP_LOGI(TAG, "Long press detected!");

    // Full-duplex live session: end it first, then toggle DND below
    handle_duplex_gesture(DUPLEX_GESTURE_LONG_PRESS);

    // Live request pending: give it up (live_session_end "button"), then DND below
    handle_live_pending_gesture(LIVE_GESTURE_LONG_PRESS);

    if (jarvis_ws_audio_is_active()) {
        int64_t now = esp_timer_get_time() / 1000;
        int64_t elapsed = now - activation_time;
        if (elapsed < MIN_SESSION_LIFETIME_MS) {
            ESP_LOGW(TAG, "Long press ignored - WS session in progress (%lldms < %dms)",
                     elapsed, MIN_SESSION_LIFETIME_MS);
            return;
        }
        ESP_LOGI(TAG, "Long press during WS session - stopping");
        jarvis_ws_audio_stop_session();
        return;
    }

    // Toggle DND mode
    set_dnd(!dnd_mode);
    save_dnd_to_nvs(dnd_mode);
    if (dnd_mode) {
        ESP_LOGI(TAG, "DND mode ENABLED");
        #ifdef USE_LOCAL_WAKEWORD
        jarvis_audio_stop_listening();
        #endif
        set_state(STATE_DND);
        jarvis_network_notify_dnd(device_config.device_id, true);
    } else {
        ESP_LOGI(TAG, "DND mode DISABLED");
        #ifdef USE_LOCAL_WAKEWORD
        jarvis_audio_start_listening();
        #endif
        set_state(STATE_IDLE);
        jarvis_network_notify_dnd(device_config.device_id, false);
    }
}

static void handle_double_tap(void) {
    ESP_LOGI(TAG, "🛑 DOUBLE TAP — SPEAKER STOP");

    // Full-duplex live session: double tap ends the session like a single tap
    // (no speaker_stop: the session end already stops the model speech)
    if (handle_duplex_gesture(DUPLEX_GESTURE_DOUBLE_TAP)) return;

    // Live request pending: drop it; the speaker_stop below tells the server
    handle_live_pending_gesture(LIVE_GESTURE_DOUBLE_TAP);

    // Flash red for visual feedback
    jarvis_display_flash_red();

    // Send speaker_stop to server via persistent WS
    jarvis_ws_audio_send_speaker_stop();

    // If we were in BUSY (waiting for TTS), go back to IDLE
    if (current_state == STATE_BUSY) {
        set_state(dnd_mode ? STATE_DND : STATE_IDLE);
    }
}

static void handle_triple_tap(void) {
    ESP_LOGI(TAG, "🔄 TRIPLE TAP — ROTATE DISPLAY");

    bool rotated = !jarvis_display_is_rotated();
    jarvis_display_set_rotation(rotated);
    save_rotation_to_nvs(rotated);
}

// =============================================================================
// LIVE FROM THE WAKE WORD / THE TAP (fw 5.3, design 19.3)
// =============================================================================
//
// Pending ("connecting"): wake_detected{live} acked "ok" by the WS module, or a
// tap that sent live_start. No activate_listening, no /speaker/suppress, no
// audio_start: the continuous mic stream goes on and the wakeword-server keeps
// it as the command said in the same breath. Exits:
//   live_session_start{duplex}  -> duplex session as today (WS module)
//   wake_detected (plain)       -> classic activation of today
//   live_declined               -> classic, or rest for duplicate/voice_gate
//   live_abort, WS lost         -> rest, silently
//   15 s without an exit        -> wake: live_session_end{"error"} + rest;
//                                  tap: classic activation
// current_state stays IDLE meanwhile (no "state" message, the server is in
// LIVE_PENDING); only the display shows the connecting view.

static void live_connecting_on(void) {
    reset_activity_timer();  // also leaves the screensaver
    if (current_state != STATE_IDLE) {
        set_state(STATE_IDLE);  // e.g. leftover BUSY/ERROR, or DND just left by the tap
    }
    connecting_display_active = true;
    last_connecting_frame = esp_timer_get_time() / 1000;
    jarvis_display_set_connecting(true);  // white flash first, never blocking
    jarvis_speaker_play_live_chirp();     // ~110 ms, non-blocking
}

static void live_connecting_off(void) {
    if (!connecting_display_active) return;
    connecting_display_active = false;
    jarvis_display_set_connecting(false);
}

static void live_to_rest(void) {
    live_connecting_off();
    ESP_LOGI(TAG, "Live request over - back to rest");
}

static void live_to_classic(void) {
    live_connecting_off();
    ESP_LOGI(TAG, ">>> LIVE FALLBACK: classic activation <<<");
    // A fast decline can land while the chirp still plays: the wake sound would be
    // skipped (speaker busy), so let the chirp (~110 ms) finish first
    jarvis_speaker_wait_done(200);
    activate_listening(false);  // wake sound, suppress, audio_start as today
}

// Gesture while a live request is pending. Returns true if fully handled.
static bool handle_live_pending_gesture(live_gesture_t gesture) {
    live_button_action_t action = live_pending_button_action(gesture, jarvis_ws_audio_live_pending());
    switch (action) {
        case LIVE_BTN_CLASSIC:
            // audio_start: the server sends live_cancel before relaying it
            if (!jarvis_ws_audio_live_cancel(NULL)) return false;
            ESP_LOGI(TAG, "Tap while connecting - classic activation");
            live_to_classic();
            return true;
        case LIVE_BTN_DROP_THEN_AS_TODAY:
            if (jarvis_ws_audio_live_cancel(NULL)) {
                ESP_LOGI(TAG, "Double tap while connecting - cancel");
                live_connecting_off();
            }
            return false;
        case LIVE_BTN_CANCEL_THEN_AS_TODAY:
            if (jarvis_ws_audio_live_cancel("button")) {
                ESP_LOGI(TAG, "Long press while connecting - cancel");
                live_connecting_off();
            }
            return false;
        default:
            return false;
    }
}

// Single tap at rest: live_start{trigger:"tap"} if the server side has live on
static bool try_live_tap(void) {
    bool at_rest = (current_state == STATE_IDLE || current_state == STATE_DND ||
                    current_state == STATE_ERROR);
    if (!jarvis_ws_audio_live_request_tap(at_rest)) return false;
    ESP_LOGI(TAG, ">>> TAP: LIVE REQUEST <<< (from state=%d)", current_state);
    error_clear_time = 0;
    live_connecting_on();
    return true;
}

// main_task: exits posted by the WS module, safety timeout, display sync
static void process_live(int64_t now) {
    ws_live_event_t ev;
    while (jarvis_ws_audio_live_next_event(&ev)) {
        switch (ev.type) {
            case WS_LIVE_EV_CONNECTING:
                if (jarvis_ws_audio_live_is_current(ev.gen)) {
                    ESP_LOGI(TAG, ">>> WAKE WORD: LIVE REQUEST (acked ok) <<<");
                    error_clear_time = 0;
                    live_connecting_on();
                }
                break;
            case WS_LIVE_EV_CLASSIC:
                if (jarvis_ws_audio_live_take(ev.gen)) live_to_classic();
                break;
            case WS_LIVE_EV_IDLE:
                if (jarvis_ws_audio_live_take(ev.gen)) live_to_rest();
                break;
            default:
                break;
        }
    }

    uint32_t gen = 0;
    uint8_t origin = LIVE_ORIGIN_WAKE;
    if (jarvis_ws_audio_live_expired(LIVE_PENDING_SAFETY_MS, &gen, &origin) &&
        jarvis_ws_audio_live_is_current(gen)) {
        ESP_LOGW(TAG, "Live request: no answer in %u ms (origin=%s)",
                 (unsigned)LIVE_PENDING_SAFETY_MS, origin == LIVE_ORIGIN_TAP ? "tap" : "wake");
        if (live_timeout_outcome((live_origin_t)origin) == LIVE_OUT_CLASSIC) {
            // Tap: classic activation; its audio_start makes the server cancel
            if (jarvis_ws_audio_live_take(gen)) live_to_classic();
        } else if (jarvis_ws_audio_live_cancel("error")) {
            live_to_rest();
        }
    }

    // Request ended inside the WS module (live_session_start: duplex view takes over)
    if (connecting_display_active && !jarvis_ws_audio_live_pending()) {
        live_connecting_off();
    }

    // Spinner animation
    if (connecting_display_active && !duplex_display_active &&
        now - last_connecting_frame >= CONNECTING_DISPLAY_FRAME_MS) {
        last_connecting_frame = now;
        jarvis_display_update();
    }
}

// =============================================================================
// CONFIG UPDATE CALLBACK
// =============================================================================

static void on_config_update(const char* friendly_name, const char* location_id) {
    bool changed = false;
    if (friendly_name && strcmp(device_config.friendly_name, friendly_name) != 0) {
        strncpy(device_config.friendly_name, friendly_name, sizeof(device_config.friendly_name) - 1);
        device_config.is_configured = true;
        changed = true;
    }
    if (location_id && strcmp(device_config.location_id, location_id) != 0) {
        strncpy(device_config.location_id, location_id, sizeof(device_config.location_id) - 1);
        changed = true;
    }
    if (changed) {
        jarvis_display_set_friendly_name(device_config.friendly_name);
        jarvis_display_update();
    }
}

// =============================================================================
// SPEAKER SUPPRESS TASK
// =============================================================================

static void suppress_speaker_task(void* arg) {
    char* device_id = (char*)arg;
    jarvis_network_suppress_speaker(device_id);
    vTaskDelete(NULL);
}

// =============================================================================
// ACTIVATION HANDLER (shared by wake word, button, and remote trigger)
// =============================================================================

static void activate_listening(bool silent) {
    // Duplex live session: mic already streams continuously, no turn to start
    if (jarvis_ws_audio_is_duplex()) {
        ESP_LOGW(TAG, "Activation ignored (duplex live session)");
        return;
    }

    if (dnd_mode) {
        ESP_LOGI(TAG, "Activation ignored (DND mode)");
        jarvis_ws_audio_send_state("dnd");
        return;
    }

    // Guard: don't activate if already in a session
    if (current_state == STATE_LISTENING || current_state == STATE_PROCESSING) {
        ESP_LOGW(TAG, "Activation ignored (already in state=%d)", current_state);
        return;
    }
    if (jarvis_ws_audio_is_active()) {
        ESP_LOGW(TAG, "Activation ignored (WS audio session active)");
        return;
    }

    ESP_LOGI(TAG, ">>> ACTIVATING (silent=%d) <<<", silent);

    if (!silent) {
        // Non-silent: flash + wake sound + speaker suppress
        jarvis_display_flash_white();
        jarvis_speaker_play_wake_sound();

        xTaskCreatePinnedToCore(
            suppress_speaker_task, "suppress_spk", 4096,
            (void*)device_config.device_id, 3, NULL, 1
        );

        jarvis_speaker_wait_done(500);
    } else {
        // Silent mode (multi-turn): play short beep as "speak now" feedback
        // No speaker suppress needed — user is already in conversation
        jarvis_speaker_play_listening_beep();
        jarvis_speaker_wait_done(200);
    }

    // Transition to LISTENING state
    set_state(STATE_LISTENING);

    // Stop wake word detection, enable raw audio streaming to ring buffer
    #ifdef USE_LOCAL_WAKEWORD
    jarvis_audio_stop_listening();
    jarvis_audio_set_streaming(true);
    #endif
    // Server-side mode: ring buffer is always-on, no need to toggle

    // Start audio session on persistent WS
    activation_time = esp_timer_get_time() / 1000;

    if (!jarvis_ws_audio_start_session()) {
        ESP_LOGE(TAG, "Failed to start WS audio session");
        #ifdef USE_LOCAL_WAKEWORD
        jarvis_audio_set_streaming(false);
        #endif
        set_state(STATE_ERROR);
        jarvis_display_set_error("WS audio failed");
        error_clear_time = esp_timer_get_time() / 1000 + 2000;
        #ifdef USE_LOCAL_WAKEWORD
        jarvis_audio_start_listening();
        #endif
    }
}

static void on_wake_word_detected(void) {
    ESP_LOGI(TAG, ">>> WAKE WORD 'JARVIS' DETECTED! <<<");
    activate_listening(false);  // Wake word = not silent (play sound)
}

// =============================================================================
// REMOTE TRIGGER CALLBACK (called from WS task context — lightweight!)
// =============================================================================

static void on_remote_trigger(bool silent) {
    remote_trigger_pending = true;
    remote_trigger_silent = silent;
}

// =============================================================================
// TTS DONE CALLBACK (called from WS task — set flag, main_task processes)
// =============================================================================

static void on_tts_done(void) {
    tts_done_pending = true;
}

// =============================================================================
// CONFIG UPDATE CALLBACK (called from WS task — set flag, main_task processes)
// =============================================================================

static void on_config_update_ws(float wake_word_sensitivity) {
    config_new_sensitivity = wake_word_sensitivity;
    config_update_pending = true;
}

// =============================================================================
// SERVER WAKE DETECTED CALLBACK (server-side wake word via WS)
// =============================================================================

static void on_server_wake_detected(void) {
    server_wake_pending = true;
}

// =============================================================================
// WS AUDIO SESSION DONE CALLBACK
// =============================================================================

static void on_session_done(bool success) {
    ESP_LOGI(TAG, "WS audio session done: %s (was state=%d)", success ? "OK" : "FAIL", current_state);

    // Stop streaming ring buffer (local MWW only — server-side keeps it always-on)
    #ifdef USE_LOCAL_WAKEWORD
    jarvis_audio_set_streaming(false);
    #endif

    // NOTE: This callback runs in ws_audio task (Core 0, pri 6).
    // Do NOT call jarvis_display_* here — it causes SPI bus race with main_task.
    // Just set state + dirty flag; main_task will update display safely.
    if (success) {
        current_state = STATE_BUSY;
        display_state_value = STATE_BUSY;
        ESP_LOGI(TAG, "State -> BUSY (display_dirty=true)");
    } else {
        current_state = STATE_ERROR;
        display_state_value = STATE_ERROR;
        error_clear_time = esp_timer_get_time() / 1000 + 2000;
        ESP_LOGI(TAG, "State -> ERROR (display_dirty=true)");
    }
    display_state_dirty = true;

    // Send state to server (safe from any context — just sets a JSON send flag)
    jarvis_ws_audio_send_state(success ? "busy" : "error");

    // Re-enable wake word listening (local MWW only)
    #ifdef USE_LOCAL_WAKEWORD
    if (!dnd_mode) {
        jarvis_audio_start_listening();
    }
    #endif
}

// =============================================================================
// NETWORK CALLBACKS
// =============================================================================

static void on_server_response(bool success, const char* message) {
    ESP_LOGI(TAG, "Server response: %s - %s", success ? "OK" : "FAIL", message);
}

// on_busy_state removed — no more HTTP polling, state transitions via WS

// =============================================================================
// INITIALIZATION
// =============================================================================

static void init_button(void) {
    gpio_config_t io_conf = {};
    io_conf.pin_bit_mask = (1ULL << BUTTON_PIN);
    io_conf.mode = GPIO_MODE_INPUT;
    io_conf.pull_up_en = GPIO_PULLUP_ENABLE;
    io_conf.pull_down_en = GPIO_PULLDOWN_DISABLE;
    io_conf.intr_type = GPIO_INTR_NEGEDGE;
    gpio_config(&io_conf);
}

static void init_nvs(void) {
    esp_err_t ret = nvs_flash_init();
    if (ret == ESP_ERR_NVS_NO_FREE_PAGES || ret == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        ret = nvs_flash_init();
    }
    ESP_ERROR_CHECK(ret);
}

// =============================================================================
// HEARTBEAT TASK (still uses HTTP for backward compat — config updates)
// =============================================================================

static void heartbeat_task(void* arg) {
    ESP_LOGI(TAG, "Heartbeat task started");
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(HEARTBEAT_INTERVAL_MS));
        if (!jarvis_network_is_connected()) continue;
        if (jarvis_ws_audio_is_active()) continue;

        device_config_t new_config = {};
        if (jarvis_network_send_heartbeat(device_config.device_id, jarvis_ota_version(), &new_config)) {
            if (new_config.friendly_name[0] != '\0' &&
                strcmp(new_config.friendly_name, device_config.friendly_name) != 0) {
                on_config_update(new_config.friendly_name, new_config.location_id);
            }
        }
    }
}

// =============================================================================
// FULL-DUPLEX LIVE SESSION SYNC (main_task context only)
// =============================================================================

static void sync_duplex_mode(void) {
    bool ws_duplex = jarvis_ws_audio_is_duplex();
    if (ws_duplex == duplex_display_active) return;

    duplex_display_active = ws_duplex;
    ESP_LOGI(TAG, "Duplex live session: %s", ws_duplex ? "ON" : "OFF");
    // LISTENING for the whole session: mic and speaker overlap, wake/trigger
    // activations are refused and the screensaver stays off.
    // Order avoids drawing one frame of the old view in between.
    if (ws_duplex) {
        jarvis_display_set_duplex(true);
        set_state(STATE_LISTENING);
    } else {
        set_state(dnd_mode ? STATE_DND : STATE_IDLE);
        jarvis_display_set_duplex(false);
    }
    last_duplex_frame = 0;
}

// =============================================================================
// FIRMWARE UPDATE (main_task context only)
// =============================================================================

// Returns true while the update owns the device: button, wake word and the normal
// display stay off. The mic stream goes on; the server sees "dnd" if it hears a wake.
static bool process_ota(void) {
    static jarvis_ota_state_t shown = JARVIS_OTA_IDLE;
    static int shown_percent = -1;

    if (jarvis_ota_take_request()) {
        bool at_rest = (current_state == STATE_IDLE || current_state == STATE_DND) &&
                       !jarvis_ws_audio_is_active() && !jarvis_ws_audio_is_duplex() &&
                       !jarvis_ws_audio_is_live_session() && !jarvis_ws_audio_live_pending();
        if (!at_rest) {
            ESP_LOGW(TAG, "Firmware update refused: device busy");
            jarvis_ws_audio_send_ota_status("busy", NULL);
            return false;
        }
        reset_activity_timer();  // also leaves the screensaver
        jarvis_ws_audio_set_dnd(true);
        jarvis_ws_audio_send_ota_status("started", NULL);
        jarvis_ota_start();
        shown_percent = -1;
    }

    jarvis_ota_state_t ota = jarvis_ota_state();
    if (ota == JARVIS_OTA_IDLE) {
        shown = ota;
        return false;
    }

    if (ota == JARVIS_OTA_FAILED) {
        ESP_LOGE(TAG, "Firmware update failed: %s", jarvis_ota_error());
        jarvis_ws_audio_send_ota_status("error", jarvis_ota_error());
        jarvis_display_show_message("Update failed");
        vTaskDelay(pdMS_TO_TICKS(2000));
        jarvis_ota_reset();
        shown = JARVIS_OTA_IDLE;
        // Drop what arrived meanwhile: it is stale by now
        wake_word_pending = false;
        server_wake_pending = false;
        remote_trigger_pending = false;
        button_was_pressed = false;
        tap_pending = false;
        tap_count = 0;
        jarvis_ws_audio_set_dnd(dnd_mode);
        reset_activity_timer();
        jarvis_display_update();
        return false;
    }

    if (ota == JARVIS_OTA_REBOOTING && shown != ota) {
        jarvis_ws_audio_send_ota_status("rebooting", NULL);
        jarvis_display_show_message("Restarting...");
    } else if (ota == JARVIS_OTA_RUNNING && jarvis_ota_percent() != shown_percent) {
        shown_percent = jarvis_ota_percent();
        char msg[20];
        snprintf(msg, sizeof(msg), "Update %d%%", shown_percent);
        jarvis_display_show_message(msg);
    }
    shown = ota;
    return true;
}

// =============================================================================
// MAIN TASK
// =============================================================================

static void main_task(void* arg) {
    ESP_LOGI(TAG, "Main task started");

    while (1) {
        if (process_ota()) {
            vTaskDelay(pdMS_TO_TICKS(20));
            continue;
        }

        int64_t now = esp_timer_get_time() / 1000;

        // Check button
        if (gpio_get_level((gpio_num_t)BUTTON_PIN) == 0) {
            handle_button_down();
        } else {
            handle_button_up();
        }

        // Deferred tap: fire after MULTI_TAP_WINDOW_MS with no more taps
        if (tap_pending && !button_was_pressed && now >= tap_deadline) {
            tap_pending = false;
            int final_count = tap_count;
            tap_count = 0;
            if (final_count >= 2) {
                handle_double_tap();
            } else {
                handle_short_press();
            }
        }

        // Process audio (wake word detection — now a no-op, detection via flag)
        jarvis_audio_process();

        // Deferred wake word activation (set by afe_detect_task callback — local MWW)
        if (wake_word_pending) {
            wake_word_pending = false;
            reset_activity_timer();
            ESP_LOGI(TAG, "Wake word flag processed by main_task");
            on_wake_word_detected();
        }

        // Deferred server-side wake word (set by WS wake_detected callback)
        if (server_wake_pending) {
            server_wake_pending = false;
            reset_activity_timer();
            ESP_LOGI(TAG, "Server wake_detected flag processed by main_task");
            on_wake_word_detected();
        }

        // Deferred remote trigger activation (set by WS control callback)
        if (remote_trigger_pending) {
            remote_trigger_pending = false;
            reset_activity_timer();
            bool silent = remote_trigger_silent;
            ESP_LOGI(TAG, "Remote trigger flag processed by main_task (silent=%d)", silent);
            activate_listening(silent);
        }

        // Deferred tts_done (server finished TTS playback → return to IDLE)
        if (tts_done_pending) {
            tts_done_pending = false;
            if (current_state == STATE_BUSY) {
                ESP_LOGI(TAG, "TTS done received - BUSY -> IDLE");
                set_state(dnd_mode ? STATE_DND : STATE_IDLE);
            } else {
                ESP_LOGD(TAG, "TTS done received but state=%d (ignored)", current_state);
            }
        }

        // Deferred config_update (server pushed new sensitivity via WS)
        if (config_update_pending) {
            config_update_pending = false;
            float new_sens = config_new_sensitivity;
            ESP_LOGI(TAG, "Config update: wake_word_sensitivity=%.2f", new_sens);
            jarvis_audio_set_sensitivity(new_sens);
        }

        // Sync live session display state from ws_audio module
        bool ws_live = jarvis_ws_audio_is_live_session();
        if (ws_live != live_session_display_active) {
            live_session_display_active = ws_live;
            jarvis_display_set_live_session(ws_live);
            ESP_LOGI(TAG, "Live session display: %s", ws_live ? "ON" : "OFF");
        }

        // Sync full-duplex live mode from ws_audio module
        sync_duplex_mode();

        // Live request from the wake word / the tap (after the duplex sync, so a
        // session that just started replaces the connecting view without a flicker)
        process_live(now);

        // Duplex view: one column of levels per frame (~14 fps)
        if (duplex_display_active && now - last_duplex_frame >= DUPLEX_DISPLAY_FRAME_MS) {
            last_duplex_frame = now;
            uint8_t jarvis_level = 0, user_level = 0;
            jarvis_ws_audio_get_duplex_levels(&jarvis_level, &user_level);
            jarvis_display_duplex_push(jarvis_level, user_level);
        }

        // Deferred display state update (from callbacks running in other tasks)
        if (display_state_dirty) {
            display_state_dirty = false;
            reset_activity_timer();
            current_state = display_state_value;
            ESP_LOGI(TAG, "Display dirty: setting state=%d", current_state);
            jarvis_display_set_state(current_state);
            if (current_state == STATE_ERROR) {
                jarvis_display_set_error("Session error");
            }
            jarvis_display_update();
        }

        // Screensaver: activate after inactivity (only in IDLE, not DND)
        if (!screensaver_active && current_state == STATE_IDLE && !duplex_display_active &&
            !connecting_display_active && last_activity_time > 0 && (now - last_activity_time > SCREENSAVER_TIMEOUT_MS)) {
            screensaver_active = true;
            screensaver_start_time = now;
            jarvis_display_screensaver_start();
            ESP_LOGI(TAG, "Screensaver activated (inactivity %llds)", (now - last_activity_time) / 1000);
        }

        // Screensaver: tick animation or auto-exit after duration
        if (screensaver_active) {
            if (now - screensaver_start_time > SCREENSAVER_DURATION_MS) {
                // Duration expired — exit screensaver, return to IDLE
                screensaver_active = false;
                jarvis_display_screensaver_stop();
                last_activity_time = now;  // Reset timer to prevent immediate re-trigger
                jarvis_display_update();
                ESP_LOGI(TAG, "Screensaver finished (duration)");
            } else {
                jarvis_display_screensaver_tick();
            }
        }

        // Update display in IDLE/DND (skip if screensaver is running)
        if (!screensaver_active && !duplex_display_active && !connecting_display_active &&
            (current_state == STATE_IDLE || current_state == STATE_DND)) {
            if (now - last_display_update > DISPLAY_UPDATE_IDLE_MS) {
                last_display_update = now;
                update_local_time();
                jarvis_display_set_time(current_hour, current_minute);
                jarvis_display_set_temperature(cached_temperature);
                jarvis_display_update();
            }
        }

        // Continuous display update for animations (duplex view has its own frame rate)
        if (!duplex_display_active &&
            (current_state == STATE_LISTENING || current_state == STATE_PROCESSING)) {
            jarvis_display_update();
        }

        // Busy state safety timeout (in case server never responds)
        // Note: with persistent WS, state transitions come via WebSocket,
        // but we keep a generous timeout as safety net
        // During live session, skip this timeout — orchestrator manages session lifecycle
        static int64_t busy_entered_at = 0;
        if (current_state == STATE_BUSY && !live_session_display_active) {
            if (busy_entered_at == 0) busy_entered_at = now;
            if (now - busy_entered_at > BUSY_STATE_TIMEOUT_MS) {
                ESP_LOGW(TAG, "BUSY safety timeout - returning to IDLE");
                set_state(dnd_mode ? STATE_DND : STATE_IDLE);
                busy_entered_at = 0;
            }
        } else {
            busy_entered_at = 0;
        }

        // Error state auto-clear
        if (current_state == STATE_ERROR && error_clear_time > 0 && now >= error_clear_time) {
            ESP_LOGI(TAG, "Error display timeout - returning to IDLE");
            error_clear_time = 0;
            set_state(dnd_mode ? STATE_DND : STATE_IDLE);
        }

        // Fetch temperature periodically
        if (now - last_temp_fetch > TEMP_REFRESH_MS) {
            last_temp_fetch = now;
            if (!jarvis_ws_audio_is_active() && !duplex_display_active &&
                !jarvis_ws_audio_live_pending() &&
                device_config.friendly_name[0] != '\0') {
                float new_temp;
                if (jarvis_network_fetch_temperature(device_config.friendly_name, &new_temp)) {
                    cached_temperature = new_temp;
                }
            }
        }

        vTaskDelay(pdMS_TO_TICKS(1));
    }
}

// =============================================================================
// APP MAIN
// =============================================================================

extern "C" void app_main(void) {
    ESP_LOGI(TAG, "=================================");
    ESP_LOGI(TAG, "JARVIS AtomS3R Starting...");
    ESP_LOGI(TAG, "Firmware: %s", jarvis_ota_version());
    ESP_LOGI(TAG, "(Persistent WS + Opus + microWakeWord)");
    ESP_LOGI(TAG, "=================================");

    // If this is the first boot after an OTA, from here on the rollback is armed
    jarvis_ota_boot_guard();

    // Initialize NVS
    init_nvs();
    vTaskDelay(pdMS_TO_TICKS(10));

    // Initialize button
    init_button();

    // Initialize display
    ESP_LOGI(TAG, "Initializing display...");
    if (!jarvis_display_init()) {
        ESP_LOGE(TAG, "Display init failed - continuing without display");
    }
    vTaskDelay(pdMS_TO_TICKS(50));

    jarvis_display_set_state(STATE_IDLE);
    jarvis_display_set_temperature(-99);
    jarvis_display_set_time(0, 0);
    jarvis_display_update();
    jarvis_display_show_message("Connecting...");
    vTaskDelay(pdMS_TO_TICKS(10));

    // WiFi, server and token of this house (partition written by the USB flash)
    if (!jarvis_settings_load()) {
        jarvis_display_show_message("NO CONFIG (USB)");
        ESP_LOGE(TAG, "House settings missing: flash them via USB - halting");
        while (1) vTaskDelay(pdMS_TO_TICKS(1000));
    }

    // Initialize network (WiFi). A router that is down is waited for, not a reason to halt
    if (!jarvis_network_init()) {
        ESP_LOGE(TAG, "No WiFi yet, waiting for it");
        jarvis_display_show_message("Waiting WiFi...");
        while (!jarvis_network_wait_connected(10000)) {}
        jarvis_display_show_message("Connecting...");
    }
    vTaskDelay(pdMS_TO_TICKS(10));

    // Get device MAC address
    if (!jarvis_network_get_device_id(device_config.device_id)) {
        jarvis_display_show_message("MAC ERROR");
        ESP_LOGE(TAG, "Failed to get MAC address - halting");
        while (1) vTaskDelay(pdMS_TO_TICKS(1000));
    }
    ESP_LOGI(TAG, "Device ID (MAC): %s", device_config.device_id);

    // Initialize codec (I2S, ES8311, amplifier) - MUST be before audio/speaker
    ESP_LOGI(TAG, "Initializing codec...");
    if (!jarvis_codec_init()) {
        jarvis_display_show_message("CODEC FAILED");
        ESP_LOGE(TAG, "Codec init failed - halting");
        while (1) vTaskDelay(pdMS_TO_TICKS(1000));
    }
    vTaskDelay(pdMS_TO_TICKS(10));

    // Initialize SNTP
    init_sntp();

    jarvis_display_show_message("Fetching config...");

    // Fetch configuration from server
    if (jarvis_network_fetch_config(device_config.device_id, &device_config)) {
        config_loaded = true;
        if (device_config.is_configured) {
            ESP_LOGI(TAG, "Device configured: %s @ %s",
                     device_config.friendly_name, device_config.location_id);
            jarvis_display_set_friendly_name(device_config.friendly_name);
        } else {
            ESP_LOGW(TAG, "Device not configured on server");
            char msg[32];
            snprintf(msg, sizeof(msg), "MAC: %s", device_config.device_id);
            jarvis_display_show_message(msg);
            vTaskDelay(pdMS_TO_TICKS(3000));
            jarvis_display_set_friendly_name("Not configured");
        }
    } else {
        ESP_LOGW(TAG, "Failed to fetch config - using defaults");
        jarvis_display_set_friendly_name("Offline");
    }
    vTaskDelay(pdMS_TO_TICKS(10));

    // Set network callbacks
    jarvis_network_set_callbacks(on_server_response, NULL);  // No busy polling — state via WS
    jarvis_network_set_config_callback(on_config_update);

    // Fetch initial temperature
    if (device_config.friendly_name[0] != '\0' && device_config.is_configured) {
        if (jarvis_network_fetch_temperature(device_config.friendly_name, &cached_temperature)) {
            ESP_LOGI(TAG, "Initial temperature: %.1f", cached_temperature);
        }
    }
    vTaskDelay(pdMS_TO_TICKS(10));

    // Initialize audio module (microWakeWord TFLite + ring buffer)
    ESP_LOGI(TAG, "Initializing audio + microWakeWord...");
    if (!jarvis_audio_init()) {
        jarvis_display_show_message("MIC FAILED");
        ESP_LOGE(TAG, "Audio init failed - halting");
        while (1) vTaskDelay(pdMS_TO_TICKS(1000));
    }
    vTaskDelay(pdMS_TO_TICKS(50));

    // Initialize speaker (uses codec for I2S TX)
    if (!jarvis_speaker_init()) {
        ESP_LOGW(TAG, "Speaker init failed - wake sound feedback disabled");
    }
    vTaskDelay(pdMS_TO_TICKS(10));

    // Initialize WS Audio module (Opus encoder/decoder)
    if (!jarvis_ws_audio_init()) {
        ESP_LOGW(TAG, "WS Audio init failed - voice streaming disabled");
    }
    vTaskDelay(pdMS_TO_TICKS(10));

    // Start persistent WebSocket connection (audio + control on single channel)
    ESP_LOGI(TAG, "Starting persistent WebSocket connection...");
    if (!jarvis_ws_audio_connect(device_config.device_id, on_session_done, on_remote_trigger)) {
        ESP_LOGW(TAG, "Persistent WS connect failed - will retry in background");
    }
    vTaskDelay(pdMS_TO_TICKS(10));

    // Register tts_done callback (server signals TTS playback complete → BUSY → IDLE)
    jarvis_ws_audio_set_tts_done_callback(on_tts_done);

    // Register config_update callback (server pushes new sensitivity from dashboard)
    jarvis_ws_audio_set_config_update_callback(on_config_update_ws);

    // Register wake_detected callback (server-side wake word from wakeword-server)
    jarvis_ws_audio_set_wake_detected_callback(on_server_wake_detected);

    // Set wake word callback (lightweight — just sets flag, main_task processes it)
    #ifdef USE_LOCAL_WAKEWORD
    jarvis_audio_set_wake_callback([]() {
        wake_word_pending = true;
    });
    #endif

    // Restore DND mode from NVS (persisted across reboots)
    set_dnd(load_dnd_from_nvs());
    if (dnd_mode) {
        ESP_LOGI(TAG, "DND mode RESTORED from NVS — staying silent");
        set_state(STATE_DND);
        jarvis_network_notify_dnd(device_config.device_id, true);
        // Don't start listening — DND means no wake word detection
    } else {
        // Start listening (wake word detection)
        jarvis_audio_start_listening();
        jarvis_display_set_state(STATE_IDLE);
    }

    // Restore display rotation from NVS (persisted across reboots)
    bool saved_rotation = load_rotation_from_nvs();
    if (saved_rotation) {
        ESP_LOGI(TAG, "Display rotation RESTORED from NVS — 180° mode");
        jarvis_display_set_rotation(true);
    }

    // Update display
    jarvis_display_set_time(current_hour, current_minute);
    jarvis_display_set_temperature(cached_temperature);

    ESP_LOGI(TAG, "=================================");
    ESP_LOGI(TAG, "JARVIS AtomS3R Ready!");
    ESP_LOGI(TAG, "Device ID: %s", device_config.device_id);
    if (device_config.is_configured) {
        ESP_LOGI(TAG, "Room: %s", device_config.friendly_name);
    }
    if (dnd_mode) {
        ESP_LOGI(TAG, "DND mode is ON");
    } else {
        ESP_LOGI(TAG, "Say 'Jarvis' to activate");
    }
    ESP_LOGI(TAG, "=================================");

    // Initialize screensaver inactivity timer
    last_activity_time = esp_timer_get_time() / 1000;

    // Create heartbeat task (still uses HTTP for config updates)
    xTaskCreatePinnedToCore(heartbeat_task, "heartbeat_task", 4096, NULL, 3, NULL, 1);

    // Create main task
    xTaskCreatePinnedToCore(main_task, "main_task", 8192, NULL, 5, NULL, 0);
}
