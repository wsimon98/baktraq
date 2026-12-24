#ifndef BAKTRAQ_FIND_H
#define BAKTRAQ_FIND_H

// Finding the receiver when the gadget was told "auto" instead of an address (docs/protocol.md).

#include <atomic>
#include <string>
#include <vector>

void BaktraqFindBegin();                          // once, early
std::vector<std::string> BaktraqFindReceivers(const std::atomic<bool>* recording = nullptr);  // phones announcing _baktraq._tcp on this network; takes about 2 s
std::string BaktraqGatewayReceiver();             // the network's gateway: the phone, when we are on its hotspot
bool BaktraqNetworkUp();                          // Wi-Fi is joined and has an address

#endif  // BAKTRAQ_FIND_H
