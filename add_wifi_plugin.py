"""Copies WifiTransferPlugin.java into the Android project and registers it.
Run from the project root after the android folder and MainActivity exist."""
import pathlib, re, sys

mains = list(pathlib.Path("android/app/src/main/java").rglob("MainActivity.java"))
if len(mains) != 1:
    sys.exit("Expected exactly one MainActivity.java, found %d" % len(mains))
main = mains[0]
code = main.read_text()
package = re.search(r"^package\s+([\w.]+);", code, re.M).group(1)
plugin = pathlib.Path(__file__).with_name("WifiTransferPlugin.java").read_text()
(main.parent / "WifiTransferPlugin.java").write_text(plugin.replace("APP_PACKAGE", package))

if "registerPlugin(WifiTransferPlugin.class)" not in code:
    reg = "registerPlugin(WifiTransferPlugin.class);\n        "
    if "super.onCreate(" in code:
        code = code.replace("super.onCreate(", reg + "super.onCreate(", 1)
    else:
        method = ("\n    @Override\n    public void onCreate(android.os.Bundle state) {\n        "
                  + reg + "super.onCreate(state);\n    }\n")
        code, n = re.subn(r"(extends\s+BridgeActivity\s*\{)", lambda m: m.group(1) + method, code)
        if not n:
            sys.exit("Could not find where to register the plugin")
    main.write_text(code)
print("WifiTransfer plugin added to", package)
