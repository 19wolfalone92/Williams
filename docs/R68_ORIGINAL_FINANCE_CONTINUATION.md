# R68 original financial inputs — bounded test integration

Base: `15b70555025e96b5ae7105c309020fb34bd5a020` on the existing PR #278 branch.

The existing isolated Android transport now has the original 1m Mark Price
responses required by the production UTC-day baseline adapter. The existing
causal ledger, REST income projection and private account events can apply
original public funding records. These are test components in `testShared` and
`androidTest`; production strategy, risk, account, version and signer code is
unchanged. This is not a new exchange transport or a live Binance test.

## Source identity

Original package: SHA-256
`fd3478441ccba140b71a024652bb701d6b9eefa1ec224c91748b5ef4c8654060`.
It was retained by R68 before executor loss. Its raw JSON response bytes are
preserved inside deterministic gzip files, without rewriting the responses.

| Input | Records | SHA-256 of decompressed original bytes |
|---|---:|---|
| Public Mark Price 1m, 15 symbols | 43,200 | `93abdf6006b7c1e2c8d1418f854df6da0c210fea08114e1e5a73c38435589451` |
| Public funding records, 15 symbols | 90 | `f46ddea60bdc3e31fd749ccd15e132b0be924e5815dd28865b29e1a3bae78750` |

Coverage: `[2024-11-26T00:00:00Z, 2024-11-28T00:00:00Z)`.
All 8,640 overlapping M5 Mark Price candles in the two existing replay cases
must equal independent Decimal aggregation of these M1 originals.

## Model semantics and fences

- The host and Android loader both verify raw source SHA-256. No signal,
  direction, readiness flag, order or position is added to the market fixture.
- Complete M1 OHLC becomes visible only after its close. No M1 contract trades
  or depth are invented; entry/STOP matching still uses the existing paired M5
  contract/mark observations, with the original within-bar admission fence.
- Public rate, mark and exact millisecond timestamps drive modeled payments:
  `-signed_position_amount * funding_mark * funding_rate`, rounded to eight
  decimal places with HALF_UP. This is an explicit test accounting convention,
  not a claim about a private Binance receipt or its rounding.
- A settlement at a market boundary applies to the position held immediately
  before that boundary's modeled fills. A settlement at `boundary + 1 ms` is a
  separate later event. The original source includes such timestamps.
- Funding inputs for flat symbols are consumed without an income receipt.
  Conflicting duplicates and backdated mutations fail. Exact duplicates cannot
  charge twice or generate another private event.
- Settlement plus a coincident market boundary commits atomically. A malformed
  portfolio batch restores wallet, orders, positions, income, journals,
  identities, replay clock and queued private frames.
- Funding is exposed as `FUNDING_FEE` in income and account events; it is never
  inserted into userTrades or relabeled as realized trade profit.

## Validation and remaining acceptance

Local host JUnit tests cover the existing ledger/peer/session and new original
input/funding cases. Python tests independently compare original M1 to M5,
preserve the 90 funding inputs and reject altered bytes. Full Python regression
and actual Android compilation/results are tracked separately in the session
evidence; host tests alone cannot establish Android execution.

The previous build 5496 API33–36 scanner artifacts contain 198 unique observed
cases. Its four causal lifecycle probes reached natural readiness and accepted
orders, but have no fills or completed campaigns. The original ETH BUY level
first crosses about 524 minutes after its ACK; the other three accepted levels
do not cross in the remaining original tape. Do not repeat these observations
as successful lifecycle evidence.

Build5498 additionally exposed a protocol race in R44-119: the Android
constructor observed a newly created but still empty clock-release file and
failed at JSON parsing before runtime startup. The host now writes a temporary
release file and renames it after completion; Android publishes its readiness
marker the same way. PID/case/epoch identity, 15-second alignment, one-second
continuity and fail-closed behavior are unchanged. Regression tests exercise
destination creation, half-written bytes and interrupted preparation. The
existing workflow repeats only the R44-119 window that was interrupted;
completed R44-079 negative evidence is retained, not relabeled as success.

The completed two-year diagnostic replay (Actions 46709190096) remains negative:
U net -1770.9197894554663 USDT, T net -1780.5552746092108 USDT, on 5000 research
capital. It is not final C-U/C-T or Android qualification. Full automatic LONG
and SHORT campaigns, signed Demo STOP/recovery, STOP25/15 and full economic
acceptance remain open. Keep PR draft/unmerged and main unchanged.
