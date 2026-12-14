#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
src=app/src/main/java/com/williamsbot
kotlinc "$src/WilliamsClosedBarPolicy.kt" "$src/Tc2AdaptiveBarChoiceCore.kt" "$src/FuturesStopTrailPolicy.kt" "$src/Tc2StopDecisionCore.kt" tools/r102_stop/StopReplayHost.kt -include-runtime -d "$1"
