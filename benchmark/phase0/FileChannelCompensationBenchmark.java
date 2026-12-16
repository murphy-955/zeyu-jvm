import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Phase 0.2 基线 benchmark：比较虚拟线程与平台线程执行 FileChannel 阻塞读时的差异。
 *
 * <p>对照 PLAN.md §0.2：
 * <ul>
 *   <li>N 个虚拟线程并发执行 FileChannel 阻塞读（JDK 25 buffered I/O 不再补偿，carrier 硬阻塞）
 *   <li>M 个平台线程作为对照组，探测同并发度下 OS 线程真并发的行为与磁盘实际上限
 *   <li>采样线程轮询 carrier（ForkJoinPool worker）数量 —— 虚拟线程核心指标
 *   <li>记录每次读的延迟，输出 P50/P99 与吞吐
 *   <li>JFR 采集：运行时加 -XX:StartFlightRecording=filename=...,settings=profile
 * </ul>
 *
 * <p>运行前提（可复现性，写入实验记录）：
 * <ul>
 *   <li>ulimit -n 调大（fd 上限），或减少并发数
 *   <li>固定缓存条件：运行前 echo 3 > /proc/sys/vm/drop_caches；数据集远大于内存或用更多文件
 *   <li>用自编译 JDK 运行：images/jdk/bin/java
 * </ul>
 *
 * <p>用法：
 * <pre>
 *   java FileChannelCompensationBenchmark [virtualThreads=10000] [durationSec=30] [fileCount=64] [fileSizeMB=768] [mode=both] [platformThreads=10000]
 *
 *   mode: virtual  | platform | both（默认，一次运行先后测虚拟线程与平台线程并打印对比）
 * </pre>
 *
 * <p><b>关键：数据集总大小必须 ≫ 物理内存</b>，否则读全部命中 page cache，
 * Blocker 微秒级返回，补偿膨胀/阻塞差异不明显。示例：64 × 768MB ≈ 48GB > 32GB 内存。
 */
public class FileChannelCompensationBenchmark {

    record Result(String mode, int threads, long totalOps, double throughput,
                  long p50, long p99, long maxCarriers, int peakThreads,
                  double elapsedSec, List<String> timeline) {
    }

    public static void main(String[] args) throws Exception {
        int virtualThreads = args.length > 0 ? Integer.parseInt(args[0]) : 10_000;
        int durationSec = args.length > 1 ? Integer.parseInt(args[1]) : 30;
        int fileCount = args.length > 2 ? Integer.parseInt(args[2]) : 64;
        long fileSize = (args.length > 3 ? Long.parseLong(args[3]) : 768) * 1024L * 1024L;
        String mode = args.length > 4 ? args[4] : "both";
        int platformThreads = args.length > 5 ? Integer.parseInt(args[5]) : virtualThreads;

        if (!mode.equals("virtual") && !mode.equals("platform") && !mode.equals("both")) {
            System.err.println("mode 必须是 virtual、platform 或 both 之一");
            System.exit(1);
        }

        long datasetMB = fileCount * fileSize / 1024 / 1024;
        long memMB = ((com.sun.management.OperatingSystemMXBean) ManagementFactory
                .getOperatingSystemMXBean()).getTotalMemorySize() / 1024 / 1024;
        System.out.printf("配置: virtualThreads=%d platformThreads=%d duration=%ds files=%d fileSize=%dMB "
                        + "数据集=%dGB 内存=%dGB mode=%s%n",
                virtualThreads, platformThreads, durationSec, fileCount,
                fileSize / 1024 / 1024, datasetMB / 1024, memMB / 1024, mode);
        if (datasetMB < memMB) {
            System.out.println("⚠ 警告：数据集小于物理内存，读会命中 page cache，差异可能不明显！");
        }

        // ---- 准备数据集（固定目录，跨运行复用，只生成一次） ----
        Path dir = Path.of(System.getenv().getOrDefault(
                "FC_BENCH_DATASET_DIR", "/tmp/fc-bench-dataset"));
        Files.createDirectories(dir);
        List<Path> files = new ArrayList<>(fileCount);
        for (int i = 0; i < fileCount; i++) {
            files.add(dir.resolve("data-" + i + ".bin"));
        }
        boolean reuse = true;
        for (Path f : files) {
            if (!Files.isRegularFile(f) || Files.size(f) != fileSize) {
                reuse = false;
                break;
            }
        }
        if (reuse) {
            System.out.println("数据集已存在且大小正确，跳过生成: " + dir);
        } else {
            System.out.println("生成数据集 " + dir + " (" + fileCount + " × "
                    + fileSize / 1024 / 1024 + "MB)，仅首次运行需要，请耐心等待...");
            byte[] chunk = new byte[1024 * 1024];
            ThreadLocalRandom.current().nextBytes(chunk);
            long genStart = System.nanoTime();
            for (int i = 0; i < fileCount; i++) {
                Path f = files.get(i);
                try (var ch = FileChannel.open(f, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    for (long off = 0; off < fileSize; off += chunk.length) {
                        ch.write(ByteBuffer.wrap(chunk));
                    }
                }
                System.out.printf("\r  数据集进度: %d/%d 文件 (%.1f GB, %.0f MB/s)",
                        i + 1, fileCount,
                        (i + 1) * (double) fileSize / (1 << 30),
                        (i + 1) * (double) fileSize / 1e6 / ((System.nanoTime() - genStart) / 1e9));
            }
            System.out.println();
        }

        List<Result> results = new ArrayList<>(2);

        if (mode.equals("virtual") || mode.equals("both")) {
            results.add(runBench(false, virtualThreads, durationSec, files, fileSize));
        }
        if (mode.equals("platform") || mode.equals("both")) {
            results.add(runBench(true, platformThreads, durationSec, files, fileSize));
        }

        // ---- 汇总对比 ----
        System.out.printf("%n=== Comparison Summary ===%n");
        System.out.printf("%-12s %8s %12s %12s %10s %10s %10s %10s%n",
                "mode", "threads", "totalOps", "ops/s", "P50(ms)", "P99(ms)",
                "maxCarrier", "peakThd");
        for (Result r : results) {
            System.out.printf("%-12s %8d %12d %12.0f %10.2f %10.2f %10d %10d%n",
                    r.mode, r.threads, r.totalOps, r.throughput,
                    r.p50 / 1e6, r.p99 / 1e6, r.maxCarriers, r.peakThreads);
        }

        // 导出虚拟线程 carrier 时间序列 CSV（如果有）
        for (Result r : results) {
            if (!r.timeline.isEmpty()) {
                Path csv = Path.of("carriers-" + r.mode + ".csv");
                Files.write(csv, r.timeline);
                System.out.println("carrier 时间序列已写入: " + csv.toAbsolutePath());
            }
        }

        // ---- 数据集保留在所选目录供后续运行复用；不需要时可手动删除 ----
    }

    private static Result runBench(boolean platform, int threads, int durationSec,
                                   List<Path> files, long fileSize) throws Exception {
        int bufSize = 4096;
        String modeName = platform ? "platform" : "virtual";
        System.out.printf("%n>>> 启动 %s 线程模式，threads=%d%n", modeName, threads);

        var stop = new AtomicBoolean(false);
        var totalOps = new AtomicLong();
        var maxCarriers = new AtomicLong();
        var latencies = Collections.synchronizedList(new ArrayList<Long>(1 << 20));
        var timeline = Collections.synchronizedList(new ArrayList<String>());
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        mx.resetPeakThreadCount();

        long t0Global = System.nanoTime();
        Thread sampler = Thread.ofPlatform().daemon().start(() -> {
            long lastPrint = -1;
            while (!stop.get()) {
                long carriers = Thread.getAllStackTraces().keySet().stream()
                        .filter(t -> t.getName().startsWith("ForkJoinPool-1-worker-"))
                        .count();
                maxCarriers.accumulateAndGet(carriers, Math::max);
                long sec = (System.nanoTime() - t0Global) / 1_000_000_000;
                timeline.add(sec + "," + carriers + "," + totalOps.get());
                if (sec != lastPrint) {
                    lastPrint = sec;
                    System.out.printf("\r  [%s] t=%3ds  carriers=%4d  ops=%d",
                            modeName, sec, carriers, totalOps.get());
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                }
            }
            System.out.println();
        });

        var ready = new CountDownLatch(threads);
        var go = new CountDownLatch(1);
        long deadline = System.nanoTime() + Duration.ofSeconds(durationSec).toNanos();

        List<Thread> workers = new ArrayList<>(threads);
        Thread.Builder builder = platform ? Thread.ofPlatform() : Thread.ofVirtual();
        for (int i = 0; i < threads; i++) {
            workers.add(builder.unstarted(() -> {
                ready.countDown();
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                ByteBuffer buf = ByteBuffer.allocate(bufSize); // heap buffer，走现有拷贝路径
                var rng = ThreadLocalRandom.current();
                while (System.nanoTime() < deadline) {
                    Path f = files.get(rng.nextInt(files.size()));
                    long pos = rng.nextLong(0, fileSize - bufSize);
                    long t0 = System.nanoTime();
                    try (var ch = FileChannel.open(f, StandardOpenOption.READ)) {
                        buf.clear();
                        ch.read(buf, pos);   // positional read
                    } catch (IOException e) {
                        // fd 耗尽等情况：记录并继续，实验记录中需说明
                    }
                    latencies.add(System.nanoTime() - t0);
                    totalOps.incrementAndGet();
                }
            }));
        }
        workers.forEach(Thread::start);

        ready.await();
        System.out.println("  all " + modeName + " threads ready, GO");
        long tStart = System.nanoTime();
        go.countDown();
        for (Thread t : workers) t.join();
        double elapsedSec = (System.nanoTime() - tStart) / 1e9;
        stop.set(true);
        sampler.join();

        List<Long> sorted = latencies.stream().sorted().toList();
        long p50 = sorted.get((int) (sorted.size() * 0.50));
        long p99 = sorted.get((int) (sorted.size() * 0.99));

        System.out.printf("  === %s Result ===%n", modeName);
        System.out.printf("  total ops        : %d%n", totalOps.get());
        System.out.printf("  throughput       : %.0f ops/s%n", totalOps.get() / elapsedSec);
        System.out.printf("  latency P50      : %.2f ms%n", p50 / 1e6);
        System.out.printf("  latency P99      : %.2f ms%n", p99 / 1e6);
        System.out.printf("  max carriers     : %d (cores=%d, platform 模式下该值不适用)%n",
                maxCarriers.get(), Runtime.getRuntime().availableProcessors());
        System.out.printf("  peak threads     : %d%n", mx.getPeakThreadCount());

        return new Result(modeName, threads, totalOps.get(), totalOps.get() / elapsedSec,
                p50, p99, maxCarriers.get(), mx.getPeakThreadCount(), elapsedSec, timeline);
    }
}
