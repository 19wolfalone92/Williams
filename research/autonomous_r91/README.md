# Williams bounded autonomous qualification — R91

Research-only. This package never calls a trading client, never changes the approved
15-symbol production universe, and cannot authorize orders, STOP changes or a release.
The replay is the existing Python simulator on a fixed historical subset/portfolio,
not Android, exchange settlement or a live strategy. A negative outcome stays negative.

## Identity and reproduction

Baseline tree `f8cc9581f28883131fb42b11f6d3eafad5fc5aad` (R90). To reproduce,
restore the exact R90 source tree via the R88 pack and R90 patch, apply the R91
research-only patch, create a local commit and verify the resulting tree against the
R91 evidence manifest. Commit IDs of reconstructed local trees are not historical
remote commit IDs. No changes outside `research/autonomous_r91/` are allowed.
Python environment used: Python 3.13, numpy 2.3.5, pandas 2.2.3, requests 2.32.5
(see environment receipt for exact installed versions). Git and the existing Python
project dependencies are required. No dependency download or Android SDK assumed.

From the clean dedicated checkout, with approved R85 original bundles in an external directory:

```sh
python -m unittest -v research.autonomous_r91.test_engine
TREE=$(git rev-parse 'HEAD^{tree}')
# independently compare TREE with the pinned R91 receipt before invoking the runner
python -m research.autonomous_r91.engine run --plan plan.json \
  --expected-tree "$TREE" --originals /absolute/originals --out /absolute/new-r91-run
# alternative separate all-15 plan, same time/cost parameters; never sum sub-portfolios:
python -m research.autonomous_r91.engine run --plan plan_15.json \
  --expected-tree "$TREE" --originals /absolute/originals --out /absolute/new-r91-all15
```

The `run` entry point bounds each subprocess, clears credential environment variables,
uses a new HOME, verifies the clean Git tree and paths, executes the pinned data audit,
replay, seal, and independent reviewer, and generates a fail-closed role decision and
next hypothesis queue. No arbitrary shell or LLM action execution. OS-level network
isolation is not established by this tool; use a network-disabled external sandbox for
stronger isolation. The code only uses saved data and the original embedded exchangeInfo
snapshot. The data audit can fail before replay. A timeout is not a successful run.

The initial R91 historical experiment was executed as individual pinned stages before
this runner was completed. The standalone review entry point was exercised on actual
sealed results, separately from the simulator. The end-to-end wrapper is supplied but
not re-run merely to duplicate that experiment. Synthetic negative controls qualify
only research tooling. They are never represented as historical results or JUnit.

For independent review of a completed run, use a separate exact local checkout:

```sh
python -m research.autonomous_r91.engine seal --expected-tree "$TREE" \
  --plan plan.json --raw /absolute/run/raw --audit /absolute/run/input/audit.json \
  --out /absolute/independent-seal.json
# Pin the printed seal digest in an external receipt before review; seal alone cannot
# establish provenance of results created before sealing.
python -m research.autonomous_r91.engine review --expected-tree "$TREE" \
  --plan plan.json --raw /absolute/run/raw --audit /absolute/run/input/audit.json \
  --seal /absolute/independent-seal.json --seal-sha EXPECTED_SHA256 \
  --out /absolute/new-independent-review
```

## Boundaries

Seven roles are separate logical duties, not independently authenticated human or LLM
agents. Reviewer is a separate implementation and process, with no simulator imports.
No reviewer can grant trading authority. The implementation and evidence require a
separate authorized external reviewer before any promotion. No service is running
persistently; the runner terminates after its fixed experiment list. New hypotheses
are queued, not automatically deployed or tuned. All failures and incomplete scopes
are retained. Neither two-month plan is a virgin out-of-sample test. Historical
exchange filters, true execution/latency, mark-price M1/tick ordering, signed STOP,
actual Android XML, natural LONG/SHORT cycles and R79 original journals remain
separate qualification requirements.
