"""Tests for the flasher that need no gadget: bundles, checks, port choice and the dry run.

Run from the flasher folder:  python -m unittest discover -s tests -v
Nothing here opens a serial port.
"""
import contextlib
import hashlib
import io
import json
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import baktraq_flash as bf  # noqa: E402

# The layout the gadget uses: name, type, subtype, offset, size.
LAYOUT = [("nvs", 1, 0x02, 0x9000, 0x4000), ("otadata", 1, 0x00, 0xD000, 0x2000), ("phy_init", 1, 0x01, 0xF000, 0x1000),
          ("ota_0", 0, 0x10, 0x20000, 0x3F0000), ("ota_1", 0, 0x11, 0x410000, 0x3F0000), ("assets", 1, 0x82, 0x800000, 0x800000)]


def table_bin(layout=LAYOUT):
    rows = b"".join(b"\xaa\x50" + struct.pack("<BBII", t, s, off, size) + name.encode().ljust(16, b"\0") + struct.pack("<I", 0)
                    for name, t, s, off, size in layout)
    md5 = b"\xeb\xeb" + b"\xff" * 14 + hashlib.md5(rows).digest()
    return (rows + md5).ljust(0xC00, b"\xff")


def fake_build(folder, app_size=200_000, assets_size=100_000):
    folder = Path(folder)
    (folder / "bootloader").mkdir(parents=True)
    (folder / "partition_table").mkdir()
    (folder / "bootloader" / "bootloader.bin").write_bytes(b"\xe9" + b"B" * 16543)
    (folder / "partition_table" / "partition-table.bin").write_bytes(table_bin())
    (folder / "ota_data_initial.bin").write_bytes(b"\xff" * 0x2000)
    (folder / "firmware.bin").write_bytes(b"\xe9" + b"A" * (app_size - 1))
    (folder / "generated_assets.bin").write_bytes(b"S" * assets_size)
    (folder / "flasher_args.json").write_text(json.dumps({
        "flash_settings": {"flash_mode": "dio", "flash_size": "16MB", "flash_freq": "80m"},
        "flash_files": {"0x0": "bootloader/bootloader.bin", "0x8000": "partition_table/partition-table.bin",
                        "0xd000": "ota_data_initial.bin", "0x800000": "generated_assets.bin", "0x20000": "firmware.bin"},
        "extra_esptool_args": {"after": "hard-reset", "before": "default-reset", "stub": True, "chip": "esp32s3"}}))
    return folder


def run(*argv):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = bf.main(list(argv))
    return code, out.getvalue(), err.getvalue()


def run2(*argv):
    code, out, err = run(*argv)
    return code, out + err


class FlasherTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.build = fake_build(self.dir / "build")
        self.bundle = self.dir / "bundle"
        code, out, err = run("make-bundle", str(self.build), str(self.bundle), "--version", "0.0.1")
        self.assertEqual(code, 0, err)

    def tearDown(self):
        self.tmp.cleanup()

    def test_bundle_has_the_real_addresses(self):
        manifest = json.loads((self.bundle / "manifest.json").read_text())
        got = {p["role"]: p["offset"] for p in manifest["parts"]}
        self.assertEqual(got, {"bootloader": "0x0", "partition-table": "0x8000", "otadata": "0xd000",
                               "app": "0x20000", "assets": "0x800000"})
        self.assertEqual(manifest["flash"], {"mode": "dio", "freq": "80m", "size": "16MB"})

    def test_dry_run_update_leaves_bootloader_alone(self):
        code, out, err = run("flash", str(self.bundle), "--dry-run", "--port", "TESTPORT")
        self.assertEqual(code, 0, err)
        command = out.split("The command would be:")[1]
        self.assertIn("--port TESTPORT", command)
        self.assertIn("0xd000", command)
        self.assertIn("0x20000", command)
        self.assertIn("0x800000", command)
        self.assertNotIn("bootloader.bin", command)
        self.assertNotIn("partition-table.bin", command)
        self.assertIn("--flash-mode dio --flash-freq 80m --flash-size 16MB", command)

    def test_dry_run_full_writes_all_five(self):
        code, out, err = run("flash", str(self.bundle), "--full", "--dry-run", "--port", "TESTPORT")
        self.assertEqual(code, 0, err)
        command = out.split("The command would be:")[1]
        for name in ("bootloader.bin", "partition-table.bin", "otadata.bin", "app.bin", "assets.bin"):
            self.assertIn(name, command)
        self.assertLess(command.index("0x0 "), command.index("0x8000 "))

    def test_erase_settings_needs_full_and_names_the_settings_area(self):
        code, _, err = run("flash", str(self.bundle), "--erase-settings", "--dry-run")
        self.assertEqual(code, 2)
        self.assertIn("--full", err)
        code, out, _ = run("flash", str(self.bundle), "--full", "--erase-settings", "--dry-run", "--port", "TESTPORT")
        self.assertEqual(code, 0)
        self.assertIn("0x009000  erase settings", out)

    def test_damaged_file_is_refused(self):
        with open(self.bundle / "app.bin", "r+b") as fh:
            fh.seek(100)
            fh.write(b"X")
        code, _, err = run("flash", str(self.bundle), "--dry-run")
        self.assertEqual(code, 2)
        self.assertIn("checksum", err)

    def test_missing_file_and_wrong_chip_are_refused(self):
        (self.bundle / "assets.bin").unlink()
        code, _, err = run("flash", str(self.bundle), "--dry-run")
        self.assertEqual(code, 2)
        self.assertIn("assets.bin", err)
        manifest = json.loads((self.bundle / "manifest.json").read_text())
        manifest["chip"] = "esp32"
        (self.bundle / "manifest.json").write_text(json.dumps(manifest))
        code, _, err = run("flash", str(self.bundle), "--dry-run")
        self.assertEqual(code, 2)
        self.assertIn("chip", err)

    def test_app_too_big_for_its_partition_is_refused(self):
        big = fake_build(self.dir / "big", app_size=0x3F0000 + 1)
        code, _, err = run("make-bundle", str(big), str(self.dir / "bigbundle"), "--version", "0.0.1")
        self.assertEqual(code, 2)
        self.assertIn("larger than its partition", err)

    def test_wrong_address_in_manifest_is_refused(self):
        manifest = json.loads((self.bundle / "manifest.json").read_text())
        for part in manifest["parts"]:
            if part["role"] == "app":
                part["offset"] = "0x10000"
        (self.bundle / "manifest.json").write_text(json.dumps(manifest))
        code, _, err = run("flash", str(self.bundle), "--dry-run")
        self.assertEqual(code, 2)
        self.assertIn("partition starts at 0x20000", err)

    def test_zip_bundle_round_trip_and_unsafe_zip(self):
        zipped = self.dir / "fw.zip"
        code, _, err = run("make-bundle", str(self.build), str(zipped), "--version", "0.0.2")
        self.assertEqual(code, 0, err)
        code, out, err = run("flash", str(zipped), "--dry-run", "--port", "TESTPORT")
        self.assertEqual(code, 0, err)
        self.assertIn("0.0.2", out)
        bad = self.dir / "bad.zip"
        with zipfile.ZipFile(bad, "w") as z:
            z.writestr("../escape.txt", "x")
            z.writestr("manifest.json", "{}")
        code, _, err = run("flash", str(bad), "--dry-run")
        self.assertEqual(code, 2)
        self.assertIn("not allowed", err)

    def test_not_a_bundle(self):
        code, _, err = run("flash", str(self.dir / "nothing-here"), "--dry-run")
        self.assertEqual(code, 2)
        code, _, err = run("flash", str(self.build), "--dry-run")
        self.assertEqual(code, 2)
        self.assertIn("manifest.json", err)


    # ---- settings over USB --------------------------------------------------------------------------------------------
    def setup_file(self, text):
        path = self.dir / "setup.toml"
        path.write_text(text, encoding="utf-8")
        return path

    GOOD = 'wifi_name = "Home, sweet"\nwifi_password = "correct horse"\nreceiver = "ws://192.168.1.50:8750/record/"\nkey = "gadget-key-123"\nvolume = 55\n'

    def test_setup_dry_run_shows_the_plan_and_never_the_password_or_key(self):
        code, out = run2("flash", str(self.bundle), "--full", "--setup", str(self.setup_file(self.GOOD)), "--dry-run")
        self.assertEqual(code, 0, out)
        self.assertIn('Wi-Fi "Home, sweet" (with its password)', out)
        self.assertIn("receiver ws://192.168.1.50:8750/record/ (with a key)", out)
        self.assertIn("0x009000  settings", out)
        self.assertIn("0x9000 <settings image>", out)
        self.assertNotIn("correct horse", out)
        self.assertNotIn("gadget-key-123", out)
        code, out = run2("setup", str(self.setup_file(self.GOOD)), "--dry-run")
        self.assertEqual(code, 0, out)
        self.assertNotIn("correct horse", out)

    def test_receiver_may_be_auto(self):
        text = 'wifi_name = "Home"\nwifi_password = "correct horse"\nreceiver = "auto"\nkey = "gadget-key-123"\n'
        code, out = run2("setup", str(self.setup_file(text)), "--dry-run")
        self.assertEqual(code, 0, out)
        self.assertIn("receiver found by itself (with a key)", out)
        self.assertNotIn("gadget-key-123", out)

    def test_setup_and_erase_settings_together_is_refused(self):
        code, out = run2("flash", str(self.bundle), "--full", "--erase-settings", "--setup", str(self.setup_file(self.GOOD)), "--dry-run")
        self.assertEqual(code, 2)
        self.assertIn("leave out --erase-settings", out)

    def test_bad_setup_files_are_refused_with_a_reason(self):
        for text, reason in (('receiver = "http://x/"', "ws://"), ('wifi_name = "a"\nwifi_password = "short"', "8 to 63"),
                             ('wifi_password = "long enough"\nreceiver = "ws://h/record/"', "wifi_name is empty"),
                             ('key = "k"\nwifi_name = "a"', "receiver is empty"), ('volume = 0\nwifi_name = "a"', "1 to 100"),
                             ('wifi = "a"', "does not know"), ("", "nothing to write"), ('wifi_name = "a', "not readable"),
                             ('wifi_name = "a"\nreceiver = "ws://h/record/"\nkey = "has space"', "space")):
            code, out = run2("setup", str(self.setup_file(text)), "--dry-run")
            self.assertEqual(code, 2, text)
            self.assertIn(reason, out, text)
        code, out = run2("setup", str(self.dir / "nope.toml"), "--dry-run")
        self.assertIn("No settings file", out)

    def test_settings_image_holds_what_the_gadget_reads(self):
        try:
            import esp_idf_nvs_partition_gen  # noqa: F401
        except ImportError:
            self.skipTest("esp-idf-nvs-partition-gen is not installed")
        setup = bf.load_setup(self.setup_file(self.GOOD))
        self.assertEqual(bf.setup_rows(setup), [("wifi", "ssid", "string", "Home, sweet"), ("wifi", "password", "string", "correct horse"),
                                                 ("wifi", "rec_url", "string", "ws://192.168.1.50:8750/record/"),
                                                 ("wifi", "rec_key", "string", "gadget-key-123"), ("audio", "output_volume", "i32", "55")])
        image = bf.settings_image(setup, 0x4000, self.dir)
        data = image.read_bytes()
        self.assertEqual(len(data), 0x4000)
        for expected in (b"wifi", b"ssid", b"Home, sweet\x00", b"correct horse\x00", b"rec_url", b"ws://192.168.1.50:8750/record/\x00",
                         b"rec_key", b"gadget-key-123\x00", b"audio", b"output_volume"):
            self.assertIn(expected, data)
        self.assertEqual(data[0x3000:], b"\xff" * 0x1000, "the last page stays free, as the gadget needs")
        self.assertFalse((self.dir / "settings.csv").exists(), "the plain-text table with the password is removed")

    def test_backup_never_overwrites(self):
        existing = self.dir / "old.bin"
        existing.write_bytes(b"x")
        code, out = run2("backup", str(existing))
        self.assertEqual(code, 2)
        self.assertIn("never overwritten", out)


class PureTests(unittest.TestCase):
    def test_partition_table_parse(self):
        parts = bf.parse_partition_table(table_bin())
        self.assertEqual([p["label"] for p in parts], ["nvs", "otadata", "phy_init", "ota_0", "ota_1", "assets"])
        self.assertEqual(bf.find_partition(parts, "app", 0x10, None)["offset"], 0x20000)
        self.assertEqual(bf.find_partition(parts, "data", None, "assets")["size"], 0x800000)
        with self.assertRaises(bf.Problem):
            bf.parse_partition_table(b"\xff" * 0xC00)

    def test_identity_from_esptool_output_old_and_new_wording(self):
        old = "esptool.py v4.8.1\nChip is ESP32-S3 (QFN56) (revision v0.2)\nDetected flash size: 16MB\nHard resetting via RTS pin...\n"
        new = "esptool v5.7.0\nChip type:          ESP32-S3 (QFN56) (revision v0.2)\nDetected flash size: 16MB\n"
        self.assertEqual(bf.parse_identity(old), ("ESP32-S3", "16MB"))
        self.assertEqual(bf.parse_identity(new), ("ESP32-S3", "16MB"))
        self.assertEqual(bf.parse_identity("A fatal error occurred: could not open port"), (None, None))

    def test_port_choice(self):
        esp = {"device": "COM7", "vid": 0x303A, "what": "USB JTAG/serial"}
        uart = {"device": "COM3", "vid": 0x1A86, "what": "CH340"}
        other = {"device": "COM1", "vid": None, "what": "Communications Port"}
        self.assertEqual(bf.choose_port([other, esp]), "COM7")
        self.assertEqual(bf.choose_port([other, uart]), "COM3")
        self.assertEqual(bf.choose_port([uart, esp]), "COM7")
        self.assertEqual(bf.choose_port([other], asked="COM9"), "COM9")
        with self.assertRaises(bf.Problem):
            bf.choose_port([other])
        with self.assertRaises(bf.Problem):
            bf.choose_port([uart, dict(uart, device="COM4")])


if __name__ == "__main__":
    unittest.main()
