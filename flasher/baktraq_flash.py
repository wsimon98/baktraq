#!/usr/bin/env python3
"""baktraq flasher: puts a firmware bundle on the gadget (ESP32-S3, 16 MB flash) with esptool.

Run it through flash.ps1 (Windows) or flash.sh (Linux), which set up Python's esptool for you.

  flash  <bundle>              update: app, assets and the boot selector. Wi-Fi and settings are kept.
  flash  <bundle> --full       first install: also the bootloader and the partition table.
  flash  <bundle> --dry-run    check the bundle and show what would be written. Touches nothing.
  flash  <bundle> --setup F    also write Wi-Fi and receiver settings from the file F (see setup.example.toml).
  setup  F                     write only the settings from F. The firmware is left alone.
  backup <file>                read everything on the gadget into one file. Writes nothing to the gadget.
  check                        connect and report the chip and flash size. Writes nothing.
  ports                        list serial ports.
  make-bundle <build> <out>    (developers) pack an ESP-IDF build folder into a bundle.
"""
import argparse
import csv
import hashlib
import json
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import tomllib
import zipfile
from pathlib import Path

FORMAT = 1
CHIP = "esp32s3"
CHIP_NAME = "ESP32-S3"
ROLES = ("bootloader", "partition-table", "otadata", "app", "assets")
UPDATE_ROLES = ("otadata", "app", "assets")      # otadata too: it points the gadget back at the first app slot
PARTITION_TABLE_SIZE = 0xC00
# USB ids worth trying first: Espressif's built-in USB, then the common USB-serial chips.
USB_IDS = {0x303A: "Espressif USB", 0x1A86: "CH34x", 0x10C4: "CP210x", 0x0403: "FTDI"}
# Which partition each bundle part has to fit in.
PART_HOME = {"otadata": ("data", 0x00, None), "app": ("app", 0x10, None), "assets": ("data", None, "assets")}


class Problem(Exception):
    """Something the person can fix; shown without a stack trace."""


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for block in iter(lambda: fh.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def num(text):
    return int(str(text), 0)


# ---- partition table -------------------------------------------------------------------------------------------
def parse_partition_table(data):
    """ESP-IDF binary partition table -> list of {label, type, subtype, offset, size}."""
    parts = []
    for i in range(0, len(data) - 31, 32):
        entry = data[i:i + 32]
        if entry[:2] != b"\xaa\x50":
            break       # the MD5 row (EB EB) or the end (FF FF)
        ptype, subtype, offset, size = struct.unpack("<BBII", entry[2:12])
        label = entry[12:28].split(b"\0", 1)[0].decode("ascii", "replace")
        parts.append({"label": label, "type": "app" if ptype == 0 else "data", "subtype": subtype,
                      "offset": offset, "size": size})
    if not parts:
        raise Problem("The partition table in this bundle cannot be read.")
    return parts


def find_partition(parts, kind, subtype, label):
    for p in parts:
        if p["type"] == kind and (subtype is None or p["subtype"] == subtype) and (label is None or p["label"] == label):
            return p
    return None


# ---- bundle ----------------------------------------------------------------------------------------------------
class Bundle:
    def __init__(self, folder, manifest, cleanup=None):
        self.folder, self.manifest, self._cleanup = folder, manifest, cleanup
        self.parts = {p["role"]: p for p in manifest["parts"]}

    def close(self):
        if self._cleanup:
            shutil.rmtree(self._cleanup, ignore_errors=True)

    def path(self, role):
        return self.folder / self.parts[role]["file"]

    def offset(self, role):
        return num(self.parts[role]["offset"])


def open_bundle(where):
    where = Path(where)
    cleanup = None
    if where.is_file():
        if not zipfile.is_zipfile(where):
            raise Problem("%s is not a firmware bundle (expected a folder or a .zip)." % where)
        cleanup = tempfile.mkdtemp(prefix="baktraq-bundle-")
        with zipfile.ZipFile(where) as z:
            for name in z.namelist():
                if name.startswith(("/", "\\")) or ".." in Path(name).parts:
                    raise Problem("This bundle has a file path that is not allowed: %s" % name)
            z.extractall(cleanup)
        folder = Path(cleanup)
    elif where.is_dir():
        folder = where
    else:
        raise Problem("No firmware bundle at %s" % where)
    manifest_path = folder / "manifest.json"
    if not manifest_path.exists():
        raise Problem("This bundle has no manifest.json. Is it a baktraq firmware bundle?")
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except ValueError:
        raise Problem("The bundle's manifest.json is damaged.")
    return Bundle(folder, manifest, cleanup)


def verify_bundle(bundle, roles):
    """Every check that needs no gadget. Returns the parsed partition table."""
    m = bundle.manifest
    if m.get("format") != FORMAT:
        raise Problem("This bundle is format %r; this flasher understands format %d. Get a newer flasher." % (m.get("format"), FORMAT))
    if m.get("chip") != CHIP:
        raise Problem("This bundle is for chip %r, not for the %s gadget." % (m.get("chip"), CHIP_NAME))
    for role in ROLES:
        if role not in bundle.parts:
            raise Problem("The bundle is missing its %s part." % role)
    for role in ROLES:
        part = bundle.parts[role]
        if Path(part["file"]).name != part["file"]:
            raise Problem("The bundle's manifest names a file outside the bundle: %s" % part["file"])
        path = bundle.path(role)
        if not path.is_file():
            raise Problem("The bundle is missing the file %s" % part["file"])
        if path.stat().st_size != part.get("size") or sha256(path) != part.get("sha256"):
            raise Problem("%s does not match its checksum. The download is damaged: get the bundle again." % part["file"])
    table = parse_partition_table(bundle.path("partition-table").read_bytes())
    if bundle.offset("bootloader") != 0x0 or bundle.path("bootloader").stat().st_size > bundle.offset("partition-table"):
        raise Problem("The bootloader in this bundle does not fit in front of the partition table.")
    if bundle.path("partition-table").stat().st_size > PARTITION_TABLE_SIZE:
        raise Problem("The partition table in this bundle is too large.")
    for role, (kind, subtype, label) in PART_HOME.items():
        home = find_partition(table, kind, subtype, label)
        if home is None:
            raise Problem("The bundle's partition table has no place for the %s part." % role)
        if bundle.offset(role) != home["offset"]:
            raise Problem("The %s part is set for address 0x%x but its partition starts at 0x%x." % (role, bundle.offset(role), home["offset"]))
        size = bundle.path(role).stat().st_size
        if size > home["size"]:
            raise Problem("The %s part (%d bytes) is larger than its partition (%d bytes)." % (role, size, home["size"]))
    spans = sorted((bundle.offset(r), bundle.offset(r) + bundle.path(r).stat().st_size, r) for r in roles)
    for (_, end, a), (start, _, b) in zip(spans, spans[1:]):
        if end > start:
            raise Problem("The %s and %s parts overlap." % (a, b))
    return table


def make_bundle(build, out, version, name, board):
    build, out = Path(build), Path(out)
    args_path = build / "flasher_args.json"
    if not args_path.exists():
        raise Problem("%s has no flasher_args.json. Point this at an ESP-IDF build folder." % build)
    args = json.loads(args_path.read_text(encoding="utf-8"))
    chip = args.get("extra_esptool_args", {}).get("chip")
    if chip != CHIP:
        raise Problem("That build is for chip %r, not %s." % (chip, CHIP))
    files = {num(offset): build / rel for offset, rel in args["flash_files"].items()}
    table_offset = next((o for o, p in files.items() if p.name == "partition-table.bin"), None)
    if table_offset is None:
        raise Problem("That build has no partition table.")
    table = parse_partition_table(files[table_offset].read_bytes())
    wanted = {0x0: "bootloader", table_offset: "partition-table"}
    for role, (kind, subtype, label) in PART_HOME.items():
        home = find_partition(table, kind, subtype, label)
        if home is None:
            raise Problem("That build's partition table has no %s partition." % role)
        wanted[home["offset"]] = role
    if set(files) != set(wanted):
        raise Problem("That build flashes addresses %s; expected %s." % (
            ", ".join(hex(o) for o in sorted(files)), ", ".join(hex(o) for o in sorted(wanted))))
    out.mkdir(parents=True, exist_ok=True)
    parts = []
    for offset in sorted(files):
        role = wanted[offset]
        target = out / (role + ".bin")
        shutil.copyfile(files[offset], target)
        parts.append({"role": role, "offset": hex(offset), "file": target.name,
                      "size": target.stat().st_size, "sha256": sha256(target)})
    settings = args.get("flash_settings", {})
    manifest = {"format": FORMAT, "name": name, "version": version, "board": board, "chip": CHIP,
                "flash": {"mode": settings.get("flash_mode", "dio"), "freq": settings.get("flash_freq", "80m"),
                          "size": settings.get("flash_size", "16MB")},
                "parts": parts}
    (out / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


# ---- the gadget ------------------------------------------------------------------------------------------------
def list_ports():
    try:
        from serial.tools import list_ports as lp
    except ImportError:
        raise Problem("pyserial is not installed. Run this through flash.ps1 or flash.sh, which install what is needed.")
    return [{"device": p.device, "vid": p.vid, "what": p.description or ""} for p in lp.comports()]


def choose_port(ports, asked=None):
    if asked:
        return asked
    known = [p for p in ports if p["vid"] in USB_IDS]
    native = [p for p in known if p["vid"] == 0x303A]
    if len(native) == 1:
        return native[0]["device"]
    if len(known) == 1:
        return known[0]["device"]
    if not known:
        raise Problem("No gadget found on USB. Plug it in with a data cable (not charge-only), switch it on, and try again.\n"
                      "If it is plugged in, name the port yourself with --port (see the 'ports' command).")
    raise Problem("More than one device could be the gadget: %s.\nUnplug the others or pick one with --port."
                  % ", ".join(p["device"] for p in known))


def esptool(args, capture=False):
    cmd = [sys.executable, "-m", "esptool"] + args
    if capture:
        done = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
        return done.returncode, done.stdout
    return subprocess.run(cmd).returncode, ""


def parse_identity(text):
    """Pull the chip name and flash size out of esptool's 'flash-id' output."""
    chip = re.search(r"^Chip (?:is|type:)\s+(\S+)", text, re.M)
    size = re.search(r"^Detected flash size:\s*(\S+)", text, re.M)
    return (chip.group(1) if chip else None), (size.group(1) if size else None)


def identify(port):
    code, out = esptool(["--port", port, "flash-id"], capture=True)
    chip, size = parse_identity(out)
    if code != 0 or chip is None:
        tail = "\n".join(out.strip().splitlines()[-4:])
        hint = ""
        if "ermission" in out:
            hint = "\nOn Linux, add yourself to the 'dialout' group (sudo usermod -aG dialout $USER), then log out and in."
        raise Problem("Could not talk to the gadget on %s.\n%s%s\nIf it keeps failing: hold the gadget's BOOT button while "
                      "plugging it in, then try again." % (port, tail, hint))
    return chip, size


def require_gadget(port, flash_size):
    chip, size = identify(port)
    if not chip.upper().startswith(CHIP_NAME):
        raise Problem("The device on %s is a %s, not an %s. Nothing was written." % (port, chip, CHIP_NAME))
    if size != flash_size:
        raise Problem("The device on %s has %s of flash; this firmware needs %s. Nothing was written." % (port, size, flash_size))
    return chip, size


def layout_matches(port, bundle):
    """True when the gadget already has this bundle's partition table (so an update is safe)."""
    with tempfile.TemporaryDirectory(prefix="baktraq-read-") as tmp:
        got = Path(tmp) / "table.bin"
        code, _ = esptool(["--chip", CHIP, "--port", port, "--after", "no-reset", "read-flash",
                           hex(bundle.offset("partition-table")), hex(PARTITION_TABLE_SIZE), str(got)], capture=True)
        if code != 0 or not got.exists():
            raise Problem("Could not read the gadget's current layout. Try again, or use --full for a first install.")
        try:
            there = parse_partition_table(got.read_bytes())
        except Problem:
            return False
    return there == parse_partition_table(bundle.path("partition-table").read_bytes())


def write_command(port, bundle, roles, baud, extra=()):
    """extra: (offset, file) pairs written in the same go, e.g. a settings image."""
    flash = bundle.manifest.get("flash", {})
    cmd = ["--chip", CHIP, "--port", port, "--baud", str(baud), "--before", "default-reset", "--after", "hard-reset",
           "write-flash", "--flash-mode", flash.get("mode", "dio"), "--flash-freq", flash.get("freq", "80m"),
           "--flash-size", flash.get("size", "16MB")]
    parts = [(bundle.offset(role), str(bundle.path(role))) for role in roles] + [(o, str(f)) for o, f in extra]
    for offset, path in sorted(parts):
        cmd += [hex(offset), path]
    return cmd


# ---- settings written over USB: Wi-Fi, where recordings go, this gadget's key ---------------------------------------
SETUP_KEYS = ("wifi_name", "wifi_password", "wifi2_name", "wifi2_password", "receiver", "key", "volume")


def load_setup(path):
    path = Path(path)
    if not path.is_file():
        raise Problem("No settings file at %s. Copy setup.example.toml, fill it in, and point --setup at it." % path)
    try:
        raw = tomllib.loads(path.read_text(encoding="utf-8"))
    except (tomllib.TOMLDecodeError, UnicodeDecodeError) as e:
        raise Problem("The settings file %s is not readable: %s" % (path.name, e))
    unknown = sorted(set(raw) - set(SETUP_KEYS))
    if unknown:
        raise Problem("The settings file has a line this tool does not know: %s. Allowed: %s." % (unknown[0], ", ".join(SETUP_KEYS)))
    wifi, password = str(raw.get("wifi_name", "")), str(raw.get("wifi_password", ""))
    receiver, key = str(raw.get("receiver", "")).strip(), str(raw.get("key", "")).strip()
    if not wifi and not receiver:
        raise Problem("The settings file sets neither wifi_name nor receiver, so there is nothing to write.")
    if len(wifi.encode()) > 32:
        raise Problem("wifi_name is longer than a Wi-Fi name can be (32 characters).")
    if password and not 8 <= len(password.encode()) <= 63:
        raise Problem("wifi_password must be 8 to 63 characters, or empty for an open network.")
    if password and not wifi:
        raise Problem("wifi_password is set but wifi_name is empty.")
    wifi2, password2 = str(raw.get("wifi2_name", "")), str(raw.get("wifi2_password", ""))
    if wifi2 and not wifi:
        raise Problem("wifi2_name is set but wifi_name is empty: fill in the first network first.")
    if len(wifi2.encode()) > 32 or (password2 and not 8 <= len(password2.encode()) <= 63) or (password2 and not wifi2):
        raise Problem("The second network is not right: a name of up to 32 characters, a password of 8 to 63 or empty.")
    if receiver and receiver != "auto" and not re.match(r"^wss?://[^\s/]+(/\S*)?$", receiver):
        raise Problem('receiver must be "auto" (find the phone app by itself) or look like '
                      "ws://192.168.1.50:8750/record/ (ws:// or wss://).")
    if len(receiver) > 240 or len(key) > 190 or re.search(r"\s", key):
        raise Problem("receiver or key is too long, or the key has a space in it.")
    if key and not receiver:
        raise Problem("key is set but receiver is empty.")
    volume = raw.get("volume")
    if volume is not None and (not isinstance(volume, int) or isinstance(volume, bool) or not 1 <= volume <= 100):
        raise Problem("volume must be a whole number from 1 to 100.")
    return {"wifi_name": wifi, "wifi_password": password, "wifi2_name": wifi2, "wifi2_password": password2,
            "receiver": receiver, "key": key, "volume": volume}


def setup_rows(setup):
    """The settings as the gadget stores them: (namespace, key, type, value)."""
    rows = []
    if setup["wifi_name"]:
        rows += [("wifi", "ssid", "string", setup["wifi_name"]), ("wifi", "password", "string", setup["wifi_password"])]
    if setup.get("wifi2_name"):
        rows += [("wifi", "ssid1", "string", setup["wifi2_name"]), ("wifi", "password1", "string", setup["wifi2_password"])]
    if setup["receiver"]:
        rows += [("wifi", "rec_url", "string", setup["receiver"])]
        if setup["key"]:
            rows += [("wifi", "rec_key", "string", setup["key"])]
    if setup["volume"] is not None:
        rows += [("audio", "output_volume", "i32", str(setup["volume"]))]
    return rows


def describe_setup(setup):
    said = []
    if setup["wifi_name"]:
        said.append("Wi-Fi \"%s\" (%s)" % (setup["wifi_name"], "with its password" if setup["wifi_password"] else "open network"))
    if setup.get("wifi2_name"):
        said.append("second Wi-Fi \"%s\"" % setup["wifi2_name"])
    if setup["receiver"]:
        said.append("receiver %s (%s)" % ("found by itself" if setup["receiver"] == "auto" else setup["receiver"],
                                           "with a key" if setup["key"] else "no key"))
    if setup["volume"] is not None:
        said.append("volume %d" % setup["volume"])
    return ", ".join(said)


def settings_image(setup, size, folder):
    """Build the settings area as one file with Espressif's own generator. The file holds the Wi-Fi password:
    it is made in a temporary folder that the caller deletes."""
    table = Path(folder) / "settings.csv"
    image = Path(folder) / "settings.bin"
    with open(table, "w", newline="", encoding="utf-8") as fh:
        out = csv.writer(fh)
        out.writerow(["key", "type", "encoding", "value"])
        space = None
        for namespace, key, kind, value in sorted(setup_rows(setup), key=lambda r: r[0]):
            if namespace != space:
                out.writerow([namespace, "namespace", "", ""])
                space = namespace
            out.writerow([key, "data", kind, value])
    done = subprocess.run([sys.executable, "-m", "esp_idf_nvs_partition_gen", "generate", str(table), str(image), hex(size)],
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
    table.unlink(missing_ok=True)
    if done.returncode != 0 or not image.is_file() or image.stat().st_size != size:
        if "No module named" in done.stdout:
            raise Problem("The settings tool is not installed. Run this through flash.ps1 or flash.sh, or:\n"
                          "  pip install esp-idf-nvs-partition-gen")
        raise Problem("Could not build the settings: %s" % (done.stdout.strip().splitlines() or ["no output"])[-1])
    return image


def read_table(port):
    with tempfile.TemporaryDirectory(prefix="baktraq-read-") as tmp:
        got = Path(tmp) / "table.bin"
        code, _ = esptool(["--chip", CHIP, "--port", port, "--after", "no-reset", "read-flash",
                           hex(0x8000), hex(PARTITION_TABLE_SIZE), str(got)], capture=True)
        if code != 0 or not got.exists():
            raise Problem("Could not read the gadget's layout.")
        return parse_partition_table(got.read_bytes())


# ---- commands --------------------------------------------------------------------------------------------------
def cmd_flash(a):
    bundle = open_bundle(a.bundle)
    try:
        roles = ROLES if a.full else UPDATE_ROLES
        table = verify_bundle(bundle, roles)
        m = bundle.manifest
        flash_size = m.get("flash", {}).get("size", "16MB")
        print("Bundle: %s %s for %s (%s, %s flash). Checksums OK." % (m.get("name"), m.get("version"), m.get("board"), CHIP_NAME, flash_size))
        print("Mode:   %s" % ("first install: everything, including the bootloader" if a.full
                                else "update: app and assets. Wi-Fi and settings are kept"))
        for role in sorted(roles, key=bundle.offset):
            print("  0x%06x  %-16s %9d bytes" % (bundle.offset(role), role, bundle.path(role).stat().st_size))
        nvs = find_partition(table, "data", 0x02, None)
        setup = load_setup(a.setup) if a.setup else None
        if setup:
            if nvs is None:
                raise Problem("This bundle's layout has no settings area to write.")
            print("  0x%06x  settings         %9d bytes (replaces what the gadget has saved)" % (nvs["offset"], nvs["size"]))
            print("Setup:  %s" % describe_setup(setup))
        if a.erase_settings:
            if setup:
                raise Problem("--setup already replaces the settings; leave out --erase-settings.")
            if not a.full:
                raise Problem("--erase-settings only goes with --full.")
            if nvs is None:
                raise Problem("This bundle's layout has no settings area to erase.")
            print("  0x%06x  erase settings   %9d bytes (saved Wi-Fi networks and settings are wiped)" % (nvs["offset"], nvs["size"]))
        if a.dry_run:
            port = a.port or "<port>"
            try:
                port = choose_port(list_ports(), a.port)
            except Problem:
                pass
            print("\nDry run. Nothing was opened or written. The command would be:")
            extra = [(nvs["offset"], "<settings image>")] if setup else []
            print("  esptool " + " ".join(write_command(port, bundle, roles, a.baud, extra)))
            return 0
        port = choose_port(list_ports(), a.port)
        print("\nGadget:  looking on %s ..." % port)
        chip, size = require_gadget(port, flash_size)
        print("Gadget:  %s, %s flash." % (chip, size))
        if not a.full and not a.skip_layout_check and not layout_matches(port, bundle):
            raise Problem("This gadget does not have this firmware's layout (a first install, or an update that changes\n"
                          "the layout), so an update alone would not start. Run again with --full: saved Wi-Fi and\n"
                          "settings are kept. Nothing was written.")
        if not a.yes:
            print("\nThis replaces the firmware on the gadget. Keep it plugged in until it finishes.")
            if input("Type yes to go ahead: ").strip().lower() != "yes":
                print("Stopped. Nothing was written.")
                return 1
        if a.erase_settings:
            code, _ = esptool(["--chip", CHIP, "--port", port, "--after", "no-reset", "erase-region", hex(nvs["offset"]), hex(nvs["size"])])
            if code != 0:
                raise Problem("Erasing the settings failed. Nothing else was written.")
        with tempfile.TemporaryDirectory(prefix="baktraq-setup-") as tmp:
            extra = [(nvs["offset"], settings_image(setup, nvs["size"], tmp))] if setup else []
            code, _ = esptool(write_command(port, bundle, roles, a.baud, extra))
        if code != 0:
            raise Problem("Flashing failed part-way. The gadget may not start until it is flashed again:\n"
                          "run the same command once more (try --baud 115200 and another cable or USB port).")
        print("\nDone. The gadget restarts by itself.")
        return 0
    finally:
        bundle.close()


def cmd_setup(a):
    setup = load_setup(a.file)
    print("Setup:  %s" % describe_setup(setup))
    if a.dry_run:
        print("Dry run. Nothing was opened or written.")
        return 0
    port = choose_port(list_ports(), a.port)
    print("Gadget:  looking on %s ..." % port)
    chip, size = require_gadget(port, "16MB")
    nvs = find_partition(read_table(port), "data", 0x02, None)
    if nvs is None:
        raise Problem("This gadget's layout has no settings area. Flash the firmware first.")
    if not a.yes:
        print("\nThis replaces the settings saved on the gadget (Wi-Fi networks, receiver, volume). The firmware stays.")
        if input("Type yes to go ahead: ").strip().lower() != "yes":
            print("Stopped. Nothing was written.")
            return 1
    with tempfile.TemporaryDirectory(prefix="baktraq-setup-") as tmp:
        image = settings_image(setup, nvs["size"], tmp)
        code, _ = esptool(["--chip", CHIP, "--port", port, "--baud", str(a.baud), "--before", "default-reset", "--after",
                           "hard-reset", "write-flash", hex(nvs["offset"]), str(image)])
    if code != 0:
        raise Problem("Writing the settings failed. Run the same command again.")
    print("\nDone. The gadget restarts by itself.")
    return 0


def cmd_backup(a):
    out = Path(a.file)
    if out.exists():
        raise Problem("%s already exists. Pick another name: backups are never overwritten." % out)
    port = choose_port(list_ports(), a.port)
    chip, size = identify(port)
    megabytes = re.match(r"^(\d+)MB$", size or "")
    if not megabytes:
        raise Problem("Could not tell how much flash the device on %s has." % port)
    print("%s: %s, %s flash. Reading all of it; this takes a few minutes." % (port, chip, size))
    code, _ = esptool(["--chip", CHIP, "--port", port, "--baud", str(a.baud), "read-flash", "0", hex(int(megabytes.group(1)) << 20), str(out)])
    if code != 0 or not out.is_file():
        raise Problem("The backup did not finish. Nothing on the gadget was changed.")
    print("\nSaved %s (%d bytes). It holds the gadget's saved Wi-Fi password and keys: keep it private." % (out, out.stat().st_size))
    return 0


def cmd_check(a):
    port = choose_port(list_ports(), a.port)
    chip, size = identify(port)
    print("%s: %s, %s flash." % (port, chip, size))
    ok = chip.upper().startswith(CHIP_NAME) and size == "16MB"
    print("This looks like a gadget baktraq can run on." if ok else "This is not the gadget baktraq firmware is built for.")
    return 0 if ok else 1


def cmd_ports(a):
    ports = list_ports()
    if not ports:
        print("No serial ports found.")
    for p in ports:
        tag = USB_IDS.get(p["vid"], "")
        print("%-14s %s%s" % (p["device"], p["what"], "   <- could be the gadget (%s)" % tag if tag else ""))
    return 0


def cmd_make_bundle(a):
    out = Path(a.out)
    as_zip = out.suffix.lower() == ".zip"
    folder = Path(tempfile.mkdtemp(prefix="baktraq-make-")) if as_zip else out
    try:
        manifest = make_bundle(a.build, folder, a.version, a.name, a.board)
        check = Bundle(folder, manifest)
        verify_bundle(check, ROLES)
        if as_zip:
            with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
                for item in sorted(folder.iterdir()):
                    z.write(item, item.name)
    finally:
        if as_zip:
            shutil.rmtree(folder, ignore_errors=True)
    print("Bundle written to %s (%s %s)." % (out, manifest["name"], manifest["version"]))
    return 0


def main(argv=None):
    p = argparse.ArgumentParser(prog="baktraq-flash", description="Put baktraq firmware on the gadget.")
    sub = p.add_subparsers(dest="command", required=True)
    f = sub.add_parser("flash", help="flash a firmware bundle")
    f.add_argument("bundle", help="bundle folder or .zip")
    f.add_argument("--full", action="store_true", help="first install: also write the bootloader and partition table")
    f.add_argument("--erase-settings", action="store_true", help="with --full: wipe saved Wi-Fi networks and settings")
    f.add_argument("--port", help="serial port, e.g. COM5 or /dev/ttyACM0 (found automatically if left out)")
    f.add_argument("--baud", type=int, default=460800)
    f.add_argument("--dry-run", action="store_true", help="check the bundle and show the plan; touch nothing")
    f.add_argument("--yes", action="store_true", help="do not ask before writing")
    f.add_argument("--skip-layout-check", action="store_true", help=argparse.SUPPRESS)
    f.add_argument("--setup", metavar="FILE", help="also write Wi-Fi and receiver settings from this file (replaces saved settings)")
    f.set_defaults(run=cmd_flash)
    u = sub.add_parser("setup", help="write Wi-Fi and receiver settings from a file; the firmware is left alone")
    u.add_argument("file", help="settings file (see setup.example.toml)")
    u.add_argument("--port")
    u.add_argument("--baud", type=int, default=460800)
    u.add_argument("--dry-run", action="store_true", help="check the file and show what would be set; touch nothing")
    u.add_argument("--yes", action="store_true", help="do not ask before writing")
    u.set_defaults(run=cmd_setup)
    k = sub.add_parser("backup", help="read everything on the gadget into one file")
    k.add_argument("file", help="where to save it")
    k.add_argument("--port")
    k.add_argument("--baud", type=int, default=460800)
    k.set_defaults(run=cmd_backup)
    c = sub.add_parser("check", help="connect and report the chip and flash size; writes nothing")
    c.add_argument("--port")
    c.set_defaults(run=cmd_check)
    sub.add_parser("ports", help="list serial ports").set_defaults(run=cmd_ports)
    b = sub.add_parser("make-bundle", help="(developers) pack an ESP-IDF build folder into a bundle")
    b.add_argument("build", help="the ESP-IDF build folder (has flasher_args.json)")
    b.add_argument("out", help="output folder, or a path ending in .zip")
    b.add_argument("--version", required=True)
    b.add_argument("--name", default="baktraq-firmware")
    b.add_argument("--board", default="esp32s3-pocket")
    b.set_defaults(run=cmd_make_bundle)
    a = p.parse_args(argv)
    try:
        return a.run(a)
    except Problem as e:
        print("\n" + str(e), file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        print("\nStopped.", file=sys.stderr)
        return 130


if __name__ == "__main__":
    sys.exit(main())
