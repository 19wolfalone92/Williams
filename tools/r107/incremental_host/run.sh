#!/bin/bash
# Host-only harness; real math classes, extracted pure helpers, minimal JUnit assertion substitutes. Not Gradle/JUnit instrumentation.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
H=tools/r107/incremental_host; M=app/src/main/java/com/williamsbot; T=app/src/test/java/com/williamsbot/IncrementalWilliamsMathTest.kt
D=$(mktemp -d); trap 'rm -rf "$D"' EXIT
javac -d "$D" "$H"/org/junit/*.java
kotlinc "$M/WilliamsExactAo.kt" "$M/IncrementalWilliamsMath.kt" "$H/Extracted.kt" "$H/Runner.kt" "$T" -cp "$D" -include-runtime -d "$D/host.jar"
java -Xmx512m -cp "$D/host.jar:$D" com.williamsbot.RunnerKt
