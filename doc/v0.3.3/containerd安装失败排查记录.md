# v0.3.3 containerd 安装失败排查记录

## 1. 现场结果

排查日期：2026-10-20。目标：amar办公网络 `10.2.10.192`（k8sc1）。管理端健康接口返回 v0.3.3、status=ok；本次现场数据中的安装任务为 **12**，创建于 14:23:42，14:25:01 结束并标记 failed。此编号对应当天当前数据库中的任务。

`16-install-containerd` 步骤只有 k8sc1 失败，k8sw1、k8sw2 均成功。该节点日志为：

```text
[INFO] containerd 未运行
Failure
```

日志文件：`/root/app/data/jobs/12/logs/16-install-containerd/k8sc1.log`。控制节点尚无 `/usr/local/bin/containerd`、`/usr/local/bin/buildkitd`，相关服务没有安装日志；失败发生在安装介质准备阶段，未进入 containerd 安装脚本的主流程。

## 2. 失败原因与证据

当前配置通过非 root 用户 `app` 执行安装。受保护目录上传使用登录用户的私有暂存目录，完整上传后才提升权限放到目标目录。

| 现场检查 | 结果 |
| --- | --- |
| `/tmp` 文件系统 | tmpfs，容量约 2.3GiB，已用 92% |
| `/tmp` 可用空间 | 218652672 字节，约 208.52MiB |
| `/root/app/kube-media/02.container_runtime` 总大小 | 289987517 字节，约 276.55MiB |
| 运行时介质目标目录 | `/tmp/k8s/02.container_runtime` 不存在，尚未完成暂存后的特权搬运 |
| 发布包解压残留 | `/tmp/tmp.*` 下发现 7 份 `kubefactory-web-v0.3.3-x86_64`，每份约 282MiB，总计约 1.9GiB |
| 根文件系统 | 约 32GiB 可用，空间充足 |
| inode | `/tmp` 仅使用约 1%，不是 inode 耗尽 |

仅第一阶段介质暂存所需空间就超过 `/tmp` 可用空间，后续原子搬运还需要额外临时空间。结合失败点和返回的 SFTP 通用 `Failure`，定位为运行时介质上传期间临时文件系统容量不足。私有传输暂存会在失败后清理，因此排查时仍显示约 209MiB 可用；不能据此认为上传过程中没有耗尽空间。

## 3. 部署脚本清理缺陷

现场 `/root/app/deploy.sh` 与工作区 `deploy.sh` 均有下列调用：

```bash
TEMP_DIR=""
trap cleanup EXIT
# extract_and_validate_package 内部执行 TEMP_DIR="$(mktemp -d)"
release_dir="$(extract_and_validate_package)"
```

命令替换中的函数在子进程执行，内部赋给 `TEMP_DIR` 的值不会回传父进程。退出清理函数读取的仍是父进程中的空值，发布包解压目录因而没有被删除。多次部署累积的临时目录占用了这台节点的内存盘。

本地无文件写入的 Bash 验证同样显示：子进程能返回发布目录字符串，但父进程 `TEMP_DIR` 保持为空。这是部署脚本需要修正的具体缺陷；已入包的 containerd 步骤和 v0.3.3 版本标记本身不能解决该问题。

## 4. 处理顺序与初次排查边界

1. 修正 `deploy.sh` 的临时目录归属，让父进程保存解压目录，并在成功或失败退出时清理；回归应覆盖两种退出路径。
2. 核对这 7 个目录确为已结束部署的解压残留，确认没有当前进程使用后定点清理，释放约 1.9GiB；不清空整个 `/tmp`，不删除管理端 data、密钥和安装介质。
3. 确认 `/tmp` 有足够空间容纳完整暂存与搬运后，从任务 12 断点续跑，验证控制节点 containerd/BuildKit 及后续步骤。
4. 后续可补充传输目标空间检查和具体错误信息，避免页面仅显示通用 `Failure`。

初次排查完成时仅进行了只读检查及本地 Bash 变量作用域验证，未修改现场文件、删除目录或重新执行安装。随后用户明确要求“修复deploy，清理/tmp空间”，处理结果如下。既有失败任务保留原始结果。

## 5. 部署修复与现场清理结果

2026-10-20 经用户授权完成以下操作：

- `deploy.sh` 改为在父进程创建并保存解压目录，再进入校验函数；临时目录使用明确的 `kubefactory-deploy.*` 前缀。解压命令失败时立即返回失败，退出清理仍能拿到目录。
- 在原有打包部署回归中增加成功部署、架构校验失败、截断包解压失败和缺少必要文件失败时的临时目录检查，并覆盖含空格的 TMPDIR。新增断言在旧脚本上复现“成功部署后残留发布包解压目录”；修复后整个 `test_web_package_deploy.sh` 通过，Bash 语法检查通过。
- 现场先检查没有 pending/running 管理任务、没有正在执行的 `deploy.sh`，再检查已知 7 个目录的真实路径、属主、文件系统、包结构、VERSION 和 ARCHITECTURE；通过进程文件句柄、当前目录、可执行文件与内存映射检查，确认没有进程占用。
- 备份原 `/root/app/deploy.sh`，验证新脚本语法和摘要后原子替换。现场新脚本 SHA-256 为 `a663456e330a5c3923632eb66cf5ace812c3761fbc7398a2d3881d219dcdf1bd`，与工作区修复文件一致。
- 仅删除初次排查记录中的 7 个完整发布包解压目录。实际释放 `2063675392` 字节，约 **1.92GiB**；`/tmp` 可用空间由 `218644480` 字节（约 208.52MiB）增至 `2282319872` 字节（约 **2.13GiB**）。
- `/root/app/data`、`/root/app/kube-media`、`/tmp/k8s`、`/tmp/kubefactory` 的目录身份保持不变。运行时安装介质总大小仍为 `289987517` 字节。
- 管理服务 PID 始终为 `110393`，未重启；清理后健康接口仍返回 v0.3.3、status=ok。本次没有重跑任务 12，实际安装恢复需要另以续跑结果验证。

原脚本、检查前快照和清理结果保存在 `/var/backups/kubefactory/maintenance/deploy-tmp-20261020T064402Z/`，目录权限 0700。源码变更仅针对解压目录清理，保留既有包路径、必要文件、架构和符号链接检查，不重新引入内部 SHA256SUMS 强制校验。

本次修复由主模型完成并执行回归，未追加 Sol 专项复核。

修复已同步至 `dist/v0.3.3-部署修复后-20261020/` 的新包，SHA-256 为 `32a495905bf493bb59cb73ed3f0ff5e78e8345f9a42167c33e60457781a4d8ec`。与原页面验收包相比只有 `deploy.sh` 及包内摘要变化，200 个普通文件摘要已逐项校验；原包保持原状用于追溯。

## 6. 用户续跑后的结果

2026-10-20 14:52 用户续跑产生任务 13。控制节点 `16-install-containerd` 执行成功，退出码 0；两个工作节点复用任务 12 已成功的结果。原临时空间阻塞已通过实际安装验证，U09 关闭。任务 13 随后在镜像仓库介质的特权搬运阶段因工作目录父路径属主规则失败，属于另一问题，见 [镜像仓库安装失败排查记录](./镜像仓库安装失败排查记录.md)。

## 7. 2026-10-22 任务 14：BuildKit socket 激活失败

当天 amar 管理端集群 `app1` 的任务 14 在 `16-install-containerd` 失败。管理端保存的三个节点日志均已进入安装脚本，完成 containerd、CNI、BuildKit 解压，随后出现：

```text
Job for buildkit.service failed because the control process exited with error code.
```

节点分别为 k8sc1（10.2.10.192）、k8sw1（10.2.10.187）、k8sw2（10.2.10.102）。这次已越过安装介质上传阶段；10 月 20 日任务 12 的临时空间结论不能直接用于本次故障。

用户提供的 k8sc1 systemd 日志明确显示：

```text
buildkit.service: Current command vanished from the unit file, execution of the command list won't be resumed.
Stopping BuildKit...
Starting BuildKit...
buildkitd: no sockets found via socket activation: make sure the service was started by systemd
```

当前 service 的 `ExecStart=/usr/local/bin/buildkitd --addr fd://`，并声明 `Requires=buildkit.socket`、`After=buildkit.socket`；socket 定义为 `ListenStream=%t/buildkit/buildkitd.sock`。`fd://` 要求进程从 systemd 获得监听 socket 的文件描述符，实际启动未拿到描述符，因此退出码为 1。官方机制说明：[BuildKit socket activation](https://github.com/moby/buildkit#systemd-socket-activation)、[systemd.socket](https://www.freedesktop.org/software/systemd/man/latest/systemd.socket.html)。

日志证实此前运行的服务在安装期间更换了启动命令，但未保存旧命令及失败瞬间的 socket 单元状态。因此，新旧监听方式或激活状态衔接异常是排查推断，具体旧状态仍需现场验证。前面的 CDI 目录告警以及跳过 containerd worker 的提示出现于昨天已成功运行的进程中，不能据此认定本次失败由它们引起。

脚本原流程在重载单元后仅启动或重启 `buildkit.service`，没有显式重新建立 socket/service 的激活关系。BuildKit 返回失败后，`errexit` 中断整个步骤，尚未执行后面的 containerd 启动命令，页面因此显示“安装 containerd”失败。

### 7.1 现场恢复与验收

在各节点以 root 执行以下命令；命令会短暂停止 BuildKit，正在执行构建时应先结束构建。本操作不删除镜像、构建缓存或 containerd 数据目录。

```bash
systemctl stop buildkit.service buildkit.socket &&
systemctl daemon-reload &&
systemctl reset-failed buildkit.service buildkit.socket &&
systemctl enable --now buildkit.socket &&
systemctl start buildkit.service &&
systemctl is-active buildkit.socket buildkit.service &&
buildctl --addr unix:///run/buildkit/buildkitd.sock debug workers
```

两个单元应输出 `active`，`debug workers` 应列出可用 worker。失败时保留下面两条命令的完整输出，继续检查 socket 激活状态，避免仅反复重启 service：

```bash
systemctl status buildkit.socket buildkit.service --no-pager -l
journalctl -u buildkit.socket -u buildkit.service -b -n 100 --no-pager -o cat
```

现场恢复后从页面断点续跑，待该步骤完成后检查 `systemctl is-active containerd buildkit.service`。手动恢复 BuildKit 不能替代整个安装步骤的验收。

### 7.2 源码修正与验证边界

- `16-install-containerd.sh` 在配置写入并重载单元后，先同时停止可用的 BuildKit service/socket，再显式启用并启动 socket，最后启用并启动 service；仅有直接监听 service、没有 socket 单元的介质仍按单服务方式处理。
- 停止失败或 socket 启动失败立即中断。socket/service 启动失败会输出统一错误日志、systemd 状态以及最近 60 条 journal 日志；诊断命令自身失败不覆盖安装失败。
- 新增 `scripts/tests/test_buildkit_service_activation.sh`，通过模拟 service/socket 绑定状态覆盖已有进程重装、首次安装、无 socket 的直接监听服务、重复执行，以及停止/socket/service 启动失败；原 BuildKit 配置回归调用此用例。
- 2026-10-24 补充验证：已在 WSL 完成 Bash 语法检查，BuildKit 激活、仓库配置、BuildKit 重置及 containerd 数据目录四组回归测试通过。文件为 UTF-8/LF，`git diff --check` 通过；服务激活测试使用模拟 systemctl，真实节点重装效果仍待验证。
- 本次没有连接节点执行恢复、没有重跑任务、没有打包或部署修正后的脚本。用户执行恢复并续跑后的结果待验证；未追加 Sol 专项复核。

## 8. 重置后全量安装的脚本根因与优化方案

用户补充：任务 14 出现在重置集群后的全量安装。本节基于工作区重置、安装和验证脚本，以及用户提供的 systemd 日志分析；未取得现场重置任务的完整日志、旧 service 基线和当时 socket 单元状态。

### 8.1 已确认的流程缺陷

| 环节 | 代码行为 | 结果 |
| --- | --- | --- |
| 节点重置 | `reset-kubernetes-node.sh` 停止 kubelet、containerd，但没有停止或禁用 `buildkit.service`、`buildkit.socket` | 旧 BuildKit 进程或监听单元可跨越重置继续存活 |
| 配置恢复 | `cleanup_managed_configuration` 调用 `restore_replacement_manifest`；原始文件不存在则删除，存在则恢复基线 | BuildKit 的磁盘 service/socket/config 可以在旧进程仍运行时改变 |
| systemd 重载 | 重置最后调用 `systemctl daemon-reload`，没有为 BuildKit 执行停止、重新绑定或服务状态恢复 | 重新读取 unit 文件不等于重启旧进程，也不等于完成监听方式切换 |
| 重置验收 | 检查 kubelet、目录、文件、网络接口和容器；没有检查 BuildKit service/socket 是否停止，也没有核对启用状态 | 留有 BuildKit 进程或可触发启动的 socket 时，仍可能报告重置成功 |
| 故障版本安装 | 覆盖 BuildKit unit/config 后重载，若 service 已运行则只重启 service；没有显式重建 socket | 对重置遗留的运行状态缺少收敛处理，重启后的 `fd://` 进程可能无法取得监听句柄 |
| 文件接管清单 | `managed_config.sh` 保存文件摘要、基线内容、权限和属主，未保存 service/socket 原始 active/enabled 状态 | 文件恢复机制不能保证服务运行状态也恢复到接管前 |

由代码能确定的根本缺陷是：**重置对 BuildKit 只处理文件，遗漏了 service/socket 生命周期；安装和验收又没有完整修复或拦截这一不一致状态。**

现场日志显示旧 BuildKit 在 10 月 21 日启动成功，10 月 22 日安装时才出现启动命令变更提示、停止及重启失败。这与上述缺陷相符。日志已证明新进程未收到 socket 激活文件描述符，但现有证据不能进一步断言旧进程一定采用直接监听，也不能断言只要有该遗漏就必然在所有 systemd 版本复现相同错误。

全量重跑只会重新建立步骤执行计划，并非将节点进程恢复成空白状态。`InstallResumeService` 的 rerun 不复用历史节点成功结果，但 `RemoteStepRunner` 仍执行步骤前置验证。containerd 已在重置中停止，所以 `verify-16-install-containerd.sh` 首先返回“containerd 未运行”，随后重新执行包含 BuildKit 的整个安装步骤；不会因为旧 BuildKit 进程还在运行就自动修复它。

### 8.2 建议实施顺序

1. **补齐重置端生命周期（P0）。** 先完成配置所有权与清单校验；在恢复或删除 BuildKit unit/config 前，同时停止受管的 BuildKit service/socket，并确认停止成功。KubeFactory 新建的单元还应禁用自启，避免留下 enable 符号链接。任何停止失败都中断重置，保留诊断信息。容器删除仍须在 containerd 停止前完成；BuildKit 应在 containerd 停止及其数据删除前停妥。
2. **明确基线恢复策略（P0）。** 对安装前不存在的单元，重置后应为未运行、未启用且文件已移除；对安装前已存在、后来被接管的单元，按记录恢复文件和启用状态。是否恢复运行须服从明确的重置契约，不能在依赖数据已删除后盲目启动原服务。清单应记录原始 active/enabled 状态及 service/socket 的对应关系，历史缺少状态的记录不能猜测恢复。
3. **安装端主动收敛（P0）。** 全量安装仍须兼容旧版本重置后的残留。先预检介质、单元依赖和配置所有权，再停止旧 BuildKit service/socket，安装或替换所需文件，重载 systemd、启动 socket、启动 service，最后检查可用 worker。上一轮补丁已增加启动前的组合停止和诊断输出，但目前停止发生在 unit/config 写入及重载之后，应进一步前移；重置端遗漏仍未修正。
4. **补齐双向验收（P0）。** 重置验收按“新建单元已清除/原单元已按策略恢复”分别检查文件、运行和启用状态；不能对所有恢复后的用户自有单元一律要求不存在。安装验收除 service active 外，还应检查 `fd://` 对应的 socket 为 listening，使用有超时的 `buildctl debug workers` 确认 API 可用且存在 worker；仅 socket 文件存在不算通过。
5. **增加真实 systemd 回归（P1）。** 在可还原的麒麟测试虚拟机执行“首次安装 → 重置 → 全量安装”，至少连续两轮。覆盖无原服务、已有原服务、安装失败后重置、service 停止失败、socket 启动失败和配置冲突。除模拟命令返回值外，实际记录 `ActiveState`、`SubState`、`MainPID`、`ExecStart`、`Listen`、enabled 状态与 worker 列表，确认中间状态和最终状态符合契约。

本项目默认常驻启动 BuildKit。如果后续希望简化服务管理，可统一生成直接监听 Unix socket 的 service，并停用已接管的 socket 激活单元；这样减少一个需要维护的单元。此方案仍须补齐重置流程，也必须在切换前停妥旧监听者，不能只把 `fd://` 字符串改成 Unix 地址。短期建议保留现有 socket 激活模式，优先实施上述 P0，避免同时扩大介质和部署方式的变更范围。

本节为优化方案，未新增重置或验收脚本改动；上一轮安装端补丁仍未经 Linux/systemd 环境回归，未追加 Sol 专项复核。

## 9. 按用户指定范围补齐 BuildKit 重置流程

用户要求仅补齐重置流程。本轮实现只修改节点重置脚本、对应测试和本记录；安装脚本、重置验收脚本、Java 编排及配置清单格式均未新增改动，上一轮安装端改动保持原状。

- 新增 `cleanup_managed_buildkit`，从已经过前置校验的受管清单中提取 `buildkit.service`、`buildkit.socket`。没有清单或没有这两个单元的记录时，不操作主机的 BuildKit 单元。
- 在 kubeadm reset 和 kubelet 停止之后、Registry/容器清理及 containerd 停止之前，组合停止已接管的 BuildKit 单元。逐个查询 `ActiveState`，仅接受 `inactive` 或 `failed`；停止失败、状态查询失败或仍处于运行/切换状态均立即中断，后续运行时目录删除和配置恢复不再执行。
- 对清单中 `original=ABSENT` 的单元执行 disable，清除 KubeFactory 新建单元的自启链接；disable 失败也中断后续清理。原先已存在的单元仅停止，沿用现有文件基线恢复及自启处理规则，不扩展原始 active/enabled 状态的记录与恢复。
- 新增 `scripts/tests/test_reset_buildkit.sh`，并由原 `test_reset_component_cleanup.sh` 调用。用例覆盖无接管记录、service/socket 混合来源、重复清理、仅有原 service，以及停止失败、状态查询失败、仍在激活、自启清理失败。另检查入口调用位于所有权预检之后、containerd 停止和目录删除/配置恢复之前。

验证结果：本轮文件均为 UTF-8/LF，`git diff --check` 通过。实际执行 `bash scripts/tests/test_reset_buildkit.sh` 时，Git Bash 因创建运行所需内核对象被拒绝而未启动，因此 Bash 语法和回归均未运行；不能据此宣称测试通过。未执行现场重置、打包或部署，未追加 Sol 专项复核。
