# Helm 介质迁移与发布包精简

## 安装与介质位置

Helm 安装来源改为独立维护的离线介质，不再读取根目录 `tools` 中的 Helm 二进制：

| 控制节点架构 | 管理端部署目录下的介质路径 |
| --- | --- |
| amd64 / x86_64 | `kube-media/02.container_runtime/helm-v4.0.0-linux-amd64.tar.gz` |
| arm64 / aarch64 | `kube-media/02.container_runtime/helm-v4.0.0-linux-arm64.tar.gz` |

归档应保留官方目录结构，二进制位于 `linux-amd64/helm` 或 `linux-arm64/helm`。管理端按主控制节点架构选择归档，检查文件并冻结归档 SHA-256，随后分发到任务资源目录。介质缺失会阻止任务受理，不会回退使用根目录旧 Helm。

安装步骤先核对归档摘要，只读取其中唯一的普通 Helm 二进制；版本必须为 v4.0.0，可带构建元数据。安装到 `/usr/local/bin/helm`，所有权标记继续保存二进制摘要。未受管文件、符号链接及冲突的新旧标记仍拒绝覆盖；旧版受管 Helm 会返回“需要更新”，不会因旧标记有效而跳过 v4.0.0 安装。

安装和验证脚本分别迁至：

- `scripts/steps/phase2_k8s_base/29-install-helm.sh`
- `scripts/verify/phase2_k8s_base/verify-29-install-helm.sh`

步骤标识 `29-install-helm` 保持不变；基础安装计划仍在 containerd 之后执行，组件加装、重装和卸载的前置工具检查使用新脚本路径。本地公共工具检查不再提前从 `tools` 安装 Helm。

历史任务若只保存了旧 `tools/helm-*` 的二进制校验项，不能用该摘要代替新归档摘要。此类任务的介质快照校验会拒绝直接套用新路径，需要重新预检查并创建安装任务。

## 发布包与恢复工具

`package.sh` 不再校验或打包根目录 `tools`、`templates`，仍不打包 `kube-media`。`deploy.sh` 同步取消对这两个目录的包内必需检查和复制替换；部署时保留已有的独立介质、工具、模板、数据与日志目录。

ETCD 恢复及快照导入需要的工具也独立准备在 `kube-media/02.container_runtime`：

- `yq_linux_amd64` / `yq_linux_arm64`
- `etcdutl-3.5.15-amd64` / `etcdutl-3.5.15-arm64`，兼容 `etcdutl-amd64` / `etcdutl-arm64` 名称

读取顺序优先使用上述介质；旧部署目录中已有的 `tools` 仅作为恢复工具兼容来源。Helm 不使用该兼容回退。缺少 yq 时明确提示目标架构介质路径；etcdutl 沿用既有节点工具的回退规则。分发第三方工具时应随介质保留对应许可证。

## 验证边界

2026-10-26，本地使用测试归档验证 Helm 安装和新旧所有权兼容，覆盖双架构、版本更新、摘要不匹配、错误版本、符号链接及重复成员拒绝；使用测试运行时验证 x86_64 / aarch64 发布包结构、新目录部署及既有目录保留。

Helm 安装兼容、双架构打包部署、构建隔离、验证脚本契约、phase3 公共逻辑和 Helm release 标签迁移六组 Bash 回归通过。后端在 WSL 原生临时目录完成完整回归：共 467 项，463 项通过、4 项跳过，无失败或错误。Windows 旧编译缓存、权限及 Bash 环境导致的失败未作为最终验证结果。

随后修复 WSL 构建副本混入运行目录的问题，已通过完整构建生成真实 x86_64 管理端验证包，日志与摘要见 [WSL 打包失败修复与验证](WSL打包失败修复与验证.md)。

本地尚未准备真实 Helm v4.0.0 压缩包，未执行目标节点上的真实 Helm 安装或部署 amar。归档与工具路径改动尚未进行 Sol 专项复核。
