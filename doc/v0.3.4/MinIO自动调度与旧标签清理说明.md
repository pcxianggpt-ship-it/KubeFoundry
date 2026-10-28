# MinIO 自动调度与旧标签清理说明

日期：2026-10-28。

## 1. 调度行为

MinIO Tenant 保留 1 个 Pool、4 个 Server、每个 Server 1 个 PVC。取消 `spec.pools[].nodeSelector`，安装脚本不再选择前 4 个 Worker，也不再写入 `kubefactory.io/minio=true` 或 `kubefoundry.io/minio=true`。

控制平面继续保留现有 `NoSchedule` 污点，MinIO 不添加对应容忍，也不新增节点亲和性。调度器根据资源请求、污点、存储和 Pod 反亲和性自动选择 Worker，不保证均匀随机。

保留基于 `kubernetes.io/hostname` 的强制 Pod 反亲和性，4 个 MinIO Pod 必须分布在 4 个不同节点。安装前检查至少有 4 个 Ready 且未禁止调度的 Worker；资源不足、其他阻断污点或存储不可用仍可能导致 Pending，需要查看 Pod 事件。

所有候选 Worker 均应完成存储目录准备，并具有可用磁盘空间。新增 Worker 不会触发既有 Pod 自动重新分布。

## 2. 修改与验证范围

| 文件 | 调整 |
| --- | --- |
| `templates/minio/tenant.yaml`、离线介质中的 `minio/tenant.yaml` | 移除专用 `nodeSelector`，保留四 Server、强制 Pod 反亲和性和本地 PVC |
| `49-install-minio.sh` | 移除新旧专用标签写入和旧选择器检测；查询失败明确报错，检查 Ready 且未禁止调度的 Worker 数量 |
| `verify-49-install-minio.sh` | 检查 Tenant 和 Pod 未设置非空节点选择器，以及 4 个 Pod 实际分布在不同节点；旧配置返回待安装状态 |
| `test_phase3_storage_observability.sh` | 覆盖 4 个及 5 个 Worker 成功安装、Worker 不足/NotReady/禁止调度/查询失败，以及旧选择器和 Pod 分布检查 |
| 重置脚本 | 保留历史标签清理，兼容旧安装环境 |

执行回归测试：

```bash
bash scripts/tests/test_phase3_storage_observability.sh
```

如已准备支持 `kubectl kustomize` 的可执行文件，可通过 `KF_STORAGE_KUSTOMIZE_BIN` 指向该文件，额外验证实际 Kustomize 渲染。

## 3. 已部署集群迁移

先同步服务器实际使用的安装脚本和 MinIO 离线资源，重新执行组件安装，保留现有 Tenant 名称、Secret、PVC 和 PV。不要通过删除 PVC 重新安装来清除调度条件。

查看 Tenant 和实际 Pod 的选择器：

```bash
kubectl -n kubemate-system get tenant kubemate-minio \
  -o jsonpath='{range .spec.pools[*]}{.name}{" => "}{.nodeSelector}{"\n"}{end}'
kubectl -n kubemate-system get pods -l v1.min.io/tenant=kubemate-minio \
  -o jsonpath='{range .items[*]}{.metadata.name}{" => "}{.spec.nodeSelector}{"\n"}{end}'
```

本项目为单 Pool。如果旧 Tenant 的 `spec.pools[0].nodeSelector` 仍然存在，可以显式删除该字段；字段不存在时跳过此命令：

```bash
kubectl -n kubemate-system patch tenant kubemate-minio --type=json \
  -p='[{"op":"remove","path":"/spec/pools/0/nodeSelector"}]'
```

等待 Operator 协调工作负载，确认 Tenant 和实际 Pod 的选择器为空，且 4 个 Pod Ready、分布在不同 Worker 后，再清理历史标签：

```bash
kubectl -n kubemate-system get pods -l v1.min.io/tenant=kubemate-minio -o wide
kubectl -n kubemate-system get pvc -l v1.min.io/tenant=kubemate-minio
kubectl get nodes -L kubefactory.io/minio,kubefoundry.io/minio
```

清理前应确认这些标签未被其他工作负载、Tenant 或已有 PV 的节点亲和性引用；仅清理本项目历史标签：

```bash
kubectl label nodes -l 'kubefactory.io/minio=true' kubefactory.io/minio-
kubectl label nodes -l 'kubefoundry.io/minio=true' kubefoundry.io/minio-
```

`openebs-hostpath` 是节点本地存储。首次调度并创建 PV 后，原 PVC 对应的 Pod 重建仍受 PV 节点亲和性约束，取消专用标签不会迁移数据。保留 PV 的节点亲和性；节点故障后的数据恢复或迁移需要另行处理。
