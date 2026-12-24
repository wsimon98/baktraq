#include "baktraq_find.h"

#include <cstdio>

#include <esp_log.h>
#include <esp_netif.h>
#include <esp_wifi.h>
#include <mdns.h>

#define TAG "BaktraqFind"

namespace {
bool s_started = false;

bool StationAddress(esp_netif_ip_info_t& info) {
    esp_netif_t* netif = esp_netif_get_handle_from_ifkey("WIFI_STA_DEF");
    return netif != nullptr && esp_netif_is_netif_up(netif) && esp_netif_get_ip_info(netif, &info) == ESP_OK && info.ip.addr != 0;
}
}  // namespace

void BaktraqFindBegin() {
    esp_netif_ip_info_t info;
    if (s_started || !StationAddress(info)) {
        return;   // started the first time it is needed with the network up
    }
    if (mdns_init() != ESP_OK) {
        ESP_LOGW(TAG, "Local name look-up is not available");
        return;
    }
    s_started = true;
}

std::vector<std::string> BaktraqFindReceivers(const std::atomic<bool>* recording) {
    std::vector<std::string> found;
    BaktraqFindBegin();
    if (!s_started) {
        return found;
    }
    // In its deepest Wi-Fi power saving the gadget sleeps through most answers that are sent to everybody.
    // So: listen more often while asking, and ask first for an answer addressed to the gadget alone.
    wifi_ps_type_t before = WIFI_PS_NONE;
    bool lighter = esp_wifi_get_ps(&before) == ESP_OK && before == WIFI_PS_MAX_MODEM &&
                   esp_wifi_set_ps(WIFI_PS_MIN_MODEM) == ESP_OK;
    mdns_result_t* results = nullptr;
    esp_err_t err = mdns_query_generic(nullptr, "_baktraq", "_tcp", MDNS_TYPE_PTR, MDNS_QUERY_UNICAST, 1500, 6, &results);
    if (err != ESP_OK || results == nullptr) {
        results = nullptr;
        err = mdns_query_generic(nullptr, "_baktraq", "_tcp", MDNS_TYPE_PTR, MDNS_QUERY_MULTICAST, 2000, 6, &results);
    }
    // Back to deep power saving, unless a recording began meanwhile (it has set the level it needs).
    if (lighter && !(recording != nullptr && recording->load())) {
        esp_wifi_set_ps(before);
    }
    if (err != ESP_OK || results == nullptr) {
        ESP_LOGI(TAG, "No receiver answered on this network");
        return found;
    }
    for (mdns_result_t* r = results; r != nullptr; r = r->next) {
        for (mdns_ip_addr_t* a = r->addr; a != nullptr; a = a->next) {
            if (a->addr.type != ESP_IPADDR_TYPE_V4 || r->port == 0) {
                continue;
            }
            char url[64];
            snprintf(url, sizeof(url), "ws://" IPSTR ":%u/record/", IP2STR(&a->addr.u_addr.ip4), static_cast<unsigned>(r->port));
            found.emplace_back(url);
        }
    }
    mdns_query_results_free(results);
    ESP_LOGI(TAG, "Found %u receiver(s) on this network", static_cast<unsigned>(found.size()));
    return found;
}

std::string BaktraqGatewayReceiver() {
    esp_netif_ip_info_t info;
    if (!StationAddress(info) || info.gw.addr == 0) {
        return "";
    }
    char url[64];
    snprintf(url, sizeof(url), "ws://" IPSTR ":8750/record/", IP2STR(&info.gw));
    return url;
}

bool BaktraqNetworkUp() {
    esp_netif_ip_info_t info;
    return StationAddress(info);
}
