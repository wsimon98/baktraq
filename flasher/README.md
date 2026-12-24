# Flashing the gadget

A small tool that puts baktraq firmware on the gadget over USB. It works on Windows and Linux and wraps Espressif's `esptool`.

> **Status:** used on one real gadget from Windows: check, backup, a first install with settings, and a settings-only write all worked. There is no ready-made firmware bundle to download yet; [build one](../firmware/#building-it). See [what is tested](#what-is-tested).

## What you need

- The gadget (ESP32-S3 with 16 MB of flash) and a USB **data** cable. Charge-only cables will not work.
- Python 3.10 or newer. On Windows get it from [python.org](https://www.python.org/downloads/) and tick "Add python.exe to PATH". On Linux it is usually there already (`sudo apt install python3 python3-venv` if not).
- A firmware bundle: one `.zip` file.

The first run downloads Espressif's `esptool` and settings tool into a private `.venv` folder next to the scripts. Nothing is installed system-wide.

## Windows

Open PowerShell in this folder.

```powershell
.\flash.ps1 check                              # is the right gadget plugged in?
.\flash.ps1 flash firmware.zip --dry-run       # check the bundle, show the plan, touch nothing
.\flash.ps1 backup before.bin                  # optional: keep a copy of what is on the gadget now
.\flash.ps1 flash firmware.zip --full --setup my-setup.toml    # first install, with your Wi-Fi and receiver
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
./flash.sh backup before.bin
./flash.sh flash firmware.zip --full --setup my-setup.toml    # first install, with your Wi-Fi and receiver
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

An update first reads the gadget's layout. If the gadget has never had baktraq on it, or the new firmware uses another layout than the one on the gadget (0.3 does: it makes more room for kept audio), the tool stops and tells you to use `--full`. Settings are kept either way.

## Wi-Fi and receiver settings over USB

Copy [setup.example.toml](setup.example.toml) to a file of your own and fill it in:

```toml
wifi_name = "My Wi-Fi"
wifi_password = "its password"
receiver = "auto"                 # the phone app; or your server: "ws://192.168.1.50:8750/record/"
key = "this gadget's key"
```

Then either add `--setup my-setup.toml` to a `flash` command, or write only the settings and leave the firmware alone:

```
flash.ps1 setup my-setup.toml
```

- It **replaces** everything saved on the gadget: Wi-Fi networks, receiver, key, volume. The file may name a second network (`wifi2_name`, `wifi2_password`), for example your phone's hotspot.
- Your file holds your Wi-Fi password. Keep it out of shared folders. The tool never prints the password or the key, and the temporary files it builds from them are deleted when it finishes.
- You can also skip all this: with no saved Wi-Fi the gadget opens its own set-up hotspot.

## Backup

`backup <file>` reads the whole 16 MB of the gadget into one file and writes nothing to the gadget. It takes about five minutes. The file holds the gadget's saved Wi-Fi password and keys, so keep it private. To put a backup back, use `esptool write-flash 0 <file>`.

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
| `0x9000` | Settings (written only with `--setup` or `setup`; erased only with `--erase-settings`) | 16 KB |
| `0xd000` | Boot selector | 8 KB |
| `0x20000` | App | 4 MB |
| `0x410000` | Assets (sounds, fonts) | 1 MB |
| `0x510000` | Audio kept on the gadget. Never written by this tool | 11 MB |

Flash settings: mode `dio`, 80 MHz, 16 MB.

## If something goes wrong

- **No gadget found:** try another cable or USB port. `flash.ps1 ports` (or `./flash.sh ports`) lists what the computer sees. Pick one yourself with `--port COM5` or `--port /dev/ttyACM0`.
- **Could not talk to the gadget:** hold its BOOT button while you plug it in, then run the command again.
- **Flashing failed part-way:** run the same command again. Add `--baud 115200` for a slower, steadier connection. A half-written gadget is not broken; it only needs a complete flash.
- **Plugging in or checking the gadget restarts it.** That is normal.

## What is tested

Tested without a gadget (`python -m unittest discover -s tests -v`, 18 tests):

- Bundles are built with the real addresses and flash settings.
- A damaged, missing, oversized or misaddressed file is refused, and so is a bundle for another chip.
- An update leaves the bootloader and partition table alone; a first install writes all five parts.
- Zip bundles work, and a zip that tries to write outside its folder is refused.
- Port choice, and reading the chip and flash size from `esptool`'s output.
- `esptool` 5.7 accepts the exact options the tool passes.
- Settings files: good ones give the exact entries the gadget reads; bad ones are refused with a reason; the password and key never appear in the output.
- `flash.ps1` was run on Windows 11 in dry-run mode.

Tried on one real gadget, from Windows, on 24 December 2026:

- `ports` and `check` found it and named the chip and flash size.
- `backup` read all 16 MB.
- `flash --full --setup` wrote all five parts and the settings, each verified, and the gadget started on the new firmware and joined the Wi-Fi from the settings file.
- `setup` alone replaced the settings (several times) and the gadget used the new Wi-Fi and receiver each time, including `receiver = "auto"`.
- `flash` without `--full` updated the app and assets (three times, once together with `--setup`) and left the recordings kept on the gadget alone, and the settings too when no `--setup` was given.

**Not tested yet:** `--erase-settings`, and anything on Linux with a gadget. `flash.sh` was run on Ubuntu only as far as its "install python3-venv" message, because that machine lacked the package.

## For developers: making a bundle

After an ESP-IDF build:

```sh
python baktraq_flash.py make-bundle path/to/build firmware-0.1.0.zip --version 0.1.0
```

The bundle is five `.bin` files and a `manifest.json` with each file's address, size and SHA-256. Check that a build holds no private settings (Wi-Fi names, server addresses, keys) before sharing its bundle.
