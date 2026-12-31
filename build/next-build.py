#!/usr/bin/env python3
"""Muse 助手 0.6.6 构建（简洁唯一界面）：二进制注入式（不重建 Gradle 工程）。

管线：
  1. 编译新代码 src/main/java/**（+ 可选 ~/workspace/apps/next-src/**，同名类取 mtime 新者）
     + MirrorUpdater 模板副本（onCreate 反射调用 Next.init）
     + 缺失的必需类用 stubs/ 占位（日志明示 STUB，待替换）
     编译期 classpath = android.jar + stubs-compile/（旧类签名 stub，不进 dex）
     -> d8 -> classes2.dex（替换 0.6.4 的旧 classes2.dex，MirrorUpdater 仍在其中）
  2. smali 补丁 classes.dex：baksmali 全量反汇编 -> LocalServer.handleMcp 方法体
     改为委托 com.jj.museagent.next.NextMcp.handle（签名逐字一致，只换 invoke 目标，
     鉴权/档位判定仍在调用方 LocalServer.handle）-> smali 回编（api 28，dex039，
     再把 magic 版本号写回 035：内容无 035 之后特性，原 dex 即 035；
     未打补丁往返实测与原 dex 仅差版本号 1 字节）
     工具：apktool_2.12.1.jar 内置 baksmali/smali 库 + build/tools/DexTool.java 薄封装
  3. Manifest 二进制补丁（复用 mirror-update/build.py 的 Axml）：
     versionName 0.6.5 / versionCode+1、新增 NextHomeActivity（exported+label+
     自定义 action intent-filter）、NextNotifyService（BIND_NOTIFICATION_LISTENER_SERVICE
     + NotificationListenerService intent-filter）；保留原 application name 与 provider
  4. 重打包（保留各条目压缩方式）-> zipalign -> 同签名（signing/）-> 验证：
     apksigner 指纹与基包一致、aapt badging、xmltree 含新组件、dex 类清单断言

用法：
  python3 build/next-build.py [--base <0.6.4.apk>] [--out <0.6.5.apk>]
                              [--no-smali] [--keep-work]
环境变量可覆盖：ANDROID_TOOLS JDK_HOME ANDROID_JAR APKTOOL_JAR SIGN_DIR
默认基包 ~/workspace/apps/muse-agent-0.6.4.apk，默认输出 ~/workspace/apps/muse-agent-0.6.6.apk
不安装到手机。
"""
import argparse
import hashlib
import importlib.util
import os
import re
import shutil
import struct
import subprocess
import sys
import zipfile

HOME = os.path.expanduser('~')
APPS = os.path.join(HOME, 'workspace/apps')


def find_project():
    here = os.path.dirname(os.path.abspath(__file__))
    for cand in (os.path.dirname(here), here,
                 os.path.join(APPS, 'muse-assistant-project')):
        if os.path.isdir(os.path.join(cand, 'src/main/java')):
            return cand
    raise SystemExit('找不到工程目录 muse-assistant-project')


PROJECT = find_project()
TOOLS = os.environ.get('ANDROID_TOOLS', os.path.join(HOME, 'workspace/gh-accel/tools/android-14'))
JDK = os.environ.get('JDK_HOME', os.path.join(HOME, 'workspace/gh-accel/tools/jdk-17.0.21.1+2'))
ANDROID_JAR = os.environ.get('ANDROID_JAR',
                             os.path.join(HOME, 'workspace/gh-accel/tools/android-34/android.jar'))
APKTOOL_JAR = os.environ.get('APKTOOL_JAR', os.path.join(APPS, 'tools/apktool_2.12.1.jar'))
SIGN = os.environ.get('SIGN_DIR', os.path.join(APPS, 'signing'))
WORK = os.path.join(PROJECT, 'build/work')
NEW_VERSION = '0.6.6'
# 必需新类：src 中缺失时用 stubs/ 占位（明确标注待替换）
REQUIRED_NEXT = ['Next', 'NextMcp', 'NextNotifyService', 'ScriptPolicy']
# 编译期 stub 的旧类：绝不能出现在 classes2.dex
OLD_CLASSES = ['Prefs', 'AgentService', 'TailnetBridge', 'VirtualDisplayManager',
               'PluginManager', 'EventStore', 'LogStore', 'TaskExecutor',
               'DeviceInfo', 'AgentNotificationListener', 'AgentAccessibilityService',
               'LocalServer', 'MainActivity']


def run(cmd, **kw):
    print('  $', ' '.join(cmd[:6]), '...' if len(cmd) > 6 else '')
    r = subprocess.run(cmd, capture_output=True, text=True, **kw)
    if r.returncode != 0:
        print(r.stdout[-4000:])
        print(r.stderr[-4000:], file=sys.stderr)
        raise SystemExit('命令失败 rc=%d: %s' % (r.returncode, cmd[0]))
    return r


def load_axml():
    """复用 mirror-update/build.py 的 Axml（不复制代码，避免双份漂移）。"""
    path = os.path.join(APPS, 'mirror-update/build.py')
    spec = importlib.util.spec_from_file_location('mirror_build', path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    # 补齐本构建用到的 android 属性 res id（Axml.build 会据此扩展 resource map）
    mod.RES.update({'label': 0x01010001, 'permission': 0x01010006})
    return mod


# ---------- dex 类清单（最小解析：type_ids -> descriptor 字符串） ----------

def dex_class_descriptors(data):
    def u32(o):
        return struct.unpack_from('<I', data, o)[0]

    string_count, string_off = u32(56), u32(60)
    type_count, type_off = u32(64), u32(68)
    class_count, class_off = u32(96), u32(100)

    def string_at(idx):
        off = u32(string_off + 4 * idx)
        # uleb128 utf16 长度，跳过
        p = off
        while data[p] & 0x80:
            p += 1
        p += 1
        end = data.index(b'\x00', p)
        return data[p:end].decode('utf-8', 'replace')

    types = []
    for i in range(type_count):
        types.append(string_at(u32(type_off + 4 * i)))
    classes = []
    for i in range(class_count):
        class_idx = u32(class_off + 32 * i)
        classes.append(types[class_idx])
    return classes


def dex_header_counts(data):
    v = struct.unpack_from('<14I', data, 56)
    return {'version': data[4:7].decode(), 'strings': v[0], 'types': v[2],
            'protos': v[4], 'fields': v[6], 'methods': v[8], 'classes': v[10]}


# ---------- 1. 编译新代码 -> classes2.dex ----------

def collect_sources():
    """返回 (java 文件列表, 使用的 stub 类名列表)。工程 src 优先，apps/next-src 补充。"""
    by_rel = {}
    roots = [os.path.join(PROJECT, 'src/main/java'),
             os.path.join(APPS, 'next-src')]
    for root in roots:
        if not os.path.isdir(root):
            continue
        for dirpath, _dirs, files in os.walk(root):
            for f in files:
                if not f.endswith('.java'):
                    continue
                full = os.path.join(dirpath, f)
                rel = os.path.relpath(full, root)
                if rel in by_rel:
                    # 同名源码（工程 src 与 apps/next-src 并行开发）：取 mtime 新者
                    if os.path.getmtime(full) > os.path.getmtime(by_rel[rel]):
                        print('  WARN 同名源码取较新者:', full, '（弃', by_rel[rel] + '）')
                        by_rel[rel] = full
                    else:
                        print('  WARN 同名源码跳过（较旧）:', full)
                    continue
                by_rel[rel] = full
    stubs_used = []
    for name in REQUIRED_NEXT:
        rel = 'com/jj/museagent/next/%s.java' % name
        if rel not in by_rel:
            stub = os.path.join(PROJECT, 'stubs', rel)
            if not os.path.isfile(stub):
                raise SystemExit('必需类 %s 在 src 中缺失且无 stub: %s' % (name, stub))
            by_rel[rel] = stub
            stubs_used.append(name)
            print('  STUB 占位（待替换）: com.jj.museagent.next.%s <- stubs/' % name)
    return sorted(by_rel.values()), stubs_used


def compile_classes2(work):
    print('== 编译新代码 -> classes2.dex')
    srcs, stubs_used = collect_sources()
    for s in srcs:
        print('   ', os.path.relpath(s, HOME))
    # MirrorUpdater 模板副本生成
    tmpl_path = os.path.join(PROJECT,
                             'src/main/java/com/jj/museagent/MirrorUpdater.java.tmpl')
    gen_dir = os.path.join(work, 'gen/com/jj/museagent')
    os.makedirs(gen_dir, exist_ok=True)
    tmpl = open(tmpl_path, encoding='utf-8').read().replace('__PKG__', 'com.jj.museagent')
    mirror_java = os.path.join(gen_dir, 'MirrorUpdater.java')
    open(mirror_java, 'w', encoding='utf-8').write(tmpl)
    srcs = srcs + [mirror_java]

    javac = os.path.join(JDK, 'bin/javac')
    env = dict(os.environ, PATH=os.path.join(JDK, 'bin') + ':' + os.environ['PATH'])
    # 编译期 stub（旧类签名）单独编译，只进 classpath 不进 dex
    stub_srcs = []
    for dirpath, _d, files in os.walk(os.path.join(PROJECT, 'stubs-compile')):
        stub_srcs += [os.path.join(dirpath, f) for f in files if f.endswith('.java')]
    stub_classes = os.path.join(work, 'stub-classes')
    os.makedirs(stub_classes, exist_ok=True)
    run([javac, '-encoding', 'UTF-8', '-source', '8', '-target', '8',
         '-cp', ANDROID_JAR, '-d', stub_classes] + stub_srcs, env=env)
    classes = os.path.join(work, 'classes')
    os.makedirs(classes, exist_ok=True)
    run([javac, '-encoding', 'UTF-8', '-source', '8', '-target', '8',
         '-cp', ANDROID_JAR + ':' + stub_classes, '-d', classes] + srcs, env=env)
    class_files = []
    for dirpath, _d, files in os.walk(classes):
        class_files += [os.path.join(dirpath, f) for f in files if f.endswith('.class')]
    print('  编译产出 %d 个 .class' % len(class_files))
    dex_dir = os.path.join(work, 'dex2')
    os.makedirs(dex_dir, exist_ok=True)
    run([os.path.join(TOOLS, 'd8'), '--min-api', '24', '--lib', ANDROID_JAR,
         '--output', dex_dir] + class_files, env=env)
    dex_path = os.path.join(dex_dir, 'classes.dex')
    data = open(dex_path, 'rb').read()
    descs = dex_class_descriptors(data)
    print('  classes2.dex %d bytes，类 %d 个:' % (len(data), len(descs)))
    for d in sorted(descs):
        print('    ', d)
    for must in ('Lcom/jj/museagent/MirrorUpdater;',
                 'Lcom/jj/museagent/next/NextHomeActivity;',
                 'Lcom/jj/museagent/next/NextMcp;',
                 'Lcom/jj/museagent/next/NextNotifyService;',
                 'Lcom/jj/museagent/next/Next;'):
        assert must in descs, 'classes2.dex 缺 %s' % must
    for old in OLD_CLASSES:
        assert 'Lcom/jj/museagent/%s;' % old not in descs, \
            '编译期 stub 误入 dex: %s' % old
    return data, stubs_used


# ---------- 2. smali 补丁 classes.dex ----------

HANDLE_MCP_SIG = ('handleMcp(Landroid/content/Context;Ljava/net/Socket;'
                  'Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;'
                  'Ljava/lang/String;Z)V')
DELEGATE_BODY = '''.method private static %s
    .locals 1
    .annotation system Ldalvik/annotation/Throws;
        value = {
            Ljava/lang/Exception;
        }
    .end annotation

    # 0.6.5 smali 补丁：委托新 MCP 实现（鉴权/档位已由调用方判定，tier 在 p5）
    invoke-static/range {p0 .. p6}, Lcom/jj/museagent/next/NextMcp;->handle(Landroid/content/Context;Ljava/net/Socket;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)Z

    move-result v0

    return-void
.end method''' % HANDLE_MCP_SIG

# 0.6.6：MainActivity 只作跳转壳，唯一界面 NextHomeActivity（转发 extras，含 LOCK_PROMPT）
REDIRECT_BODY = """.method protected onCreate(Landroid/os/Bundle;)V
    .locals 3

    invoke-super {p0, p1}, Landroid/app/Activity;->onCreate(Landroid/os/Bundle;)V

    new-instance v0, Landroid/content/Intent;

    const-class v1, Lcom/jj/museagent/next/NextHomeActivity;

    invoke-direct {v0, p0, v1}, Landroid/content/Intent;-><init>(Landroid/content/Context;Ljava/lang/Class;)V

    invoke-virtual {p0}, Landroid/app/Activity;->getIntent()Landroid/content/Intent;

    move-result-object v2

    if-eqz v2, :skip_extras

    invoke-virtual {v0, v2}, Landroid/content/Intent;->putExtras(Landroid/content/Intent;)Landroid/content/Intent;

    :skip_extras
    invoke-virtual {p0, v0}, Landroid/content/Context;->startActivity(Landroid/content/Intent;)V

    invoke-virtual {p0}, Landroid/app/Activity;->finish()V

    return-void
.end method"""


def patch_classes_dex(base_dex, work):
    print('== smali 补丁 classes.dex（LocalServer.handleMcp -> NextMcp.handle）')
    if not os.path.isfile(APKTOOL_JAR):
        raise SystemExit(
            '缺 apktool jar: %s\n下载（GitHub 镜像）: curl -L -o %s '
            'https://gh-proxy.com/https://github.com/iBotPeaches/Apktool/'
            'releases/download/v2.12.1/apktool_2.12.1.jar\n或用 --no-smali 跳过（MCP 保持旧实现）'
            % (APKTOOL_JAR, APKTOOL_JAR))
    orig_counts = dex_header_counts(base_dex)
    print('  原 classes.dex', orig_counts, len(base_dex), 'bytes')
    dex_in = os.path.join(work, 'classes-orig.dex')
    open(dex_in, 'wb').write(base_dex)
    # 编译 DexTool
    tool_classes = os.path.join(work, 'dextool-classes')
    os.makedirs(tool_classes, exist_ok=True)
    env = dict(os.environ, PATH=os.path.join(JDK, 'bin') + ':' + os.environ['PATH'])
    run([os.path.join(JDK, 'bin/javac'), '-encoding', 'UTF-8', '-cp', APKTOOL_JAR,
         '-d', tool_classes,
         os.path.join(PROJECT, 'build/tools/DexTool.java')], env=env)
    cp = APKTOOL_JAR + ':' + tool_classes
    java = os.path.join(JDK, 'bin/java')
    smali_dir = os.path.join(work, 'smali')
    run([java, '-cp', cp, 'DexTool', 'dis', dex_in, smali_dir, '34'], env=env)
    target = os.path.join(smali_dir, 'com/jj/museagent/LocalServer.smali')
    text = open(target, encoding='utf-8').read()
    pattern = re.compile(r'\.method private static ' + re.escape(HANDLE_MCP_SIG)
                         + r'\n.*?^\.end method', re.S | re.M)
    m = pattern.search(text)
    assert m, 'LocalServer.smali 中找不到 handleMcp 方法'
    print('  原 handleMcp 方法体 %d 行 -> 委托体' % m.group(0).count('\n'))
    text = text[:m.start()] + DELEGATE_BODY + text[m.end():]
    open(target, 'w', encoding='utf-8').write(text)
    # MainActivity.onCreate -> 跳转 NextHomeActivity（唯一界面，原版页面不再出现）
    main_target = os.path.join(smali_dir, 'com/jj/museagent/MainActivity.smali')
    mtext = open(main_target, encoding='utf-8').read()
    mpattern = re.compile(r'\.method protected onCreate\(Landroid/os/Bundle;\)V\n.*?^\.end method', re.S | re.M)
    mm = mpattern.search(mtext)
    assert mm, 'MainActivity.smali 中找不到 onCreate'
    print('  原 MainActivity.onCreate %d 行 -> 跳转壳' % mm.group(0).count('\n'))
    mtext = mtext[:mm.start()] + REDIRECT_BODY + mtext[mm.end():]
    open(main_target, 'w', encoding='utf-8').write(mtext)
    dex_out = os.path.join(work, 'classes-patched.dex')
    run([java, '-cp', cp, 'DexTool', 'asm', smali_dir, dex_out, '28'], env=env)
    data = bytearray(open(dex_out, 'rb').read())
    # 内容无 dex035 之后特性（原包即 035，未补丁往返仅差版本号），写回 035 保旧设备兼容；
    # magic 不参与 dex checksum/signature，无需重算。
    assert data[:4] == b'dex\n'
    print('  回编 dex 版本 %s -> 写回 035' % data[4:7].decode())
    data[4:7] = b'035'
    counts = dex_header_counts(bytes(data))
    print('  补丁后 classes.dex', counts, len(data), 'bytes')
    assert counts['classes'] == orig_counts['classes'], '类数变化，补丁异常'
    assert b'Lcom/jj/museagent/next/NextMcp;' in bytes(data), '补丁 dex 无 NextMcp 引用'
    assert b'Lcom/jj/museagent/next/NextHomeActivity;' in bytes(data), '补丁 dex 无 NextHomeActivity 跳转引用'
    descs = dex_class_descriptors(bytes(data))
    assert 'Lcom/jj/museagent/LocalServer;' in descs
    return bytes(data)


# ---------- 3. Manifest 补丁 ----------

def nested_element(ax, mod, elem, attrs, children):
    """生成带子元素的 AXML chunk 列表。attrs 按 res id 排序；children 同结构递归。
    attrs: [(name, ('s',str)|('b',bool))]，children: [(elem, attrs, children)]"""
    ns = ax.sidx(mod.ANDROID_NS)
    en = ax.sidx(elem)
    attrs = sorted(attrs, key=lambda a: mod.RES.get(a[0], 0xffffffff))
    body = bytearray()
    body += struct.pack('<HHI', 0x0102, 16, 36 + 20 * len(attrs))
    body += struct.pack('<II', 0, 0xffffffff)
    body += struct.pack('<II', 0xffffffff, en)
    body += struct.pack('<HHHHHH', 20, 20, len(attrs), 0, 0, 0)
    for an, (kind, v) in attrs:
        nm = ax.sidx(an)
        if kind == 's':
            val = ax.sidx(v)
            body += struct.pack('<IIIHBBI', ns, nm, val, 8, 0, 0x03, val)
        else:
            body += struct.pack('<IIIHBBI', ns, nm, 0xffffffff, 8, 0, 0x12,
                                0xffffffff if v else 0)
    chunks = [[0x0102, body]]
    for c_elem, c_attrs, c_children in children:
        chunks += nested_element(ax, mod, c_elem, c_attrs, c_children)
    end = struct.pack('<HHIII', 0x0103, 16, 24, 0, 0xffffffff) \
        + struct.pack('<II', 0xffffffff, en)
    chunks.append([0x0103, bytearray(end)])
    return chunks


def patch_manifest(data):
    print('== Manifest 补丁')
    mod = load_axml()
    ax = mod.Axml(data)
    ax.patch_version(NEW_VERSION)
    # 基包 0.6.4 code38，0.6.5 已用 code39，本版固定 code40 保证覆盖升级
    for ci, name, attrs in ax.elements():
        if name != 'manifest':
            continue
        c = ax.chunks[ci][1]
        for ns, nm, raw, tt, td, ao in attrs:
            if ax.strings[nm] == 'versionCode':
                struct.pack_into('<I', c, ao + 16, 40)
                print('  versionCode 固定 -> 40')
        break
    # 定位 application 及其结束 chunk；校验现有组件
    app_ci = app_end_ci = None
    existing = []
    for ci, name, attrs in ax.elements():
        vals = {}
        for ns, nm, raw, tt, td, ao in attrs:
            if tt == 3:
                vals[ax.strings[nm]] = ax.strings[td]
        if name == 'application' and app_ci is None:
            app_ci = ci
            print('  application android:name =', vals.get('name'))
            assert vals.get('name') == 'com.jj.museagent.MirrorUpdater', \
                'application name 不是 MirrorUpdater，基包不对，停'
        if name in ('activity', 'service', 'provider'):
            existing.append((name, vals.get('name'), vals.get('authorities')))
    for ci, (t, c) in enumerate(ax.chunks):
        if t == 0x0103 and ax.strings[struct.unpack_from('<I', c, 20)[0]] == 'application':
            app_end_ci = ci
    assert app_ci is not None and app_end_ci is not None
    names = [n for _k, n, _a in existing]
    for must in ('com.jj.museagent.ApkProvider', 'rikka.shizuku.ShizukuProvider',
                 'com.jj.museagent.MainActivity'):
        assert must in names, '原组件缺失: %s' % must
    print('  原 provider/activity 保留:', [n for n in names if n])
    for new_cls in ('com.jj.museagent.next.NextHomeActivity',
                    'com.jj.museagent.next.NextNotifyService'):
        assert new_cls not in names, '%s 已在 Manifest 中，基包可能已是 0.6.5，停' % new_cls
    # 唯一界面：LAUNCHER 从 MainActivity 移到 NextHomeActivity；
    # MainActivity 的 LAUNCHER category 改 DEFAULT（类保留作跳转壳，见 smali 补丁）
    in_main = False
    launcher_moved = 0
    for ci, name, attrs in ax.elements():
        vals = {}
        for ns, nm, raw, tt, td, ao in attrs:
            if tt == 3:
                vals[ax.strings[nm]] = ax.strings[td]
        if name == 'activity':
            in_main = vals.get('name') == 'com.jj.museagent.MainActivity'
        elif in_main and name == 'category' and \
                vals.get('name') == 'android.intent.category.LAUNCHER':
            ax.set_attr(ci, 'name', 'android.intent.category.DEFAULT')
            launcher_moved += 1
            in_main = False
    assert launcher_moved == 1, 'MainActivity LAUNCHER category 未找到/多于一个: %d' % launcher_moved
    print('  LAUNCHER 已从 MainActivity 移出')
    inserts = []
    inserts += nested_element(ax, mod, 'activity', [
        ('label', ('s', 'Muse助手')),
        ('name', ('s', 'com.jj.museagent.next.NextHomeActivity')),
        ('exported', ('b', True)),
    ], [('intent-filter', [], [
        ('action', [('name', ('s', 'android.intent.action.MAIN'))], []),
        ('category', [('name', ('s', 'android.intent.category.LAUNCHER'))], []),
        ('action', [('name', ('s', 'com.jj.museagent.next.HOME'))], []),
        ('category', [('name', ('s', 'android.intent.category.DEFAULT'))], []),
    ])])
    print('  + activity NextHomeActivity LAUNCHER label=Muse助手（唯一界面）')
    inserts += nested_element(ax, mod, 'service', [
        ('label', ('s', 'Muse助手通知操作')),
        ('name', ('s', 'com.jj.museagent.next.NextNotifyService')),
        ('permission', ('s', 'android.permission.BIND_NOTIFICATION_LISTENER_SERVICE')),
        ('exported', ('b', True)),
    ], [('intent-filter', [], [
        ('action', [('name', ('s',
                 'android.service.notification.NotificationListenerService'))], []),
    ])])
    print('  + service NextNotifyService BIND_NOTIFICATION_LISTENER_SERVICE')
    ax.chunks[app_end_ci:app_end_ci] = inserts
    return ax.build()


# ---------- 4. 重打包 + 对齐 + 签名 + 验证 ----------

def cert_digest(apk, env):
    r = subprocess.run([os.path.join(TOOLS, 'apksigner'), 'verify',
                        '--print-certs', apk],
                       capture_output=True, text=True, env=env)
    digests = [l.split(':', 1)[1].strip() for l in r.stdout.splitlines()
               if 'SHA-256 digest' in l]
    return r.returncode, digests


def build(base_apk, out_apk, do_smali, keep_work):
    print('== 基包 %s -> %s' % (base_apk, out_apk))
    if os.path.isdir(WORK):
        shutil.rmtree(WORK)
    os.makedirs(WORK)
    env = dict(os.environ, PATH=os.path.join(JDK, 'bin') + ':' + os.environ['PATH'])
    zin = zipfile.ZipFile(base_apk)
    names = zin.namelist()
    assert 'classes.dex' in names and 'AndroidManifest.xml' in names
    classes2, stubs_used = compile_classes2(WORK)
    classes1 = patch_classes_dex(zin.read('classes.dex'), WORK) if do_smali \
        else zin.read('classes.dex')
    if not do_smali:
        print('== 跳过 smali 补丁（--no-smali）：MCP 保持旧实现，NextMcp 不会被调用')
    manifest = patch_manifest(zin.read('AndroidManifest.xml'))

    unsigned = os.path.join(WORK, 'unsigned.apk')
    aligned = os.path.join(WORK, 'aligned.apk')
    replaced = {'AndroidManifest.xml': manifest, 'classes.dex': classes1,
                'classes2.dex': classes2}
    with zipfile.ZipFile(unsigned, 'w') as z:
        for info in zin.infolist():
            n = info.filename
            if n.startswith('META-INF/') and \
                    n.rsplit('.', 1)[-1] in ('SF', 'RSA', 'DSA', 'EC', 'MF'):
                continue
            data = replaced.pop(n, None)
            if data is None:
                data = zin.read(n)
            zi = zipfile.ZipInfo(n, date_time=(1980, 1, 1, 0, 0, 0))
            zi.compress_type = info.compress_type
            zi.external_attr = info.external_attr
            z.writestr(zi, data)
        for n, data in replaced.items():  # 基包没有的条目（如无 classes2 时）
            zi = zipfile.ZipInfo(n, date_time=(1980, 1, 1, 0, 0, 0))
            zi.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(zi, data)
            print('  新增条目', n)
    run([os.path.join(TOOLS, 'zipalign'), '-f', '-p', '4', unsigned, aligned], env=env)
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
         '--out', out_apk, aligned], env=env)

    print('== 验证')
    base_rc, base_certs = cert_digest(base_apk, env)
    out_rc, out_certs = cert_digest(out_apk, env)
    print('  基包签名 rc=%d %s' % (base_rc, base_certs))
    print('  新包签名 rc=%d %s' % (out_rc, out_certs))
    assert out_rc == 0 and base_certs and base_certs == out_certs, '签名指纹与基包不一致！'
    print('  签名指纹与基包一致，可覆盖安装保数据')
    r = run([os.path.join(TOOLS, 'aapt'), 'dump', 'badging', out_apk], env=env)
    print(' ', r.stdout.splitlines()[0])
    assert "versionName='%s'" % NEW_VERSION in r.stdout
    r = run([os.path.join(TOOLS, 'aapt'), 'dump', 'xmltree', out_apk,
             'AndroidManifest.xml'], env=env)
    for must in ('NextHomeActivity', 'NextNotifyService',
                 'BIND_NOTIFICATION_LISTENER_SERVICE', 'MirrorUpdater',
                 'ApkProvider', 'ShizukuProvider'):
        assert must in r.stdout, 'xmltree 缺 %s' % must
        print('  xmltree 含', must)
    r = subprocess.run([os.path.join(TOOLS, 'zipalign'), '-c', '-p', '4', out_apk],
                       capture_output=True, text=True, env=env)
    print('  zipalign check rc=', r.returncode)
    assert r.returncode == 0
    data = open(out_apk, 'rb').read()
    print('  OUT %s %d bytes sha256=%s' % (out_apk, len(data),
                                           hashlib.sha256(data).hexdigest()))
    if stubs_used:
        print('  注意：以下类为 STUB 占位，待真实现替换后重构建:', ', '.join(stubs_used))
    if not keep_work:
        shutil.rmtree(WORK, ignore_errors=True)
    else:
        print('  工作目录保留:', WORK)


if __name__ == '__main__':
    ap = argparse.ArgumentParser(description='Muse 助手 0.6.6 构建（简洁唯一界面）')
    ap.add_argument('--base', default=os.path.join(APPS, 'muse-agent-0.6.4.apk'))
    ap.add_argument('--out', default=os.path.join(APPS, 'muse-agent-0.6.6.apk'))
    ap.add_argument('--no-smali', action='store_true',
                    help='跳过 handleMcp smali 补丁（MCP 保持旧实现）')
    ap.add_argument('--keep-work', action='store_true')
    args = ap.parse_args()
    build(args.base, args.out, not args.no_smali, args.keep_work)
