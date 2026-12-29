idf_component_register(
    SRCS "jarvis_ota.c"
    INCLUDE_DIRS "include"
    REQUIRES app_update
    PRIV_REQUIRES jarvis_settings esp_http_client esp_app_format esp_timer esp_wifi mbedtls
)
