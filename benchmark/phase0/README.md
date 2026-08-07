# Phase 0.2 基线 Benchmark

对应 `docs/PLAN.md` §0.2：观测虚拟线程文件 I/O 导致的**补偿载体线程膨胀**。

## 编译与运行

```bash
JDK=/path/to/zeyu-jvm/build/linux-x86_64-server-release/images/jdk

# 1. 调大 fd 上限（10000 并发 × 每线程 1 fd）
ulimit -n 65536

# 2. 固定缓存条件：清 page cache（需 root），保证可复现
echo 3 | sudo tee /proc/sys/vm/drop_caches

# 3. 编译（无需进 classpath，单文件即可）
$JDK/bin/javac benchmark/phase0/FileChannelCompensationBenchmark.java

# 4. 运行（带 JFR 采集）
$JDK/bin/java -cp benchmark/phase0 \
  -XX:StartFlightRecording=filename=baseline-fileio.jfr,settings=profile \
  FileChannelCompensationBenchmark 10000 30 64 16
```

参数：`threads durationSec fileCount fileSizeMB`，默认 `10000 30 64 16`。

## 核心指标

| 指标 | 来源 | 预期（基线） |
|---|---|---|
| **max carriers**（补偿线程峰值） | 采样 `ForkJoinPool-1-worker-*` 线程数 | ≫ CPU 核数（本课题要降到 = 核数） |
| P50/P99 延迟 | 每次 `ch.read` 计时 | 补偿线程创建销毁拉高 P99 |
| 吞吐 | total ops / elapsed | 基线值 |
| `jdk.VirtualThreadPinned` | JFR | ≈0（仅对照，本课题无关 pinning） |

## 实验记录模板（每次运行必须填写）

- [ ] 日期 / 机器 / 内核版本（`uname -r`）
- [ ] JDK 构建（release/fastdebug，commit hash）
- [ ] ulimit -n 值
- [ ] 缓存条件：drop_caches 已执行？数据集总大小 vs 内存大小
- [ ] 参数：threads / duration / fileCount / fileSizeMB
- [ ] 结果：max carriers / 吞吐 / P50 / P99
- [ ] JFR 文件名

## Socket 对照组（PLAN.md §0.2 motivation 图）

后续在此目录新增 `SocketIoBenchmark.java`：同等并发下 socket I/O（走 Poller，零补偿）
vs 文件 I/O（有补偿），作为论文 motivation 图的数据来源。
