#!/usr/bin/env python3
"""Build the HALs a firmware of one Android release can lack, for one guest ABI.

    python3 build.py <api> <x86|x86_64|arm32> [hal ...]        AOSP=<dir with <api>/ trees> ZIG="python3 -m ziglang"

The trees (aosp-mirror-neo, one release branch each, with generated HIDL headers in gen/) come from fetch.sh, hidlgen.sh and gen.sh
beside this file. Our own sources are used where we have them (sensors module, gralloc module, audio module, hwcomposer module); the
HIDL implementations are AOSP's. Output: app/src/main/assets/engines/fill/<api>/<abi>/<hal>/ with '#' for '/' in the names.
Each <hal> directory is a self-contained group (program, libraries, rc, VINTF fragment): TreeFixer installs a group as a whole,
only when the firmware has no HAL of that kind.
"""
import glob, hashlib, os, re, shutil, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
NATIVE = os.path.dirname(HERE)
ZIG = os.environ.get('ZIG', 'python3 -m ziglang').split()
api, abi = int(sys.argv[1]), sys.argv[2]
A = os.path.join(os.environ.get('AOSP', os.path.join(HERE, 'aosp')), str(api))
OUT = os.path.join(NATIVE, '..', 'app', 'src', 'main', 'assets', 'engines', 'fill', str(api), abi)
WORK = os.path.join(os.environ.get('HALWORK', os.path.join(HERE, 'work')), str(api), abi)
os.makedirs(WORK, exist_ok=True)

TRIPLE, LIB, LINKER, ASM, EXTRA = {
    'x86_64': ('x86_64-linux-android', 'lib64', '/system/bin/linker64', 'asm-x86', []),
    'x86': ('x86-linux-android', 'lib', '/system/bin/linker', 'asm-x86', ['-DLONG_BIT=32']),
    'arm32': ('arm-linux-androideabi', 'lib', '/system/bin/linker', 'asm-arm',
              ['-DLONG_BIT=32', '-mcpu=cortex_a7', '-mfloat-abi=softfp', '-mfpu=neon']),
}[abi]
TREBLE_OLD = api <= 28          # libhidltransport / libhwbinder are still separate libraries


def run(cmd, what):
    p = subprocess.run(cmd, capture_output=True, text=True)
    if p.returncode:
        raise RuntimeError('%s\n%s' % (what, '\n'.join([l for l in p.stderr.splitlines() if 'error' in l][:6]) or p.stderr[-1500:]))
    return p.stdout


def toolchain():
    env = run(ZIG + ['env'], 'zig env')
    m = re.search(r'lib_dir"?\s*[:=]\s*"([^"]+)"', env)
    zl = m.group(1)
    ci, cfg = os.path.join(WORK, 'clang-inc'), os.path.join(WORK, 'cfg')
    if not os.path.isdir(ci):
        shutil.copytree(os.path.join(zl, 'include'), ci)
        for h in ('stdint.h', 'inttypes.h', 'stdatomic.h'):
            os.remove(os.path.join(ci, h))
    os.makedirs(cfg, exist_ok=True)
    open(os.path.join(cfg, '__config_site'), 'w').write(
        '#ifndef _LIBCPP_CONFIG_SITE\n#define _LIBCPP_CONFIG_SITE\n#define _LIBCPP_HAS_THREAD_API_PTHREAD\n#endif\n')
    return zl, ci, cfg


ZL, CLANG_INC, CFG = toolchain()


def includes():
    roots = ['system_libhidl', 'system_libhwbinder', 'system_libfmq', 'system_core/libutils', 'system_core/libcutils',
             'system_core/libsync', 'system_core/libsystem', 'system_core/liblog', 'system_logging/liblog', 'system_libbase',
             'system_core/base', 'system_core/libbacktrace', 'system_core/libprocessgroup', 'system_media', 'hardware_libhardware',
             'frameworks_av', 'system_keymaster', 'hardware_interfaces/graphics', 'hardware_interfaces/sensors',
             'hardware_interfaces/power', 'hardware_interfaces/keymaster', 'boringssl', 'system_core/libgrallocusage', 'frameworks_native']
    out = ['gen']
    if api == 31:                   # android12-release's system_core has a libutils older than its own HAL sources
        out.append('../33/system_core/libutils/include')
    for r in roots:
        for d, sub, _ in os.walk(os.path.join(A, r)):
            sub[:] = sorted(s for s in sub if s not in ('test', 'tests', 'vts', 'fuzz', 'fuzzer', 'trusty'))
            b = os.path.basename(d)
            if b == 'include' or (b == 'base' and r == 'system_libfmq'):
                out.append(os.path.relpath(d, A))
    out.append('system_core/include')
    out.append(os.path.join(HERE, 'stub'))
    for d in ('libnativehelper/include/nativehelper', 'libnativehelper/include_deprecated'):
        out.append(d)
    return ['-I' + os.path.join(A, d) for d in out]


INC = includes()
# (8.x: the headers of Android 9, compiled for the older API level: their own predate today's clang)
BA = A if api >= 28 else os.path.join(os.path.dirname(A), '28')
BIONIC = [x for d in ('bionic/libc/include', 'bionic/libc/kernel/uapi', 'bionic/libc/kernel/uapi/' + ASM, 'bionic/libc/kernel/android/uapi')
          for x in ('-isystem', os.path.join(BA, d))]
LIBCXX = []
# (the 8.x trees' libc++ headers do not compile with today's clang; the std::__1 ABI is the same)
for base in [os.path.join(os.path.dirname(A), str(k)) for k in (max(api, 28) if api < 29 else api, api - 1, 33, 31)]:
    if os.path.isfile(os.path.join(base, 'libcxx/include/string')):
        LIBCXX = ['-isystem', CFG, '-isystem', base + '/libcxx/include', '-isystem', base + '/libcxxabi/include']
        break
STD = 'c++17' if api < 35 else 'c++20'
COMMON = ['-target', TRIPLE, '-fPIC', '-Os', '-w', '-fno-stack-protector', '-D__ANDROID_API__=%d' % max(api, 26),
          '-DANDROID_VNDK', '-D__ANDROID_VNDK__'] + EXTRA


def compile_one(src, extra=()):
    cpp = src.endswith(('.cpp', '.cc'))
    key = hashlib.md5((src + ' '.join(extra)).encode()).hexdigest()[:12]
    obj = os.path.join(WORK, '%s-%s.o' % (os.path.splitext(os.path.basename(src))[0], key))
    if os.path.exists(obj):
        return obj
    if cpp:
        cmd = ZIG + ['c++'] + COMMON + ['-std=' + STD, '-fno-exceptions', '-fno-rtti', '-D_LIBCPP_HAS_THREAD_API_PTHREAD',
                                        '-nostdinc', '-nostdinc++'] + (['-D_USING_LIBCXX'] if api <= 29 else []) + LIBCXX + ['-isystem', CLANG_INC]
    else:
        cmd = ZIG + ['cc'] + COMMON + ['-std=gnu11', '-nostdinc', '-isystem', CLANG_INC, '-fno-unwind-tables',
                                       '-fno-asynchronous-unwind-tables']
    run(cmd + list(extra) + INC + BIONIC + ['-c', src, '-o', obj + '.new'], 'compile ' + os.path.relpath(src, os.path.dirname(A)))
    if cpp:
        # zig's clang emits the generated headers' `inline constexpr hidl_enum_values<E>` specialisations as strong symbols
        run(['arm-linux-gnueabi-objcopy' if abi == 'arm32' else 'objcopy', '-w', '-W', '*hidl_enum_values*', obj + '.new'], 'objcopy')
    os.replace(obj + '.new', obj)
    return obj


def compiler_rt():
    """__udivdi3 / __aeabi_* and friends, private to each output"""
    obj, vs = os.path.join(WORK, 'crt.o'), os.path.join(WORK, 'crt.map')
    if not os.path.exists(vs):
        run(ZIG + ['build-obj', ZL + '/compiler_rt.zig', '-target', TRIPLE, '-OReleaseSmall', '-fPIC', '-femit-bin=' + obj]
            + (['-mcpu=cortex_a7'] if abi == 'arm32' else []), 'compiler-rt')
        names = sorted({l.split()[-1] for l in run(['nm', '--defined-only', '-g', obj], 'nm').splitlines() if l.split()})
        open(vs, 'w').write('{ local:\n' + ''.join(n + ';\n' for n in names) + '  __*; };\n')
    return ['-Wl,--gc-sections', '-Wl,--version-script=' + vs, obj]


def stub(soname, symbols=()):
    d = os.path.join(WORK, 'so', hashlib.md5(' '.join(symbols).encode()).hexdigest()[:8])
    os.makedirs(d, exist_ok=True)
    so = os.path.join(d, soname)
    if not os.path.exists(so):
        c = so + '.c'
        open(c, 'w').write(''.join('void %s(void){}\n' % s for s in symbols) or '')
        run(ZIG + ['cc', '-target', TRIPLE, '-w', '-fno-builtin', '-nostdlib', '-shared', '-fPIC', '-Wl,-soname,' + soname,
                   '-Wl,--build-id=none', '-o', so, c] + EXTRA[1:], 'stand-in ' + soname)
    return so


LDF = ['-Wl,--build-id=none', '-Wl,--hash-style=both', '-Wl,-z,norelro', '-Wl,-z,max-page-size=4096', '-Wl,--no-as-needed', '-Wl,-s']


def base_libs():
    l = ['libhidlbase.so', 'liblog.so', 'libutils.so', 'libcutils.so', 'libc++.so', 'libm.so', 'libdl.so']
    if TREBLE_OLD:
        l[1:1] = ['libhidltransport.so', 'libhwbinder.so']
    return l


def emit(path):
    out = os.path.join(OUT, path[0], path[1].replace('/', '#'))
    os.makedirs(os.path.dirname(out), exist_ok=True)
    return out


def text(hal, path, body):
    open(emit((hal, path)), 'w').write(body)


def shared(hal, path, objs, needed, soname=None):
    soname = soname or os.path.basename(path)
    run(ZIG + ['c++', '-target', TRIPLE, '-nostdlib', '-shared', '-Wl,-soname,' + soname] + EXTRA[1:] + LDF + objs
        + [compile_one(NATIVE + '/x86_64/gralloc2/dso_handle.c')] + compiler_rt()
        + [stub(n) for n in needed + base_libs() + ['libc.so']] + ['-o', emit((hal, path))], 'link ' + path)


def module(hal, path, source, extra=()):
    """one of our own C modules: every libc symbol it wants is named by a stand-in"""
    obj = compile_one(source, extra)
    und = [l.split()[-1] for l in run(['nm', '-u', obj], 'nm').splitlines()]
    crt = {l.split()[-1] for l in run(['nm', '--defined-only', '-g', compiler_rt()[-1]], 'nm').splitlines()}
    und = [s for s in und if s not in crt and s != '_GLOBAL_OFFSET_TABLE_']
    logs = [s for s in und if s.startswith('__android_log')]
    libs = [stub('libc.so', sorted(set(und) - set(logs)))] + ([stub('liblog.so', logs)] if logs else [])
    run(ZIG + ['c++', '-target', TRIPLE, '-nostdlib', '-shared', '-Wl,-soname,' + os.path.basename(path)] + EXTRA[1:] + LDF
        + [obj, compile_one(NATIVE + '/x86_64/gralloc2/dso_handle.c')] + compiler_rt() + libs + ['-o', emit((hal, path))],
        'link ' + path)


def ours(hal, name):
    """one of our own HAL modules, as its own build script made it (they do not depend on the release)"""
    E = NATIVE + '/../app/src/main/assets/engines/'
    here = {'arm32': ['n64-36/arm32', 'n64-30/arm32', 'common'], 'x86': ['common-x86', 'n64-30/x86'],
            'x86_64': ['common-x86_64', 'n64-30/x86_64']}[abi]
    for d in here:
        for f in (E + d + '/vendor#%s#hw#%s' % (LIB, name), E + d + '/' + name):
            if os.path.isfile(f):
                head = open(f, 'rb').read(20)
                if head[18] == {'arm32': 40, 'x86': 3, 'x86_64': 62}[abi]:
                    shutil.copy(f, emit((hal, 'vendor/%s/hw/%s' % (LIB, name))))
                    return
    raise RuntimeError('no %s build of our %s' % (abi, name))


def program(hal, path, source, needed, extra=()):
    objs = [compile_one(source, extra), compile_one(NATIVE + '/x86_64/gralloc2/crt_begin.c'),
            compile_one(NATIVE + '/x86_64/gralloc2/crt_end.c')]
    und = set()
    for o in objs[:2]:
        und |= {l.split()[-1] for l in run(['nm', '-u', o], 'nm').splitlines() if ' U ' in l}
    defined = {l.split()[-1] for o in objs for l in run(['nm', '--defined-only', '-g', o], 'nm').splitlines() if l.split()}
    crt = {l.split()[-1] for l in run(['nm', '--defined-only', '-g', compiler_rt()[-1]], 'nm').splitlines()}
    und = sorted(und - defined - crt - {'_GLOBAL_OFFSET_TABLE_'})
    run(ZIG + ['c++', '-target', TRIPLE, '-nostdlib', '-pie', '-Wl,-dynamic-linker=' + LINKER] + EXTRA[1:] + LDF
        + [objs[1], objs[0], objs[2]] + compiler_rt() + [stub(n) for n in needed + base_libs()] + [stub('libc.so', und)]
        + ['-o', emit((hal, path))], 'link ' + path)


def service(hal, name, interfaces, iface_libs, threads=4, klass='hal', user='system', group='system', rcname=None):
    """a passthrough HIDL service for [interfaces] = [(package, version, interface)]"""
    src = os.path.join(WORK, hal + '_service.cpp')
    code = '#include <hidl/HidlTransportSupport.h>\n#include <hidl/LegacySupport.h>\n'
    code += ''.join('#include <%s/%s/%s.h>\n' % (p.replace('.', '/'), v, i) for p, v, i in interfaces)
    code += 'int main() {\n    android::hardware::configureRpcThreadpool(%d, true);\n    int ok = 0;\n' % threads
    for p, v, i in interfaces:
        ns = '::'.join(p.split('.')) + '::V' + v.replace('.', '_')
        code += '    ok += android::hardware::registerPassthroughServiceImplementation<%s::%s>() == 0;\n' % (ns, i)
    code += '    if (!ok) return 1;\n    android::hardware::joinRpcThreadpool();\n    return 1;\n}\n'
    if not os.path.exists(src) or open(src).read() != code:
        open(src, 'w').write(code)
    path = 'vendor/bin/hw/' + name
    program(hal, path, src, iface_libs)
    text(hal, 'vendor/etc/init/%s.rc' % (rcname or name),
         'service aemu-%s /vendor/bin/hw/%s\n    class %s\n    user %s\n    group %s\n' % (hal, name, klass, user, group))


def manifest(hal, entries, passthrough=()):
    body = '<manifest version="1.0" type="device">\n'
    for p, v, i in entries:
        pt = p in passthrough
        body += ('    <hal format="hidl">\n        <name>%s</name>\n        <transport%s>%s</transport>\n        <version>%s</version>\n'
                 '        <interface><name>%s</name><instance>default</instance></interface>\n    </hal>\n'
                 % (p, ' arch="%s"' % ('32+64' if abi == 'x86_64' else '32') if pt else '',
                    'passthrough' if pt else 'hwbinder', v, i))
    text(hal, 'vendor/etc/vintf/manifest/aemu.fill.%s.xml' % hal, body + '</manifest>\n')


H = A + '/hardware_interfaces'


# ------------------------------------------------------------------------------------------------------------------------ sensors
def sensors():
    p = 'android.hardware.sensors'
    d = H + '/sensors/1.0/default'
    ex = ['-I' + d, '-I' + d + '/include', '-I' + d + '/include/sensors', '-I' + A + '/hardware_libhardware/modules/sensors', '-DLOG_TAG="Sensors"']
    if api == 30:                   # no import from libbase's LogMessage: see the stub header
        ex.insert(0, '-I' + os.path.join(HERE, 'stub', 'nolibbase'))
    conv = compile_one(d + '/convert.cpp', ex)
    # Sensors.cpp calls get_multi_hal_module_info(): AOSP links the static "multihal" library into the impl
    multi = [compile_one(A + '/hardware_libhardware/modules/sensors/' + f, ex) for f in ('multihal.cpp', 'SensorEventQueue.cpp')]
    shared('sensors', 'vendor/lib/hw/x'.replace('lib/hw/x', LIB + '/hw/%s@1.0-impl.so' % p),
           [compile_one(d + '/Sensors.cpp', ex), conv] + multi, [p + '@1.0.so', 'libhardware.so', 'libbase.so'])
    service('sensors', p + '@1.0-service', [(p, '1.0', 'ISensors')], [p + '@1.0.so'])
    ours('sensors', 'sensors.default.so')
    manifest('sensors', [(p, '1.0', 'ISensors')])


# ------------------------------------------------------------------------------------------------------------------------- power
def power():
    if api >= 35:
        return                      # the AIDL service of native/powerhal
    p = 'android.hardware.power'
    d = H + '/power/1.0/default'
    shared('power', 'vendor/%s/hw/%s@1.0-impl.so' % (LIB, p), [compile_one(d + '/Power.cpp', ['-I' + d, '-DLOG_TAG="power"'])],
           [p + '@1.0.so', 'libhardware.so', 'libbase.so'])
    service('power', p + '@1.0-service', [(p, '1.0', 'IPower')], [p + '@1.0.so'])
    module('power', 'vendor/%s/hw/power.default.so' % LIB, HERE + '/power_none.c')
    manifest('power', [(p, '1.0', 'IPower')])


# ---------------------------------------------------------------------------------------------------------------------- keymaster
def keymaster():
    p = 'android.hardware.keymaster'
    d = H + '/keymaster/3.0/default'
    libs = [p + '@3.0.so', 'libhardware.so', 'libcrypto.so', 'libsoftkeymasterdevice.so', 'libkeymaster_portable.so',
            'libpuresoftkeymasterdevice.so']
    if api >= 28:
        libs.append('libkeymaster3device.so')
    if api <= 27:
        libs = [l for l in libs if l != 'libkeymaster_portable.so'] + ['libkeymaster1.so', 'libkeymaster_messages.so']
    ex = ['-I' + d, '-DLOG_TAG="keymaster"']
    for x in glob.glob(A + '/system_keymaster/**/AndroidKeymaster3Device.h', recursive=True):
        ex.append('-I' + os.path.dirname(x))
    shared('keymaster', 'vendor/%s/hw/%s@3.0-impl.so' % (LIB, p), [compile_one(d + '/KeymasterDevice.cpp', ex)], libs)
    service('keymaster', p + '@3.0-service', [(p, '3.0', 'IKeymasterDevice')], [p + '@3.0.so'], klass='early_hal',
            group='system drmrpc')
    manifest('keymaster', [(p, '3.0', 'IKeymasterDevice')])


# ------------------------------------------------------------------------------------------------------------------------- audio
AUDIO_VERSION = {26: '2.0', 27: '2.0', 28: '4.0', 29: '5.0'}.get(api, '6.0')     # Android 11..17 all still take 6.0
# (7.x needs enums xsdc generates from the policy XSD)


def reuse_34(hal):
    """15+ sources need libraries and language features the release branches here do not carry: take Android 14's build"""
    src = os.path.join(OUT, '..', '..', '34', abi, hal)
    if not os.path.isdir(src):
        raise RuntimeError('build 34 first')
    shutil.copytree(src, os.path.join(OUT, hal))


def audio():
    if api >= 35:
        return reuse_34('audio')            # (audio@6.0 is the same interface in every release)
    V = AUDIO_VERSION
    major, minor = V.split('.')
    AU = H + '/audio'
    old = os.path.isfile(AU + '/2.0/default/Device.cpp')
    core = AU + ('/2.0/default' if old else '/core/all-versions/default')
    fxd = AU + ('/effect/2.0/default' if old else '/effect/all-versions/default')
    cm = AU + '/common/all-versions/default'
    ex = ['-DLOG_TAG="AudioHAL"', '-DMAJOR_VERSION=' + major, '-DMINOR_VERSION=' + minor]
    for d in ([core, fxd, cm, cm + '/include', core + '/include', core + '/util/include', AU + '/common/all-versions/util/include',
               AU + '/common/%s/default' % V, AU + '/common/2.0/default'] + glob.glob(AU + '/*/all-versions/**/include', recursive=True)):
        if os.path.isdir(d):
            ex.append('-I' + d)
    for r in ('frameworks_av/media/libeffects/factory', 'frameworks_av/media/libmediahelper/include'):
        if os.path.isdir(A + '/' + r):
            ex.append('-I%s/%s' % (A, r))
    if glob.glob(AU + '/common/all-versions/**/VersionMacro.h', recursive=True):
        ex += ['-I' + AU, '-include', 'common/all-versions/VersionMacro.h']
    cpps = lambda d: sorted(f for f in glob.glob(d + '/*.cpp') if not re.search(r'service\.cpp|test|Test', os.path.basename(f)))
    core_src = cpps(core) + (cpps(core + '/util') if os.path.isdir(core + '/util') else [])
    common_src = cpps(cm) + cpps(AU + '/common/2.0/default') + cpps(AU + '/common/all-versions/util')
    af = A + '/frameworks_av/media/libaudiofoundation/AudioContainers.cpp'
    if os.path.isfile(af):
        common_src.append(af)
    common = [compile_one(f, ex) for f in common_src]
    # AudioParameter and TypeConverter: libmedia_helper is linked in (it is not VNDK, a firmware without audio HALs may lack it)
    av = A + '/frameworks_av/media'
    mh = av + ('/libmediahelper' if os.path.isfile(av + '/libmediahelper/TypeConverter.cpp') else '/libmedia')
    common += [compile_one(mh + '/' + f, ex + ['-I' + mh + '/include']) for f in ('AudioParameter.cpp', 'TypeConverter.cpp')]
    common.append(compile_one(HERE + '/stub/aemu_memdump.cpp'))
    pre = 'android.hardware.audio'
    ifl = [pre + '@' + V + '.so', pre + '.common@' + V + '.so']
    extra = ['libbase.so', 'libfmq.so', 'libhardware.so']
    shared('audio', 'vendor/%s/hw/%s@%s-impl.so' % (LIB, pre, V), [compile_one(f, ex) for f in core_src] + common, ifl + extra)

    fx = A + '/frameworks_av/media/libeffects'
    efxinc = ['-I%s/factory' % fx, '-I%s/factory/include' % fx, '-I%s/factory/include/media' % fx, '-I%s/config/include' % fx,
              '-I' + A + '/tinyxml2', '-DLOG_TAG="EffectsFactory"', '-fvisibility=hidden']
    fac = [compile_one(f, efxinc + (['-include', HERE + '/stub/aemu_status.h'] if api >= 34 and f.endswith('.cpp') else []) + (['-include', 'linux/limits.h'] if f.endswith('.c') else []))
           for f in sorted(glob.glob(fx + '/factory/*.c') + glob.glob(fx + '/factory/*.cpp'))]
    if os.path.isfile(fx + '/config/src/EffectsConfig.cpp') and os.path.isfile(fx + '/factory/EffectsXmlConfigLoader.cpp'):
        fac += [compile_one(fx + '/config/src/EffectsConfig.cpp', efxinc + (['-include', HERE + '/stub/aemu_status.h'] if api >= 34 else [])), compile_one(A + '/tinyxml2/tinyxml2.cpp', efxinc)]
    shared('audio', 'vendor/%s/libeffects.so' % LIB, fac, ['libexpat.so'] if api <= 27 else [])
    shared('audio', 'vendor/%s/hw/%s.effect@%s-impl.so' % (LIB, pre, V), [compile_one(f, ex + efxinc[:4]) for f in cpps(fxd)] + common,
           [pre + '.effect@' + V + '.so', pre + '.common@' + V + '.so', 'libhidlmemory.so', 'android.hidl.memory@1.0.so',
            'libeffects.so'] + extra)
    name = pre + ('@2.0-service' if api <= 31 else '.service')
    service('audio', name, [(pre, V, 'IDevicesFactory'), (pre + '.effect', V, 'IEffectsFactory')],
            [pre + '@' + V + '.so', pre + '.effect@' + V + '.so'], threads=16, user='audioserver', group='audio')
    ours('audio', 'audio.primary.default.so')
    for f in ('audio_policy_configuration.xml', 'audio_effects.xml'):
        src = glob.glob(os.path.join(NATIVE, '..', 'app/src/main/assets/engines/n64-30/x86_64', '*' + f))
        if src:
            shutil.copy(src[0], emit(('audio', os.path.basename(src[0]).replace('#', '/'))))
    manifest('audio', [(pre, V, 'IDevicesFactory'), (pre + '.effect', V, 'IEffectsFactory')])


# ---------------------------------------------------------------------------------------------------------------------- composer
def composer():
    if api >= 35:
        return reuse_34('composer')         # SurfaceFlinger still speaks composer@2.1
    p = 'android.hardware.graphics.composer'
    d = H + '/graphics/composer/2.1/default'
    srcs = [f for f in sorted(glob.glob(d + '/*.cpp')) if os.path.basename(f) not in ('service.cpp',)]
    ex = ['-I' + d, '-DLOG_TAG="ComposerHal"']
    for x in glob.glob(H + '/graphics/composer/2.1/utils/*/include'):
        ex.append('-I' + x)
    needed = [p + '@2.1.so', 'android.hardware.graphics.mapper@2.0.so', 'libbase.so', 'libfmq.so', 'libhardware.so', 'libsync.so']
    res = H + '/graphics/composer/2.1/utils/resources'
    if os.path.isdir(res):
        rs = sorted(glob.glob(res + '/*.cpp'))
        if rs:
            shared('composer', 'vendor/%s/%s@2.1-resources.so' % (LIB, p), [compile_one(f, ex) for f in rs], needed)
            needed = needed + [p + '@2.1-resources.so']
    if api <= 27:
        needed += ['libhwc2on1adapter.so', 'libhwc2onfbadapter.so']
    if api >= 29:
        needed.append('android.hardware.graphics.mapper@3.0.so')
    if api >= 30:
        needed.append('android.hardware.graphics.mapper@4.0.so')
    shared('composer', 'vendor/%s/hw/%s@2.1-impl.so' % (LIB, p), [compile_one(f, ex) for f in srcs], needed)
    service('composer', p + '@2.1-service', [(p, '2.1', 'IComposer')], [p + '@2.1.so', 'libsync.so', 'libbinder.so'],
            klass='hal animation', group='graphics drmrpc')
    ours('composer', 'hwcomposer.default.so')
    manifest('composer', [(p, '2.1', 'IComposer')])


# ----------------------------------------------------------------------------------------------------------------------- gralloc
def gralloc():
    if api >= 35:
        return reuse_34('gralloc')
    g = 'android.hardware.graphics'
    ex = ['-DLOG_TAG="gralloc"']
    al, mp = H + '/graphics/allocator/2.0/default', H + '/graphics/mapper/2.0/default'
    for x in [al, mp] + glob.glob(H + '/graphics/*/2.0/utils/*/include'):
        ex.append('-I' + x)
    needed = [g + '.allocator@2.0.so', g + '.mapper@2.0.so', 'libbase.so', 'libhardware.so', 'libsync.so']
    if api <= 27:
        needed.append('libgrallocusage.so')
    srcs = lambda d: [compile_one(f, ex) for f in sorted(glob.glob(d + '/*.cpp')) if os.path.basename(f) != 'service.cpp']
    shared('gralloc', 'vendor/%s/hw/%s.allocator@2.0-impl.so' % (LIB, g), srcs(al), needed)
    shared('gralloc', 'vendor/%s/hw/%s.mapper@2.0-impl.so' % (LIB, g), srcs(mp), needed)
    service('gralloc', g + '.allocator@2.0-service', [(g + '.allocator', '2.0', 'IAllocator')], [g + '.allocator@2.0.so'],
            klass='hal animation', group='graphics drmrpc')
    ours('gralloc', 'gralloc.default.so')
    # our module is a wrapper that loads AOSP's default gralloc from /vendor
    for d in {'arm32': ['n64-36/arm32'], 'x86': ['common-x86'], 'x86_64': ['common-x86_64']}[abi]:
        shutil.copy(NATIVE + '/../app/src/main/assets/engines/%s/vendor#%s#libgralloc_aosp.so' % (d, LIB), emit(('gralloc', 'vendor/%s/libgralloc_aosp.so' % LIB)))
    manifest('gralloc', [(g + '.allocator', '2.0', 'IAllocator'), (g + '.mapper', '2.0', 'IMapper')], passthrough=(g + '.mapper',))


ALL = dict(sensors=sensors, power=power, keymaster=keymaster, audio=audio, composer=composer, gralloc=gralloc)
failed = 0
for hal in sys.argv[3:] or ALL:
    shutil.rmtree(os.path.join(OUT, hal), ignore_errors=True)
    try:
        ALL[hal]()
        print('%d %s %s ok' % (api, abi, hal), flush=True)
    except RuntimeError as e:
        failed += 1
        shutil.rmtree(os.path.join(OUT, hal), ignore_errors=True)        # a group is whole or absent
        print('%d %s %s FAILED: %s' % (api, abi, hal, e), flush=True)
sys.exit(failed != 0)
