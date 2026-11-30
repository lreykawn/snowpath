#!/bin/sh
# fetch-offline-debs.sh —— 取「写卡时没网也必须装上」的那几个 arm64 包。
#
# 为什么要有离线包（2026-11-26 真机教训）：
#   写卡是在鸿蒙里做的：用户可能没连 Wi-Fi，或者 dd 刚写完 6 GB、卡还在回写脏页。
#   这两种情况下 apt 拉不下 40 MB 索引，extras.sh 就会「装失败但报成功」——
#   开进 Linux 没声音（缺 alsa-ucm-conf）、ssh 也进不来（缺 sshd）。
#   所以这几个包随 App 带，注入时本地 dpkg 装，不依赖网络。
#
# 编译机是 x86_64，目标机是 arm64 —— 不能直接 apt-get download（会按本机架构取）。
# 这里用一套独立的 apt 目录 + 只写 arm64 的源，索引跟系统那份完全隔离，
# 不污染 /var/lib/apt/lists，也不需要 root。
set -eu

HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
APP=$(dirname "$HERE")
OUT=$APP/../pkg/offline
WORK=/tmp/dby-arm64-apt

MIRROR=${MIRROR:-http://mirrors.huaweicloud.com/ubuntu-ports}
SUITE=${SUITE:-noble}

# 只放「缺了用户立刻撞墙」的：没声音 / 进不来。
# fcitx5、v4l-utils、power-profiles-daemon、systemd-timesyncd 属于「锦上添花」，
# 有网时由 extras.sh 自己装，没网也还能 ssh 进去装 —— 不占包体。
PKGS="openssh-server openssh-sftp-server openssh-client libwrap0 alsa-ucm-conf"

# dash 没有大括号展开，逐个建（这脚本要能在任何 /bin/sh 上跑）
for d in etc state state/lists state/lists/partial cache cache/archives cache/archives/partial log; do
	mkdir -p "$WORK/$d"
done
: >"$WORK/status"

cat >"$WORK/etc/sources.list" <<EOF
deb [arch=arm64] $MIRROR $SUITE main universe
deb [arch=arm64] $MIRROR $SUITE-updates main universe
deb [arch=arm64] $MIRROR $SUITE-security main universe
EOF

APTOPT="-o Dir::Etc::sourcelist=$WORK/etc/sources.list -o Dir::Etc::sourceparts=/dev/null -o Dir::State=$WORK/state -o Dir::State::status=$WORK/status -o Dir::Cache=$WORK/cache -o Dir::Log=$WORK/log -o APT::Architecture=arm64 -o Debug::NoLocking=1 -o APT::Get::List-Cleanup=0"

echo "== 取 arm64 索引（$MIRROR $SUITE）"
# shellcheck disable=SC2086
apt-get $APTOPT update 2>&1 | tail -3

mkdir -p "$OUT"
cd "$OUT"
# shellcheck disable=SC2086
apt-get $APTOPT download $PKGS 2>&1 | tail -8

# apt 会把 epoch 写成 %3a（1%3a9.6p1-...），dpkg 不看文件名但人看着别扭
for f in *%3a*; do
	[ -f "$f" ] || continue
	mv "$f" "$(echo "$f" | sed 's/_1%3a/_/')"
done

echo "== 结果：$(du -sh "$OUT" | cut -f1) / $(ls "$OUT"/*.deb | wc -l) 个"
ls -1 "$OUT"/*.deb
