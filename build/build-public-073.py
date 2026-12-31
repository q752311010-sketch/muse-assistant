#!/usr/bin/env python3
"""公开版 0.7.3 (code47) 去 Tailscale：基包 0.6.9，无超级密码+防盗用户自设开启。
- classes2.dex：工程 src 重编译（不含 LockManager，避免与 classes.dex 重复）
- classes.dex：smali 替换 LockManager 为用户自设版（hasPassword/setPassword）
- Manifest：versionName 0.7.3 / versionCode 47
- 同签名重打包
"""
import hashlib, importlib.util, os, shutil, struct, subprocess, sys, zipfile

HOME = os.path.expanduser('~')
APPS = os.path.join(HOME, 'workspace/apps')
PROJECT = os.path.join(APPS, 'muse-assistant-project')
TOOLS = os.path.join(HOME, 'workspace/gh-accel/tools/android-14')
JDK = os.path.join(HOME, 'workspace/gh-accel/tools/jdk-17.0.21.1+2')
ANDROID_JAR = os.path.join(HOME, 'workspace/gh-accel/tools/android-34/android.jar')
APKTOOL_JAR = os.path.join(APPS, 'tools/apktool_2.12.1.jar')
SIGN = os.path.join(APPS, 'signing')
BASE = os.path.join(APPS, 'muse-agent-0.6.9-chromium.apk')
OUT = os.path.join(APPS, 'muse-agent-0.7.3-core.apk')
WORK = os.path.join(PROJECT, 'build/work-public073')
ENV = dict(os.environ, PATH=os.path.join(JDK, 'bin') + ':' + os.environ['PATH'])

def run(cmd):
    print('  $', ' '.join(cmd[:5]), '...' if len(cmd) > 5 else '')
    r = subprocess.run(cmd, capture_output=True, text=True, env=ENV)
    if r.returncode != 0:
        print(r.stdout[-3000:]); print(r.stderr[-3000:], file=sys.stderr)
        raise SystemExit('失败 rc=%d %s' % (r.returncode, cmd[0]))
    return r

def javac(cp, dest, srcs):
    os.makedirs(dest, exist_ok=True)
    run([os.path.join(JDK, 'bin/javac'), '-encoding', 'UTF-8', '-source', '8',
         '-target', '8', '-cp', cp, '-d', dest] + srcs)

def d8(class_files, out_dir):
    os.makedirs(out_dir, exist_ok=True)
    run([os.path.join(TOOLS, 'd8'), '--min-api', '24', '--lib', ANDROID_JAR,
         '--output', out_dir] + class_files)
    return open(os.path.join(out_dir, 'classes.dex'), 'rb').read()

def class_files(root):
    out = []
    for dp, _d, fs in os.walk(root):
        out += [os.path.join(dp, f) for f in fs if f.endswith('.class')]
    return sorted(out)

if os.path.isdir(WORK):
    shutil.rmtree(WORK)
os.makedirs(WORK)
zin = zipfile.ZipFile(BASE)

# ---- 1. classes2 ----
print('== 编译 classes2（不含 LockManager）')
stub_srcs = []
for dp, _d, fs in os.walk(os.path.join(PROJECT, 'stubs-compile')):
    stub_srcs += [os.path.join(dp, f) for f in fs if f.endswith('.java')]
stub_classes = os.path.join(WORK, 'stub-classes')
javac(ANDROID_JAR, stub_classes, stub_srcs)
srcs = []
for dp, _d, fs in os.walk(os.path.join(PROJECT, 'src/main/java')):
    for f in fs:
        if f.endswith('.java') and f != 'LockManager.java':
            srcs.append(os.path.join(dp, f))
gen = os.path.join(WORK, 'gen/com/jj/museagent')
os.makedirs(gen, exist_ok=True)
tmpl = open(os.path.join(PROJECT, 'src/main/java/com/jj/museagent/MirrorUpdater.java.tmpl'),
            encoding='utf-8').read().replace('__PKG__', 'com.jj.museagent')
open(os.path.join(gen, 'MirrorUpdater.java'), 'w', encoding='utf-8').write(tmpl)
srcs.append(os.path.join(gen, 'MirrorUpdater.java'))
print('  源文件', len(srcs))
c2_classes = os.path.join(WORK, 'classes2-classes')
javac(ANDROID_JAR + ':' + stub_classes, c2_classes, sorted(srcs))
classes2 = d8(class_files(c2_classes), os.path.join(WORK, 'dex2'))
assert b'Lcom/jj/museagent/next/NextHomeActivity;' in classes2
assert b'Lcom/jj/museagent/LockManager;' not in classes2 or b'hasPassword' in classes2
print('  classes2.dex', len(classes2))

# ---- 2. 新 LockManager -> smali -> 替换 classes.dex ----
print('== 编译新 LockManager')
lock_stub_dir = os.path.join(WORK, 'lock-stubs/com/jj/museagent')
os.makedirs(lock_stub_dir, exist_ok=True)
for name, body in [
    ('LogStore', 'public final class LogStore { public static synchronized void log(String t,String m){} }'),
    ('DeviceAdminReceiver', 'public class DeviceAdminReceiver extends android.app.admin.DeviceAdminReceiver {}'),
    ('MainActivity', 'public class MainActivity extends android.app.Activity {}'),
]:
    open(os.path.join(lock_stub_dir, name + '.java'), 'w').write(
        'package com.jj.museagent;\n' + body + '\n')
lock_stub_classes = os.path.join(WORK, 'lock-stub-classes')
javac(ANDROID_JAR, lock_stub_classes,
      [os.path.join(lock_stub_dir, f) for f in os.listdir(lock_stub_dir)])
lock_classes = os.path.join(WORK, 'lock-classes')
javac(ANDROID_JAR + ':' + lock_stub_classes, lock_classes,
      [os.path.join(PROJECT, 'src/main/java/com/jj/museagent/LockManager.java')])
lock_dex = d8(class_files(lock_classes), os.path.join(WORK, 'dex-lock'))
open(os.path.join(WORK, 'lock.dex'), 'wb').write(lock_dex)

print('== smali 替换 classes.dex 的 LockManager')
tool_classes = os.path.join(WORK, 'dextool-classes')
os.makedirs(tool_classes, exist_ok=True)
run([os.path.join(JDK, 'bin/javac'), '-encoding', 'UTF-8', '-cp', APKTOOL_JAR,
     '-d', tool_classes, os.path.join(PROJECT, 'build/tools/DexTool.java')])
cp = APKTOOL_JAR + ':' + tool_classes
java = os.path.join(JDK, 'bin/java')
smali_dir = os.path.join(WORK, 'smali')
open(os.path.join(WORK, 'classes-orig.dex'), 'wb').write(zin.read('classes.dex'))
run([java, '-cp', cp, 'DexTool', 'dis', os.path.join(WORK, 'classes-orig.dex'), smali_dir, '34'])
lock_smali_dir = os.path.join(WORK, 'smali-lock')
run([java, '-cp', cp, 'DexTool', 'dis', os.path.join(WORK, 'lock.dex'), lock_smali_dir, '34'])
target_dir = os.path.join(smali_dir, 'com/jj/museagent')
removed = [f for f in os.listdir(target_dir) if f.startswith('LockManager')]
for f in removed:
    os.remove(os.path.join(target_dir, f))
added = []
src_dir = os.path.join(lock_smali_dir, 'com/jj/museagent')
for f in os.listdir(src_dir):
    if f.startswith('LockManager'):
        shutil.copy(os.path.join(src_dir, f), os.path.join(target_dir, f))
        added.append(f)
print('  移除旧', removed, '加入新', added)
assert 'LockManager.smali' in added
# 去 Tailscale：TailnetBridge 入口 no-op，LocalServer 绑 0.0.0.0 局域网直连
import re as _re
_tb = os.path.join(smali_dir, 'com/jj/museagent/TailnetBridge.smali')
_t = open(_tb).read()
for _m in [r'public static login\(\)V', r'public static logout\(\)V',
           r'public static declared-synchronized start\(Landroid/content/Context;\)V',
           r'public static declared-synchronized stop\(\)V',
           r'public static restart\(Ljava/lang/String;\)V']:
    _t2 = _re.sub(r'(\.method ' + _m + r'\n)(.*?)(\.end method)',
                  r'\1    .locals 0\n    return-void\n\3', _t, flags=_re.S)
    assert _t2 != _t, _m
    _t = _t2
open(_tb, 'w').write(_t)
_ls = os.path.join(smali_dir, 'com/jj/museagent/LocalServer.smali')
_l = open(_ls).read()
assert '"127.0.0.1"' in _l
open(_ls, 'w').write(_l.replace('const-string v0, "127.0.0.1"', 'const-string v0, "0.0.0.0"'))
print('  已去 Tailscale 入口，LocalServer 绑 0.0.0.0')
dex_out = os.path.join(WORK, 'classes-patched.dex')
run([java, '-cp', cp, 'DexTool', 'asm', smali_dir, dex_out, '28'])
classes1 = bytearray(open(dex_out, 'rb').read())
assert classes1[:4] == b'dex\n'
classes1[4:7] = b'035'
classes1 = bytes(classes1)
for must in (b'hasPassword', b'setPassword', b'pw_hash_b64', b'enableAntiTheft', b'remoteUnlockWithKey', b'antitheft_enabled'):
    assert must in classes1, must
print('  classes.dex', len(classes1), '含 hasPassword/setPassword')

# ---- 3. Manifest 版本 ----
print('== Manifest 0.7.3 / code47')
spec = importlib.util.spec_from_file_location(
    'mirror_build', os.path.join(APPS, 'mirror-update/build.py'))
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
mod.RES.update({'label': 0x01010001, 'permission': 0x01010006})
ax = mod.Axml(zin.read('AndroidManifest.xml'))
ax.patch_version('0.7.3')
done = False
for ci, name, attrs in ax.elements():
    if name != 'manifest':
        continue
    c = ax.chunks[ci][1]
    for ns, nm, raw, tt, td, ao in attrs:
        if ax.strings[nm] == 'versionCode':
            struct.pack_into('<I', c, ao + 16, 47)
            done = True
    break
assert done
manifest = ax.build()

# ---- 4. 重打包签名 ----
print('== 重打包签名')
unsigned = os.path.join(WORK, 'unsigned.apk')
aligned = os.path.join(WORK, 'aligned.apk')
replaced = {'AndroidManifest.xml': manifest, 'classes.dex': classes1,
            'classes2.dex': classes2}
with zipfile.ZipFile(unsigned, 'w') as z:
    for info in zin.infolist():
        n = info.filename
        if n == 'lib/arm64-v8a/libtsbridge.so' or n == 'lib/arm64-v8a/libcef.so':
            continue
        if n.startswith('classes') and n.endswith('.dex') and n not in ('classes.dex','classes2.dex'):
            continue
        if n.startswith('assets/cefrium/') or '+com.cefrium+' in n:
            continue
        if n.startswith('META-INF/') and n.rsplit('.', 1)[-1] in ('SF', 'RSA', 'DSA', 'EC', 'MF'):
            continue
        data = replaced.pop(n, None)
        if data is None:
            data = zin.read(n)
        zi = zipfile.ZipInfo(n, date_time=(1980, 1, 1, 0, 0, 0))
        zi.compress_type = info.compress_type
        zi.external_attr = info.external_attr
        z.writestr(zi, data)
assert not replaced, replaced.keys()
run([os.path.join(TOOLS, 'zipalign'), '-f', '-p', '4', unsigned, aligned])
props = {}
for line in open(os.path.join(SIGN, 'signing.properties')):
    if '=' in line:
        k, v = line.strip().split('=', 1)
        props[k] = v
run([os.path.join(TOOLS, 'apksigner'), 'sign',
     '--ks', os.path.join(SIGN, props['keystore']),
     '--ks-key-alias', props['alias'],
     '--ks-pass', 'pass:' + props['storePassword'],
     '--key-pass', 'pass:' + props['keyPassword'],
     '--out', OUT, aligned])

def certs(apk):
    r = subprocess.run([os.path.join(TOOLS, 'apksigner'), 'verify', '--print-certs', apk],
                       capture_output=True, text=True, env=ENV)
    return r.returncode, [l.split(':', 1)[1].strip() for l in r.stdout.splitlines()
                          if 'SHA-256 digest' in l]
brc, bc = certs(BASE)
orc, oc = certs(OUT)
print('  签名基包', brc, '新包', orc, '一致', bc == oc and bool(bc))
assert orc == 0 and bc == oc
r = run([os.path.join(TOOLS, 'aapt'), 'dump', 'badging', OUT])
print(' ', r.stdout.splitlines()[0])
assert "versionCode='47'" in r.stdout and "versionName='0.7.3'" in r.stdout
data = open(OUT, 'rb').read()
print('OUT', OUT, len(data), 'md5', hashlib.md5(data).hexdigest(),
      'sha256', hashlib.sha256(data).hexdigest())
