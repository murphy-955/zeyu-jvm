#!/bin/bash
# 基线复现：虚拟线程磁盘 I/O 阻塞 → carrier 饥饿（原生 JDK 25）
set -e
cd "$(dirname "$0")"

TMP_DIR="$HOME/.zeyu-jvm-tmp"
DATASET_DIR="$TMP_DIR/fc-bench-dataset"
mkdir -p "$DATASET_DIR"

#jdk25
java --version

# 数据集参数：64 × 768MB ≈ 48GB ≫ 32GB 内存（必须超过内存，否则 page cache 全吸收，看不到阻塞差异）
THREADS=10000
DURATION=30
FILES=64
FILESIZE_MB=768
MODE=both
# 平台线程对照组并发数：OS 线程成本远高于虚拟线程，默认用 256 探测磁盘实际上限即可
PLATFORM_THREADS=256

# 0. 磁盘空间检查（数据集 48GB，检查实际数据集目录所在分区）
FREE_GB=$(df -BG --output=avail "$DATASET_DIR" | tail -1 | tr -dc '0-9')
NEED_GB=$(( FILES * FILESIZE_MB / 1024 + 5 ))
if [ "$FREE_GB" -lt "$NEED_GB" ]; then
    echo "磁盘空间不足: 需要 ${NEED_GB}GB, 可用 ${FREE_GB}GB"
    exit 1
fi

# 1. 调大 fd 上限（10000 并发 × 每线程 1 fd）
ulimit -n 65536

# 2. 清 page cache（需 root）；运行中缓存会回暖，但 48GB > 32GB 内存，随机读仍大量穿透到磁盘
if sudo -n true 2>/dev/null; then
    echo 3 | sudo tee /proc/sys/vm/drop_caches
else
    echo "警告：无密码 sudo 不可用，跳过 drop_caches；结果可能受 page cache 影响"
fi

# 3. 编译 & 运行（mode=both 时同时对比虚拟线程与平台线程）
javac ./FileChannelCompensationBenchmark.java
FC_BENCH_DATASET_DIR="$DATASET_DIR" java -cp . \
  "-XX:StartFlightRecording=filename=$TMP_DIR/baseline-fileio-jdk25.jfr,settings=profile" \
  FileChannelCompensationBenchmark $THREADS $DURATION $FILES $FILESIZE_MB $MODE $PLATFORM_THREADS

# 4. 时间序列 CSV 重命名归档（gnuplot/excel 直接画 carrier 时间序列）
mv -f carriers-virtual.csv "$TMP_DIR/carriers-virtual-jdk25.csv" 2>/dev/null || true
mv -f carriers-platform.csv "$TMP_DIR/carriers-platform-jdk25.csv" 2>/dev/null || true
echo "完成。结果目录: $TMP_DIR"
echo "画图示例: gnuplot -e \"set datafile separator ','; plot '$TMP_DIR/carriers-virtual-jdk25.csv' using 1:2 with lines\""
