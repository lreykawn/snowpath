#!/system/bin/sh
# unpack.sh — 把 rootfs.tar.zst 铺到一个已挂载的空目录里
#
# 只用同目录 bin/ 下的静态工具，不依赖鸿蒙用户态有什么（toybox 既没有 zstd，
# 它的 tar 也不保证能吃 GNU 长名 / 硬链接 / xattr）。
#
# 用法： ./unpack.sh <rootfs.tar.zst> <目标目录> [--skip-verify]
#   目标目录必须是已挂载好的、空的分区根（ext4/f2fs），脚本不负责 mount。
#   --skip-verify 跳过解压前的 zstd -t 完整性校验（省一半时间，不建议）。
#
# 退出码：0 成功 / 2 目标非空 / 3 完整性校验失败 / 4 解包失败 / 64 用法错误
set -u

HERE=$(cd -- "$(dirname -- "$0")" && pwd)
ZSTD=$HERE/bin/zstd
TAR=$HERE/bin/tar

usage() { sed -n '2,13p' "$0" >&2; exit 64; }

[ $# -ge 2 ] || usage
SRC=$1 DST=$2 VERIFY=1
[ "${3:-}" = "--skip-verify" ] && VERIFY=0

[ -f "$SRC" ] || { echo "unpack: 找不到 $SRC" >&2; exit 64; }
[ -x "$ZSTD" ] && [ -x "$TAR" ] || { echo "unpack: bin/ 里缺 zstd 或 tar" >&2; exit 64; }
[ -d "$DST" ] || { echo "unpack: 目标 $DST 不存在（先 mount 分区）" >&2; exit 64; }

# 只允许铺到空目录：已有内容再铺会留下上一版的文件（旧包残留 = 最难查的启动失败）
# lost+found 是 mkfs.ext4 的固有产物，不算「有内容」
LEFTOVER=$(ls -A "$DST" 2>/dev/null | grep -v '^lost+found$' | head -1)
if [ -n "$LEFTOVER" ]; then
    echo "unpack: 目标 $DST 非空（如 $LEFTOVER），拒绝覆盖。要重装请先清空该分区。" >&2
    exit 2
fi

if [ "$VERIFY" = 1 ]; then
    echo "unpack: 校验 $SRC ..."
    "$ZSTD" -t -- "$SRC" || { echo "unpack: 压缩流损坏" >&2; exit 3; }
fi

echo "unpack: 解包到 $DST ..."
# 用 fifo 分别取两端的退出码：管道的退出码在 sh 里只有最后一段，zstd 挂掉会被吞。
FIFO=$DST/.unpack.fifo
rm -f "$FIFO"; mkfifo "$FIFO" || exit 4

# root 才 -p --same-owner（否则 tar 会为 chown 失败报错退出 2）；非 root 测试时降级
if [ "$(id -u)" = 0 ]; then OWN="--same-owner"; else OWN="--no-same-owner"; fi

# --ignore-zeros 是必须的：tar 读到归档末尾的全零块就退出，不读尾部对齐填充，
# zstd 还在写就吃到 EPIPE 退 1，于是「文件全解完了却判失败」。
"$ZSTD" -dcq -- "$SRC" > "$FIFO" & ZPID=$!
"$TAR" --ignore-zeros --xattrs --xattrs-include='*' --numeric-owner $OWN \
       -xpf "$FIFO" -C "$DST" & TPID=$!

wait $TPID; TRC=$?
wait $ZPID; ZRC=$?
rm -f "$FIFO"

if [ $ZRC -ne 0 ] || [ $TRC -ne 0 ]; then
    echo "unpack: 失败（zstd=$ZRC tar=$TRC）。目标目录已写脏，清空后重试。" >&2
    exit 4
fi

echo "unpack: 完成（$(ls -A "$DST" | wc -l) 个顶层条目）"
