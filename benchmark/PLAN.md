# 虚拟线程调度器与 io_uring CQ 集成 — 完整设计与实施计划

> 基于 OpenJDK 25u 代码线（本仓库 `dev` 分支）。
> 本文档为修订版计划，历次修订要点：
> 1. 修正了"文件 I/O 触发 pinning"的认知偏差、砍掉冗余的 CarrierThread 状态机重构、确定 eventfd + 现有 Poller 的技术路线；
> 2. **根据 JDK-8329593（since JDK 23）重写问题定义**：buffered 文件 I/O 已无补偿机制，课题目标从"消除补偿载体膨胀"修正为"
>    **让 FileChannel 支持 unmount/park（像 NioSocketImpl 那样），消除 carrier 饥饿**"。范围为 Linux io_uring 实现 +
>    其他平台透明回退（不做跨平台异步抽象）。

## 0. 设计目标与核心思路

**目标**：让 `FileChannel` 的阻塞读写像 Socket I/O（`NioSocketImpl`）一样支持虚拟线程 **unmount/park**——将 io_uring
的完成队列（CQ）接入 VirtualThread 的 park/unpark 基础设施，让文件 I/O 与 Socket I/O 共享同一套调度机制，消除文件 I/O 导致的
**carrier 饥饿（carrier starvation）**：N 个虚拟线程并发文件 I/O 时，I/O 并发度与吞吐不再被钉死在 CPU 核数上。

**核心事实（已对照源码核实）**：

1. ~~虚拟线程执行 `FileChannelImpl.read/write` 时走 `Blocker.begin()/end()`，ForkJoinPool 创建补偿载体线程~~
   **已过时（本课题问题定义的根基，务必理解）**：上游 **JDK-8329593**（fixVersion 23，"Drop adjustments to target parallelism
   when virtual threads do I/O on files opened for buffered I/O"）移除了 buffered 文件 I/O 的补偿——JDK 25 源码实证：
   `FileChannelImpl` 中 read/write 处为 `Blocker.begin(direct)` / `Blocker.begin(sync || direct)`（FileChannelImpl.java:
   249/302/353/405/1196/1259），仅 O_DIRECT / O_SYNC 通道仍补偿；`begin(false)` 直接返回不尝试补偿。因此 JDK 25 上 buffered
   文件 I/O 的行为是：**carrier 硬阻塞在 pread/pwrite syscall 上，且不再补偿** → 虚拟线程文件 I/O 并发度被钉死在核数，即
   **carrier 饥饿**。仍在补偿的仅剩：O_DIRECT 读写、O_SYNC 写、`force()`（implForce:618）、`lock()`（FileLock:1691）。
   `jdk.VirtualThreadPinned` 与本课题无关（它只在 synchronized / native 帧内 park 时触发）。
    - **Phase 0 实测基线**（4 核 / 31GB 内存 / 48GB 数据集 / 10000 虚拟线程随机读，benchmark/phase0）：**carrier 数全程恒为
      4，冷缓存 30s 吞吐 6561 ops/s、P50 0.51ms、P99 2.06ms**。同缓存条件对照：256 VT = 7785 ops/s，10000 VT = 7892 ops/s（线程数
      ×40 吞吐 +1.4%，**饥饿铁证**）；256 平台线程 = 9529 ops/s 但 P99 暴涨至 350ms（本机 SATA SSD QD 扩展性弱，上限 ~9.5k
      IOPS）。
    - **硬件限制（threats to validity）**：饥饿危害 ∝ 存储设备 QD 扩展性。本机 SATA SSD 是最不利环境（改善空间 ~20%）；真正场景是
      NVMe（QD32 可达数十万 IOPS）与云块存储（EBS/ESSD，QD 扩展近线性）。本机可用 dm-delay 给 loop
      设备注入固定延迟，构造"高延迟 + QD 线性扩展"的可控存储做 motivation 实验。
2. `sun.nio.ch.Poller`（Poller.java:197/236）已经使用 **public API** `LockSupport.park()` / `LockSupport.unpark(Thread)`
   实现 socket I/O 的"注册 fd → park → Poller 线程唤醒后 unpark"链路。io_uring 方案直接复用此模式，**不存在 unpark
   可见性问题**，不需要触碰 `VirtualThread` 的 package-private 方法。
3. LockSupport 的 permit 语义天然处理"unpark 先于 park"的竞态（permit 保留，下次 park 立即返回）。
4. 一旦 read 提交 io_uring 后走 `LockSupport.park()`，虚拟线程走**正常 unmount 路径**，carrier
   立即释放去执行其他虚拟线程——取代现状的"carrier 硬阻塞在 syscall"。该路径**不经过 `beginBlocking()`
   ，天然与补偿机制无关**，因此无需修改 CarrierThread 状态机与 ForkJoinPool 补偿逻辑（原 Phase 3 降级为验证性工作）。

**技术路线（已确定）**：

```
VirtualThread: FileChannelImpl.read
    → 检测虚拟线程 + io_uring 可用
    → 注册 pending op（opId → Thread 引用 + buffer 引用，保证 GC 可达）
    → 构造 SQE（IORING_OP_READ/READV/WRITE/WRITEV）提交到 per-carrier ring
    → park 前再检查一次 CQ/pending 结果（快速路径）
    → LockSupport.park()  ← carrier 正常 unmount，立即释放（对比现状：硬阻塞在 pread）

Poller 线程（现有 EPollPoller 基础设施）:
    → io_uring 通过 IORING_REGISTER_EVENTFD 绑定 eventfd
    → CQ 有事件 → 内核写 eventfd → epoll 唤醒
    → 批量收割 CQ → 按 opId 找到 pending op → LockSupport.unpark(thread)
```

---

## Phase 0：环境准备与基线（第 1–3 周）

### 0.1 编译环境(已完成)

- [ ] 基于本仓库（25u 代码线，`dev` 分支），无需重新 clone；master 可作为对照
- [ ] 安装编译依赖，确认 GCC ≥ 12、Linux 内核 ≥ 5.10（建议 ≥ 6.1）
- [ ] 执行 `bash configure --with-debug-level=fastdebug` 并编译出 `java` 可执行文件
- [ ] 验证：`java -version` 输出为刚编译的 JDK 25-fastdebug

### 0.2 建立基线 Benchmark（现象已修正：carrier 饥饿，非补偿膨胀）

- [ ] 编写 `FileChannelCompensationBenchmark.java`（已实现于 `benchmark/phase0/`，类名保留）：10000 个虚拟线程并发文件读取
    - 注意 fd 上限（`ulimit -n` 调大，或减少并发文件数）
    - **必须固定缓存条件**：`drop_caches`，数据集必须 ≫ 物理内存（当前 64 × 768MB = 48GB > 31GB 内存），写入实验记录，保证可复现
    - `start-jdk25.sh` 的数据集与输出固定写入 `~/.zeyu-jvm-tmp/` 跨运行复用；直接运行 Java 时默认数据集目录为
      `/tmp/fc-bench-dataset`，可用 `FC_BENCH_DATASET_DIR` 覆盖；注意压测前避免刚写完大数据集的后台 writeback 污染读性能
- [ ] 采集指标（已按饥饿现象修正）：
    - **carrier 数时间序列**（名称匹配 `ForkJoinPool-1-worker-` 的平台线程数轮询）——基线预期恒 ≈ 核数；**吞吐量与 P50/P99
      延迟 ← 核心指标**（饥饿的直接体现）
    - `jdk.VirtualThreadPinned` 采集但预期为 0（仅作对照）
- [ ] **Socket 对照组**：同等并发下 socket I/O（走 Poller，unmount/park）vs 文件 I/O（carrier 硬阻塞）——作为论文 motivation 图
- [ ] **O_DIRECT 对照组**（可选，验证测量方法学）：以 `ExtendedOpenOption.DIRECT` 打开文件跑同一 benchmark，应能复现补偿膨胀（JDK
  25 保留该路径），证明"两种失败模式"并存
- [ ] 记录基线：吞吐、P50/P99 延迟、carrier 数曲线、CPU 利用率
- [ ] **平台线程对照组**（已实现：benchmark 第 5 参数 `platform`）：同条件 256 VT vs 256 platform vs 10000 VT——证明吞吐被
  carrier 数钉死，并测量磁盘 QD 上限。本机已测：7785 / 9529 / 7892 ops/s
- [ ] **dm-delay 可控存储**（可选，强化 motivation）：loop 设备 + dm-delay 注入固定延迟，展示 QD 线性扩展设备上虚拟线程吞吐封顶的危害

### 0.3 io_uring 环境验证

- [ ] 安装 liburing 开发头文件（仅用于参考，最终走裸 syscall）
- [ ] 独立 C 程序验证 `io_uring_setup` + `IORING_OP_READ` + `IORING_OP_WRITE` 正常工作
- [ ] 确认 `IORING_FEAT_FAST_POLL`、`IORING_FEAT_SQPOLL_NONFIXED` 支持情况
- [ ] 探测本机 `/proc/sys/kernel/io_uring_disabled` 当前值

---

## Phase 1：Native 层 io_uring 封装（第 4–8 周，含 1 周余量）

### 1.1 新增 IoUring 系统调用封装

目标：在 java.base 模块中提供 io_uring 的裸 syscall 封装（不依赖 liburing.so，方便容器部署）。

- [x] 新建 `src/java.base/share/classes/sun/nio/ch/IoUring.java`（共享声明供 `FileChannelImpl` 跨平台编译，native 实现仍仅
  Linux 生效）
    - `setup(int entries, int flags)` → 返回 ring 上下文句柄
    - `submit(...)` → `io_uring_enter`
    - `peekCqe(...)` → 非阻塞收割（直接读 CQ ring 内存，无 syscall）
    - `registerEventFd(...)` → `IORING_REGISTER_EVENTFD`
- [x] 新建 `src/java.base/unix/native/libnio/ch/IoUring.c`
    - 裸 `syscall(__NR_io_uring_setup / __NR_io_uring_enter / __NR_io_uring_register)`
    - 自行实现 SQ/CQ 的 mmap 布局（按 `io_uring_params` 的 offsets），工作量已在排期中留余量
    - 非 Linux 平台提供 stub 或条件编译，保证 macOS/Windows 构建不挂
- [x] 确认构建系统接入：检查 `make/modules/java.base/Lib.gmk` 中 libnio 的源码组织方式（native 一般按目录 glob，但需验证）
- [x] 新增 `test/jdk/sun/nio/ch/IoUringTest.java`，验证 positional write、短读、CQE `user_data` 与 eventfd 通知

### 1.2 修改 FileChannelImpl 增加 io_uring 分支（已完成）

- [x] 修改 `src/java.base/share/classes/sun/nio/ch/FileChannelImpl.java`
  ```java
  if (Thread.currentThread().isVirtual() && IoUring.isSupported()) {
      // 走 io_uring 异步路径
  }
  // 平台线程保持原有 Blocker.begin() 阻塞路径，零退化
  ```
- [x] 区分两类 read 语义：
    - `read(dst, position)`（positional）→ `IORING_OP_READ` + offset，等价 pread，天然避免共享文件指针竞态
    - `read(dst)`（维护 channel position）→ 需单独处理 fd 偏移语义（offset = -1 使用当前文件位置），计划中单列任务
- [x] 注意：被替换的 buffered 路径现状是**无补偿硬阻塞**（`Blocker.begin(direct)` 对非 direct 通道为 no-op，见 §0 事实
  1）；O_DIRECT / O_SYNC 通道仍依赖补偿，io_uring 路径同样可覆盖
- [x] 短读/短写：io_uring 可能返回部分字节，Java 层必须有循环补齐逻辑，与现有 `readInternal` 循环语义对齐
- 实现说明：新增 `IoUringDispatcher`，复用 `IOUtil` 的 direct/heap buffer 与对齐处理；ring 通过 `TerminatingThreadLocal` 绑定
  carrier 并随其终止释放。FileChannel 每次调用仍同步等待 CQ，短操作在 dispatcher 内累计；`IoUringQueue` 已支持多个 pending
  operation 与 opId 映射，Phase 2 再由 eventfd + Poller + park/unpark 替换等待路径。`IoUring.isSupported()` 使用实际
  `setup` 探测，并支持 `jdk.nio.file.ioUring=false` 回退。
- 验证：`make exploded-image` 通过；`FileChannelIoUringTest`（含禁用回退）与原 `IoUringTest` 均已通过 jtreg。

### 1.3 ring 粒度决策（已完成：per-carrier ring）

三选项对比：

| 方案                                | 优点                                                     | 缺点                                      |
|-------------------------------------|----------------------------------------------------------|-------------------------------------------|
| 全局单 ring + 锁                    | 实现简单                                                 | SQ 提交竞争大                             |
| **per-carrier ring（ThreadLocal）** | 无竞争；carrier 即提交上下文，unpark 后顺手收割自己的 CQ | ring 数 = carrier 数，内存略增            |
| SQPOLL 内核轮询                     | 提交无 syscall                                           | 容器内常因权限失败（见 Phase 5 两级回退） |

- [x] 实现 `sun.nio.ch.IoUringQueue`：per-carrier ring 管理 + SQ 满时的背压处理（同步 enter 或溢出队列）
- [x] CQ 收割与 opId（user_data）→ pending op 的映射
- 实现说明：每个 carrier 默认持有 32-entry ring；in-flight 操作数达到 ring 容量时同步轮询并收割 CQ，native SQ 返回 `EBUSY`
  时通过 `flush` 再次 `io_uring_enter`。每个操作使用唯一正数 opId，`HashMap`
  保存未完成操作与已完成但尚未消费的结果，因此可以按任意顺序等待完成。当前等待仍为主动轮询，Phase 2 才切换为 park/unpark。
- 验证：`IoUringQueueTest` 使用 2-entry ring 提交 16 个不同长度的 positional write/read，反向消费 CQE 并校验
  opId、结果和数据；同时验证相同 carrier 复用 ring、不同 carrier 使用不同 ring。`make exploded-image` 通过；`IoUringTest`、
  `IoUringQueueTest`、`FileChannelIoUringTest`（含禁用回退）使用 `jtreg -jdk:build/linux-x86_64-server-release/jdk` 运行，结果为
  3/3 通过。

### 1.4 缓冲区生命周期（已完成，关键风险点）

SQE 提交到 CQE 收割之间，内核直接读写用户缓冲区：

- [x] heap ByteBuffer **不能直接交给内核**（`GetDirectBufferAddress` 仅对 direct buffer 有效）→ 走 `TemporaryDirectBuffer`
  式拷贝，或仅 direct buffer 走 io_uring 路径
- [x] pending op 注册表同时持有 Thread 引用和 buffer 引用 → 保证 park 期间 GC 可达（写入设计注释）
- [ ] 可选优化：`IORING_REGISTER_BUFFERS` / fixed files（未来工作，非必需）
- 实现说明：继续复用 `IOUtil` 的 heap→temporary direct buffer 拷贝；`NativeDispatcher` 新增携带 `ByteBuffer` 的默认重载，只有
  `IoUringDispatcher` 覆写这些重载，其他平台 dispatcher 仍走原地址接口。`IoUringQueue.PendingOp` 在 CQE 消费前强引用提交线程与
  direct buffer，消费后随注册项移除。
- 验证：`IoUringQueueTest` 新增弱引用 + `ForceGC` 用例，在提交线程退出后、CQE 消费前强制 GC，确认线程和 direct buffer 均保持可达；
  `FileChannelIoUringTest` 覆盖 heap/direct buffer 读写。

### 1.5 验收标准

- [x] 独立单元测试：Java 调用 io_uring read/write 数据正确（含短读、大文件、positional）
- [x] 先用平台线程轮询 CQ 验证正确性，不集成虚拟线程
- 验证：`IoUringTest` 明确在平台线程轮询 CQ，覆盖短读、eventfd、positional 及 2 GiB 以上稀疏文件偏移；
  `FileChannelIoUringTest` 同步覆盖大文件偏移。`make exploded-image` 通过；`IoUringTest`、`IoUringQueueTest`、
  `FileChannelIoUringTest`（含禁用回退）3/3 通过；标准 `make test TEST="test/jdk/java/nio/channels/FileChannel"` 为 52 通过、1
  跳过、0 失败。

---

## Phase 2：VirtualThread 的 park/unpark 集成（第 9–12 周）

### 2.1 CQ 事件通知（已确定：方案 A — eventfd 接入现有 Poller）

- ~~方案 B：新建 IoUringPoller 线程~~（这就是方向 4，本课题要消灭的就是它）
- [ ] `IORING_REGISTER_EVENTFD` 将 eventfd 绑定到 ring，CQ 有事件时内核写 eventfd
- [ ] 复用 `EPollPoller` 基础设施：将 eventfd 作为被 poll 的 fd 注册，唤醒回调中批量收割 CQ
- [ ] 收割循环：`peekCqe` 批量取出 → 对每个 CQE 按 opId 找 pending op → 写结果 → `LockSupport.unpark(thread)`

### 2.2 FileChannelImpl.read 的 Java 层逻辑

```java
// 伪代码（已修正竞态处理）
long opId = IoUringPendingOps.register(Thread.currentThread(), buffer); // 先注册

submitIoUringRead(ring, opId, fd, buffer, position);                     // 再提交

Object result = IoUringPendingOps.pollResult(opId);  // 快速路径：提交后立即完成
if(result ==null){
        LockSupport.

park();        // permit 语义兜底 unpark-before-park 竞态

result =IoUringPendingOps.

pollResult(opId);
}
        return

unwrap(result);
```

- [ ] 新增 `sun.nio.ch.IoUringPendingOps`：`ConcurrentHashMap<Long, PendingOp>`，PendingOp 含 Thread、buffer、结果/异常
- [ ] **竞态清单**（全部有明确处理策略）：
    1. unpark 先于 park → LockSupport permit 语义天然解决
    2. CQE 在注册前到达 → 先注册 pending op 再提交 SQE
    3. 提交后 park 前已完成 → park 前 check 一次结果（快速路径）

### 2.3 中断、取消与异步关闭（原计划缺失，必须补）

- [ ] **中断**：虚拟线程被 interrupt → `IORING_OP_ASYNC_CANCEL`（user_data 匹配）；CQE 返回 `-ECANCELED` 时抛
  `ClosedByInterruptException`，与现有语义对齐
- [ ] **异步 close**：I/O 进行中另一线程 `channel.close()` → fd 关闭后可能被复用，悬空 SQE 会误写新文件
    - close 前 drain/cancel 该 fd 所有 pending SQE
    - 研究现有 `NativeThreadSet` / `FileDispatcher` 的 signal 机制如何对接
- [ ] **超时**：`IORING_OP_LINK_TIMEOUT`（如需要）

### 2.4 验收标准

- [ ] Phase 0 Benchmark 复测（与基线同条件）：
    - **carrier 数全程 ≈ 核数，不随并发增长**（基线已如此，属回归保护项）
    - **吞吐 / P99 延迟相比基线数量级改善**（41 ops/s → 磁盘真实随机 IOPS 量级）← 核心验收指标
    - JFR `jdk.VirtualThreadStart/End` + park 事件证明虚拟线程在 read 处 unmount/park
- [ ] 中断/close 语义测试通过（对照现有 FileChannel 行为）

---

## Phase 3：调度器行为验证（第 13 周，原"CarrierThread 重构"降级）

**结论先行**：park/unpark 路径不经过 `beginBlocking()`，不需要改 CarrierThread 状态机或 ForkJoinPool 补偿逻辑。本 Phase
只做验证：

- [ ] JFR/日志证明：io_uring 路径下虚拟线程在 read 处 **park**（而非 carrier 硬阻塞在 pread），`beginCompensatedBlock` 零调用
- [ ] carrier 数恒等于 `Runtime.availableProcessors()`，且不随并发规模增长
- [ ] 压力测试：100K 虚拟线程并发文件 I/O，无死锁、无泄漏、无重复 mount/unmount
- [ ] 论文素材：将 JDK-8329593（buffered I/O 去补偿）作为 motivation 核心论据——上游为小读写 overhead 放弃补偿，制造了
  carrier 饥饿痛点，本课题用 io_uring 根治

---

## Phase 4：NIO.2 兼容性（第 14–16 周，jtreg 全程滚动执行）

### 4.1 接口完整性

- [ ] 保持 `SeekableByteChannel` / `GatheringByteChannel` / `ScatteringByteChannel` 语义不变
- [ ] Gathering Read → `IORING_OP_READV`；Scattering Write → `IORING_OP_WRITEV`
- [ ] iovec 数量上限 `UIO_MAXIOV`，超出时分批

### 4.2 FileLock —— 保持同步路径（已修正）

- **事实修正**：主线内核（截至 6.x）**不存在** `IORING_OP_FLOCK` opcode；"`IORING_OP_OPENAT + O_APPEND` 实现文件锁"语义不成立
- [ ] FileLock 维持现有 `lock0` 阻塞路径 + 补偿，在论文中列为已知限制（锁获取通常很快，频率低）

### 4.3 Memory Mapped File

- [ ] `map()` 走 mmap，缺页中断在 carrier 上发生属 JVM/Unsafe 层面，**明确不在本课题范围**，文档说明

### 4.4 其他

- [ ] `transferTo`：无 sendfile opcode；`IORING_OP_SPLICE` 列为未来工作
- [ ] `AsynchronousFileChannel` 行为不受影响（独立验证）；复用 io_uring 替代线程池列为未来工作

### 4.5 验收标准

- [ ] `test/jdk/java/nio/channels/FileChannel/` 全部 jtreg 通过（**从 Phase 2 起每 Phase 滚动执行**，fastdebug assert
  帮助早期发现 race）
- [ ] 自定义兼容性测试：FileLock、transferTo/transferFrom、map、异步 close

---

## Phase 5：云原生探测与回退（第 17–18 周）

### 5.1 运行时探测（三级判断）

- [ ] 读 `/proc/sys/kernel/io_uring_disabled`：0=启用，1=非特权禁用，2=完全禁用
- [ ] 内核版本 ≥ 5.1（仅作参考）
- [ ] **以实际 `io_uring_setup(8, NULL)` 试探为准**（seccomp 放行情况随 Docker 版本变化大，不能只看 /proc 和版本号）

### 5.2 两级回退

- [ ] SQPOLL 失败（≤5.10 内核需 `CAP_SYS_NICE`，容器内常见）→ 降级为非 SQPOLL，**而非整体禁用 io_uring**
- [ ] io_uring 完全不可用 → 自动回退传统 `Blocker.begin()` 阻塞路径
- [ ] 系统属性强制开关：`jdk.nio.file.ioUring=false`（命名遵循 JDK 惯例）
- [ ] 启动时记录实际生效路径（JFR 事件或日志），论文与运维两用

### 5.3 容器验证

- [ ] Dockerfile：ubuntu:22.04 / 24.04 + 自编译 JDK
- [ ] 对比矩阵：宿主机 / Docker 默认 seccomp / `seccomp=unconfined`
- [ ] Kubernetes：CPU limit 1c/2c，观察 CPU throttling 影响
- [ ] 已知 CVE 缓解 flag（如 `IORING_SETUP_NO_MMAP`）评估

### 5.4 验收标准

- [ ] io_uring 被禁用的容器中应用正常运行（透明回退）
- [ ] 支持 io_uring 的容器中性能优于传统模式
- [ ] 产出"云原生部署检查清单"文档

---

## Phase 6：评估与论文（第 19–22 周，文档贯穿全程）

### 6.1 评估实验设计（论文核心）

- [ ] 对照矩阵：**原生 JDK 25** vs **方向 4（独立 Poller 线程）** vs **本方案（eventfd + 共享 Poller）**
- [ ] 指标：carrier 峰值、吞吐、P50/P99 延迟、CPU 利用率、CQ 收割批大小分布
- [ ] **回归保护**：证明平台线程路径零退化（独立 benchmark 对照）
- [ ] Threats to validity：page cache 条件、内核版本、硬件差异

### 6.2 既有工作调研

- [ ] 检索 JBS 与 loom-dev 邮件列表中 "file I/O / virtual thread / io_uring" 相关讨论，写入 related work，避免重复造轮子

### 6.3 代码提交规范

- [ ] 按 OpenJDK 风格拆分为独立 commit：
    1. `sun.nio.ch.IoUring` 裸 syscall 封装
    2. FileChannelImpl io_uring 分支 + pending ops
    3. eventfd + Poller 集成
    4. 运行时探测与回退
- [ ] commit message 遵循 OpenJDK 格式（`<bugid>: <synopsis>`）
- [ ] 本 README/PLAN 同步更新：编译步骤、测试命令、已知限制

---

## 已知限制（写入论文）

1. FileLock 维持阻塞路径 + 补偿（内核无 flock 的 io_uring opcode）
2. mmap 缺页导致的 carrier 占用不在本课题范围
3. heap ByteBuffer 需拷贝到 direct buffer（或限制 io_uring 路径仅支持 direct buffer）
4. io_uring 在部分容器/云环境中不可用，依赖运行时探测与透明回退
5. `transferTo`/`AsynchronousFileChannel` 的 io_uring 化为未来工作
