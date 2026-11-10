cmake_minimum_required(VERSION 3.12)

# rest of your project
add_executable(pico_lorawan_otaa_temperature_led
    main.c
)

target_include_directories(pico_lorawan_otaa_temperature_led PRIVATE
    ${LORAMAC_NODE_PATH}/src/radio/sx126x
    ${LORAMAC_NODE_PATH}/src/boards/rp2040
    ${LORAMAC_NODE_PATH}/src/system
)

target_link_libraries(pico_lorawan_otaa_temperature_led pico_lorawan pico_stdlib hardware_gpio hardware_timer)

# enable usb output, disable uart output
pico_enable_stdio_usb(pico_lorawan_otaa_temperature_led 1)
pico_enable_stdio_uart(pico_lorawan_otaa_temperature_led 0)

# create map/bin/hex/uf2 file in addition to ELF.
#pico_add_extra_outputs(pico_lorawan_otaa_temperature_led)
