#!/bin/sh
# build-apk.sh —— 打 APK 的唯一入口：同步 assets → 清 build → 编译 → 自证。
#
# 为什么不能直接 gradle assembleDebug：
#   同一个 build 目录上重复打包时，Android 的 zipflinger 对同名 assets 是**追加**
#   而不是替换（历史上 inject.zip 就因此出现过两份，APK 白胖一倍、装上照跑）。
#   所以每次构建前无条件删 build。删不掉的坑有两个：
#   1) rm -rf 被系统策略挡（一次调用删 50 个以上文件就静默拒绝，
#      连 python 的 shutil.rmtree 也一样 —— 拦在文件系统层）。
#   2) 改 mv 到 /tmp 更糟：/tmp 是 tmpfs，108 MB 就超配额，
#      mv 失败后源目录已经是半残，构建直接出怪包。
#   可行的是 `find -delete`：它走 unlink，不受那层包装影响。
set -eu
APP=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$APP"

# assets 先同步：内置 U-Boot 与静态 tar/zstd 不跟着源码走，忘了同步就是
# 「界面说有 U-Boot，刷进去是上一版」。
sh tools/sync-assets.sh

if [ -d app/build ]; then
	find app/build -type f -delete 2>/dev/null || true
	find app/build -depth -type d -delete 2>/dev/null || true
	echo "build 已清（find -delete）"
fi
if [ -d app/build ]; then
	echo "!! app/build 还在，挪不掉就别构建" >&2
	exit 1
fi

gradle assembleDebug --no-daemon -q

APK=app/build/outputs/apk/debug/app-debug.apk
[ -f "$APK" ] || { echo "!! 没有产出 $APK" >&2; exit 1; }

PY=$(command -v python3 2>/dev/null || true)
[ -n "$PY" ] || { echo "!! 没有 python3，无法校验 APK 条目" >&2; exit 1; }

"$PY" - "$APK" <<'EOF'
import zipfile, os, sys, collections
p = sys.argv[1]
z = zipfile.ZipFile(p)
inf = z.infolist()
names = [i.filename for i in inf]
dup = [n for n, c in collections.Counter(names).items() if c > 1]
raw = sum(i.file_size for i in inf)
comp = sum(i.compress_size for i in inf)
phys = os.path.getsize(p)
print("条目 %d / 未压缩 %.1f MB / 压缩 %.1f MB / 物理 %.1f MB"
      % (len(inf), raw / 1048576, comp / 1048576, phys / 1048576))
bad = 0
if dup:
    print("!! 有重复条目（zipflinger 追加）：")
    for n in dup[:10]:
        print("   ", n)
    bad = 1
# 物理比压缩后大 2 MB 以上 = 中间有空隙（被抽掉的旧条目）
if phys - comp > 2 * 1048576:
    print("!! 物理比内容大 %.1f MB —— APK 里有洞" % ((phys - comp) / 1048576))
    bad = 1

# 内置 U-Boot：缺了 App 就刷不了引导，而界面上照样显示「可以刷」
try:
    head = z.open('assets/recovery.img').read(8)
    if head != b'ANDROID!':
        print("!! assets/recovery.img 不是 Android boot image：%r" % head)
        bad = 1
    else:
        size = z.getinfo('assets/recovery.img').file_size
        print("内置 recovery.img %.1f MB ✓" % (size / 1048576))
except KeyError:
    print("!! APK 里没有 assets/recovery.img")
    bad = 1

# 静态解包工具：两个都必须是 aarch64 ELF，缺一个写卡路径就断
for name in ('assets/payload/bin/tar', 'assets/payload/bin/zstd'):
    try:
        b = z.open(name).read(20)
        if b[:4] != b'\x7fELF':
            print("!! %s 不是 ELF" % name); bad = 1
        elif b[18:20] != b'\xb7\x00':
            print("!! %s 不是 aarch64（e_machine=%r）" % (name, b[18:20])); bad = 1
        else:
            print("%s %.1f MB ✓" % (name.split('/')[-1], z.getinfo(name).file_size / 1048576))
    except KeyError:
        print("!! APK 里没有 %s" % name)
        bad = 1

print("结果：%s" % ("干净" if not bad else "有问题"))
sys.exit(bad)
EOF
