// baktraq bench testing (off by default, CONFIG_BAKTRAQ_TEST_CONSOLE): one-letter commands on the USB
// serial port, so the recorder can be exercised without pressing the button.
//   r  start or stop a recording      m  bookmark      s  print the state
//   u  send what is kept on the gadget now             d  delete what is kept on the gadget
//   p  print what the baktraq screen shows, as text (see firmware/tools/screen_shot.py)
#include "sdkconfig.h"

#if CONFIG_BAKTRAQ_TEST_CONSOLE
#include <cstdio>
#include <vector>

#include <driver/usb_serial_jtag.h>
#include <esp_log.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

#include "application.h"
#include "baktraq_find.h"
#include "baktraq_recorder.h"
#include "baktraq_screen.h"
#include "board.h"
#include "wifi_board.h"
#include "baktraq_store.h"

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
            auto& recorder = BaktraqRecorder::GetInstance();
            auto& store = BaktraqStore::GetInstance();
            if (c == 'r') {
                ESP_LOGI(TAG, "toggle recording");
                app.ToggleRecording();
            } else if (c == 'm' || c == 'k') {
                ESP_LOGI(TAG, "tap");
                app.BaktraqWake();
                app.BaktraqTap();
            } else if (c == 'l') {
                ESP_LOGI(TAG, "double tap");
                app.BaktraqWake();
                app.ToggleLoop();
            } else if (c == 'y') {
                ESP_LOGI(TAG, "triple tap");
                app.BaktraqReplay();
            } else if (c == 'w') {
                // Four taps: Wi-Fi set-up. The gadget leaves its Wi-Fi for this; restart it to get back.
                ESP_LOGI(TAG, "four taps");
                if (!app.IsRecording()) {
                    app.SetDeviceState(kDeviceStateWifiConfiguring);
                    static_cast<WifiBoard&>(Board::GetInstance()).EnterWifiConfigMode();
                }
            } else if (c == 'F') {
                // Fills the storage with stretches of a made-up loop, to try "the oldest makes room" without
                // waiting an hour. Delete it afterwards with d: it is not audio.
                std::vector<uint8_t> fake(160, 0x55);
                int stretches = 0;
                while (store.CleanSectors() > 60 && store.Create("filler", stretches * 4000, 60, true)) {
                    for (int i = 0; i < 4000; i++) {
                        if (i % 25 == 0 && store.CleanSectors() <= 50) {
                            break;
                        }
                        store.AppendPacket(fake.data(), fake.size());
                    }
                    store.Close();
                    stretches++;
                    vTaskDelay(1);
                }
                ESP_LOGI(TAG, "filled: %d stretches, %u clean sectors left", stretches, static_cast<unsigned>(store.CleanSectors()));
            } else if (c == 'u') {
                ESP_LOGI(TAG, "send what is kept");
                recorder.SendSoon();
            } else if (c == 'd') {
                store.DeleteAll();
                ESP_LOGI(TAG, "deleted what was kept");
            } else if (c == 'p') {
                std::vector<uint8_t> pixels;
                int width = 0, height = 0;
                if (!BaktraqScreen::GetInstance().Snapshot(pixels, width, height)) {
                    ESP_LOGI(TAG, "the baktraq screen is not showing");
                } else {
                    // One line of hex per row of pixels: slow, but nothing to decode but hex.
                    printf("\nBAKTRAQ-SCREEN %d %d\n", width, height);
                    std::vector<char> row(static_cast<size_t>(width) * 4 + 1);
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width * 2; x++) {
                            snprintf(&row[static_cast<size_t>(x) * 2], 3, "%02x", pixels[static_cast<size_t>(y) * width * 2 + x]);
                        }
                        printf("%s\n", row.data());
                        if (y % 16 == 15) {
                            vTaskDelay(pdMS_TO_TICKS(20));
                        }
                    }
                    printf("BAKTRAQ-SCREEN-END\n");
                }
            } else if (c == 's') {
                ESP_LOGI(TAG, "state=%d recording=%d seconds=%d receiver=%d network=%d sending=%d on_gadget=%d busy=%d",
                         static_cast<int>(app.GetDeviceState()), app.IsRecording() ? 1 : 0, recorder.Seconds(),
                         BaktraqRecorder::HasReceiver() ? 1 : 0, BaktraqNetworkUp() ? 1 : 0, recorder.IsSending() ? 1 : 0,
                         recorder.IsOnGadget() ? 1 : 0, recorder.IsBusy() ? 1 : 0);
                ESP_LOGI(TAG, "loop=%d looping=%d replaying=%d receiver_seen=%d keep_min=%d", recorder.IsLoop() ? 1 : 0,
                         app.IsLooping() ? 1 : 0, recorder.IsReplaying() ? 1 : 0, recorder.SecondsSinceReceiver(), recorder.KeepMinutes());
                ESP_LOGI(TAG, "storage ready=%d waiting=%d free_kb=%u of %u clean=%u longest_erase_ms=%d", store.Ready() ? 1 : 0,
                         store.Waiting(), static_cast<unsigned>(store.FreeBytes() / 1024), static_cast<unsigned>(store.TotalBytes() / 1024),
                         static_cast<unsigned>(store.CleanSectors()), store.LongestEraseMs());
                for (const auto& info : store.List()) {
                    ESP_LOGI(TAG, "kept: %s from=%u sectors=%u ended=%d age_known=%d ended_ago=%u loop=%d keep=%d", info.id.c_str(),
                             static_cast<unsigned>(info.from), static_cast<unsigned>(info.sectors), info.ended ? 1 : 0,
                             info.age_known ? 1 : 0, static_cast<unsigned>(info.ended_ago), info.loop ? 1 : 0, info.keep ? 1 : 0);
                }
            }
        }
    }, "baktraq_test", 4096, nullptr, 1, nullptr);
    ESP_LOGI(TAG, "Test console ready: r hold, k tap, l double tap, y triple tap, w four taps, s state, u send, d delete, F fill, p screen");
}
#endif
