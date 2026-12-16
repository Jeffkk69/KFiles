set -e
cp node_modules/pdfjs-dist/build/pdf.min.mjs node_modules/pdfjs-dist/build/pdf.worker.min.mjs www/
cp node_modules/mammoth/mammoth.browser.min.js node_modules/xlsx/dist/xlsx.full.min.js node_modules/jszip/dist/jszip.min.js node_modules/pdf-lib/dist/pdf-lib.min.js www/
npx cap add android
D=android/app/src/main/java/com/jeff/filex
cp native/FXPlugin.java $D/FXPlugin.java
cp native/FXDocumentsProvider.java $D/FXDocumentsProvider.java
cat > $D/MainActivity.java <<'J'
package com.jeff.filex;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;
public class MainActivity extends BridgeActivity {
  @Override public void onCreate(Bundle b) { registerPlugin(FXPlugin.class); super.onCreate(b); }
}
J
cat > $D/PickerActivity.java <<'J'
package com.jeff.filex;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;
public class PickerActivity extends BridgeActivity {
  @Override public void onCreate(Bundle b) { registerPlugin(FXPlugin.class); super.onCreate(b); }
}
J
python3 - <<'P'
p='android/app/src/main/AndroidManifest.xml'; s=open(p).read()
perm=''.join('<uses-permission android:name="android.permission.%s"/>'%x for x in ['REQUEST_INSTALL_PACKAGES','CAMERA','MANAGE_EXTERNAL_STORAGE','READ_EXTERNAL_STORAGE','WRITE_EXTERNAL_STORAGE'])
s=s.replace('<application',perm+'<application',1).replace('<application','<application android:requestLegacyExternalStorage="true"',1)
s=s.replace('android:allowBackup="true"','android:allowBackup="false"')
s=s.replace('</application>','<provider android:name="androidx.core.content.FileProvider" android:authorities="${applicationId}.fxprovider" android:exported="false" android:grantUriPermissions="true"><meta-data android:name="android.support.FILE_PROVIDER_PATHS" android:resource="@xml/fx_paths"/></provider></application>')
open(p,'w').write(s)
P
# let Android offer this app (not for web pages, which belong in a browser) (and let you pick it as default) for opening files and folders
python3 - <<'P'
p='android/app/src/main/AndroidManifest.xml'; s=open(p).read()
f='<intent-filter><action android:name="android.intent.action.VIEW"/><category android:name="android.intent.category.DEFAULT"/><category android:name="android.intent.category.BROWSABLE"/><data android:scheme="file"/><data android:scheme="content"/><data android:mimeType="image/*"/><data android:mimeType="video/*"/><data android:mimeType="audio/*"/><data android:mimeType="application/pdf"/><data android:mimeType="text/plain"/><data android:mimeType="text/csv"/><data android:mimeType="text/markdown"/><data android:mimeType="application/json"/><data android:mimeType="application/zip"/><data android:mimeType="application/vnd.openxmlformats-officedocument.wordprocessingml.document"/><data android:mimeType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"/><data android:mimeType="application/vnd.openxmlformats-officedocument.presentationml.presentation"/><data android:mimeType="application/vnd.oasis.opendocument.text"/></intent-filter>'
f+='<intent-filter><action android:name="android.intent.action.VIEW"/><category android:name="android.intent.category.DEFAULT"/><data android:scheme="content"/><data android:scheme="file"/><data android:mimeType="vnd.android.document/directory"/><data android:mimeType="resource/folder"/><data android:mimeType="inode/directory"/></intent-filter>'
s=s.replace('</activity>',f+'</activity>',1)
# show up in the system file picker under "Browse files in other apps"
s=s.replace('</application>','<provider android:name=".FXDocumentsProvider" android:authorities="${applicationId}.documents" android:exported="true" android:grantUriPermissions="true" android:permission="android.permission.MANAGE_DOCUMENTS"><intent-filter><action android:name="android.content.action.DOCUMENTS_PROVIDER"/></intent-filter></provider></application>',1)
open(p,'w').write(s)
P
# list this app in other apps' "choose a file" dialogs (attach / upload): a separate picker screen that hands the chosen file back
python3 - <<'P'
import re
p='android/app/src/main/AndroidManifest.xml'; s=open(p).read()
t=re.search(r'<activity\b[^>]*MainActivity[^>]*>',s).group(0)
at=''
for k in ('android:configChanges','android:theme'):
    v=re.search(k+r'="([^"]*)"',t)
    if v: at+=' %s="%s"'%(k,v.group(1))
f=lambda a:'<intent-filter><action android:name="android.intent.action.%s"/><category android:name="android.intent.category.DEFAULT"/><category android:name="android.intent.category.OPENABLE"/><data android:mimeType="*/*"/></intent-filter>'%a
act='<activity android:name=".PickerActivity" android:exported="true" android:label="kfiles" android:icon="@mipmap/ic_launcher" android:launchMode="standard"'+at+'>'+f('GET_CONTENT')+f('PICK')+'</activity>'
s=s.replace('</application>',act+'</application>',1)
open(p,'w').write(s)
P
mkdir -p android/app/src/main/res/xml
echo '<paths><root-path name="r" path="."/></paths>' > android/app/src/main/res/xml/fx_paths.xml
# app icon: one PNG (icon/icon.png) replaces all of Capacitor's default launcher icons
R=android/app/src/main/res
rm -rf $R/mipmap-*
mkdir -p $R/mipmap-xxxhdpi
cp icon/icon.png $R/mipmap-xxxhdpi/ic_launcher.png
# adaptive icon (Android 8+): fills the whole launcher shape instead of sitting small inside a white circle
mkdir -p $R/mipmap-anydpi-v26
cp icon/ic_bg.png $R/mipmap-xxxhdpi/ic_launcher_bg.png
cp icon/ic_fg.png $R/mipmap-xxxhdpi/ic_launcher_fg.png
cat > $R/mipmap-anydpi-v26/ic_launcher.xml <<'X'
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android"><background android:drawable="@mipmap/ic_launcher_bg"/><foreground android:drawable="@mipmap/ic_launcher_fg"/></adaptive-icon>
X
sed -i 's#@mipmap/ic_launcher_round#@mipmap/ic_launcher#g' android/app/src/main/AndroidManifest.xml
npx cap sync android
