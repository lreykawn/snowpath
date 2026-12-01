# Snowpath

![platform](https://img.shields.io/badge/platform-HarmonyOS_4.x-1f6feb?style=flat-square)
![minSdk](https://img.shields.io/badge/minSdk-26-3fb950?style=flat-square)
![version](https://img.shields.io/badge/version-0.8.7-blue?style=flat-square)
![license](https://img.shields.io/badge/license-MIT-3fb950?style=flat-square)

在 HarmonyOS 侧把 Linux 系统写入 microSD 卡的安装器，目标设备为华为 MatePad 11（`DBY-W09`，SM8250 / Snapdragon 865）。

安装只在卡上写入数据。设备内部的 `boot`、`ramdisk`、`dtbo` 分区不被修改，本次开机仍进入 HarmonyOS，下一次开机才从卡引导。因此它装入的是一套可以拔卡撤回的附属系统，不是把平板改成 Linux 设备。

<p align="center">
  <img src="docs/screenshot-app.png" width="520" alt="Snowpath 主界面，左侧五步栏与设备、系统包两张卡片"><br>
  <sub>设备、系统包、SD 卡、账号四项就绪后，底部「写入 SD 卡」变为可用</sub>
</p>

## 目录

- [功能](#功能)
- [与整盘镜像写法的区别](#与整盘镜像写法的区别)
- [安装流程](#安装流程)
- [实现](#实现)
- [数据流](#数据流)
- [构建](#构建)
- [使用](#使用)
- [发布系统包](#发布系统包)
- [写入范围](#写入范围)
- [已知限制](#已知限制)
- [目录结构](#目录结构)
- [许可与第三方组件](#许可与第三方组件)
- [归属](#归属)
- [相关项目](#相关项目)

## 功能

安装流程共五步：设备预检、选择系统包、选择 SD 卡、填写账号、写卡与设置引导标志。全部在设备本地完成，不依赖电脑、adb 或 fastboot。

写入结果：

| 项目 | 内容 |
|:--|:--|
| 分区 | 单分区，起始 LBA 2048（1 MiB），卷标 `LINUX70ROOT` |
| 文件系统 | `ext4`，`-m 1`，预留 1% |
| 数据 | `.tar.zst` 系统包，由内置静态 GNU tar + zstd 解包 |
| 账号 | 不写入 ext4，写入 `misc` 分区偏移 4096 起的载荷区，首次启动读取后清零 |
| 引导 | `misc` 前 32 字节写入 `boot-recovery`，ABL 据此进入 recovery 分区 |

填写过的用户名与密码在 App 侧经 `AndroidKeyStore` 加密后才落盘，密钥不离开 TEE；写卡时只把它们送进 `misc` 载荷区，不经过网络。确认密码的值只用于本次输入比对，不保存。

## 与整盘镜像写法的区别

不使用整盘 `.img` 加 `dd` 的写入方式，改为依次建立分区表、`mkfs`、`mount`、解包。原因有三：

1. 保留文件 capability。内置静态 GNU tar 1.35 支持 `--xattrs`，可还原 `security.capability`；系统自带的 toybox tar 不支持该选项，解包 `kwin_wayland`、`ping`、`start_kdeinit` 等六个文件时会丢失该属性，且不产生错误输出，桌面仍能正常启动，依赖 capability 的功能失效。
2. 分区按卡容量一次建立，无需在首次启动时执行 `growroot`。
3. 更新无需重建镜像。修改配置后重打 `.tar.zst` 约需三分钟；重建 `.img` 需对约二十万个文件重新执行 `mke2fs` 并压缩。

代价是客户端需自行处理分区与挂载，写卡后的那次 `mount` 无法省略。

## 安装流程

| 步骤 | 操作 | 判据 |
|:--:|:--|:--|
| 1 | 只读预检：机型、系统版本、Root | 机型可读到 `DBY` / `W09`；`su -c id` 返回 `uid=0` |
| 2 | 选择系统包：从 Release 下载或扫描本地目录 | 存在 `.tar.zst`；长度与清单登记值一致；`zstd -tq` 全流通过；与清单同名时 sha256 必须相同；系统包所在挂载点不在目标卡上；下载前分区可用空间 ≥ 剩余字节 + 256 MiB |
| 3 | 选择 SD 卡 | 仅列 `/sys/block/mmcblk*`，容量 ≥ 1 GiB，且非根分区所在盘 |
| 4 | 填写账号：用户名、主机名、密码、语言、时区 | 写卡前校验，不合法则中止 |
| 5 | 写卡、刷引导、写 BCB | 回读比对 |

三项预检任一未通过时，后续按钮保持禁用。机型不符会写入错误的设备，卡选择错误会写入内置存储，未获取 root 会在写入过程中因权限失败中止。

## 实现

| 模块 | 文件 | 说明 |
|:--|:--|:--|
| 预检 | `Probe.kt` | 机型读 `/proc/device-tree/model`；Root 判据为实际执行 `su -c id` |
| 卡枚举 | `Cards.kt` | 仅识别 MMC 控制器，排除根分区所在磁盘 |
| 镜像扫描 | `Images.kt` | 扫描 `/sdcard/Download`、`/sdcard/w09`、`/data/local/tmp/w09` 等目录，`readlink -f` 去重，小于 512 MiB 忽略 |
| 清单 | `Catalog.kt` | 支持自托管 JSON 与 `gh:owner/repo`；GitHub 的 `digest` 字段直接作为 sha256 |
| 下载 | `Downloader.kt` | 镜像前缀优先、直连回退，`Range` 续传，服务端不支持 206 时重新下载 |
| 写卡 | `Flasher.kt` | 校验系统包（长度、`zstd -tq` 全流、与清单 sha256 比对、源包不在目标卡上）→ 卸载 → 写分区表 → `mkfs.ext4` → 挂载 → 解包（解包前复核大小与 mtime）→ 注入账号 → `sync` → 卸载 |
| 账号 | `Account.kt` | `DBYACCT1 <len> <crc32>` 纯文本载荷，写至 `misc` 偏移 4096 |
| 引导 | `Bcb.kt` | 清 4 KiB → 写 `boot-recovery` → 回读比对 |
| recovery 校验 | `Recovery.kt` | 取前 4 MiB，解出 gzip 流，查找 `U-Boot` 版本串与 `/dby-w09-kubuntu.itb` |
| root 封装 | `Shell.kt` | 超时控制、合并 stderr，区分「无 su」与「有 su 未授权」 |

以下几项约束来自实测，代码注释中有对应说明：

- 工作目录必须为 `/data/local/tmp`。应用私有目录标记为 `app_data_file`，root 子进程读取时返回 `EACCES`，错误信息与文件不存在相似。
- 该机型的 SD 卡 `removable` 属性为 `0`，不能作为可移动介质判据。
- 有意不使用 GPT。现役卡为 MBR，U-Boot 通过 `ext4load mmc 0:1` 查找 `/boot`。
- `umount` 在设备忙时可能返回 0 而未实际卸载，需要复查 `/proc/mounts`。

## 数据流

```
HarmonyOS（Snowpath）
  ├── 预检：机型 / 系统 / root
  ├── 取包：判可用空间 → GitHub Release → 镜像前缀 → sha256 校验
  ├── 写卡：/dev/block/mmcblkX
  │     ├── 分区表（LBA 2048）→ mkfs.ext4 → mount
  │     └── zstd | tar --xattrs → 4.8 GiB → sync → umount
  ├── 刷引导：recovery 分区 ← recovery.img（原文件备份为 recovery-prev.img）
  └── 写 BCB：misc[0..32) = "boot-recovery"
        ↓ 下一次开机
ABL → recovery 分区（U-Boot）→ extlinux.conf → /dby-w09-kubuntu.itb
        ↓
Linux（rootfs 位于 SD 卡，内部 UFS 不变）
  └── 首次启动：dby-firstboot 从 misc 读取账号载荷 → 应用 → 清零
```

## 构建

需要 JDK 17、Android SDK（compileSdk 34）。仓库不含 Gradle wrapper，使用系统 `gradle`。

```bash
# 1. 将不随源码分发的二进制同步进 assets，并校验 recovery.img 的 ANDROID! 头
sh tools/sync-assets.sh

# 2. 同步 assets → 清理 build → 编译 → 校验 APK 条目
sh tools/build-apk.sh
```

`tools/build-apk.sh` 每次无条件删除 `app/build`。在同一目录重复打包时，Android 的 zipflinger 对同名 assets 执行追加而非替换，APK 体积会翻倍且仍可运行。删除使用 `find -delete`，`rm -rf` 在部分策略下会中途静默失败。

以下三个二进制不进入 git，构建期由 `tools/sync-assets.sh` 注入；`app/src/main/assets/payload/` 下的 `flash.sh` 与 `unpack.sh` 属于源码，随仓库提供：

| 文件 | 来源 | 许可 |
|:--|:--|:--|
| `recovery.img` | 本机 U-Boot 构建产物 | GPL-2.0-or-later |
| `payload/bin/tar` | 静态 GNU tar 1.35 | GPL-3.0-or-later |
| `payload/bin/zstd` | 静态 zstd 1.5.7 | BSD-3-Clause |

`tools/fetch-offline-debs.sh` 不参与 APK 构建，用于获取 `openssh-server`、`alsa-ucm-conf` 等 arm64 包，供 rootfs 打包时离线注入。写卡环境可能无网络，缺少这些包会导致系统无法安装软件。

## 使用

1. 安装 APK。包名 `org.w09.linux`，可与 `org.matepad.installer` 共存。
2. 等待三项预检完成，未通过项需先处理。
3. 选择系统包，支持内置 GitHub Release 源、`gh:owner/repo` 或自建静态 JSON。
4. 选择 SD 卡。该卡现有数据将被全部清除。
5. 填写账号，点击「写入存储卡」。下载与解包耗时取决于网络，通常十余分钟。
6. 关机、插卡，按 recovery 组合键开机，经 U-Boot 菜单进入 Linux。

恢复原状：首页「改回鸿蒙启动」清除 BCB，下次开机进入 HarmonyOS。

## 发布系统包

内置源为 `gh:lreykawn/dby-w09-releases`，读取该仓库的 Release 列表。发布新包不需要改动或重新发行 App，满足以下条件即会出现在「线上下载」中：

- 作为 Release 资产上传，提交进仓库的文件不会被读到；
- 文件名以 `.tar.zst` 结尾，大小写不敏感；
- tag 采用 `YYYY-MM-DD`，列表按 tag 字符串倒序排列；
- 只读取最近 10 个 Release，更早的条目不再出现；
- 资产带 GitHub 计算的 `digest` 时直接作为 sha256；缺失时界面标注「没有校验值」，下载后不做校验。

应用内下载的包在下载完成后核对清单 sha256，不符即删除。手动拷入 `/sdcard/Download` 的副本不经过这一步，写卡前按清单同名条目先比长度、再比 sha256：长度不符报「不完整」，给出本地字节数与登记值；长度对而 sha256 不符报「这份系统包是坏的」，列出官方值与本地值。两种情形都在失败对话框提供「重新下载」，由 App 下到内置存储、续传、下完核对 sha256。长度与 sha256 都与登记值一致但 `zstd -tq` 读不过时，判为存储读取错误（扩容卡、坏块、读写中拔卡），提示把包放到内置存储。多线程下载器与第三方镜像可能产出长度正确、文件头正确、中段损坏的文件，只有 sha256 能识别。

`recovery.img` 与 `u-boot.img` 会被识别为 U-Boot 候选，当前界面只使用 APK 内置的 recovery 镜像，该列表尚无入口。

更换发布位置有两种方式：界面「改下载源」接受 `gh:owner/repo`，或接受一份返回 `{"rootfs":[…],"uboot":[…]}` 的静态 JSON，字段见 `Catalog.kt` 的头部注释。

## 写入范围

> [!WARNING]
> 本应用以 root 权限写入块设备。目标选择错误会破坏设备，而不是仅安装失败。

写入范围仅限三处：

- `misc` 前 4 KiB，实际使用前 32 字节；
- 用户选中 SD 卡的整盘；
- `recovery` 分区，写入前备份至 `/data/local/tmp/w09/recovery-prev.img`。

不写入 `boot`、`ramdisk`、`dtbo`，也不修改内部 UFS 的分区表。因此始终存在回退路径：清除 BCB 回到 HarmonyOS，重刷备份的 recovery 恢复原厂引导。

`recovery` 写入失败时设备仍可正常开机并进入 Linux，仅缺少 U-Boot 菜单中的救援入口。因此应用会从 recovery 中解出 gzip 流，确认包含 `U-Boot` 版本串与 `/dby-w09-kubuntu.itb`；读取失败时报告错误，不视为成功。

## 已知限制

- 仅支持 `DBY-W09`。分区表、固件路径、触摸与手写笔的假设均按该机型固定。
- 仅支持写入 `.tar.zst`。`.img`、`.img.xz`、`.img.gz` 仍会被识别，仅用于提示更换旧包。
- 不支持 USB 读卡器，只扫描 `mmcblk*`；不使用 SAF 文件选择器，`su dd` 只接受路径，`content://` 的 fd 无法传递给另一进程。
- 最低 API 26，实测环境为 HarmonyOS 4.2（API 31）。
- 下载源与镜像前缀可在界面修改，默认值位于 `app/src/main/res/values/strings.xml` 的 `manifest_url` 与 `mirror_url`。

## 目录结构

```
app/src/main/kotlin/org/w09/linux/   界面与安装逻辑，16 个文件约 4.7k 行
  MainActivity.kt                    五步向导与状态机（1.9k 行）
  Flasher.kt / Recovery.kt / Bcb.kt  写卡、刷引导、写 BCB
  Catalog.kt / Downloader.kt         清单与下载（续传、sha256）
  Cards.kt / Images.kt / Probe.kt    卡、镜像、预检
  Account.kt / Shell.kt / Ui.kt      账号载荷、root 封装、配色与控件
  Secret.kt                          账号字段的落盘加密（AndroidKeyStore）
app/src/main/res/                    主题、图标、中英文文案
app/src/main/assets/                 payload 脚本（入库）与构建期注入的二进制（不入库）
docs/                                实机截图
tools/                               assets 同步、APK 构建、图标生成、离线 deb 抓取
```

## 许可与第三方组件

本仓库源码按 MIT 发布，全文见 [`LICENSE`](LICENSE)。第三方依赖与构建期注入的二进制遵循各自许可，不随 MIT 变更，见 [`NOTICE`](NOTICE)。

依赖与内置二进制：

| 组件 | 许可 |
|:--|:--|
| `androidx.core:core-ktx`、`appcompat`、`material` | Apache-2.0 |
| `org.tukaani:xz` | Public Domain |
| `recovery.img`（U-Boot） | GPL-2.0-or-later，源码在另一仓库 |
| `payload/bin/tar` | GPL-3.0-or-later |
| `payload/bin/zstd` | BSD-3-Clause |

> [!IMPORTANT]
> GNU tar 为 GPL-3.0。二进制随 Release 分发时须同时提供对应源码，并在说明中标注源码版本。

## 归属

应用安装的是另外三个仓库的产物：

| 仓库 | 内容 |
|:--|:--|
| `dby-w09-kernel` | SD 卡上 Linux 的内核补丁集，46 个补丁，基线 7.2.10 |
| `dby-w09-port` | 板级 dts 与移植登记册，`recovery.img`、`.tar.zst` 的构建输入 |
| `dby-w09-services` | rootfs 侧系统层：systemd 单元、手写笔桥、生产内核配置 |

外部参考：

- [youzjuzi/dby-w09-kernel](https://github.com/youzjuzi/dby-w09-kernel)、[dby-w09-linux](https://github.com/youzjuzi/dby-w09-linux)、[dby-w09-uboot](https://github.com/youzjuzi/dby-w09-uboot)：内核补丁 0001–0015 的基线、U-Boot 与用户态方案的起点。
- [CoWave-Fall/linux-on-arm-matepad11](https://github.com/CoWave-Fall/linux-on-arm-matepad11)：同一设备的独立主线移植。

本项目与华为、HarmonyOS、MatePad、Qualcomm 无隶属关系，名称与商标归各自所有者。

## 相关项目

- [dby-w09-kernel](https://github.com/lreykawn/dby-w09-kernel)：内核补丁集
- [dby-w09-port](https://github.com/lreykawn/dby-w09-port)：板级 dts 与移植登记册
- [dby-w09-services](https://github.com/lreykawn/dby-w09-services)：rootfs 侧系统层
