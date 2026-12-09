# Avium mount namespace service

Android 原生 AIDL/Binder 守护程序，服务名 `avium.mountns`。实现位于本目录；init、
SELinux 和产品接入文件均放在 `vendor/avium`。不需要启用 permissive。

进程枚举和 namespace 挂载工具函数放在 `utils/` 子目录，声明位于
`utils/mountns_utils.h`；Binder 服务、客户端、服务名常量和启动入口位于本目录。

## 接入

平台 `neverallow` 禁止额外域读取跨 UID namespace 及在系统分区路径上挂载。
因此在 `sepolicy/patches/0001-avium-mountns-platform-policy.patch` 保存了最小平台例外，
这里只保存补丁，**没有修改或应用到 `system/sepolicy`**。

接入者需先应用补丁：

```sh
git -C system/sepolicy apply ../../vendor/avium/sepolicy/patches/0001-avium-mountns-platform-policy.patch
```

在继承 Avium 产品配置前设置：

```make
AVIUM_MOUNTNS_ENABLED := true
```

该开关同时纳入 `avium_mountns`、`avium_mountnsctl` 和
`vendor/avium/sepolicy/mountns/private`。未设置时不安装服务，也不引入依赖平台补丁的策略。
服务安装到 `/system_ext/bin`，由 init 的 `late_start` 类启动。
补丁仅为 `avium_mountns_domain` 属性添加例外，其他域的限制保持有效。
更新平台策略后，应重新检查补丁和策略断言。

## 接口

AIDL 包为 `org.avium.mountns`，Soong 依赖为 `avium_mountns_aidl-cpp` 或
`avium_mountns_aidl-java`。

| 方法 | 用途 |
| --- | --- |
| `listProcesses(startAfterPid, maxCount)` | 按 PID 分页枚举 Linux 进程，包含 Android 应用、原生服务、普通 Unix 进程及可读的内核线程 |
| `getMountId(pid, startTimeTicks, target)` | 读取目标当前可见挂载的内核 mount ID，识别堆叠挂载 |
| `magicMount(pid, startTimeTicks, sourceFd, target)` | 合并替换目录树，镜像保留未替换条目并支持新增文件 |
| `unmountMagic(pid, startTimeTicks, target)` | 验证 magic 标签后分离整个合并树及其子挂载 |
| `getMountInfo(pid, startTimeTicks)` | 获取目标 `/proc/PID/mountinfo` |
| `bindMount(pid, startTimeTicks, source, target)` | 在目标 namespace 中执行只读、非递归 bind mount |
| `bindMountFromFd(pid, startTimeTicks, sourceFd, target)` | 接收调用方 namespace 中已打开的源，由 worker 执行只读 bind |
| `mountTmpfs(pid, startTimeTicks, target)` | 挂载 16 MiB、0755、nosuid/nodev/noexec 的空 tmpfs |
| `unmount(pid, startTimeTicks, target)` | 普通卸载，忙碌时返回错误 |

首次枚举传 `(0, 64)`，随后把本页最后一个 PID 作为 `startAfterPid`，直到返回空页。
`maxCount` 范围为 1..64。枚举为即时快照：进程可能随时退出、新建；不可读或读取期间
退出的条目会跳过，不会伪造进程信息。名称取 `cmdline` 第一项，空时取 `comm`。
名称最多 4096 字节，SELinux context 最多 512 字节。

`ProcessInfo.mountNamespaceId` 提供 namespace 的设备号/inode 标识，不可读时为空。

`ProcessInfo` 包含 PID、UID、Android userId、启动时钟 ticks、进程名、UID 对应包名列表
及 SELinux context。包名从 `/data/system/packages.list` 获取；普通 Unix UID 没有对应包时
列表为空，共享 UID 列出候选包。isolated UID、SDK sandbox UID 无法直接映射回宿主包，
其包名也可能为空，但进程仍会被枚举。

方法需要 root 或 system UID，同时需要 SELinux Binder `find` / `call` 权限。
策略已允许 `system_server`；调试构建允许 shell 域连接，但普通 shell UID 2000
仍会被服务拒绝。其他客户端域应按调用方添加专用 Binder 策略。
错误通过 Binder `Status` 返回，包括权限、参数和 worker 操作错误。
单次 mountinfo 响应最多 256 KiB，超出时返回错误，避免超过 Binder 事务缓冲区。

平台 Java 调用示例（调用方需要上述 UID 与域权限）：

```java
IMountNamespaceService service = IMountNamespaceService.Stub.asInterface(
        ServiceManager.checkService("avium.mountns"));
int after = 0;
while (true) {
    ProcessInfo[] page = service.listProcesses(after, 64);
    if (page.length == 0) break;
    for (ProcessInfo process : page) {
        // 使用 process.pid / process.startTimeTicks 进行后续操作。
        after = process.pid;
    }
}
```

## 命令行

以具备上述 SELinux 权限的 root 身份运行：

```sh
avium_mountnsctl list
# 以下 token 是示例；必须替换成 list 实际返回的 PID:START_TICKS。
avium_mountnsctl mounts 12345:987654
avium_mountnsctl bind 12345:987654 /data/avium/mountns/replacement.conf /system/etc/example.conf
avium_mountnsctl tmpfs 12345:987654 /vendor/etc/example-directory
avium_mountnsctl unmount 12345:987654 /vendor/etc/example-directory
avium_mountnsctl unmount 12345:987654 /system/etc/example.conf
```

目标必须已存在，解析符号链接后位于 `/system`、`/vendor`、`/product`、`/system_ext`
或 `/odm`。bind 源在守护程序 namespace 中打开并固定 FD，目标在目标进程的 root 中解析。
`bindMountFromFd` 接收 Binder 传递的 FD，通过 posix_spawn 显式继承给 worker，
适用于 `avium_blockd` 的私有 staging 文件系统。
文件只能覆盖文件，目录只能覆盖目录。bind 为非递归挂载，不复制源目录下已有子挂载。

init 创建 `/data/avium/mountns`，放入替换数据后执行
`restorecon -RF /data/avium/mountns`，并为需要读取的文件设置合适的 DAC 权限。
该标签只提供读取权限，覆盖后标签仍来自源文件；源文件作为可执行文件或共享库使用时，
需单独设计可执行标签及目标域权限。本服务不会自动重标记源文件或开放执行权限。
该数据源标签默认允许 core 域和 app 域读取；vendor 原生进程应使用它已有读取权限的
源标签（例如合适的 vendor 文件），并按设备策略接入。
`/data` 源挂载本身的 noexec 也会保留。

## namespace 行为

Binder 线程通过 `posix_spawn()` 执行全新 worker。只有 worker 调用 `setns()` / `chroot()`；
每次操作结束即退出，守护程序始终留在原 namespace。变更前将目标挂载树设置为递归
slave，以阻止挂载向宿主或 peer namespace 传播；这也会改变该 namespace 原有传播关系。

操作拒绝 init、守护程序及已发现的 zygote 共用的 mount namespace。普通 Unix 进程若
与这些进程共用 namespace，也会被拒绝；需让该程序启动时自行创建独立 namespace。
**同一 namespace 内的其他进程也会看到变更**，无法只改变其中一个进程的视图。
变更不会自动应用到进程重启后新建的 namespace。

PID 与启动 ticks 必须匹配，防止 PID 复用。固定 namespace FD 后还会再次检查目标
身份和 namespace，但仍无法冻结目标在检查后的退出或自行切换 namespace；此时被修改的
可能是原先固定的 namespace。执行中的超时或 worker 异常退出可能留下已完成的挂载步骤，
应先检查目标 mountinfo 再重试。

## 验证状态

按要求未对最终实现执行构建或设备部署。已进行代码、AIDL 声明与实现对应关系检查，
并检查保存的平台补丁能应用到当前源码。最终版本尚未经过设备 Binder 调用、SELinux
策略编译和真实 namespace 挂载验证。

`tests/check_policy.py` 可在已有产品 Soong ninja 的环境中手动检查 user/userdebug
策略：它将平台文件复制到临时目录并应用补丁，不改平台工作树，随后编译策略并检查
neverallow。该脚本会编译策略，请在需要验证时自行执行。

Java 服务与 UI 的接入和 magic mount 行为见 `../../services/mountmanager/README.md`。
magic 目录合并使用专用 context mount 标签并最终重挂只读；普通 `unmount` 继续保持忙碌时
拒绝的语义，撤销整个 magic 树使用单独的 `unmountMagic`。
