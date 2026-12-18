# v0.3.3 YUM 离线仓库白名单机制

## 适用范围

麒麟 V10 SP3 节点可能同时启用原厂网络源和指向 `file:///mnt/cdrom/` 的光盘源。部署命令先用 `--disablerepo='*'` 禁用全部仓库，再按节点选择一个受管仓库。原厂和用户的其他 `.repo` 文件保持原样，普通的 `yum search` 仍遵循系统默认配置。

| 节点 | 步骤 | 仓库 ID | 配置文件 |
|---|---|---|---|
| 首个控制节点 | 10、13 | `k8s-yum` | `/etc/yum.repos.d/k8s.repo` |
| 其他控制节点和工作节点 | 12、13 | `k8s-repo` | `/etc/yum.repos.d/k8s-http.repo` |
| 独立 Registry 节点 | 15 | 卸载冲突包时禁用全部仓库 | 无需 Kubernetes 仓库 |

- 步骤 10、12 仅在本次建缓存时将目标仓库的 `metadata_expire` 设为 `0`。受管配置显式写入 `skip_if_unavailable=0`，仓库不可用时报告错误。
- 步骤 13 比较 `KF_NODE_IP` 和 `KF_PRIMARY_CONTROL_IP`，再核对配置的受管标记和仓库 ID。缺少节点信息、配置不匹配或安装失败时返回非零状态。缺包时保留 YUM 报错，不回退到其他仓库。
- 步骤 15 在所有节点禁用仓库后移除冲突的 podman、containerd。重置仅移除受管仓库文件，保留其他仓库和缓存。

## 介质和升级

管理端按首个控制节点的架构选择 `${install_media}/01.rpm_package/k8srepo_kylinos_sp3_${arch}.tar.gz`。安装器将其上传为 `/tmp/k8s/k8s-repo-source.tar.gz`，作为步骤 10 的第一个参数。压缩包直接解到 `/var/www/html/`，两个架构均使用以下布局。

```text
repo/
├── Packages/*.rpm
└── repodata/
    ├── repomd.xml
    └── 其他索引文件
```

首控使用 `file:///var/www/html/repo/`，其他节点访问 `http://<首控主机名>/repo/`。一个首控发布一套架构的 RPM，两个压缩包分别用于同架构集群。

**已有环境升级**时，先更新管理端脚本和对应架构的离线包，再按顺序执行步骤 10、12、13。旧版受管文件沿用 `# Managed by KubeFactory v0.3.2` 归属标记。步骤 10、12 的预检发现旧配置缺少 `skip_if_unavailable=0` 时返回 10，触发重新发布和刷新。单独重试步骤 13 不会上传新介质。预检不比较本地和远端压缩包的摘要。

### 麒麟 V10 SP3 2212 介质清单

| 文件 | RPM 数量 | 文件大小（字节） | SHA-256 |
|---|---:|---:|---|
| `k8srepo_kylinos_sp3_amd64.tar.gz` | 163 | 167275452 | `fe2ccd4db3ca88c666cd1b3dd4946ceac7d08ce1e9a60b4d70561837e15e86a9` |
| `k8srepo_kylinos_sp3_arm64.tar.gz` | 164 | 156918833 | `a0830a1a148d0b241373405f653c6f88b1cd45e10808179faecba0cb914a94e6` |

保留原介质的 kubelet、kubeadm、kubectl 1.30.14，cri-tools 1.30.1 和 kubernetes-cni 1.4.0。两种架构的 kubelet RPM 均要求 `conntrack-tools`、`ethtool`、`iproute`、`iptables >= 1.4.21`、`kubernetes-cni >= 1.2.0`、`util-linux`，还需要 `/bin/sh` 和相应架构的 glibc 运行库。旧包均缺少 ethtool、iproute、iptables、util-linux 和 libnetfilter_conntrack。

制作时以原介质和对应架构的麒麟 V10 SP3 General Release 2212 安装镜像为来源。用空 RPM 数据库解析 [安装目标清单](../../kube-media/yum-required-packages.txt) 的强依赖，包括 httpd 和 nfs-utils 的依赖。保留原有 socat 和 ARM64 的 sshpass 供手动使用。移除无关的开发包、重复旧版本和非麒麟的 EL7 包。按源元数据核对 RPM 的 SHA-256 后，用 `createrepo_c` 重新生成索引。

## 验收与排查

在项目根目录执行脚本测试。第二条命令可传入一份或两份实际介质，需要 Linux 上的 DNF、repoclosure 插件、RPM 工具和创建临时安装根目录的权限。测试校验 RPM 摘要、架构和依赖，使用 `tsflags=test` 做事务检查，不向宿主机安装软件。

```bash
bash scripts/tests/test_yum_repo_permissions.sh
bash scripts/tests/test_yum_repo_whitelist.sh \
    /path/to/k8srepo_kylinos_sp3_amd64.tar.gz \
    /path/to/k8srepo_kylinos_sp3_arm64.tar.gz
```

现场排查时，首控设置 `repo_id=k8s-yum`，其他 Kubernetes 节点设置 `repo_id=k8s-repo`。先核对仓库能否刷新，再查软件包版本。

```bash
repo_id=k8s-repo
yum --disablerepo='*' --enablerepo="${repo_id}" --setopt="${repo_id}.metadata_expire=0" makecache
yum --disablerepo='*' --enablerepo="${repo_id}" list --showduplicates \
    kubelet kubernetes-cni conntrack-tools ethtool iproute iptables util-linux
```

若提示未知仓库，检查步骤 10 或 12 是否成功及配置中的仓库 ID。若提示 `repomd.xml` 不可达，检查首控解压目录及 HTTP 服务。若提示 `nothing provides`，核对介质架构和缺失依赖，避免通过启用外网源绕过错误。
