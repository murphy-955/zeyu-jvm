# AGENTS.md — zeyu-jvm 项目指南

> 本文件面向 AI 编程助手，假设读者对本项目一无所知。请在进行任何修改前先阅读本文。

## 1. 项目概述

**zeyu-jvm** 是 [OpenJDK jdk25u](https://github.com/openjdk/jdk25u)（JDK 25 Updates 代码线，当前版本 25.0.4）的 fork，用作福州大学（FZU）毕业设计项目：

> **让 FileChannel 支持虚拟线程 unmount/park（像 NioSocketImpl 那样）** —— 将 io_uring 完成队列（CQ）接入 VirtualThread 的 park/unpark 基础设施，让文件 I/O 与 Socket I/O 共享同一套调度机制，消除文件 I/O 导致的 **carrier 饥饿（carrier starvation）**。范围为 Linux io_uring 实现 + 其他平台透明回退。
>
> **关键背景（问题定义根基）**：上游 JDK-8329593（since JDK 23）移除了 buffered 文件 I/O 的 ForkJoinPool 补偿（`FileChannelImpl` 中 read/write 为 `Blocker.begin(direct)`/`Blocker.begin(sync || direct)`，仅 O_DIRECT/O_SYNC 通道仍补偿）。因此 JDK 25 上 buffered 文件 I/O 是 **carrier 硬阻塞在 pread/pwrite 且不补偿**，虚拟线程文件 I/O 并发度被钉死在核数。Phase 0 实测基线（4 核/48GB 数据集）：冷缓存 6561 ops/s、P50 0.51ms、P99 2.06ms、carrier 恒=4；对照 256VT=7785 / 10000VT=7892 / 256platform=9529 ops/s——吞吐被 carrier 数钉死（饥饿铁证），但本机 SATA SSD QD 上限仅 ~9.5k IOPS，评估需考虑 NVMe/云存储或 dm-delay 可控存储。旧的"补偿载体膨胀"前提（JDK 21/22 行为）已作废。

**核心设计文档**：`docs/PLAN.md`（完整设计与实施计划，分 Phase 0–6，含验收标准）。任何涉及本课题的改动都应先对照该文档确认所处阶段与已确定的技术决策（如 per-carrier ring、eventfd + 复用现有 Poller、裸 syscall 不依赖 liburing、Linux-only + 透明回退）。

**当前状态**：Phase 0 进行中。release exploded image 已编译完成（`build/linux-x86_64-server-release/jdk/bin/java` 可执行）；基线 benchmark 已实现于 `benchmark/phase0/`，`start-jdk25.sh` 的数据集与输出在 `~/.zeyu-jvm-tmp/` 跨运行复用，初步基线数据已测得（见上方背景，待重跑干净数据存档）。课题代码尚未开始实现。仓库中没有 `pyproject.toml` / `package.json` / `Cargo.toml` 等文件——这是 OpenJDK 源码树，构建系统为 **autoconf + GNU Make**。

### Git 分支与远程

- `master`：跟踪上游 `openjdk/jdk25u`，用作对照基线。
- `dev`：课题开发分支（所有改动应在 `dev` 上进行）。
- `origin` = `git@github.com:murphy-955/zeyu-jvm.git`（本 fork）；`upstream` = `https://github.com/openjdk/jdk25u.git`。
- `clone.sh`：克隆脚本（depth 1 浅克隆 + 重试），仅供恢复仓库用。

## 2. 技术栈与代码组织

典型的 OpenJDK 源码树结构：

| 目录 | 内容 |
|---|---|
| `src/hotspot/` | JVM 本体（HotSpot），C++。`share/` 为跨平台代码，`os/`、`cpu/`、`os_cpu/` 为平台相关代码 |
| `src/java.base/` | java.base 模块。注意平台目录划分：`share/`（共享）、`linux/`、`unix/`、`windows/`、`macosx/`、`aix/` |
| `src/java.*`、 `src/jdk.*` | 其余 Java 模块（每模块一个目录，结构同 java.base） |
| `make/` | 构建系统（.gmk Makefile 片段 + autoconf）。模块构建规则在 `make/modules/<模块名>/` 下 |
| `test/` | 测试套件（见第 5 节） |
| `doc/` | 官方文档：`building.md`（构建权威指南）、`hotspot-style.md`（HotSpot 代码风格）、`ide.md` 等 |
| `docs/` | **本项目自有文档**（注意与官方 `doc/` 区分），目前只有 `PLAN.md` |
| `.github/workflows/` | CI：各平台构建（`build-linux.yml` 等）与测试（`test.yml`） |
| `.jcheck/conf` | OpenJDK jcheck 提交规范检查配置（commit message、whitespace、copyright 等） |

### 与本课题直接相关的关键文件

- `src/java.base/share/classes/sun/nio/ch/FileChannelImpl.java` — 文件 I/O 入口。read/write 路径为 `Blocker.begin(direct)` / `Blocker.begin(sync || direct)`（buffered I/O 自 JDK 23 起**不补偿**，JDK-8329593）；`force()`/`lock()` 仍无条件补偿。需在 read/write 处增加 io_uring 分支。
- `src/java.base/share/classes/sun/nio/ch/Poller.java` — socket I/O 的 park/unpark 范式（`LockSupport.park()/unpark()`），io_uring 方案复用此模式。
- 计划新增：`src/java.base/linux/classes/sun/nio/ch/IoUring.java`（Linux 专用，注意放 linux 平台目录）、`src/java.base/unix/native/libnio/ch/IoUring.c`（裸 syscall，非 Linux 平台需 stub/条件编译保证构建不挂）。
- 构建接入点：`make/modules/java.base/Lib.gmk`（libnio 的 native 源码组织方式，改动前需验证 glob 规则）。

## 3. 构建

权威参考：`doc/building.md`。常用命令：

```bash
# 配置（PLAN.md 要求课题开发使用 fastdebug；仓库现有的 build/linux-x86_64-server-release 是 release 配置）
bash configure --with-debug-level=fastdebug
# 或复用已有配置：
bash configure CONF=linux-x86_64-server-release

make images          # 构建完整 JDK 镜像 → build/<conf>/images/jdk/
make exploded-image  # 只构建 exploded image（build/<conf>/jdk/），增量编译更快
make hotspot         # 只重编 JVM（改了 hotspot C++ 时）
make jdk             # 只重编 JDK 类库
./build/*/images/jdk/bin/java -version   # 验证产物
```

### 当前环境事实（已核实）

- OS：Linux x86_64，内核 **7.0.0**（io_uring 完全可用，满足 PLAN 中 ≥ 5.10 的要求）。
- GCC 13.3.0；Boot JDK：`/usr/lib/jvm/java-25-openjdk-amd64`（OpenJDK 25.0.3）。
- 现有构建目录 `build/linux-x86_64-server-release/`（release、JVM_VARIANTS=server）的 exploded image 已完成：`jdk/bin/java` 可用（25.0.4-internal）；`images/` 尚未生成。
- `jtreg` 不在 PATH 中，运行 jtreg 测试前需安装/下载（`make test` 可通过 `--with-jtreg=` 指定）。

## 4. 代码风格与提交规范

### 代码风格

- HotSpot C++：遵循 `doc/hotspot-style.md`；`.editorconfig` 规定 `src/hotspot/**.{cpp,hpp,h}` 使用 **2 空格缩进**。
- 全仓库（.cpp/.hpp/.c/.h/.java/.md/.gmk 等）：去除行尾空白（jcheck whitespace 检查强制）；Makefile/.gmk 允许 tab。
- 所有源文件必须带 Oracle GPL v2 + Classpath 例外版权头（jcheck copyright 检查），改动既有文件时**不要删除或改动版权头**，按惯例更新年份。
- Java 层改动须保持现有 NIO 语义零退化：平台线程路径（无补偿硬阻塞路径 / O_DIRECT 补偿路径）必须完全不受影响。

### 提交规范（见 PLAN.md §6.3 与 .jcheck/conf）

- Commit message 遵循 OpenJDK 格式：`<bugid>: <synopsis>`（如 `8387910: ...`），按 jcheck issues 检查的正则 `^([124-8][0-9]{6}): (\S.*)$`。
- 按 OpenJDK 风格拆分为独立 commit：① IoUring 裸 syscall 封装 → ② FileChannelImpl io_uring 分支 + pending ops → ③ eventfd + Poller 集成 → ④ 运行时探测与回退。
- 未经用户明确要求，不要执行 `git commit` / `git push` 等变更操作。

## 5. 测试

OpenJDK 测试体系：

| 类型 | 位置 | 运行方式 |
|---|---|---|
| jtreg 回归测试 | `test/jdk/`、`test/hotspot/jtreg/`、`test/langtools/`、`test/jaxp/` | `make test TEST="test/jdk/java/nio/channels/FileChannel"` |
| gtest（C++ 单元测试） | `test/hotspot/gtest/` | `make test TEST="gtest:all"` |
| 冒烟测试 | tier1 | `make test-tier1` |
| 微基准 | `test/micro/` | `make test TEST="micro:..."` |

课题特定的验收要求（PLAN.md）：

- **`test/jdk/java/nio/channels/FileChannel/` 全部 jtreg 必须通过**，从 Phase 2 起每个 Phase 滚动执行；使用 fastdebug 构建以利用 assert 早期发现 race。
- 基线 benchmark：`benchmark/phase0/FileChannelCompensationBenchmark.java`（10000 虚拟线程并发文件读；数据集 64×768MB=48GB ≫ 31GB 内存）；`start-jdk25.sh` 的数据集与输出固定写入 `~/.zeyu-jvm-tmp/` 跨运行复用，直接运行 Java 时默认数据集目录仍为 `/tmp/fc-bench-dataset`；**验收标准：io_uring 路径下 carrier 数 ≈ 核数不随并发增长（回归保护），吞吐/P99 相比基线数量级改善（达到磁盘真实 IOPS 量级）**——旧标准"补偿载体数降为 0"已作废（JDK 25 基线本就不补偿）。
- 中断 / 异步 close / 短读写语义需与现有 FileChannel 行为对照测试。
- 非 Linux 平台构建不得破坏（macOS/Windows 配置需能编译通过）。

## 6. 安全与部署注意事项（课题相关，源自 PLAN.md Phase 5）

- io_uring 可用性**以实际 `io_uring_setup(8, NULL)` 试探为准**，不能只看 `/proc/sys/kernel/io_uring_disabled` 或内核版本（容器 seccomp 放行情况随 Docker 版本变化大）。
- 必须实现两级回退：SQPOLL 失败 → 降级非 SQPOLL；io_uring 完全不可用 → 透明回退传统 `Blocker.begin()` 路径。任何情况下应用不得因 io_uring 缺失而崩溃。
- 系统属性开关命名遵循 JDK 惯例：`jdk.nio.file.ioUring=false`。
- 待评估内核 CVE 缓解 flag（如 `IORING_SETUP_NO_MMAP`）。
- fd 生命周期风险：异步 close 后 fd 可能被复用，悬空 SQE 会误写新文件——close 前必须 drain/cancel 该 fd 的所有 pending SQE。
- 缓冲区安全：SQE 提交到 CQE 收割期间内核直接读写用户缓冲区，pending op 注册表必须同时持有 Thread 与 buffer 引用以保证 GC 可达；heap ByteBuffer 需拷贝到 direct buffer。

## 7. 工作语言约定

- 仓库主体（OpenJDK 源码与官方文档）为英文；**本项目自有文档（`docs/PLAN.md`、脚本注释、本文件）使用中文**，技术术语保留英文原文。
- 与用户交流、撰写设计文档、实验记录时使用中文；源码内注释与 commit message 使用英文（遵循 OpenJDK 惯例）。
- 修改了本文件涉及的构建流程、目录结构或规范时，需同步更新本文件与 `docs/PLAN.md`。
