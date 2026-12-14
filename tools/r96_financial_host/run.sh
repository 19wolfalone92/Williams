#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
src=app/src/main/java/com/williamsbot
jar=$(mktemp --suffix=.jar)
trap 'rm -f "$jar"' EXIT
kotlinc "$src/FuturesEntryFinancial.kt" "$src/FuturesEntryCommitment.kt" "$src/FuturesCumulativeEntryFill.kt" "$src/FuturesCampaignStateStore.kt" tools/r96_financial_host/RuntimeLedgerTest.kt -include-runtime -d "$jar"
java -jar "$jar"
