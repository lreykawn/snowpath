#!/system/bin/sh
# flash.sh — 把 rootfs.tar.zst 铺进一个已挂载的空目录。
#
# 用法: flash.sh <tools-dir> <rootfs.tar.zst> <target-dir>
#
# 输出约定（App 侧按行解析，前缀必须原样保留）：
#   STAGE verify|unpack|done      阶段切换
#   NOT_EMPTY <条目名>            目标目录非空
#   VERIFY_FAIL <rc>              压缩流损坏
#   RESULT zstd=<rc> tar=<rc>     解包结束
#   DONE                          全部成功
#
# 退出码: 0 成功 / 2 目标非空 / 3 校验失败 / 4 解包失败 / 64 用法错误
#
# 为什么自带 bin/tar 与 bin/zstd：鸿蒙的 toybox tar 不认 SCHILY.xattr.*，
# 会把 security.capability 静默丢掉（kwin_wayland / ping / start_kdeinit 等 6 个），
# 结果就是桌面起不来而没有任何报错。静态 GNU tar 1.35 才能原样铺回。
#
# 两个必须保留的细节（都是实测踩出来的，改回去会立刻坏）：
#
#   1. `--ignore-zeros`。GNU tar 碰到归档末尾那两个全零块就认为结束，**不读**
#      剩下的对齐填充（归档补齐到 10240 的倍数），然后退出关掉 fifo。
#      此时 zstd 还在往 fifo 写尾部填充 → EPIPE → zstd 退 1。
#      表现为「tar 明明把 11 万文件全解完了，目录却判失败」。
#      加 --ignore-zeros 让 tar 一直读到 EOF，两端都干净退出 0。
#
#   2. zstd 用 -q 不用 --progress。--progress 用 \r 刷新同一行，
#      App 侧按行读取会一直卡在缓冲里等 \n。进度由 App 自己 statfs 目标分区算。
set -u

TOOLS=$1
SRC=$2
DST=$3

ZSTD=$TOOLS/bin/zstd
TAR=$TOOLS/bin/tar
FIFO=$TOOLS/.unpack.fifo

[ -x "$ZSTD" ] && [ -x "$TAR" ] || { echo "MISSING_TOOLS"; exit 64; }
[ -f "$SRC" ] || { echo "MISSING_SRC $SRC"; exit 64; }
[ -d "$DST" ] || { echo "MISSING_DST $DST"; exit 64; }

# 只允许铺到空目录：旧包残留是最难查的一类启动失败
LEFT=$(ls -A "$DST" 2>/dev/null | grep -v '^lost+found$' | head -1)
if [ -n "$LEFT" ]; then
	echo "NOT_EMPTY $LEFT"
	exit 2
fi

echo "STAGE verify"
# 失败原因分三行吐出去：zstd 的 stderr、文件长度、开头 16 字节。
# 只有退出码时「rc 1」什么也说明不了 —— 截断、HTML 错误页、被格式化掉之后
# 读到的 ext4 元数据都是 1，而三种的处理办法完全不同。
VOUT=$("$ZSTD" -tq -- "$SRC" 2>&1)
ZRC=$?
if [ "$ZRC" -ne 0 ]; then
	echo "VERIFY_FAIL $ZRC"
	echo "VERIFY_WHY $(echo "$VOUT" | tr '\n' ' ' | cut -c1-300)"
	echo "VERIFY_SIZE $(stat -c %s -- "$SRC" 2>/dev/null)"
	echo "VERIFY_HEAD $(od -An -tx1 -N16 -- "$SRC" 2>/dev/null | tr -d '\n')"
	exit 3
fi

echo "STAGE unpack"
rm -f "$FIFO"
mkfifo "$FIFO" || { echo "FIFO_FAIL"; exit 4; }

# 用 fifo 分别取两端退出码：sh 的管道退出码只反映最后一段，
# 直接 `zstd -dc | tar -x` 会把「压缩流坏了、tar 见到 EOF 正常退出」当成成功。
"$ZSTD" -dcq -- "$SRC" > "$FIFO" &
ZPID=$!
"$TAR" --ignore-zeros --xattrs --xattrs-include='*' --numeric-owner --same-owner \
	-xpf "$FIFO" -C "$DST" &
TPID=$!

wait "$TPID"; TRC=$?
wait "$ZPID"; ZRC=$?
rm -f "$FIFO"

echo "RESULT zstd=$ZRC tar=$TRC"
if [ "$ZRC" -ne 0 ] || [ "$TRC" -ne 0 ]; then
	exit 4
fi

echo "STAGE done"
echo "DONE"
exit 0
