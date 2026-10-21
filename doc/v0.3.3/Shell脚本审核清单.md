# v0.3.3 Shell 脚本审核清单

> 首次审核日期：2026-10-16；更新日期：2026-10-20。首次只读基线为 94 个脚本；当前实际枚举 `scripts/lib` 10 个、`scripts/steps` 47 个、`scripts/verify` 42 个，共 99 个，另新增统一入口 `scripts/run-step.sh`。下列原有逐文件表保留审核起点，新增脚本与已关闭缺口见第 5 节，最终测试结果见管理端升级与接口验收记录。
>
> 文档中的“当前计划未发现”表示在现有安装计划工厂中没有找到对应引用，不等同于脚本一定不可用；“待确认”表示代码或当前入口不足以确认执行节点、参数或部署语义。独立入口提供库与日志准备，不会自动消除介质、工具和实际目标机状态的前置条件。

## 1. 审核口径与统一执行契约

### 1.1 审核结论标签

- **完整逻辑，保留**：包含节点路由、幂等处理、资源就绪、所有权或安全检查等完整行为，不能按“命令包装”处理。
- **直接命令**：主要是顺序执行的安装或检查命令，没有发现无价值的函数转发；后续应优先补齐参数和依赖提示，而不是为了减少行数删除逻辑。
- **可独立但有前置条件**：脚本有主流程，但仍要求明确的环境变量、资源目录、root 权限、目标节点状态或注入的日志函数。
- **依赖编排上下文**：脚本通过 Web 远程执行器获得 `runtime.env`、参数、日志函数、工作目录或上传资源，直接在任意目录运行不成立。
- **库文件**：设计为 `source` 使用，不应作为独立安装命令。
- **当前计划未发现，待确认**：当前 `BaseInstallPlanFactory` 或 `ComponentPlanFactory` 未发现调用，执行节点和正式入口需后续确认。

### 1.2 Web 执行事实

`RemoteStepRunner` 为每个作业创建远程工作目录，上传 `runtime.env`、`step.sh`、`verify.sh`，需要时上传 `phase3.sh`、`managed_config.sh` 和组件资源；随后在远程目录执行 `source ./runtime.env` 后运行步骤或验证脚本。`scripts/lib/exec_script.sh` 的 `exec_script_on_single_node` 通过 SSH 流式传输脚本，注入项目路径、配置、架构、Kubernetes 和网络变量，并注入 `log_info`、`log_success`、`log_warn`、`log_error` 等日志函数。它只剥离脚本中对 `logger.sh`、`config.sh` 的直接 source，其他库仍须由编排器上传或由脚本自行定位。

因此，脚本的“独立执行”至少要同时说明：调用目录、必要 source 文件、环境变量或位置参数、安装介质或 `/tmp/k8s` 资源、root 和 systemd 要求，以及目标节点当前状态。验证脚本通常是目标节点状态检查器，不应被描述为无状态本地测试。

### 1.3 资源与历史标记边界

安装计划中可核实的主要执行节点如下：phase2 的基础安装按控制平面、工作节点、注册表节点或全部 Kubernetes 节点分发；phase3 的 Helm、Kubemate、观测、存储和 Redis 步骤主要在首个控制平面执行，NFS 导出在 NFS 服务器执行，worker 准备脚本在工作节点执行。未被当前计划引用的旧脚本按“待确认”记录。

脚本或验证脚本中的受管标记、快照版本和历史兼容值属于运行数据契约，本轮不将其当作应用版本迁移对象，也不建议为简化代码而删除。尤其是 `managed_config.sh`、phase3 的资源和就绪等待封装、SSH 连接与聚合逻辑，均属于可复用完整逻辑。

## 2. `scripts/lib`（10 个）

| 文件 | 类型、用途与执行节点 | 入口、参数与依赖 | 独立执行现状 | 函数或简单包装审核结论 | 现有对应测试 |
|---|---|---|---|---|---|
| `scripts/lib/config.sh` | 配置解析库；为管理端及远程脚本提供集群、节点、注册表、Kubernetes、子网、安装介质和生态配置读取。 | 以 `source` 载入；依赖 `logger.sh`、`yq`、`CONFIG_FILE`，默认读取 `config/cluster.yaml`；调用方通过各类 getter 获取值。 | **库文件**，无独立主流程；不能脱离 logger、配置文件和 yq 使用。 | 包含占位符展开、节点分类、地址和配置校验等完整逻辑，应保留；不是简单转发。 | 被安装计划、phase3 和 verify 间接覆盖；未发现单独的 config 库测试。 |
| `scripts/lib/exec.sh` | SSH 命令批量执行库；按控制平面、worker、注册表、全部节点和单节点聚合执行结果。 | 以 `source` 载入；依赖 `config.sh`、`ssh.sh`、`logger.sh` 以及节点配置；调用方传入命令和节点范围。 | **库文件**；需要完整配置、SSH 凭据和目标节点。 | 节点路由、并发/顺序执行、错误汇总和返回码属于完整逻辑，应保留；不是仅包一层命令。 | 由 Web 安装计划和 `exec_script.sh` 间接使用；未发现仅针对本库的 Shell 测试。 |
| `scripts/lib/exec_script.sh` | 远程脚本执行适配器；向 SSH 目标流式传输步骤脚本并注入环境、日志函数和通用 getter。 | 入口主要为 `exec_script_on_single_node`；依赖 SSH、配置、日志、目标节点参数，以及 `PROJECT_ROOT`、`CONFIG_FILE`、架构、K8s、网络、NFS 等环境。 | **依赖编排上下文**；直接运行缺少远端参数和 SSH 目标。 | 环境注入、source 过滤、远端退出码和输出处理是完整适配逻辑，应保留；不能按简单包装删除。 | `scripts/tests/test_containerd_root_config.sh`；Java `RemoteStepRunnerTest` 及安装计划测试间接覆盖。 |
| `scripts/lib/logger.sh` | 日志库；统一时间戳、级别、终端和文件输出，并提供初始化与调试日志。 | 以 `source` 载入；依赖 `date`、`mkdir` 和初始化时的配置 getter；调用方使用 `log_info`、`log_success`、`log_warn`、`log_error`。 | **库文件**；需要日志路径和调用方上下文。 | 日志级别、文件句柄、错误输出和初始化属于通用完整逻辑，应保留；不能以简单包装论处。 | 被所有安装、验证和 Web 流程间接使用；未发现独立 logger 测试。 |
| `scripts/lib/managed_config.sh` | 受管配置库；负责路径和键校验、SHA-256 清单、基线、归属、原子替换和 managed block。 | 以 `source` 载入；依赖 `sha256sum`、`awk`、`install`、`stat`、`chown` 及 root 路径；调用方传入目标文件、键和值或受管块参数。 | **库文件**；通常由环境、containerd、NFS、etcd 和 reset 脚本在 root 目标节点中调用。 | 配置所有权、原子写入、校验和恢复是完整安全逻辑，必须保留；不应为了“简化”合并或删除。 | `scripts/tests/test_managed_config_ownership.sh`、`test_containerd_root_config.sh`、`test_buildkit_registry_config.sh`、`test_environment_sysctl.sh`。 |
| `scripts/lib/phase3.sh` | phase3 组件通用库；资源路径越界防护、Helm 标签、CRD 优先 apply、资源等待、managed apply/configmap、rollout 和镜像检查。 | 以 `source` 载入；依赖 `KUBECONFIG`、`KF_COMPONENT_RESOURCE_DIR`、kubectl/helm 和注入日志；调用方传组件资源和命名空间。 | **库文件**；依赖组件资源目录、Kubernetes 上下文和目标集群。 | 资源安全、就绪等待、镜像 HEAD/HTTP、日志脱敏和所有权标记是完整逻辑，应保留；不是简单命令集合。 | `scripts/tests/test_phase3_common.sh`，以及 Kubemate、NFS、Prometheus、存储观测、Traefik、Redis 等 phase3 测试间接覆盖。 |
| `scripts/lib/progress.sh` | 安装进度库；读写 `${PROJECT_ROOT}/.kubefoundry_progress` 中的阶段状态。 | 以 `source` 载入；依赖 `PROJECT_ROOT` 和进度文件；调用方传阶段或状态值。 | **库文件**；没有独立主流程。 | 状态读写属于小型但有复用价值的库逻辑；不是应被删除的命令转发。 | 未发现单独测试；由安装流程间接使用。 |
| `scripts/lib/ssh.sh` | SSH/SCP 传输库；连接控制路径、命令执行、文件和目录传输、结果捕获。 | 以 `source` 载入；依赖 SSH/SCP、连接参数、临时目录和调用方日志；调用方传主机、命令、文件和超时。 | **库文件**；需要 SSH 配置和可达目标。 | 连接复用、超时、传输、输出捕获和错误码是完整传输逻辑，应保留；不是简单包装。 | 由 exec、verify 旧入口和 Java 远程执行间接使用；未发现独立 Shell 测试。 |
| `scripts/lib/tools.sh` | 管理端工具准备脚本；检查或安装本地 `ssh`、`scp`、`rsync`、`bc`、`yq`、`helm`，按架构选择工具。 | 文件顶层即执行；计算项目根目录并加载 logger、validator；依赖本机包管理器、`tools/` 目录、架构和 root 写路径；没有统一 CLI 参数。 | **可直接调用但有副作用**；会检查或安装工具，依赖项目目录、权限和网络/安装介质。 | 不是简单包装；工具选择、架构路径和安装失败处理是实际逻辑。后续可补充明确的 `--help` 和 dry-run 契约，但不应随意抽空顶层流程。 | 未发现针对 tools 库的专门测试；安装计划和 Web 前置检查间接依赖。 |
| `scripts/lib/validator.sh` | 通用校验库；IP、IPv6、端口、命令、文件、目录、主机名、SSH、节点范围校验。 | 以 `source` 载入；依赖基础命令、SSH 以及配置/日志；调用方传校验对象和错误信息。 | **库文件**；不能脱离调用方参数和节点配置作为安装命令。 | 校验组合和错误返回有复用价值，应保留；不是仅转发单一命令。 | 由配置、安装步骤和 `scripts/tests/test_yum_repo_permissions.sh` 等间接覆盖；未发现独立 validator 测试。 |

## 3. `scripts/steps`（首次基线 44 个）

### 3.1 phase1 与 phase2 基础安装

| 文件 | 用途与执行节点 | 运行参数、依赖和资源 | 独立执行现状 | 函数或简单包装审核结论 | 现有对应测试 |
|---|---|---|---|---|---|
| `scripts/steps/phase1_precheck/02-init-config.sh` | 初始化配置；执行节点为管理端，当前代码未给出更细目标范围。 | 主要使用项目配置、logger/config/yq；无明确位置参数；默认配置路径受 `PROJECT_ROOT`、`CONFIG_FILE` 影响。 | **依赖编排上下文**；可在管理端调用，但需要项目根、配置和工具。 | 主流程为直接配置初始化命令，未发现无价值函数；后续应补参数/失败提示契约。 | 未发现针对本文件的专门 Shell 测试；由安装计划和配置流程间接覆盖。 |
| `scripts/steps/phase1_precheck/03-validate-config.sh` | 配置预检；执行节点为管理端，具体范围待确认。 | 依赖 `config.sh`、`validator.sh`、logger、yq 和 `config/cluster.yaml`；无明确 CLI 参数。 | **依赖编排上下文**；直接调用需先准备配置和 yq。 | 校验主流程直接清晰；未发现简单转发函数。 | 未发现单独测试；配置和安装计划测试间接覆盖。 |
| `scripts/steps/phase2_k8s_base/10-setup-yum-source.sh` | 准备 YUM 源；当前计划目标为首个控制平面。 | 位置参数 `$1` 为源包名；依赖 `KF_YUM_WEB_ROOT`、`KF_YUM_LOCAL_REPO_CONFIG`、`KF_YUM_LOCAL_METADATA_URL`、root、httpd/firewalld/yum 和源 tar 包。 | **可独立但有前置条件**；需目标节点、源包、root、服务和日志函数。 | 以直接命令完成解包、repo 写入和服务配置；没有发现空转发函数。 | `scripts/tests/test_yum_repo_permissions.sh`；`test_verify_contract.sh` 间接涉及 verify。 |
| `scripts/steps/phase2_k8s_base/12-setup-k8s-repo.sh` | 配置非首个控制面节点的 Kubernetes YUM 源。 | 依赖 `PRIMARY_CONTROL_HOSTNAME`、`KF_YUM_HTTP_REPO_CONFIG`、curl、yum、配置和注入日志；无位置参数。 | **依赖编排上下文**；需要首控地址、管理端 HTTP 源和日志函数。 | `fail_step` 主要统一错误输出和退出码，虽短但承载一致错误契约；不建议机械删除。 | `scripts/tests/test_yum_repo_permissions.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase2_k8s_base/13-install-k8s-deps.sh` | 安装 Kubernetes 基础依赖；目标为全部 Kubernetes 节点。 | 依赖静态软件包列表、yum、systemd、root 和注入日志；无位置参数。 | **依赖编排上下文**；需要目标节点和日志函数，不能在普通用户本机模拟。 | 命令顺序直接；未发现无价值函数。 | `scripts/tests/test_verify_contract.sh` 间接覆盖对应验证；未发现专门安装测试。 |
| `scripts/steps/phase2_k8s_base/14-replace-kubeadm.sh` | 用定制 kubeadm 替换系统版本；目标为首个控制平面。 | `KUBEADM_100Y_FILE` 默认 `/tmp/k8s/kubeadm-100y`；依赖 root、备份目录、可执行文件和注入的架构/版本环境。 | **可独立但有前置条件**；需准备定制文件和目标节点 root。 | 备份、复制、权限和版本检查为直接完整主流程，无空函数。 | `scripts/tests/test_verify_contract.sh` 间接覆盖；未发现专门安装测试。 |
| `scripts/steps/phase2_k8s_base/15-environment-config.sh` | 配置节点基础环境，包括 DNS、swap、模块、sysctl、limits 和 firewalld；目标为全部节点。 | 严格模式；必须在可找到的 `./managed_config.sh` 下执行；依赖 root、systemd、网络配置路径和日志函数。 | **依赖编排上下文**；直接执行对当前目录和受管配置库有硬依赖。 | 受管写入、幂等处理和服务配置是完整逻辑，应保留；`managed_config.sh` source 不是可删除包装。 | `scripts/tests/test_environment_sysctl.sh`、`test_managed_config_ownership.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase2_k8s_base/16-install-containerd.sh` | 安装 containerd、runc、CNI、BuildKit、nerdctl 及 registry 配置；目标为全部节点。 | 严格模式，`source ./managed_config.sh`；需 `ARCH`、`REGISTRY_IP`、`KF_REGISTRY_PORT` 或 `REGISTRY_PORT`、`CONTAINERD_ROOT`、注入 `log_*`；固定读取 `/tmp/k8s/02.container_runtime` 中的 containerd、runc、CNI、BuildKit、配置和 nerdctl 资源，并调用 systemd/root。 | **独立执行缺口明确**：要求当前目录存在 `managed_config.sh`、注入日志函数、`/tmp/k8s` 资源和完整环境变量；任一缺失即失败，直接运行尚无统一缺失项提示。Web 执行器会上传库和资源后满足这些前置条件。 | 安装服务、受管配置、BuildKit registry、containerd hosts 和 systemd 单元为完整逻辑，必须保留；不是简单转发。 | `scripts/tests/test_containerd_root_config.sh`、`test_buildkit_registry_config.sh`、`test_managed_config_ownership.sh`、`test_verify_contract.sh`；Java `RemoteStepRunnerTest` 覆盖注入契约。 |
| `scripts/steps/phase2_k8s_base/17-install-registry.sh` | 在注册表节点安装本地 registry；执行节点为 registry 节点。 | 依赖 `REGISTRY_IP`、`INSTALL_MEDIA`、`ARCH`、`K8S_HOME`，registry 镜像归档和 nerdctl/docker，部分资源位于 `/tmp/k8s` 或介质目录；需要 root、容器运行时和日志函数。 | **可独立但有前置条件**；需明确介质、架构、地址和节点服务状态。 | 容器运行时选择、配置生成和健康检查是完整主流程；未发现无价值函数。 | `scripts/tests/test_verify_contract.sh` 间接覆盖；未发现专门 registry 安装测试。 |
| `scripts/steps/phase2_k8s_base/18-init-k8s-cluster.sh` | 初始化首个 Kubernetes 控制平面并生成 join 文件；目标为首个控制平面。 | 使用 `$1`、`$2`、`$3` 位置参数；依赖 `K8S_VERSION`、`KUBELET_ROOT`、`ETCD_DATA_DIR`、`DUAL_STACK`、`managed_config.sh`、kubeadm、root，以及输出 `/tmp/k8s/cluster.yaml`、`kube_join_master`、`kube_join_nodes`。 | **依赖编排上下文**；当前目录 source、位置参数、主机名和 kubeadm 状态缺一不可。 | 集群配置、初始化、输出 join 信息和受管文件属于完整流程；不得按简单命令包装处理。 | `scripts/tests/test_fixed_api_server_port.sh`、`test_verify_contract.sh`；Java `InstallPlanFactoryTest` 间接覆盖。 |
| `scripts/steps/phase2_k8s_base/18-recover-k8s-keys.sh` | 从已初始化控制平面恢复 join 密钥和相关输出；目标为控制平面恢复节点。 | 依赖 kubeadm、admin.conf、超时、root 和 `/tmp/k8s` 输出；参数和执行节点由恢复计划传入，代码外部契约需继续确认。 | **依赖已有集群状态**；不是从零独立安装入口。 | 密钥恢复、超时和输出文件为完整恢复逻辑；无空转发函数。 | `scripts/tests/test_verify_contract.sh`；Java 恢复计划相关测试间接覆盖。 |
| `scripts/steps/phase2_k8s_base/19-modify-cert-expiry.sh` | 修改控制平面证书有效期并触发相关资源处理；目标为首个控制平面。 | 依赖 `/etc/kubernetes/manifests/kube-controller-manager.yaml`、kubectl、root、KUBECONFIG 和日志；无明确位置参数。 | **可独立但有前置条件**；要求已初始化控制平面和现有 manifest。 | 直接编辑、备份和重启流程有明确目的；未发现无价值函数。 | `scripts/tests/test_verify_contract.sh`；未发现专门安装测试。 |
| `scripts/steps/phase2_k8s_base/20-add-control-nodes.sh` | 加入其他控制平面节点；目标为其他控制平面。 | 位置参数 `$1` 为首控 IP；依赖 `./managed_config.sh`、`/tmp/k8s/kube_join_master`、kubeadm、root、日志和 kubeconfig。 | **依赖编排上下文**；需要 join 文件、首控地址和当前目录库文件。 | join、kubeconfig 和节点校验是完整流程；source managed config 为实质依赖。 | `scripts/tests/test_verify_contract.sh`；Java `InstallPlanFactoryTest` 间接覆盖。 |
| `scripts/steps/phase2_k8s_base/21-add-worker-nodes.sh` | 加入 worker 节点；目标为 worker 节点。 | 位置参数 `$1` 为 join 命令或其来源；未提供时读取 `/tmp/k8s/kube_join_nodes`；依赖 root、kubeadm、注入日志和节点状态。 | **依赖编排上下文**；`eval` join、文件位置和环境变量需要明确提供，尚无统一 CLI。 | 节点加入与 kubelet 配置是完整主流程；不建议只因使用一条 join 命令而重构。 | `scripts/tests/test_verify_contract.sh`；Java `InstallPlanFactoryTest` 间接覆盖。 |
| `scripts/steps/phase2_k8s_base/22-install-cni-flannel.sh` | 安装 Flannel CNI；目标为首个控制平面。 | 依赖 `INSTALL_MEDIA`、`DUAL_STACK`，默认资源 `/tmp/k8s/kube-flannel.yml`，kubectl/KUBECONFIG、root 和日志。 | **可独立但有前置条件**；必须已有控制平面和 Flannel 资源。 | 网络地址渲染、apply、重启和检查是直接完整流程；未发现空包装函数。 | `scripts/tests/test_verify_contract.sh`；未发现专门 CNI 安装测试。 |
| `scripts/steps/phase2_k8s_base/23-configure-coredns-affinity.sh` | 配置 CoreDNS 节点亲和性和相关 annotation；目标为首个控制平面。 | 依赖 `KUBECTL_BIN`、`KUBECONFIG_PATH`、kubectl、jq/yq 类解析工具和现有 CoreDNS；无必须位置参数。 | **可独立但有前置条件**；必须已有集群和可用 CoreDNS。 | `run_kubectl` 统一上下文、错误输出和返回码，不是无价值转发；解析、幂等 patch 和 rollout 属于完整逻辑，应保留。 | `scripts/tests/test_phase2_coredns_affinity.sh`、`test_verify_contract.sh`。 |

### 3.2 phase3 生态与组件安装

| 文件 | 用途与执行节点 | 运行参数、依赖和资源 | 独立执行现状 | 函数或简单包装审核结论 | 现有对应测试 |
|---|---|---|---|---|---|
| `scripts/steps/phase3_ecosystem/29-install-helm.sh` | 安装 Helm；当前计划目标为首个控制平面。 | 依赖 `KF_COMPONENT_RESOURCE_DIR`、`KF_HELM_SHA256`、资源目录中的 `helm`、sha256sum、root 和日志。 | **可独立但有前置条件**；资源目录和校验值必须显式提供。 | 校验、安装、权限和 marker 写入为直接完整流程；无自定义函数。 | `scripts/tests/test_phase3_common.sh` 间接覆盖 phase3 契约；未发现专门 Helm 安装测试。 |
| `scripts/steps/phase3_ecosystem/30-create-namespace.sh` | 创建 `kubemate-system` 命名空间；目标为首个控制平面。 | 先 source `phase3.sh`，调用 `phase3_init`；依赖 `KUBECONFIG`、`KF_COMPONENT_RESOURCE_DIR`、kubectl/日志。 | **依赖编排上下文**；需要本地 phase3 库或编排器上传的库文件和集群。 | phase3 初始化和幂等 apply 是通用完整逻辑；无自定义空函数。 | `scripts/tests/test_phase3_common.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/31-install-kubemate-ui.sh` | 安装 Kubemate UI 及相关 CRD/资源；目标为首个控制平面。 | 依赖 phase3 库、`KF_PRIMARY_CONTROL_IP`、可选命名空间和 `KF_K8S_HOME`，组件 CRD、资源及发布文件，KUBECONFIG、kubectl/helm。 | **依赖编排上下文**；需要组件资源目录、集群、首控地址和 phase3 库。 | CRD 优先、资源等待、标签和磁盘检查属于完整逻辑；不应删除 phase3 封装。 | `scripts/tests/test_phase3_kubemate.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/32-configure-nfs-exports.sh` | 配置 NFS 导出；执行节点为 NFS 服务器。 | source phase3 和 managed config；需要 `KF_NFS_SERVER`、`KF_NFS_SHARE_PATH`、`KF_NFS_EXPORTS_MODE`、root、`/etc/exports` 或受控替代路径、nfs 服务。 | **依赖编排上下文**；直接执行需当前目录库文件、受管配置和 NFS 服务。 | managed block、外部配置模式、幂等和 reload 是完整逻辑；保留。 | `scripts/tests/test_phase3_nfs.sh`、`test_managed_config_ownership.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/32-import-nfs-image.sh` | 导入 NFS 相关容器镜像；旧 phase3 辅助脚本，执行节点当前计划未确认。 | 依赖 phase3 资源定位、固定源/目标镜像文件、nerdctl/docker 和镜像归档；资源由组件目录或介质提供。 | **当前计划未发现，待确认**；测试仍使用该文件，不能据此推定现行 Web 主入口。 | 资源定位、导入、tag 和失败处理是有实际用途的完整小流程；未发现需要删除的空函数。 | `scripts/tests/test_phase3_nfs.sh`；当前 `ComponentPlanFactory` 未发现正式调用。 |
| `scripts/steps/phase3_ecosystem/32-install-nfs.sh` | 安装 NFS provisioner；目标为首个控制平面。 | source phase3；需 NFS 服务器、共享目录、storage class、chart 资源、KUBECONFIG、helm/kubectl。 | **依赖编排上下文**；需要 phase3 库、组件资源和集群。 | Helm upgrade、restart、等待和检查是完整逻辑；无空转发函数。 | `scripts/tests/test_phase3_nfs.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/32-mount-nfs-workers.sh` | 在 worker 挂载 NFS；目标为 worker 节点。 | source phase3 和 managed config；需服务器、共享目录、worker 挂载路径、fstab 受管块、root 和 mount 工具。 | **依赖编排上下文**；当前目录库、环境变量和 NFS 可达性都是硬条件。 | fstab managed block、挂载幂等和状态检查属于完整逻辑，应保留。 | `scripts/tests/test_phase3_nfs.sh`、`test_managed_config_ownership.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/33-install-elasticsearch.sh` | 旧 Elasticsearch 安装入口；文件头指向 `k8sc1`，当前计划调用未确认。 | source logger/config；依赖 `INSTALL_MEDIA`、资源 yaml、kubectl 和目标集群；代码包含较多手工 apply 路径。 | **当前计划未发现，待确认**；适合作为历史/手工入口，不能按当前自动化独立契约宣称。 | 直接命令较多，若继续支持应先明确资源、节点和非交互参数；不建议仅删除函数或改成空包装。 | 未发现针对该文件的当前专项测试。 |
| `scripts/steps/phase3_ecosystem/34-install-skywalking.sh` | 旧 SkyWalking 安装入口；文件头指向 `k8sc1`，当前计划调用未确认。 | source logger/config；依赖 `INSTALL_MEDIA`、kubectl、secret 和资源；含 `vi` 等交互式编辑路径。 | **当前计划未发现，待确认**；存在人工交互，当前不具备稳定独立自动化契约。 | 应先拆分交互配置和安装逻辑再评估；现有命令涉及业务部署，不按简单包装删除。 | 未发现当前专项测试。 |
| `scripts/steps/phase3_ecosystem/35-install-loki.sh` | 安装 Loki；目标为首个控制平面。 | source phase3；需 chart `loki-5.45.0.tgz`、可选 values、固定 registry 镜像、MinIO service/secret、worker 数量、KUBECONFIG、helm/kubectl。 | **依赖编排上下文**；需要组件资源目录、集群和 phase3 初始化。 | 镜像检查、values 渲染、Helm、rollout 和 worker 预检是完整逻辑；无空函数。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/36-install-traefik.sh` | 安装 Traefik；目标为首个控制平面。 | source phase3；依赖资源目录、NodePort 预检、managed apply、DaemonSet/Service rollout、KUBECONFIG、helm/kubectl。 | **依赖编排上下文**；需要 phase3 库、资源和集群。 | NodePort 检查、受管 apply 和 rollout 为完整逻辑，应保留。 | `scripts/tests/test_phase3_traefik.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/37-install-traefik-mesh.sh` | 旧 Traefik Mesh 安装入口；当前计划调用未确认。 | source logger/config；依赖 `INSTALL_MEDIA`、kubectl、资源和目标集群；执行节点代码头指向 `k8sc1`。 | **当前计划未发现，待确认**；需要补正式入口、参数和资源契约。 | 当前以直接 apply/check 为主，未发现应删除的空函数；若恢复使用需先去除手工前置假设。 | 未发现当前专项测试。 |
| `scripts/steps/phase3_ecosystem/37-prepare-prometheus-workers.sh` | 准备 Prometheus worker 目录；目标为 worker 节点。 | source phase3；依赖 `KF_K8S_HOME`、`prom_data`、root/目录权限；无复杂位置参数。 | **可独立但有前置条件**；需明确 Kubernetes home 和 worker 目标。 | 目录准备是直接命令流程，无空包装函数。 | `scripts/tests/test_verify_contract.sh`；Prometheus 端到端资源测试间接覆盖。 |
| `scripts/steps/phase3_ecosystem/38-install-prometheus.sh` | 安装 Prometheus 及告警资源；目标为首个控制平面。 | source phase3；依赖资源清单、`KF_K8S_HOME/prom_data`、worker 标签、CRD、KUBECONFIG、kubectl/helm。 | **依赖编排上下文**；需要资源目录、集群和 worker 准备状态。 | worker 标记、PV 渲染、CRD/资源顺序和 readiness 是完整逻辑；无空函数。 | `scripts/tests/test_phase3_prometheus.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/39-update-coredns.sh` | 旧 CoreDNS 更新入口；当前计划调用未确认。 | source logger/config；依赖 `INSTALL_MEDIA`、kubectl 和已有集群，包含 `kubectl edit` 交互路径。 | **当前计划未发现，待确认**；交互式编辑不满足稳定独立执行契约。 | 应先确定资源化 patch 和参数；当前命令有部署语义，不能简单删减。 | 未发现当前专项测试；CoreDNS affinity 测试覆盖另一正式脚本。 |
| `scripts/steps/phase3_ecosystem/40-install-metrics-server.sh` | 安装 metrics-server 的旧/兼容入口；当前计划引用未确认。 | source phase3；依赖组件资源目录、KUBECONFIG、kubectl/helm 和 rollout/top。 | **当前计划未发现，待确认**；可复用 phase3 依赖但正式节点和资源需确认。 | apply、rollout 和指标检查是完整主流程；无空函数。 | 未发现本文件专项测试。 |
| `scripts/steps/phase3_ecosystem/41-setup-kubectl-permission.sh` | 为应用用户配置 kubeconfig 权限；旧入口，当前计划调用未确认。 | 文件头指向 `k8sc1`；依赖 logger/config/SSH、`/home/appusr`、root、chown 和交互式 `su`。 | **当前计划未发现，待确认**；存在用户、主机和交互前置条件。 | 权限复制和归属修改有实际逻辑；交互部分若要自动化应另行定义，不是简单包装。 | 未发现当前专项测试。 |
| `scripts/steps/phase3_ecosystem/42-setup-f5-ha.sh` | 配置 F5 HA 相关节点；文件头为全部控制面，当前计划调用未确认。 | 依赖 logger/config、控制面节点、`/etc/hosts` 和手工 `vi`；参数契约未见统一定义。 | **当前计划未发现，待确认**；交互式配置、节点范围和回滚边界均待确认。 | 现有主流程很短但会修改主机配置；先确认产品入口后再决定是否拆分，不应主观删除。 | 未发现当前专项测试。 |
| `scripts/steps/phase3_ecosystem/43-install-redis-sentinel.sh` | 安装 Redis Sentinel；目标为首个控制平面。 | source phase3；必须提供 `KF_REDIS_PASSWORD_FILE`，可选 `KF_REDIS_STORAGE_CLASS`；依赖 chart/values、KUBECONFIG、helm/kubectl 和安全 secret。 | **依赖编排上下文**；需资源、集群和外部密码文件，密码不能改成明文参数。 | secret、临时渲染 values、Helm 和 readiness 是完整逻辑；无空包装函数。 | `scripts/tests/test_redis_sentinel.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/44-setup-etcd-backup.sh` | 安装 etcd 备份脚本、service/timer 并执行备份；目标为首个控制平面。 | 严格模式，source managed config；支持 `KF_SYSTEM_ROOT` 测试根和 `KF_ETCD_BACKUP_TIMESTAMP`；依赖 etcd pod/data、systemd、sha/checksum、root。 | **可独立但有前置条件**；可用 `KF_SYSTEM_ROOT` 做隔离检查，但真实安装需已运行集群和 systemd。 | `cleanup`、受管文件安装、备份、校验、revision 和 timer 为完整逻辑，应保留。 | `scripts/tests/test_etcd_backup.sh`、`test_verify_contract.sh`、`test_managed_config_ownership.sh`。 |
| `scripts/steps/phase3_ecosystem/45-setup-traefik-cleanup.sh` | 旧 Traefik 清理任务入口；文件头为控制面，当前计划调用未确认。 | source logger/config；依赖 SSH、远端 cron 和交互式 `crontab -e`。 | **当前计划未发现，待确认**；不具备明确的非交互独立入口。 | 需先明确 cleanup 责任和幂等策略；不能只按“命令少”删除。 | 未发现当前专项测试。 |
| `scripts/steps/phase3_ecosystem/46-prepare-storage-workers.sh` | 准备 OpenEBS、MinIO、Loki 等存储目录；目标为 worker 节点。 | source phase3；依赖安全的 `KF_K8S_HOME`、root 和目录权限，创建 `openebs-root`、`minio-root`、`loki-root`。 | **可独立但有前置条件**；需明确 worker 和 Kubernetes home。 | 目录创建和权限检查直接清楚，无空函数。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/46-setup-log-cleanup.sh` | 旧日志清理入口；文件头为 worker，当前计划调用未确认。 | source logger/config；依赖 SSH、worker 目标、远端 cron 和交互式 `crontab -e`。 | **当前计划未发现，待确认**；参数和非交互契约不足。 | 现有远端命令有运维语义；应先明确计划入口和配置方式再评估简化。 | 未发现当前专项测试。 |
| `scripts/steps/phase3_ecosystem/47-install-openebs.sh` | 安装 OpenEBS 和 storage class；目标为首个控制平面。 | source phase3；依赖 chart/values 资源、安全的 `KF_K8S_HOME`、KUBECONFIG、helm/kubectl、storage class。 | **依赖编排上下文**；需 phase3 库、组件资源、集群和 worker 目录准备。 | values 渲染、Helm、storage class 和检查属于完整逻辑；无空函数。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/48-install-alloy.sh` | 安装 Alloy 日志采集；目标为首个控制平面。 | source phase3；需 `alloy.config`、`alloy-1.4.0.tgz`、可选 values、ConfigMap、KUBECONFIG、helm/kubectl。 | **依赖编排上下文**；需要组件资源目录、集群和日志配置。 | ConfigMap、Helm、rollout 和 pod 检查是完整逻辑；无空函数。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |
| `scripts/steps/phase3_ecosystem/49-install-minio.sh` | 安装 MinIO operator/tenant；目标为首个控制平面。 | source phase3；依赖 operator、kustomization、tenant、环境文件、PVC/CPU/内存/超时参数、KUBECONFIG、kubectl/kustomize。 | **依赖编排上下文**；需要资源目录、四节点标签和 worker 存储准备。 | CRD/operator 顺序、镜像检查、PVC/pod/service 等待和数量校验是完整逻辑；无空函数。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |

### 3.3 reset 脚本

| 文件 | 用途与执行节点 | 运行参数、依赖和资源 | 独立执行现状 | 函数或简单包装审核结论 | 现有对应测试 |
|---|---|---|---|---|---|
| `scripts/steps/reset/reset-kubemate-components.sh` | 清理 Kubemate 及组件资源；目标节点由 reset 计划按控制平面/组件范围决定。 | 依赖 KUBECONFIG、phase3/Helm、组件目录、systemd/容器运行时和受管配置边界；具体参数随 reset 计划传入。 | **依赖编排上下文**；需要现有集群、组件资源和明确 reset 范围。当前复核结果与新增验证见第 5 节。 | 资源清理、顺序、所有权和失败处理属于完整逻辑；已复核清理顺序和边界，保留必要完整逻辑。 | `scripts/tests/test_reset_component_cleanup.sh`；`test_verify_contract.sh` 间接覆盖。 |
| `scripts/steps/reset/reset-kubernetes-node.sh` | 重置 Kubernetes 节点环境；目标为 reset 计划选定的 Kubernetes 节点。 | 依赖节点角色、Kubernetes/containerd 路径、systemd、managed config、root 和清理范围参数。 | **依赖编排上下文**；需目标节点状态、角色和明确清理边界。当前复核结果与新增验证见第 5 节。 | 节点清理、归属恢复、服务停启和安全边界是完整逻辑；不得因命令重复而删除。 | `scripts/tests/test_reset_component_cleanup.sh`、`test_environment_sysctl.sh`、`test_buildkit_registry_config.sh`。 |

## 4. `scripts/verify`（首次基线 40 个）

### 4.1 phase2 基础安装验证

| 文件 | 验证对象与执行节点 | 参数、依赖和检查 | 独立执行现状 | 函数或简单包装审核结论 | 现有对应测试 |
|---|---|---|---|---|---|
| `scripts/verify/phase2_k8s_base/verify-10-setup-yum-source.sh` | 验证 YUM 源；对应首个控制平面。 | 依赖 `KF_YUM_*`、标记文件、repo、httpd、yum、curl、systemctl；通用 `missing`、`error`、`run` 检查并返回分层状态。 | **可独立但有前置条件**；需目标节点实际安装状态和环境变量。 | 校验函数承担统一错误和超时契约，属于有价值验证封装。 | `scripts/tests/test_yum_repo_permissions.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-11b-setup-hostname.sh` | 验证 hostname 和 hosts；对应目标节点，当前计划为内置步骤。 | 依赖 `KF_NODE_HOSTNAME`、`KF_NODE_IP`、`/etc/hosts` 受管块和 hostname 命令；`missing`。 | **可独立但有前置条件**；需明确节点变量和目标状态。 | 简单检查集中在缺失项函数中，未发现无价值转发。 | `scripts/tests/test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-12-setup-k8s-repo.sh` | 验证非首控节点的 Kubernetes 源。 | 依赖 `KF_YUM_HTTP_REPO_CONFIG`、`PRIMARY_CONTROL_HOSTNAME`、curl、yum、systemctl；`missing`、`error`、`run`。 | **可独立但有前置条件**；需 HTTP 源和节点环境。 | 通用检查函数统一退出码，属于完整验证契约。 | `scripts/tests/test_yum_repo_permissions.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-13-install-k8s-deps.sh` | 验证 kubeadm、kubectl、kubelet、crictl 和 kubelet 服务；对应全部 Kubernetes 节点。 | 依赖命令路径、systemctl 和包状态；使用 `missing` 等通用检查。 | **可独立但有前置条件**；只读检查仍需目标节点和工具。 | 多命令检查有实际验证价值，保留。 | `scripts/tests/test_verify_contract.sh`；无单独依赖安装验证。 |
| `scripts/verify/phase2_k8s_base/verify-14-replace-kubeadm.sh` | 验证定制 kubeadm 和备份；对应首个控制平面。 | 检查 `/usr/bin/kubeadm`、`/tmp/k8s/kubeadm_bak`、版本和超时。 | **可独立但有前置条件**；需目标节点和备份文件。 | 直接验证逻辑清楚，无空包装。 | `scripts/tests/test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-15-environment-config.sh` | 验证环境、受管 DNS/swap/sysctl/limits 和服务；对应全部节点。 | 依赖 `swapon`、`sysctl`、`grep`、受管文件和 markers；`missing`。 | **可独立但有前置条件**；需节点权限和环境变量，目标系统状态不可在普通本机推断。 | 受管标记和多项检查属于完整验证逻辑，应保留。 | `scripts/tests/test_environment_sysctl.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-16-install-containerd.sh` | 验证 containerd、BuildKit、runc、nerdctl 和 registry 配置；对应全部节点。 | 依赖 `KF_CONTAINERD_ROOT`、`KF_REGISTRY_IP`、可选端口、systemctl、runc/nerdctl/buildctl、`/etc/containerd/config.toml`、BuildKit 配置、hosts 和受管 manifest。 | **可独立但有前置条件**；无需 source logger，但必须显式给目标根路径、注册表变量并具备实际服务状态；不是无状态本地测试。 | `missing`、`error`、`run` 及 manifest 检查形成完整验证契约，应保留。 | `scripts/tests/test_containerd_root_config.sh`、`test_buildkit_registry_config.sh`、`test_managed_config_ownership.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-17-install-registry.sh` | 验证 registry 容器和健康接口；对应 registry 节点。 | 依赖 registry 地址/端口、nerdctl/docker、容器状态、curl 和超时；使用 `missing`、`error`、`run`。 | **可独立但有前置条件**；需运行时、容器和网络状态。 | 健康检查和错误分类有实际价值，保留。 | `scripts/tests/test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-18-init-k8s-cluster.sh` | 验证首控初始化和 kubelet 配置；对应首个控制平面。 | 依赖 `KF_KUBECONFIG`、`KF_NODE_HOSTNAME`、manifest、kube 和受管 kubelet 配置；`missing`、`error`、`kube`。 | **可独立但有前置条件**；必须已有集群和 KUBECONFIG。 | kube 超时包装和资源检查属于完整验证逻辑。 | `scripts/tests/test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-19-modify-cert-expiry.sh` | 验证证书有效期修改和 API 可用性；对应首个控制平面。 | 依赖 controller-manager manifest、KUBECONFIG、API readyz、kubectl 超时。 | **可独立但有前置条件**；需现有控制平面。 | 直接检查足够清晰，无空函数。 | `scripts/tests/test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-20-add-control-nodes.sh` | 验证其他控制面加入；对应其他控制面。 | 依赖节点主机变量、KUBECONFIG、manifest、kubelet 和 kubectl；`missing`、`error`、`kube`。 | **可独立但有前置条件**；需已加入节点和 kubeconfig。 | 统一检查和超时有价值，应保留。 | `scripts/tests/test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-21-add-worker-nodes.sh` | 验证 worker 加入和 kubelet；对应 worker 节点。 | 依赖 kubelet 文件、systemctl、kubeconfig/节点状态和命令；直接检查。 | **可独立但有前置条件**；需目标 worker 实际状态。 | 检查逻辑直接，无无价值包装。 | `scripts/tests/test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-22-install-cni-flannel.sh` | 验证 Flannel namespace、DaemonSet 和就绪状态；对应首控。 | 依赖 KUBECONFIG、kubectl、readyz、rollout 和 pod 状态；通用 kube 检查。 | **可独立但有前置条件**；需集群可达。 | rollout 和 readiness 封装有清楚语义，保留。 | `scripts/tests/test_verify_contract.sh`。 |
| `scripts/verify/phase2_k8s_base/verify-23-configure-coredns-affinity.sh` | 验证 CoreDNS annotation、亲和性和 rollout；对应首控。 | 依赖 KUBECONFIG、kubectl、CoreDNS deployment 和节点调度结果。 | **可独立但有前置条件**；需现有 CoreDNS。 | 检查命令聚合成统一 kube helper 有维护价值。 | `scripts/tests/test_phase2_coredns_affinity.sh`、`test_verify_contract.sh`。 |

### 4.2 phase3 生态与组件验证

| 文件 | 验证对象与执行节点 | 参数、依赖和检查 | 独立执行现状 | 函数或简单包装审核结论 | 现有对应测试 |
|---|---|---|---|---|---|
| `scripts/verify/phase3_ecosystem/verify-29-install-helm.sh` | 验证 Helm、版本和校验 marker；对应首控。 | 依赖 `/usr/local/bin/helm`、marker、sha256 和超时。 | **可独立但有前置条件**；需目标节点安装结果。 | 直接检查，无空包装。 | `scripts/tests/test_phase3_common.sh` 间接覆盖公共契约；无专门 verify 测试。 |
| `scripts/verify/phase3_ecosystem/verify-30-create-namespace.sh` | 验证 `kubemate-system` 命名空间；对应首控。 | 依赖 KUBECONFIG、kubectl readyz、namespace 和超时；`missing`、`error`。 | **可独立但有前置条件**；需集群。 | 通用 kube 检查是完整验证契约，保留。 | `scripts/tests/test_phase3_common.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-31-install-kubemate-ui.sh` | 验证 Kubemate deployment、CRD、发布资源和磁盘；对应首控。 | 依赖 KUBECONFIG、`KF_K8S_HOME`、磁盘根、kubectl、namespace 和 kube helper。 | **可独立但有前置条件**；需集群和资源状态。 | CRD、deployment、磁盘及超时检查有完整语义，应保留。 | `scripts/tests/test_phase3_kubemate.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-32-configure-nfs-exports.sh` | 验证 NFS 导出和受管块；对应 NFS 服务器。 | 依赖 NFS 服务器、共享路径、模式变量、受管 block、showmount/systemctl。 | **可独立但有前置条件**；需 NFS 服务或隔离测试根/受控目标。 | managed block 和服务检查是完整验证逻辑。 | `scripts/tests/test_phase3_nfs.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-32-install-nfs.sh` | 验证 NFS provisioner、Helm 和资源；对应首控。 | 依赖 KUBECONFIG、helm/kubectl、NFS 变量、rollout 和超时；`missing`、`error`、`run`。 | **可独立但有前置条件**；需已安装集群。 | Helm、pod/rollout 检查有价值，保留。 | `scripts/tests/test_phase3_nfs.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-32-mount-nfs-workers.sh` | 验证 worker NFS 挂载和 fstab；对应 worker。 | 依赖 NFS、fstab managed block、挂载路径、节点变量和 mount。 | **可独立但有前置条件**；需 worker、NFS 和受管配置。 | 受管块和挂载幂等检查属于完整逻辑。 | `scripts/tests/test_phase3_nfs.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-33-install-elasticsearch.sh` | 验证旧 Elasticsearch 入口；执行节点和正式计划引用待确认。 | source/依赖 logger、config、SSH 或远端检查函数；检查服务和资源。 | **当前计划未发现，待确认**；直接运行需旧入口的远端上下文。 | `check_pass`、`check_fail` 等函数用于结果聚合和日志，不是无价值转发。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-34-install-skywalking.sh` | 验证旧 SkyWalking 入口；执行节点和正式计划引用待确认。 | 依赖 logger/config、SSH、资源及远端 kubectl；检查函数聚合结果。 | **当前计划未发现，待确认**；依赖旧手工/远端环境。 | 检查聚合函数有实际价值；当前不能据此推断支持现行 Web 计划。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-35-install-loki.sh` | 验证 Loki、MinIO 关联服务和 pod；对应首控。 | 依赖 KUBECONFIG、helm/kubectl、rollout、pod 和超时。 | **可独立但有前置条件**；需现有组件和集群。 | 通用 `run`/kube 检查和 pod 条件完整，保留。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-36-install-traefik.sh` | 验证 Traefik DaemonSet、Service 和 rollout；对应首控。 | 依赖 KUBECONFIG、kubectl、状态检查和 service/nodeport 条件。 | **可独立但有前置条件**；需现有集群。 | `check_status`、rollout 和服务检查是完整验证逻辑。 | `scripts/tests/test_phase3_traefik.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-37-install-traefik-mesh.sh` | 验证旧 Traefik Mesh；节点和当前计划引用待确认。 | 依赖 logger/config、SSH、远端 kubectl 和旧资源；包含检查聚合函数。 | **当前计划未发现，待确认**。 | 远端验证和结果聚合不是简单包装；需要未来入口确认。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-37-prepare-prometheus-workers.sh` | 验证 worker Prometheus 目录；对应 worker。 | 依赖 `KF_K8S_HOME`、目录、df 和 timeout。 | **可独立但有前置条件**；需目标 worker 和路径。 | 目录、容量及超时检查直接清楚。 | `scripts/tests/test_verify_contract.sh`；Prometheus 测试间接覆盖。 |
| `scripts/verify/phase3_ecosystem/verify-38-install-prometheus.sh` | 验证 Prometheus、CRD、资源和副本；对应首控。 | 依赖 KUBECONFIG、kubectl、rollout、deployment/replica 条件和超时。 | **可独立但有前置条件**；需现有集群。 | kube/rollout 辅助检查有明确复用价值。 | `scripts/tests/test_phase3_prometheus.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-39-update-coredns.sh` | 验证旧 CoreDNS 更新入口；节点和正式计划引用待确认。 | 依赖 logger/config、SSH、远端 kubectl 和旧资源。 | **当前计划未发现，待确认**。 | 远端检查函数有实际语义；当前不能归入现行自动化验收。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-40-install-metrics-server.sh` | 验证旧 metrics-server 入口；节点和正式计划引用待确认。 | 依赖 phase3/KUBECONFIG、kubectl wait/top、资源和 rollout。 | **当前计划未发现，待确认**；需后续确认是否被新计划替代。 | wait/top 检查有价值，不应按简单转发删除。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-41-setup-kubectl-permission.sh` | 验证应用用户 kubeconfig 权限；旧入口，节点待确认。 | 依赖 logger/config/SSH、用户目录、远端文件和检查函数。 | **当前计划未发现，待确认**；依赖远端用户和 SSH。 | 检查函数聚合结果，属于完整旧入口契约。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-42-setup-f5-ha.sh` | 验证 F5 HA/hosts；旧入口，节点范围待确认。 | 依赖 logger/config、SSH、配置路径和检查函数。 | **当前计划未发现，待确认**。 | 远端配置检查有实际用途；需正式入口后再评估。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-43-install-redis-sentinel.sh` | 验证 Redis Sentinel、secret、pod 和服务；对应首控。 | 依赖 KUBECONFIG、密码文件、可选 storage class、helm/kubectl、redis-cli、超时。 | **可独立但有前置条件**；密码文件和集群状态必须显式提供。 | 安全输入、资源和 redis 检查属于完整验证逻辑。 | `scripts/tests/test_redis_sentinel.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-44-setup-etcd-backup.sh` | 验证 etcd 备份脚本、service/timer、文件和校验；对应首控。 | 依赖 `KF_SYSTEM_ROOT`、历史 marker、systemd、age/checksum、备份文件和 etcd 状态。 | **可独立但有前置条件**；支持隔离系统根进行部分验证，真实 service 验证仍需节点。 | 文件、计时器、校验和 revision 检查是完整逻辑，保留历史标记契约。 | `scripts/tests/test_etcd_backup.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-45-setup-traefik-cleanup.sh` | 验证旧 Traefik cleanup；节点和正式计划待确认。 | 依赖 logger/config/SSH、远端 cron/脚本和结果检查函数。 | **当前计划未发现，待确认**；需要旧远端环境。 | 远端检查和结果聚合有价值。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-46-prepare-storage-workers.sh` | 验证 worker 存储目录；对应 worker。 | 依赖 `KF_K8S_HOME`、目录、df 和超时。 | **可独立但有前置条件**；需 worker 路径和容量。 | 直接检查清楚，无空包装。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-46-setup-log-cleanup.sh` | 验证旧日志 cleanup；节点和正式计划待确认。 | 依赖 logger/config/SSH、远端 cron/脚本和检查聚合函数。 | **当前计划未发现，待确认**。 | 结果聚合函数有实际语义，不能按简单转发删掉。 | 未发现当前专项测试。 |
| `scripts/verify/phase3_ecosystem/verify-47-install-openebs.sh` | 验证 OpenEBS、storage class 和 pod；对应首控。 | 依赖 KUBECONFIG、helm/kubectl、pod/rollout 和超时。 | **可独立但有前置条件**；需现有集群。 | 组件状态检查完整，保留。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-48-install-alloy.sh` | 验证 Alloy ConfigMap、Helm、rollout 和 pod；对应首控。 | 依赖 KUBECONFIG、helm/kubectl、资源和超时。 | **可独立但有前置条件**；需组件状态。 | 资源和就绪检查为完整验证逻辑。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |
| `scripts/verify/phase3_ecosystem/verify-49-install-minio.sh` | 验证 MinIO operator、tenant、PVC、pod、service 和资源数量；对应首控。 | 依赖 KUBECONFIG、kubectl、超时、CPU/字节/资源数量解析辅助和 4 节点状态。 | **可独立但有前置条件**；需实际集群、worker 标签和 PVC。 | 数量、容量、pod 和就绪检查是复杂完整逻辑，必须保留。 | `scripts/tests/test_phase3_storage_observability.sh`、`test_verify_contract.sh`。 |

### 4.3 reset 验证

| 文件 | 验证对象与执行节点 | 参数、依赖和检查 | 独立执行现状 | 函数或简单包装审核结论 | 现有对应测试 |
|---|---|---|---|---|---|
| `scripts/verify/reset/verify-reset-kubernetes-node.sh` | 验证 Kubernetes 节点 reset 后的角色、服务、containerd 和受管配置状态；节点由 reset 计划选择。 | 依赖 reset 角色/环境变量、systemd、Kubernetes/containerd 路径、managed config 标记和目标节点状态。 | **依赖编排上下文**；需要实际 reset 后节点或隔离根，不能脱离节点状态判定。当前清理默认 namespace 的全部 nerdctl 容器，并传播失败；外部仓库和 BuildKit 配置按受管归属清理。 | 所有权、安全边界和服务检查是完整验证逻辑，应保留。 | `scripts/tests/test_reset_component_cleanup.sh`、`test_environment_sysctl.sh`、`test_buildkit_registry_config.sh`、`test_verify_contract.sh`。 |

## 5. 收尾复核与独立执行

### 5.1 本期新增脚本

| 文件 | 作用与依赖 | 审核与验证 |
| --- | --- | --- |
| `scripts/run-step.sh` | root 执行，可信 runtime.env、目标步骤和原位置参数；私有目录复制脚本和库，统一日志及退出码 | 复用原安装实现；test_standalone_step.sh 覆盖路径拒绝、参数、日志、失败和清理 |
| `scripts/steps/components/require-component-cluster-ready.sh` | 组件操作前检查 API 与全部节点 Ready | 直接命令；组件准入及生命周期测试覆盖 |
| `scripts/steps/components/uninstall-component.sh` | 按 UID、标签、Helm 和 owner 链核对归属，停止 Operator 后清理运行资源；默认保留数据 | 资源图与清除审计为完整逻辑，保留函数；不执行 helm uninstall，不删 Namespace/CRD/OpenEBS |
| `scripts/verify/components/verify-uninstall-component.sh` | 验证所选组件运行资源退出，识别 Helm/Operator 子资源 | 与清理归属一致；保留必要解析与错误处理 |
| `scripts/steps/restore/restore-etcd.sh` | 备份发现、完整性与原环境预检、同版本离线恢复、分阶段控制面启动及失败处理 | 路径、证书、版本、原子切换和中断处理为完整逻辑；隔离模拟和真实只读预检覆盖 |
| `scripts/verify/restore/verify-restore-etcd.sh` | 复用恢复脚本 verify 动作，验证 etcd、API 和原节点 Ready | 对完整验证流程提供入口，避免第二套恢复验证逻辑 |

### 5.2 已关闭的执行缺口

- 安装与验证步骤统一通过 scripts/run-step.sh 调用，明确参数、日志和 root 要求，详见 [步骤脚本独立执行说明](./步骤脚本独立执行说明.md)。
- 发布包携带完整 Shell 库、步骤、验证脚本及独立入口；containerd 仍需对应架构的介质，phase3 仍需组件资源和 Kubernetes 上下文。
- reset 已复核顺序：kubeadm reset/停止 kubelet 后清理默认 namespace 全部 nerdctl 容器，再停止 containerd 和清理受管数据；缺工具、查询或删除失败不记为成功。未扩大 namespace 或 Docker 清理范围。
- 外部仓库 hosts.toml、BuildKit 配置和历史标记保留归属校验，冲突拒绝覆盖；preverify 同样上传依赖库。
- MinIO 重装保留已有受管 Tenant Secret，不用介质旧凭据覆盖；查询失败或归属冲突在首次 apply 前拒绝。
- 停机演练发现内置 Helm 为 v4.0.0：生命周期列表和 Redis 失败回滚参数已兼容 Helm 3/4。完整 Bash 26 组及真实 Kubemate/Redis 生命周期通过，详见 [现场停机演练与验收记录](./现场停机演练与验收记录.md)。

### 5.3 简化与剩余边界

- 普通 apply、服务操作和安装命令直接编写；日志、SSH、配置归属、资源审计、就绪等待和恢复事务保留必要函数。
- 旧 Elasticsearch、SkyWalking、Traefik Mesh、F5、cleanup 等未纳入当前计划的入口仍需确认产品用途；部分含交互命令，不能因增加独立入口就宣称支持无交互自动安装。
- 全目录审核已完成；“减少不必要封装”不以删函数数量衡量，历史入口重整不混入本次功能修改。
- 自动化与真实节点演练分别记录。已执行真实 etcd 数据切换及新建 Redis 测试卷清除；未执行全集群重置。后续已解除原策略阻塞并完成管理端升级、关键 API 与浏览器联合验收，见 [管理端升级与接口验收记录](./管理端升级与接口验收记录.md)；剩余真实环境场景见 [未完成项检查](./未完成项检查.md)。
