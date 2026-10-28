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

## 10. 配置格式预检查失败与模板兼容修复

2026-10-27，用户反馈 k8sc1 提示“containerd 配置格式检查失败，请检查模板和仓库配置”，且 `/etc/containerd` 为空。内网节点无法方便回传模板输出，本轮未连接现场，也未取得实际模板或 containerd 的底层错误，不能直接认定现场根因。

### 10.1 空目录与已确认的源码缺陷

安装脚本先创建 `/etc/containerd`，在 `mktemp` 临时文件中生成配置，执行 `containerd --config <临时文件> config dump`，成功后才安装为 `/etc/containerd/config.toml`。旧逻辑丢弃全部校验输出，失败退出又通过 EXIT trap 删除临时文件。因此，空目录符合预检查失败的执行顺序，不能据此认定安装介质缺少模板，也不应跳过预检查手动启动服务。

源码中 registry 表的匹配只接受 `[plugins."io.containerd.grpc.v1.cri".registry]`。合法的单引号写法 `[plugins.'io.containerd.grpc.v1.cri'.registry]`、表标题后的行尾注释或键周围的空白会被误判为缺少 registry 表。脚本随后追加同名表，生成无效 TOML。

本地使用修复前脚本和独立测试模板复现，真正的 TOML 解析器报告：

```text
Cannot declare ('plugins', 'io.containerd.grpc.v1.cri', 'registry') twice
```

### 10.2 修正、诊断与现场处理

- 安装渲染和安装前置验证统一兼容单引号、双引号、行尾注释、键周围空白及 CRLF；直接更新已有表的 `config_path`，仅在确实缺少该表时追加。保留其他插件配置及重复执行的幂等行为。
- 校验失败时将待检配置和原始 stderr 保存到 `/etc/containerd/kubefactory-config-error.XXXXXX/`，分别命名为 `config.toml`、`error.log`。目录权限为 `0700`，文件权限为 `0600`；安装日志仅记录诊断目录，不输出可能包含仓库认证值的原始内容。成功时仍清理临时文件。
- 将更新后的 `scripts/steps/phase2_k8s_base/16-install-containerd.sh` 和 `scripts/verify/phase2_k8s_base/verify-16-install-containerd.sh` 同步到实际管理端对应路径，再从失败步骤断点续跑。仅修改本地工作区不会改变内网运行中的发布目录。
- 若仍失败，在 k8sc1 上以 root 查看本次日志标明的诊断目录内的 `error.log`，据其中的解析位置或运行错误继续定位；不要把包含认证值的完整配置粘贴到普通日志。诊断文件需要手动保管及在排查结束后清理。

新增 `scripts/tests/test_containerd_config_format.sh`，运行需要 Python 3 和 `tomllib`（Python 3.11+）、`tomli` 或 pip 内置的 `tomli` 之一，生产安装仍仅使用 Bash 和原有工具。测试执行真实生产渲染与验证段，使用 TOML 解析器检查语义，覆盖八类模板、保留无关配置、重复执行，以及模拟校验失败后的中断、诊断内容与文件权限。

本轮在 WSL Oracle Linux 完成 Bash 语法检查；新增配置格式、既有外部仓库、仓库认证、containerd 数据目录、BuildKit 仓库配置及其服务激活、验证契约回归均通过。对照修复前脚本运行新增测试，确认在单引号模板上因重复表声明而失败。未使用真实 containerd 二进制完成配置检查，未执行内网节点重装、打包或部署；现场恢复结果待验证，未追加 Sol 专项复核。

## 11. 现场详细错误为 containerd 命令不存在（历史处理）

同日用户回传新脚本保留的 `error.log`：

```text
./step.sh: line 108 containerd : command not found
```

该证据将本次现场失败定位到配置校验命令的查找阶段，尚未进入 TOML 解析；第 10 节的模板兼容缺陷是独立确认的源码问题，不能作为这次现场失败的已证实原因。

脚本把官方 containerd 安装包解压到 `/usr/local`，目标二进制为 `/usr/local/bin/containerd`，随后却使用无路径的 `containerd` 调用。用户进一步提供版本输出 `containerd github.com/containerd/containerd v1.7.18`，说明其执行命令的环境中二进制可以运行。结合安装阶段的 `command not found`，优先判断为安装进程与交互终端的 PATH 不一致，安装进程缺少 `/usr/local/bin`；具体 PATH 仍需在相同 SSH/sudo 执行环境中核实。

本轮修正：

- 配置校验直接调用 `/usr/local/bin/containerd`；解压后立即检查该文件是否可执行，失败时明确提示安装包目录结构和文件权限，在写入 service 和配置之前中断。
- 安装和验证脚本均在现有 PATH 前补入 `/usr/local/sbin`、`/usr/local/bin`，使验证阶段能找到同一流程安装的 runc、nerdctl、buildctl。只修改交互终端的 PATH 不能保证页面启动的新 SSH/sudo 进程继承它。
- 将笼统的“配置格式检查失败”改为“配置校验命令执行失败”，仍保留私有诊断文件，以覆盖配置解析、二进制执行及依赖等实际错误。

现场可用 root 权限执行 `/usr/local/bin/containerd --version`，输出很短：能返回版本说明二进制可运行，应同步更新管理端的安装和验证脚本后断点续跑；若提示文件不存在、权限不足或无法执行，则先核对介质解压结果及架构。不要通过手工复制待检配置来绕过执行失败。

新增回归覆盖受限 PATH 下的绝对路径调用、安装/验证脚本的 PATH 补齐，以及二进制正常、缺失、不可执行时的检查行为。WSL 下新增配置格式回归、外部仓库、仓库认证、containerd 数据目录、BuildKit 配置/服务激活及验证契约测试均通过；未执行内网节点命令或部署，现场恢复待验证。本轮未改动 SSH 或认证机制，未追加 Sol 专项复核。

收到版本输出后再次核查，工作区已包含上述修正，无需重复修改脚本；旧错误提示表明现场执行的仍是旧版校验逻辑，应更新实际管理端发布目录内的安装和验证脚本后重试。本次复跑时 WSL 返回 `Wsl/E_ACCESSDENIED`，Git Bash 创建 MSYS 内核对象返回 `0xC0000022`，均未能启动测试，不能将历史测试结果视为本次复跑通过。相关脚本 LF 检查和 `git diff --check` 通过。

## 12. 确认 PATH 根因后改为部署前检查（历史方案）

用户确认现场根因是 PATH，并要求回滚步骤内的临时修补，改为部署前统一检查。第 11 节中的步骤内 PATH 补齐、containerd 绝对路径调用及附带的二进制检查已撤回；与此独立的 TOML 模板兼容和私有诊断文件逻辑保留。

### 12.1 组件安装目录核对

| 组件或工具 | 安装位置 | 脚本依据 |
| --- | --- | --- |
| containerd、ctr、containerd-shim 系列 | `/usr/local/bin` | `16-install-containerd.sh` 将官方 containerd 归档解压至 `/usr/local`，使用归档内 `bin/` 布局 |
| buildkitd、buildctl | `/usr/local/bin` | 同一脚本将官方 BuildKit 归档解压至 `/usr/local`，使用归档内 `bin/` 布局 |
| nerdctl | `/usr/local/bin` | 同一脚本显式执行 `mv nerdctl /usr/local/bin/` |
| runc | `/usr/local/sbin` | 同一脚本显式安装至 `/usr/local/sbin/runc` |
| Helm | `/usr/local/bin` | `29-install-helm.sh` 显式安装至 `/usr/local/bin/helm` |
| kubeadm | `/usr/bin` | `14-replace-kubeadm.sh` 显式替换 `/usr/bin/kubeadm` |
| kubelet、kubectl、cri-tools 等 | RPM 包决定，通常为 `/usr/bin` | `13-install-k8s-deps.sh` 通过 yum 安装，不在脚本中迁移目录 |
| CNI 插件 | `/opt/cni/bin` | `16-install-containerd.sh` 解压至该目录，由运行时加载，无需加入 PATH |
| yq（管理端工具） | `/usr/local/bin` | `scripts/lib/tools.sh` 的工具安装目标 |

上述为脚本安装目标核对；本次没有现场离线归档或 RPM 可供核对文件清单。组件并非全部安装于 `/usr/local/bin`，因此节点部署环境同时要求 `/usr/local/bin` 和 `/usr/local/sbin`。

### 12.2 检查与处置

- `PrecheckService` 通过现有 `runCommandCapture` 在各节点执行环境采集实际 PATH；预检查和安装均经过相同 root/sudo 会话以及 `bash -lc`，不使用浏览器、管理端进程或手工终端的 PATH 代替。
- 新增 `runtime_path`（运行时 PATH）检查项，级别为 `error`。按冒号拆分后匹配完整目录，允许目录末尾 `/`，不会把 `/usr/local/bin-old` 或 `/usr/local/bin/tools` 当作 `/usr/local/bin`。PATH 为空或未返回也视为失败。
- 缺少任一必需目录即使节点预检查失败；结果包含缺失目录、实际 PATH 和配置方法，现有安装确认入口要求最新预检查成功，因此不能通过该入口继续安装。不修改节点 PATH 或 sudoers，也不要求部署前已存在 containerd 等二进制。
- 管理员可在节点 `/etc/profile.d/runtime-path.sh` 中配置 `export PATH="/usr/local/sbin:/usr/local/bin:$PATH"`；sudo 部署还需检查 sudoers 的 `secure_path`。配置后必须从页面重新执行部署预检查，以实际执行环境的结果为准。
- 发布时除同步安装、验证脚本外，必须更新包含 `PrecheckService` 的后端程序；只同步 Shell 脚本不会启用新的预检查规则。独立运行步骤入口不经过页面预检查，执行前需自行确认 PATH。

回归覆盖 PATH 缺失、空值、漏掉任一目录、近似目录名、顺序变化、末尾斜杠，以及 root/sudo 和未安装二进制时的预检查行为。撤回与旧修补绑定的 Bash 测试断言，保留原有配置渲染及诊断回归。本次测试结果见下方验证记录。

### 12.3 本次验证结果

- 使用 JDK 17、离线 Maven 及预加载 Byte Buddy agent 执行测试：`mvn -o -Dtest=io.kubefactory.installer.PrecheckServiceTest,io.kubefactory.installer.InstallPreviewServiceTest -DforkCount=0 test`，共 23 项通过，无失败、错误或跳过。预检查结果持久化和任务失败判定经过真实 Spring/H2 集成测试，SSH 输出通过 mock 提供。
- 初次按简单类名选择测试时，构建目录残留的旧包 `io.kubefoundry` 测试也被选中，旧测试应用上下文失败；最终按当前完整类名重跑，结果为 `BUILD SUCCESS`。未删除或修改旧构建文件。
- 相关文件 UTF-8/LF 与 `git diff --check` 通过。WSL 返回 `Wsl/E_ACCESSDENIED`，Git Bash 启动 MSYS 内核对象返回 `0xC0000022`，因此本次未能执行 Bash 回归，不沿用历史结果作为本次通过证明。
- 未打包、提交 Git、连接内网节点或执行现场部署。

## 13. 统一 runc 目录并在部署入口补齐 PATH（历史方案）

用户进一步明确：runc 统一安装到 `/usr/local/bin`，PATH 在部署执行阶段缺失时自动补齐，不放到部署预检查中。第 12 节新增的 `runtime_path` 预检查、PATH 采集和对应测试已全部撤回，预检查服务恢复原有职责。

### 13.1 安装和执行行为

- `16-install-containerd.sh` 的 runc 安装目标改为 `/usr/local/bin/runc`，与 containerd、nerdctl、buildkitd、buildctl 和 Helm 的可执行文件目录一致。CNI 插件仍放在 `/opt/cni/bin`，RPM 安装的 Kubernetes 工具仍由软件包决定目录。
- Web 部署生成的 `runtime.env` 增加下列 Shell 逻辑。安装、步骤验证和恢复命令都在运行脚本前 source 此文件；每个 SSH/sudo 会话分别判断并补齐，避免只在前一步 export、后续新进程再次丢失 PATH。
- `scripts/run-step.sh` 在加载调用方的 runtime 文件后执行同样的逻辑，覆盖独立执行安装及验证脚本；旧 `scripts/lib/exec_script.sh` 的 SSH 注入头也在目标节点判断 PATH，不使用管理端的 PATH 代替。

```bash
case ":${PATH:-}:" in
    *:/usr/local/bin:*) ;;
    *) export PATH="/usr/local/bin${PATH:+:$PATH}" ;;
esac
```

按冒号分隔的完整目录判断，已包含时保持原顺序；缺失时在最前面补入 `/usr/local/bin`，保留其他目录。PATH 未设置或为空时不会引入空目录项；重复加载不重复追加，也不会把 `/usr/local/bin-old` 或 `/usr/local/bin/tools` 当作目标目录。补齐后通过 export 传给步骤及其子进程。

该修改作用于部署执行环境，每次部署会话都自动处理；不依赖修改 `/etc/profile` 或 sudoers。管理员交互终端和其他 systemd 服务的 PATH 不由该逻辑修改。runc 的安装目标已变更，节点上以前遗留的 `/usr/local/sbin/runc` 不在本次代码修改中自动删除，已有同名版本需在实际升级节点上核对。

### 13.2 验证范围

新增运行时脚本测试覆盖 PATH 未设置、空值、缺失、已有目录位于不同位置、近似目录及带空格目录，并执行两次加载以验证幂等性及子进程继承。独立入口 Bash 回归增加安装/验证两类目标的 PATH 自动补齐、保持原顺序和子进程继承检查。实际验证结果见下方记录。

本次使用 JDK 17 和离线 Maven 执行 `RuntimeEnvRendererTest`、`PrecheckServiceTest`、`RemoteStepRunnerTest`，构建成功：38 项通过，11 项因无可用 Bash 跳过，无失败或错误。其中 9 项为新增 Linux PATH 行为用例，另 2 项为既有 Bash 集成用例。Git Bash 仍因 MSYS 内核对象权限限制无法启动，新增独立入口 Bash 回归未执行；不将跳过用例视为通过。相关文件 UTF-8/LF 和 `git diff --check` 通过。未打包、提交 Git 或执行现场部署。

## 14. PATH 配置集中到环境准备步骤

2026-10-28，按用户要求，将 PATH 判断和补齐逻辑集中到 `scripts/steps/phase2_k8s_base/15-environment-config.sh`，使用直接的 Bash 条件判断和文件写入，不新增函数。撤回 `runtime.env` 生成器、SSH 注入头及独立入口中的补齐逻辑和相应测试；runc 安装目标保持 `/usr/local/bin/runc`。

缺少完整的 `/usr/local/bin` 目录项时，环境配置步骤创建 `/etc/profile.d/kubefactory-path.sh`（权限 0644），并立即 source，使当前步骤和后续登录会话均能使用。保存的 profile 同样按完整目录判断，重复加载不会重复补入，保留其余 PATH。目录已经存在时不写文件。该文件带 KubeFactory 标记，沿用现有所有权检查，并纳入重置清理和重置验证，避免覆盖同名外部文件。

`verify-15-environment-config.sh` 增加一条只读 PATH 判断，防止旧环境其余配置已完成时直接跳过环境步骤；页面部署预检查不增加 PATH 项。后续 Web 步骤使用 `bash -lc`，由系统 `/etc/profile` 加载 profile；单独从已经打开的终端运行后续脚本时，需先 source `/etc/profile.d/kubefactory-path.sh` 或重新登录。

环境脚本回归增加 profile 生成及权限、后续会话生效、重复加载、子进程继承、已有 PATH 时不改写文件，以及步骤验证缺 PATH 时返回 10 的场景。Git Bash 在启动时仍报 MSYS 内核对象权限错误 `0xC0000022`，因此本次 Bash 语法检查及回归未实际执行。改动文件 UTF-8/LF 与 `git diff --check` 通过；未打包、提交 Git 或部署到现场。
