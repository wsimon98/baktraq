#!/bin/sh
# baktraq flasher for Linux. Sets up Python's esptool in a private folder next to this script, then runs the flasher.
#   ./flash.sh flash firmware.zip            update (keeps Wi-Fi and settings)
#   ./flash.sh flash firmware.zip --full     first install
#   ./flash.sh flash firmware.zip --dry-run  check only, touches nothing
#   ./flash.sh check                         is this the right gadget?
set -eu
here=$(cd "$(dirname "$0")" && pwd)
venv="$here/.venv"
py="$venv/bin/python"

if [ ! -x "$py" ]; then
    base=""
    for try in python3 python; do
        if command -v "$try" >/dev/null 2>&1 && "$try" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)' 2>/dev/null; then
            base=$try
            break
        fi
    done
    if [ -z "$base" ]; then
        echo "Python 3.10 or newer is needed. Install it with your package manager (for example: sudo apt install python3 python3-venv), then run this again."
        exit 3
    fi
    echo "First run: setting up the flashing tools (about a minute) ..."
    if ! "$base" -m venv "$venv"; then
        rm -rf "$venv"
        echo "Could not set up Python tools. On Debian or Ubuntu: sudo apt install python3-venv"
        exit 3
    fi
    if ! "$py" -m pip install --quiet --disable-pip-version-check 'esptool>=5,<6' 'esp-idf-nvs-partition-gen>=0.1,<1'; then
        rm -rf "$venv"
        echo "Could not download esptool. Check the internet connection and run this again."
        exit 3
    fi
fi

exec "$py" "$here/baktraq_flash.py" "$@"
