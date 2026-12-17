"""Lists the app in Android's 'Choose an app for the USB device' dialog for flash drives.
Run from the project root after the android folder exists."""
import pathlib, re, sys

main = pathlib.Path("android/app/src/main")
manifest = main / "AndroidManifest.xml"
xml = manifest.read_text()

(main / "res/xml").mkdir(parents=True, exist_ok=True)
(main / "res/xml/usb_filter.xml").write_text(
    '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <usb-device class="8" />\n</resources>\n')  # 8 = mass storage

if "USB_DEVICE_ATTACHED" not in xml:
    block = """
            <intent-filter>
                <action android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED" />
            </intent-filter>
            <meta-data android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED" android:resource="@xml/usb_filter" />
        """
    activity = re.search(r'<activity\b[^>]*android:name="[^"]*MainActivity"[^>]*(?<!/)>.*?(?=</activity>)', xml, re.S)
    if not activity:
        sys.exit("MainActivity not found in AndroidManifest.xml")
    xml = xml[:activity.end()] + block + xml[activity.end():]
    manifest.write_text(xml)
print("USB flash drive support added")
