#!/bin/bash

JDK="/home/zeyuli/zeyuli-job/fzu/design/zeyu-jvm/build/linux-x86_64-server-release/images/jdk"

# 1. 调大 fd 上限
ulimit -n 65536

# 2. 清 page cache（需 root）
echo 3 | sudo tee /proc/sys/vm/drop_caches

# 3. 编译（当前目录就是 phase0，所以直接用 ./）
$JDK/bin/javac ./FileChannelCompensationBenchmark.java

# 4. 运行（-cp . 表示当前目录）
$JDK/bin/java -cp . \
  -XX:StartFlightRecording=filename=baseline-fileio.jfr,settings=profile \
  FileChannelCompensationBenchmark 10000 30 64 16