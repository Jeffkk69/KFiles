"""Adds VideoEditPlugin and the Media3 libraries to the Android project. Run from the project root."""
import pathlib, re, sys

mains = list(pathlib.Path("android/app/src/main/java").rglob("MainActivity.java"))
if len(mains) != 1:
    sys.exit("Expected exactly one MainActivity.java, found %d" % len(mains))
main = mains[0]
code = main.read_text()
package = re.search(r"^package\s+([\w.]+);", code, re.M).group(1)
plugin = pathlib.Path(__file__).with_name("VideoEditPlugin.java").read_text()
(main.parent / "VideoEditPlugin.java").write_text(plugin.replace("APP_PACKAGE", package))

if "registerPlugin(VideoEditPlugin.class)" not in code:
    if "super.onCreate(" not in code:
        sys.exit("No super.onCreate in MainActivity.java")
    main.write_text(code.replace("super.onCreate(", "registerPlugin(VideoEditPlugin.class); super.onCreate(", 1))

gradle = pathlib.Path("android/app/build.gradle")
text = gradle.read_text()
if "media3-transformer" not in text:
    libs = "".join('    implementation "androidx.media3:media3-%s:1.4.1"\n' % n for n in ("transformer", "effect", "common"))
    gradle.write_text(text + "\ndependencies {\n" + libs + "}\n")
print("Video editor added")
