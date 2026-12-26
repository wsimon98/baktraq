#!/usr/bin/env python3
"""Shows the gadget's Wi-Fi set-up page in a browser without a gadget.

    python preview_setup_page.py            then open http://127.0.0.1:8765/  (and /done.html)

It serves the two pages in components/esp-wifi-connect/assets and answers the page's questions
(saved networks, networks in range, settings) with made-up data. Nothing is saved.
"""
import http.server
import json
from pathlib import Path

root = str(Path(__file__).resolve().parent.parent / "components" / "esp-wifi-connect" / "assets")


class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, body, ctype="application/json"):
        b = body if isinstance(body, bytes) else body.encode()
        self.send_response(200); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/": self.send(open(root + "/wifi_configuration.html", "rb").read(), "text/html; charset=utf-8")
        elif path == "/done.html": self.send(open(root + "/wifi_configuration_done.html", "rb").read(), "text/html; charset=utf-8")
        elif path == "/saved/list": self.send(json.dumps(["Home Wi-Fi", "Workshop"]))
        elif path == "/scan": self.send(json.dumps({"support_5g": False, "aps": [
            {"ssid": "Home Wi-Fi", "rssi": -48, "authmode": 3}, {"ssid": "Workshop", "rssi": -63, "authmode": 3},
            {"ssid": "Cafe guest", "rssi": -74, "authmode": 0}, {"ssid": "A neighbour with a very long network name indeed", "rssi": -86, "authmode": 3}]}))
        elif path == "/advanced/config": self.send(json.dumps({"rec_url": "auto", "rec_key_set": True, "max_tx_power": 80, "remember_bssid": False, "sleep_mode": False}))
        else: self.send("{}")
    def do_POST(self): self.send("{}")
if __name__ == "__main__":
    print("http://127.0.0.1:8765/")
    http.server.ThreadingHTTPServer(("127.0.0.1", 8765), H).serve_forever()
