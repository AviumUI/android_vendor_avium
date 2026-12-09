# Avium 挂载视图管理

本目录包含两个独立应用模块。`AviumMountService` 是 system UID 的 Java 后端，
`AviumMountManager` 是普通应用 UID 的 UI。UI 不链接 native AIDL、不使用 root、
不调用 shell，也不创建 loop、dm 或挂载文件系统。

调用链：

```text
UI → IMountManager（bound service，signature 权限）
       ├─ IMountNamespaceService.Stub.asInterface → avium.mountns
       └─ IBlockService.Stub.asInterface → avium.blockd
                                          └─ Binder → avium.mountns
```

所有 Java/native 通信均为生成的 AIDL/Binder 调用，没有 JNI 或命令行桥接。

## 接入

在继承 Avium 产品配置前设置：

```make
AVIUM_MOUNT_MANAGER_ENABLED := true
```

这会安装 UI、Java 服务以及已有的 `avium_mountns`、`avium_blockd`，纳入三套策略，
并安装创建资产目录的 init 配置。Java 服务由 boot receiver 启动，使用设备保护存储，
支持重启后恢复规则。UI 用显式绑定访问它。两个 APK 使用 platform 证书。

必须使用当前版本的 native AIDL 和服务，不能与旧版二进制混用。新增接口包括
`magicMount`、`unmountMagic`、`getMountId` 和 `ProcessInfo.mountNamespaceId`。

平台策略补丁仍只保存于 `vendor/avium/sepolicy/patches`，没有改动 `system/sepolicy`。
集成时按顺序应用当前两份补丁。第一份补丁增加了仅供 mountns 构建临时 magic 树的
context mount 写权限例外；最终合并树以只读方式呈现。没有关闭 SELinux neverallow。

## 界面与规则

- 显示当前前台用户的全部已安装应用，可切换为仅运行中的应用；可搜索名称或包名。
- 应用列表显示实时 PID。服务结合 AMS 的 `pkgList` 与 native 进程信息匹配应用，
  能区分共享 UID 的常规包进程；AMS 未公开关联的 isolated 进程不会猜测归属。
- 选择应用后可查看其具体进程的 mountinfo，选择来源、编辑目标路径并保存规则。
- 已保存规则可编辑、删除和撤销；显示后端状态、两项 native 服务状态及每条规则结果。
- 目录和映像均通过系统文件选择器导入，由服务完成复制和所有后续工作。
  UI 只传 URI，服务校验调用者原有的读取授权，再使用后端的 `MANAGE_DOCUMENTS`
  权限读取文档；跨用户 URI 保留源用户 ID。资产 ID 绑定导入用户，不能跨用户引用。
- 目标是已有的 `/system`、`/vendor`、`/product`、`/system_ext` 或 `/odm` 路径。
  暂不支持目标路径含空格、特殊转义字符，以及任意 `/data` 或 `/apex` 目标。

一条规则描述一个替换目录树或一个映像子路径。通过多条规则编辑视图；同一应用的
重叠目标会被拒绝，共用 namespace 的不同应用出现重叠目标时也会显示冲突。
规则修改先停用、持久化并撤销旧挂载，再提交新规则。撤销失败会保留旧停用规则供重试。

## 两种模式

### Magic mount

选择替换目录，并指定已有目标目录。所选目录的**内容**对应目标目录的内容，
例如选中包含 `foo.conf` 的目录并指定 `/system/etc`，即可替换或添加
`/system/etc/foo.conf`。

native worker 将目标挂为临时 tmpfs，镜像绑定未修改的原始条目，递归合并替换目录，
绑定替换文件，最后将合并根重挂为只读。未声明的原文件保持可见；支持新增文件和目录。
普通失败会尝试整体撤销临时树；撤销规则时校验专用标签并分离整棵 magic 树，以处理
其子挂载。保留的原文件仍保留源标签，目录尽量保留普通权限与 UID/GID。

这实现了类似 magic mount 的目录合并机制，并非完整 Magisk 模块协议：没有 `.replace`、
whiteout 删除、启动脚本、SELinux 模块或可执行载荷授权。文件选择器导入的内容按数据文件
处理，不授予执行权限。复制目录最多 5000 项、32 层、256 MiB；native 合并最多 20000 项、
64 层，tmpfs 元数据上限 16 MiB。系统目录的 symlink 会复制为 symlink。

构建过程会逐步改变目标 namespace 的可见内容，不能保证对正在读取目标的线程原子切换。
应用启动后的轮询也不能保证在它第一次打开系统文件之前完成替换。

### Block

选择完整的原始文件系统映像（ext4、f2fs 或 erofs），选择文件系统类型，填写映像内
相对路径（空表示根）和系统目标路径。流程固定为：

```text
文件选择器 → 服务复制并校验映像 → blockd.createImage/writeImage
  → attachLoop（只读）→ createLinear（只读 dm）→ mountFilesystem（只读）
  → blockd.bindMountToProcess → mountns.bindMountFromFd
```

不会直接将映像当成目录，也不会跳过 loop 或 dm。映像必须是完整、非 Android sparse
容器的文件系统映像，至少 4096 字节、512 字节对齐，导入上限 8 GiB。
不在 UI 暴露原始设备节点、dm 表、dm-crypt 密钥或内核 ioctl。

staging 挂载留在 blockd 的 namespace；通过 Binder 传递已打开 FD 给 mountns。
旧目标仍有只读挂载时，blockd 重启后允许重建同一只读映射的 staging 挂载，
但仍拒绝有 kernel holder、上层资源依赖或进行中 bind 的设备。
删除最后一条引用规则时按目标挂载 → staging → dm → loop 清理；被应用持有时保留规则
供重试。原始导入资产和 blockd 映像保留以供再用，不会随规则删除破坏内容。
编辑后不再引用的旧 loop/dm 由扫描任务继续清理；失败时在服务状态中显示，等待引用释放。

## 自动应用、存储与恢复

Java 后端串行执行规则操作，另有独立导入线程。每轮扫描结束两秒后进行下一轮，
规则匹配全部存活用户进程；UI 只操作当前前台用户。`PID + startTimeTicks` 防止 PID 复用，
namespace 标识用于去重。同一 namespace 中多个进程共享结果，不重复叠挂。
init/守护程序/zygote namespace 继续由 native 拒绝修改。

规则和 journal 位于后端的设备保护私有目录。导入内容位于
`/data/avium/mountmanager/assets`，有独立数据标签；服务元数据不暴露给目标应用。
blockd 映像位于 `/data/avium/blockd/images`。

journal 在调用 native 前记录意图，成功后记录内核返回的**当前可见 mount ID**。
不会仅依赖 mountinfo 第一行判断堆叠挂载。服务重启后匹配 mount ID，避免重复挂载；
设备重启后按 boot count 丢弃旧 journal，重新建立 loop/dm 和视图。映像导入完成状态
另行记录，避免把崩溃中断的半个映像当作完整输入。

如果 worker 超时、异常退出或外部改动造成无法确认的结果，后端停止对该项盲目重试。
UI 显示错误，需要核实挂载后重试删除规则；若进程已经结束，旧 namespace 消失后记录
会自动回收。配置/journal 写入失败会停止所有自动变更，避免落盘状态和内核状态失配。
持久化文件损坏时保留文件并报告初始化失败，不用空配置覆盖它。

规则仅自动应用到发现的新 namespace；轮询存在延迟。无法归属到应用的普通 Unix
进程依然可通过原有 native 工具管理，本 UI 的选择范围为 Android 已安装应用。

## 验证

遵循“不构建”的要求，未执行 Soong、javac、AIDL 代码生成、SELinux 策略编译或设备部署。
Java 经 google-java-format 的解析与格式化，XML 经过解析；静态检查检查接口覆盖、
构建文件路径、双向 Binder 接入、loop→dm 顺序、权限边界以及两份补丁在临时平台副本中
的顺序应用。真实设备上仍需验证 Binder 访问、SELinux enforcing、文件系统映像和重启恢复。
