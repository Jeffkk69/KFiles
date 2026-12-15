"""Adds the Android permissions the app needs to the generated manifest."""
import pathlib
m = pathlib.Path('android/app/src/main/AndroidManifest.xml')
s = m.read_text()
perms = ['android.permission.INTERNET', 'android.permission.ACCESS_COARSE_LOCATION',
         'android.permission.ACCESS_FINE_LOCATION', 'android.permission.POST_NOTIFICATIONS']
add = ''.join(f'\n    <uses-permission android:name="{p}" />' for p in perms if p not in s)
m.write_text(s.replace('</manifest>', add + '\n</manifest>'))
print('Manifest patched')
