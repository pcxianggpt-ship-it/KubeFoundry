# WSL 打包失败修复与验证

## 问题与原因

2026-10-22，在 OracleLinux_9_5 的 WSL 环境中，以 root 运行 `package.sh`，后端测试出现 151 个错误，首个根因是：

```text
java.io.IOException: 导入暂存父目录属主或写权限不安全
```

源码位于 `/mnt/d/code/KubeFactory`，Windows 挂载盘上的后端目录显示为 `0777`。打包脚本虽然使用 Linux 临时目录编译，但原有 `tar -xf -` 在 root 下会恢复归档权限，包括归档中 `.` 对应的构建目录。临时后端目录因此也变成 `0777`，ETCD 快照暂存目录检查拒绝启动，引发多个 Spring 测试上下文初始化失败。

## 修复内容

- `package.sh` 固定使用 `umask 022`，避免继承调用环境的宽松写权限。
- 后端、前端临时源码解包均使用 `--no-same-owner --no-same-permissions`，目录归当前构建账号所有，并按当前 umask 限制权限。
- 保留 ETCD 快照目录的权限校验；继续运行后端和前端测试。
- 源码目录以及现有 `target`、`node_modules`、`dist` 不做权限修改或清理。
- 扩充 `test_package_frontend_isolation.sh`，模拟源码目录为 `0777`、调用方 umask 为 `000` 的场景，验证临时目录权限、构建测试调用及源目录产物保留。

## 验证结果

| 验证项目 | 结果 |
| --- | --- |
| 新增回归测试运行旧版脚本 | 复现临时构建目录 `0777` 并失败 |
| 修复后构建隔离回归 | root、普通用户 nobody 均通过 |
| 双架构打包部署脚本测试 | 通过，使用测试构建产物 |
| JDK 选择与架构保护测试 | 通过，显式配置和 ARM64 回退规则保留 |
| WSL 实际后端构建 | 446 项，0 失败、0 错误、4 项条件跳过 |
| WSL 实际前端构建 | 30 个测试文件、214 项全部通过，生产构建成功 |
| 实际发布包运行时验证 | 通过包内文件校验、x86_64 Java 启动、健康检查、首页和深层路由、创建集群及重启后读取 H2 数据 |

前端构建仍有依赖注释和大文件分块提示，不影响本次构建完成。实际构建验证命令如下，JDK 路径应按构建机配置填写：

```bash
cd /mnt/d/code/KubeFactory
KF_TARGET_ARCH=x86_64 \
KF_JAVA_HOME=/opt/jdk-17.0.17 \
KF_DIST_DIR=/mnt/d/code/KubeFactory/dist/v0.3.3-WSL打包修复-20261022 \
bash package.sh
```

真实发布包冒烟验证命令：

```bash
KF_PACKAGE_SMOKE_PORT=12339 bash scripts/tests/test_java_package_runtime.sh \
    dist/v0.3.3-WSL打包修复-20261022/kubefactory-web-v0.3.3-x86_64.tar.gz
```

本次产物：

```text
dist/v0.3.3-WSL打包修复-20261022/kubefactory-web-v0.3.3-x86_64.tar.gz
SHA-256: 1b50eb3bb7688c2762ced866582301682f9369998b095cab3c3c89a8da058e53
```

验证范围为本地 WSL 构建及发布包测试，本次未部署至 amar 主机。ARM64 仅完成脚本回归，未生成实际 ARM64 发布包。

## 2026-10-26：构建副本混入运行目录

在当前 WSL 执行完整 x86_64 打包，后端 Maven 测试出现 17 个错误并中止，首个凭据相关根因是：

```text
MasterKeyPermissionException: dataDir 目录权限必须为 chmod 700
```

`package.sh` 复制后端构建输入时原先仅排除 `target`，把本地运行、测试遗留的 `web/backend-java/data` 和 `logs` 也复制到临时目录。Windows 挂载盘中的源目录在 WSL 显示为 `0777`，解包按构建 umask `022` 限制为 `0755`，仍不满足主密钥目录必须为 `0700` 的要求。

修复为同时排除 `./target`、`./data`、`./logs`，让临时测试环境独立创建受保护数据目录。保持主密钥权限校验，源目录中的数据、日志和构建产物均不修改或删除。

构建隔离回归已补充运行目录污染和原始数据保留场景：旧版脚本可复现失败，修复后通过。完整打包的复现日志和产物保存在未提交的 `tmp/wsl-package-diagnose-20261026/`，未连接或部署 amar。

修复后执行 `KF_TARGET_ARCH=x86_64 bash package.sh` 的完整构建流程（输出重定向至上述隔离目录），后端测试和前端 31 个测试文件、259 项测试均通过，生产构建及真实 x86_64 JRE 生成成功，脚本退出码为 0。

验证包：`tmp/wsl-package-diagnose-20261026/dist/kubefactory-web-v0.3.3-x86_64.tar.gz`，SHA-256 为 `edce58d2c6a1f8079cb0d02da00c351a73a49c8672963433d4849a00523ca18b`。本轮未重新生成 ARM64 实际发布包。
