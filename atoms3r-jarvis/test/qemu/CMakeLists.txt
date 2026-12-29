# Banco OTA in QEMU: i componenti veri (jarvis_ota, jarvis_settings, partitions.csv,
# bootloader con rollback) con una rete Ethernet emulata al posto di WiFi e WebSocket.
cmake_minimum_required(VERSION 3.16)
set(PROJECT_VER $ENV{TEST_VER})
set(EXTRA_COMPONENT_DIRS ../../components/jarvis_ota ../../components/jarvis_settings)
set(COMPONENTS main)
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
idf_build_set_property(COMPILE_DEFINITIONS "JARVIS_OTA_CONFIRM_TIMEOUT_S=8" APPEND)
project($ENV{TEST_PROJECT})
