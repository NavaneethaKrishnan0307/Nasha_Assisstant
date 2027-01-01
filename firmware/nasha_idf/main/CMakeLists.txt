idf_component_register(
    SRCS
        "main.cpp"
        "protocol.cpp"
        "wifi_manager.cpp"
        "relay_client.cpp"
        "audio_input.cpp"
        "audio_output.cpp"
        "wake_word.cpp"
        "sync_store.cpp"
        "anim_player.cpp"
        "tone_store.cpp"
        "http_server.cpp"
        "udp_audio_receiver.cpp"
        "lbra_audio_receiver.cpp"
        "display_ili9341.cpp"
        "lovebot_ui.cpp"
        "touch_xpt2046.cpp"
        "sd_store.cpp"
        "face_studio.cpp"
        "arcade_games.cpp"
        "telemetry_hub.cpp"
        "nasha_tiny_ai.cpp"
        "tiny_llama.cpp"
    INCLUDE_DIRS "."
    EMBED_FILES
        "wp_assets/spring.jpg"
        "wp_assets/summer.jpg"
        "wp_assets/monsoon.jpg"
        "wp_assets/autumn.jpg"
        "wp_assets/prewinter.jpg"
        "wp_assets/winter.jpg"
        "wp_assets/morning.jpg"
        "wp_assets/afternoon.jpg"
        "wp_assets/evening.jpg"
        "wp_assets/night.jpg"
        "wp_assets/midnight.jpg"
    REQUIRES
        nvs_flash
        esp_wifi
        esp_event
        esp_netif
        esp_http_client
        esp_http_server
        esp-tls
        mbedtls
        json
        driver
        esp_driver_usb_serial_jtag
        fatfs
        sdmmc
        vfs
        spiffs
        esp_partition
        freertos
        esp_websocket_client
        espressif__esp-sr
        espressif__esp_new_jpeg
)

spiffs_create_partition_image(garden "${CMAKE_CURRENT_SOURCE_DIR}/garden_assets" FLASH_IN_PROJECT)

set(LLM_BIN "${CMAKE_BINARY_DIR}/llm.bin")
add_custom_command(
    OUTPUT "${LLM_BIN}"
    COMMAND "${PYTHON}" "${CMAKE_CURRENT_SOURCE_DIR}/pack_llm.py"
            "${CMAKE_CURRENT_SOURCE_DIR}/llm_assets/stories260K.bin"
            "${CMAKE_CURRENT_SOURCE_DIR}/llm_assets/tok512.bin"
            "${LLM_BIN}"
    DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/pack_llm.py"
            "${CMAKE_CURRENT_SOURCE_DIR}/llm_assets/stories260K.bin"
            "${CMAKE_CURRENT_SOURCE_DIR}/llm_assets/tok512.bin"
    COMMENT "Packing XIP raw llama2.c image (llm.bin)"
    VERBATIM
)
add_custom_target(llm_image ALL DEPENDS "${LLM_BIN}")
