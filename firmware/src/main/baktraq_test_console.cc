// baktraq bench testing (off by default, CONFIG_BAKTRAQ_TEST_CONSOLE): one-letter commands on the USB
// serial port, so the recorder can be exercised without pressing the button.
//   r  start or stop a recording      m  bookmark      s  print the state
#include "sdkconfig.h"

#if CONFIG_BAKTRAQ_TEST_CONSOLE
#include <driver/usb_serial_jtag.h>
#include <esp_log.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

#include "application.h"
#include "baktraq_recorder.h"

#define TAG "BaktraqTest"

void StartBaktraqTestConsole() {
    usb_serial_jtag_driver_config_t config = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    if (!usb_serial_jtag_is_driver_installed() && usb_serial_jtag_driver_install(&config) != ESP_OK) {
        ESP_LOGW(TAG, "No USB serial driver, test console off");
        return;
    }
    xTaskCreate([](void*) {
        uint8_t c = 0;
        while (true) {
            if (usb_serial_jtag_read_bytes(&c, 1, pdMS_TO_TICKS(1000)) != 1) {
                continue;
            }
            auto& app = Application::GetInstance();
            if (c == 'r') {
                ESP_LOGI(TAG, "toggle recording");
                app.ToggleRecording();
            } else if (c == 'm') {
                ESP_LOGI(TAG, "bookmark");
                app.MarkRecording();
            } else if (c == 's') {
                ESP_LOGI(TAG, "state=%d recording=%d seconds=%d receiver=%d", static_cast<int>(app.GetDeviceState()),
                         app.IsRecording() ? 1 : 0, BaktraqRecorder::GetInstance().Seconds(),
                         BaktraqRecorder::HasReceiver() ? 1 : 0);
            }
        }
    }, "baktraq_test", 4096, nullptr, 1, nullptr);
    ESP_LOGI(TAG, "Test console ready: r, m, s");
}
#endif
