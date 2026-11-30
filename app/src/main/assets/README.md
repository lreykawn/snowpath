# 构建期资源

本目录在源码仓库里是空的。构建前用 `tools/sync-assets.sh` 从本机 U-Boot 构建产物
与静态工具目录同步：

- `recovery.img` —— 内置 U-Boot，来自 `k72/uboot/out-recovery/`，GPL-2.0+；
- `payload/bin/tar` —— 静态 GNU tar 1.35，GPL-3.0；
- `payload/bin/zstd` —— 静态 zstd 1.5.7，BSD-3-Clause。

二进制不放进 git：体积大，而且 GNU tar 的 GPL-3.0 要求随发行提供源码。
发布二进制时请走 GitHub Release，并在 Release 说明里给出对应源码版本。
