# avium_blockd

Android 原生 AIDL/Binder 块设备与映像管理服务，注册名 `avium.blockd`。
源码、init、SELinux 配套和平台策略补丁均在 `vendor/avium`。
本树 `libdm` 为静态库，服务通过 `static_libs` 链接 `libdm` 与 `libext2_uuid`，
不依赖系统分区中的 `libdm.so`。
通用参数校验、块设备大小和挂载引用检查复用 `../avium_utils.h/.cpp`，通过
`libavium_utils` 链接。服务专用的路径生成、设备身份和 Binder 辅助函数保留在
`utils/BlockUtils.h/.cpp`，Binder 接口与资源生命周期管理保留在 `BlockService`。

提供以下操作：

- 映像：创建稀疏文件或预分配、扩容、重命名、删除、从 Binder FD 导入指定区间。
- loop：绑定映像、设置偏移和大小限制、只读模式、解绑。
- dm：linear、snapshot、verity、crypt 创建，查询运行状态，暂停/恢复及删除。
- 文件系统：ext4/f2fs 格式化与非修复检查，ext4/f2fs/erofs 挂载和卸载。
- 进程挂载：通过 `avium.mountns` Binder 接口执行 bind mount 与目标卸载。

所有变更操作需要 root 或 system UID，并需要对应 SELinux Binder 权限。默认授权
`system_server`；调试构建允许 shell 域连接，但 shell UID 2000 仍会被服务拒绝。
本服务只接受自身创建的资源 ID，不提供任意真实分区路径或原始 dm 表字符串接口。

## 产品接入

在继承 Avium 产品配置之前设置：

```make
AVIUM_BLOCKD_ENABLED := true
```

该开关同时纳入 `avium_mountns`、`avium_mountnsctl`、`avium_blockd` 和两套 SELinux 配置。
`avium_blockd` 还依赖并安装本树的 `mke2fs`、`e2fsck`、`make_f2fs`、`fsck.f2fs`。
服务位于 `/system_ext/bin/avium_blockd`，由 init `late_start` 启动。

平台策略补丁**只保存，未应用到平台工作树**。接入者需按顺序应用：

```sh
git -C system/sepolicy apply ../../vendor/avium/sepolicy/patches/0001-avium-mountns-platform-policy.patch
git -C system/sepolicy apply ../../vendor/avium/sepolicy/patches/0002-avium-blockd-platform-policy.patch
```

第二个补丁在第一个补丁基础上，为专用 `avium_blockd_domain` 增加跨 UID proc 读取、
所需 capability 和文件系统挂载例外。不会关闭全局 neverallow 检查。
设备内核还需支持 loop、device-mapper 和所用 target：`dm-linear`、`dm-snapshot`、
`dm-verity`、`dm-crypt`（AES-XTS）、对应文件系统。内核不支持时接口返回操作失败。

## Binder 接口

AIDL 包 `org.avium.blockd`，Soong 依赖 `avium_blockd_aidl-java` 或
`avium_blockd_aidl-cpp`。具体参数见 `aidl/org/avium/blockd/IBlockService.aidl`。
资源名仅允许 1..64 个 ASCII 字母、数字、`_`、`-`；资源 ID 为
`image:NAME`、`loop:NAME`、`dm:NAME`。设备路径只能通过服务内部解析。

`listResources(afterId, maxCount)` 按 ID 排序分页，首次 `afterId=""`、`maxCount=64`，
后续使用本页末尾 ID，空页结束。最多管理 1024 个资源。
返回类型包含路径、依赖、大小、只读标志、staging 路径和状态，不包含密钥或完整 dm 表。
命令失败以 Binder `Status` / Java `ServiceSpecificException` 返回；
文件系统检查返回工具原始退出码，非零并不统一表示调用失败，应按对应工具解释。

下面是平台 Java 调用流程，调用方需上述 UID 与策略权限：

```java
import android.os.ServiceManager;
import org.avium.blockd.IBlockService;
import org.avium.mountns.IMountNamespaceService;
import org.avium.mountns.ProcessInfo;

IBlockService block = IBlockService.Stub.asInterface(
        ServiceManager.checkService("avium.blockd"));
IMountNamespaceService mountns = IMountNamespaceService.Stub.asInterface(
        ServiceManager.checkService("avium.mountns"));

block.createImage("demo", 256L * 1024 * 1024, false);
String loop = block.attachLoop("demo", "demo", 0, 0, false);
block.formatFilesystem(loop, "ext4");
String dm = block.createLinear("demo", loop, 0, 256L * 1024 * 1024 / 512, false);
block.mountFilesystem(dm, "ext4", true);

// 实际使用时分页寻找目标进程，保留其 pid 与 startTimeTicks。
ProcessInfo[] page = mountns.listProcesses(0, 64);
// ProcessInfo targetProcess = ...;
// block.bindMountToProcess(dm, "", targetProcess.pid,
//         targetProcess.startTimeTicks, "/system/etc/existing-directory");
```

`bindMountToProcess` 的 `relativePath` 是 staging 文件系统内的相对路径，空字符串表示根。
禁止 `..` 和解析符号链接后逃出 staging 根。源路径用 `O_PATH` 固定，通过新增的
`IMountNamespaceService.bindMountFromFd` 传递到 mountns worker，解决双方 namespace
不同而无法通过普通路径访问源文件的问题。`blockd` 不进入目标进程 namespace。
bind 为只读、非递归；目标需已存在，并满足 mountns 的系统分区路径及 namespace 限制。
同一目标 namespace 内所有进程都会看到变更。

按以下顺序清理：目标 `unmountFromProcess` → `unmountFilesystem` →
`removeMapping`（从最上层往下）→ `detachLoop` → `deleteImage`。
有依赖、挂载或进行中的 bind 时会拒绝破坏性操作。销毁、格式化等操作还会扫描
`/proc/*/mountinfo` 和内核 holders；无法确定是否空闲时拒绝操作。
这些检查保护服务内部的并发操作，不协调其他 root 管理工具同时修改块设备的行为。

## 映像与文件系统

文件位于 `/data/avium/blockd/images/NAME.img`。禁止覆盖已有文件，扩容只改变容器文件
长度，**不会自动扩展文件系统**；不提供截断缩容。映像被 loop 绑定后禁止写入、扩容、
改名和删除。`writeImage` 只接受可读的普通文件 FD，在指定范围使用 pread/pwrite，
用于导入完整文件系统或 verity hash tree；不会通过 Binder 传大块 byte 数组。
传入 FD 仍需允许 blockd 读取其 SELinux 文件标签和使用来源域的 FD；默认支持
system_server 传入的 system_data_file，以及调试构建的 shell_data_file。其他来源需配套策略。
导入中断时已写入部分不会回滚，应重新导入或删除重建。

ext4 检查使用 `e2fsck -n`，f2fs 使用本树支持的 `fsck.f2fs --dry-run`。
格式化使用固定二进制和固定参数，无 shell；超时 120 秒后终止工具。
格式化中断或失败时设备内容可能已改变。

挂载位于 blockd 的私有 mount namespace，采用 `nosuid,nodev,noexec`。读取只读 ext4/f2fs
时分别禁用 journal replay / recovery。挂载内容统一使用
`avium_blockd_content_file` context mount 标签，支持普通数据读取，不授权执行程序或加载
可执行共享库。格式化原始块设备和文件系统挂载为不同操作；即便块设备和文件系统允许
RW，当前固定挂载标签也没有开放文件内容写入权限。

## dm 配置

所有偏移和长度的单位以接口名为准：loop 使用字节；dm 使用 **512 字节 sector**。

- **linear**：设备区间必须落在受管理的 loop/dm 内，不允许从只读源建立可写映射。
- **snapshot**：origin 必须只读、未被其他服务资源使用；COW 必须独立、可写、未被使用。
  chunk 为 8..1024 sector 的 2 次幂。支持 persistent 和 transient snapshot。
  新 COW 映像应为空（例如新创建的零填充/稀疏映像）；persistent COW 可用于恢复同一
  origin、大小及 chunk 的已有快照。服务不会替调用者验证 COW 与 origin 的历史匹配关系。
  不提供 snapshot-merge，避免把快照写回只读 origin。
- **verity**：支持 v0/v1、sha256/sha512、块大小 512..65536 的 2 次幂；data/hash 源都
  必须只读。调用者提供预先生成的 hash tree、可信 root digest 和十六进制 salt。
  空 salt 编码为内核的 `-`。校验数据区、hash tree 容量以及同设备时的非重叠范围。
  不生成 hash tree、不验证 root digest 签名、不启用 FEC 或忽略损坏的模式。
- **crypt**：支持 `aes-xts-plain64`，raw key 为 32 或 64 字节（非 hex 字符串）。
  通过 Binder `CryptConfig.key` 传入，接口标记 `@SensitiveData`。不把密钥放进命令行、
  元数据、状态列表或日志。dm 表通过直接 ioctl 加载，避免本树 `libdm` 失败日志打印密钥；
  临时 hex 和 ioctl 缓冲区使用 `memset_explicit` 清理。调用方仍需负责自身 key 数组的生命周期。
  这是原始 dm-crypt 映射，不是 LUKS，也不含密码 KDF、密钥托管或认证完整性保护。

## 状态与重启

成功操作后的资源记录通过临时文件、fsync、rename 保存到
`/data/avium/blockd/state.json`；保存 image inode、loop backing/offset 标识和 dm UUID，
重新操作前检查身份。状态写入失败后停止变更操作，仍可查询；返回失败不代表内核操作
没有发生，应先查询、核实再处理。

服务重启会读回资源记录，但不会自动重建 loop/dm，不会保存密钥，也不会恢复 staging
挂载。进程 namespace 中的既有 bind 可能仍存活；操作前重新检查挂载引用。
设备重启后内核资源消失，记录会显示 `missing-or-changed`；可按依赖逆序调用
`forgetMissingResource` 删除**已不存在**资源的元数据，再重新 attach/map/mount。
该方法不删除文件、不操作内核设备、不接管同名外部设备。

内核变更和 JSON 提交之间不是跨内核/文件系统的事务。突然掉电或崩溃可能留下未入账
loop/dm，或已变更但元数据未更新的映像。服务不会自动接管或删除这类资源；
管理员应核对 `/dev/block/loop*`、`avium-blockd-*` dm 名称、映像文件及 state 文件后恢复。
即使 loop 未入账，映像破坏性操作也会通过扫描 loop backing 引用拒绝操作。

## 验证范围

按要求未执行构建、AIDL 生成、策略编译或设备部署。静态检查覆盖 AIDL/实现方法对应、
构建源路径、策略类型与 ioctl 名称、两个平台补丁的顺序应用，以及 Binder FD 传递路径。
实际运行前仍需验证目标内核 target 支持、设备 SELinux enforcing 行为和文件系统工具结果。

### 只读 staging 恢复

当 blockd 重启而应用 namespace 仍持有只读 bind 时，可再次对同一受管理只读设备调用
`mountFilesystem(..., true)` 重建 staging。仍会检查上层资源依赖、kernel holders 及进行中
bind；可写设备保留原先拒绝已挂载设备的行为。Java 规则管理入口见
`../../services/mountmanager/README.md`。
