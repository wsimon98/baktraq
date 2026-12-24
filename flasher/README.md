# Flashing the gadget

A small tool that puts baktraq firmware on the gadget over USB. It works on Windows and Linux and wraps Espressif's `esptool`.

> **Status:** the tool is written and its checks are tested, but it has **not been tried on a real gadget yet**, and there is no public firmware bundle to flash yet. See [what is tested](#what-is-tested).

## What you need

- The gadget (ESP32-S3 with 16 MB of flash) and a USB **data** cable. Charge-only cables will not work.
- Python 3.10 or newer. On Windows get it from [python.org](https://www.python.org/downloads/) and tick "Add python.exe to PATH". On Linux it is usually there already (`sudo apt install python3 python3-venv` if not).
- A firmware bundle: one `.zip` file.

The first run downloads `esptool` into a private `.venv` folder next to the scripts. Nothing is installed system-wide.

## Windows

Open PowerShell in this folder.

```powershell
.\flash.ps1 check                              # is the right gadget plugged in?
.\flash.ps1 flash firmware.zip --dry-run       # check the bundle, show the plan, touch nothing
.\flash.ps1 flash firmware.zip --full          # first install
.\flash.ps1 flash firmware.zip                 # later updates
```

If PowerShell refuses to run the script, start it this way instead:

```powershell
powershell -ExecutionPolicy Bypass -File .\flash.ps1 flash firmware.zip --full
```

## Linux

```sh
chmod +x flash.sh
./flash.sh check
./flash.sh flash firmware.zip --dry-run
./flash.sh flash firmware.zip --full           # first install
./flash.sh flash firmware.zip                  # later updates
```

If it says permission denied on the port, add yourself to the `dialout` group, then log out and back in:

```sh
sudo usermod -aG dialout $USER
```

## First install or update?

| | Command | What is written | Wi-Fi and settings |
|---|---|---|---|
| **First install** | `flash firmware.zip --full` | Bootloader, partition table, boot selector, app, assets | Kept, unless you add `--erase-settings` |
| **Update** | `flash firmware.zip` | Boot selector, app, assets | Kept |

An update first reads the gadget's layout. If the gadget has never had baktraq on it, the tool stops and tells you to use `--full`.

## What the tool checks before it writes anything

1. Every file in the bundle matches its checksum.
2. Each part fits the place it is going to, and nothing overlaps.
3. The device on the port is an ESP32-S3.
4. It has 16 MB of flash.
5. You typed `yes` (skip with `--yes`).

If any check fails, nothing is written.

## Where things go

| Address | Part | Size limit |
|---|---|---|
| `0x0` | Bootloader | up to the partition table |
| `0x8000` | Partition table | 3 KB |
| `0x9000` | Settings (never written; only erased with `--erase-settings`) | 16 KB |
| `0xd000` | Boot selector | 8 KB |
| `0x20000` | App | 4 MB |
| `0x800000` | Assets (sounds, fonts, speech models) | 8 MB |

Flash settings: mode `dio`, 80 MHz, 16 MB.

## If something goes wrong

- **No gadget found:** try another cable or USB port. `flash.ps1 ports` (or `./flash.sh ports`) lists what the computer sees. Pick one yourself with `--port COM5` or `--port /dev/ttyACM0`.
- **Could not talk to the gadget:** hold its BOOT button while you plug it in, then run the command again.
- **Flashing failed part-way:** run the same command again. Add `--baud 115200` for a slower, steadier connection. A half-written gadget is not broken; it only needs a complete flash.
- **Plugging in or checking the gadget restarts it.** That is normal.

## What is tested

Tested without a gadget (`python -m unittest discover -s tests -v`, 13 tests):

- Bundles are built with the real addresses and flash settings.
- A damaged, missing, oversized or misaddressed file is refused, and so is a bundle for another chip.
- An update leaves the bootloader and partition table alone; a first install writes all five parts.
- Zip bundles work, and a zip that tries to write outside its folder is refused.
- Port choice, and reading the chip and flash size from `esptool`'s output.
- `esptool` 5.7 accepts the exact options the tool passes.
- `flash.ps1` was run on Windows 11 in dry-run mode.

**Not tested yet:** anything that talks to a real gadget (`check`, the layout read, the actual write, `--erase-settings`). `flash.sh` was run on Ubuntu only as far as its "install python3-venv" message, because that machine lacked the package; a full Linux run is still to do.

## For developers: making a bundle

After an ESP-IDF build:

```sh
python baktraq_flash.py make-bundle path/to/build firmware-0.1.0.zip --version 0.1.0
```

The bundle is five `.bin` files and a `manifest.json` with each file's address, size and SHA-256. Check that a build holds no private settings (Wi-Fi names, server addresses, keys) before sharing its bundle.
