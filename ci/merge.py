# Builds one APK: AEmulator Plus (GPL-3.0, pinned tag) with Firmware Box on top
import pathlib, re, shutil, subprocess
subprocess.run(['git','clone','-q','--depth','1','--branch','v0.0.0.3.23',
    'https://github.com/somerandomusernam2/AEmulator-Plus.git','ae'], check=True)
ours = pathlib.Path('app/src/main'); theirs = pathlib.Path('ae/app/src/main')
def edit(p, a, b):
    s = p.read_text(); assert a in s, (p, a); p.write_text(s.replace(a, b, 1))
(theirs/'java/dev/fwbox').mkdir(parents=True)
for f in (ours/'java/dev/fwbox').glob('*.kt'):
    s = f.read_text()
    if f.name == 'MainActivity.kt':
        s = s.replace('R.string.', 'R.string.fw_').replace('import android.content.Intent', 'import app.aemu.R\nimport android.content.Intent')
        a = 'if (!on && !Vm.busy) root.listFiles()'
        assert a in s
        s = s.replace(a, '''if (android.os.Process.is64Bit()) Button({ startActivity(Intent(this@MainActivity, app.aemu.ui.MainActivity::class.java)) }) {
                            Text("Android ROM (AEmulator Plus)") }
                        ''' + a)
    (theirs/'java/dev/fwbox'/f.name).write_text(s)
# Keep JVM unit tests in the merged Android project so protocol tests run in CI.
# The pinned upstream tag contains an accidental duplicate PldHintsTest.kt.kt;
# remove it before copying our tests to avoid compiling the same class twice.
upstream_test_typo = pathlib.Path('ae/app/src/test/java/app/aemu/core/PldHintsTest.kt.kt')
if upstream_test_typo.exists():
    upstream_test_typo.unlink()
tests_src = pathlib.Path('app/src/test')
if tests_src.exists():
    for f in tests_src.rglob('*.kt'):
        target = pathlib.Path('ae/app/src/test') / f.relative_to(tests_src)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(f, target)

for d in (ours/'res').glob('values*'):
    f = d/'strings.xml'
    (theirs/'res'/d.name).mkdir(exist_ok=True)
    (theirs/'res'/d.name/'fw_strings.xml').write_text(f.read_text().replace('name="', 'name="fw_'))
for sub in ('jniLibs', 'assets'):
    shutil.copytree(ours/sub, theirs/sub, dirs_exist_ok=True)
shutil.copy(theirs/'jniLibs/armeabi-v7a/libbusybox32.so', theirs/'jniLibs/arm64-v8a/libbusybox32.so')
m = theirs/'AndroidManifest.xml'
# only our activity stays in the launcher; theirs opens from a button
edit(m, '<category android:name="android.intent.category.LAUNCHER" />', '<category android:name="android.intent.category.DEFAULT" />')
edit(m, 'android:label="@string/app_name"', 'android:label="Firmware Box"')
edit(m, '</application>', '''<activity android:name="dev.fwbox.MainActivity" android:exported="true"
            android:theme="@android:style/Theme.DeviceDefault.NoActionBar" android:configChanges="orientation|screenSize|uiMode">
            <intent-filter><action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" /></intent-filter>
        </activity>
    </application>''')
g = pathlib.Path('ae/app/build.gradle.kts')
# the application id stays app.aemu.plus: parts of their engine expect that data path
edit(g, 'abiFilters += listOf("arm64-v8a")', 'abiFilters += listOf("arm64-v8a", "armeabi-v7a")')
edit(g, 'versionCode = 323', 'versionCode = 400')
# our own icon instead of theirs
for d in ('drawable', 'mipmap-anydpi-v26'):
    shutil.copytree(ours/'res'/d, theirs/'res'/d, dirs_exist_ok=True)
shutil.copy(ours/'res/values/fw_icon.xml', theirs/'res/values/fw_icon.xml')
for a in ('android:icon', 'android:roundIcon'):
    edit(m, a + '="@mipmap/ic_launcher"', a + '="@mipmap/ic_fw"')
