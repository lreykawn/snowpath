#!/bin/sh
# sync-assets.sh —— 打包前把「跟着 App 走的二进制」同步进 assets。
#
# 现在 assets 里只有两类东西，都是「没有它 App 就干不了活」的：
#
#   recovery.img           内置 U-Boot。没有它，原厂机器就刷不了引导 ——
#                          而刷引导是这套方案里唯一能救砖的动作，不能依赖联网。
#   payload/bin/{tar,zstd} 静态 aarch64 GNU tar 1.35 + zstd 1.5.7。鸿蒙自带的是
#                          toybox tar，**没有 --xattrs**，capability 会静默丢光
#                          （kwin_wayland 的 cap_sys_nice 一丢桌面就起不来，
#                           而解包过程一句错都不报）。
#
# 为什么不手工拷：这两样都会随内核 / U-Boot 一起更新，手工拷必然出现
# 「APK 里是三周前那个 U-Boot」，而界面上显示的版本来自实际刷进去的东西 —— 越看越对不上。
set -eu

HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
APP=$(dirname "$HERE")
K72=$(CDPATH= cd -- "$APP/../.." && pwd)
ASSETS=$APP/app/src/main/assets

UBOOT=$K72/uboot/out-recovery/recovery.img
SRC_BIN=$K72/rootfs-src/payload/bin

mkdir -p "$ASSETS/payload/bin"

# ── 内置 U-Boot ────────────────────────────────────────────────
[ -f "$UBOOT" ] || {
	echo "!! 没有 $UBOOT" >&2
	echo "   先构建它：cd $K72/uboot && sh build.sh（输出在 out-recovery/）" >&2
	exit 1
}
cp "$UBOOT" "$ASSETS/recovery.img"

# 只认 ANDROID! 头。写错文件不会变砖（ABL 起不来会自己回鸿蒙），但会白刷一次，
# 而且从界面上完全看不出来。
magic=$(dd if="$ASSETS/recovery.img" bs=1 count=8 2>/dev/null || true)
[ "$magic" = "ANDROID!" ] || {
	echo "!! recovery.img 不是 Android boot image（头是 '$magic'）" >&2
	exit 1
}

# ── 静态解包工具 ───────────────────────────────────────────────
for f in tar zstd; do
	[ -f "$SRC_BIN/$f" ] || {
		echo "!! 没有 $SRC_BIN/$f" >&2
		exit 1
	}
	cp "$SRC_BIN/$f" "$ASSETS/payload/bin/$f"
	chmod 755 "$ASSETS/payload/bin/$f"
	# 必须是 aarch64 ELF。x86 的 tar 拷进去，到平板上 exec 直接 ENOEXEC，
	# 而 Flasher 的报错只会说「内置 tar 跑不起来」，看不出是架构不对。
	ident=$(dd if="$ASSETS/payload/bin/$f" bs=1 count=4 2>/dev/null | od -An -tx1 | tr -d ' \n')
	[ "$ident" = "7f454c46" ] || {
		echo "!! $f 不是 ELF（头 $ident）" >&2
		exit 1
	}
	# e_machine 在偏移 18，小端 AArch64 = 0xB7
	machine=$(dd if="$ASSETS/payload/bin/$f" bs=1 skip=18 count=2 2>/dev/null | od -An -tx1 | tr -d ' \n')
	[ "$machine" = "b700" ] || {
		echo "!! $f 不是 aarch64（e_machine=$machine）" >&2
		exit 1
	}
done

# 脚本必须跟源码一致：flash.sh 改过却忘了拷，是「本机演练全过、装机失败」的经典来源
for f in flash.sh unpack.sh; do
	[ -f "$ASSETS/payload/$f" ] || {
		echo "!! assets/payload 里没有 $f" >&2
		exit 1
	}
done

echo "assets 同步完成："
for f in "$ASSETS/recovery.img" "$ASSETS/payload/bin/tar" "$ASSETS/payload/bin/zstd"; do
	printf '  %-14s %s\n' "$(basename "$f")" "$(du -h "$f" | cut -f1)"
done
