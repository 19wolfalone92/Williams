#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
src=app/src/main/java/com/williamsbot
jar=$(mktemp --suffix=.jar)
trap 'rm -f "$jar"' EXIT
kotlinc "$src/WilliamsClosedBarPolicy.kt" "$src/Tc2AdaptiveBarChoiceCore.kt" "$src/FuturesStopTrailPolicy.kt" "$src/Tc2StopDecisionCore.kt" tools/r96_stop_core/StopCoreRunner.kt -include-runtime -d "$jar"
java -jar "$jar" "$1"
