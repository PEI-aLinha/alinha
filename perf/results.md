# NFR16 performance results

Source: [`k6/smoke.js`](k6/smoke.js), run as described in [`README.md`](README.md). NFR16 asks for p95 < 500 ms on
reads and < 2 s on the assessment submit with 50 concurrent users.

This file is empty on purpose. Fill one row per run; a row without a run stays blank.

## Results

| Date (UTC) | Commit | p95 reads, target < 500 ms | p95 submit, target < 2000 ms | NFR16 | Run notes |
|---|---|---|---|---|---|
| _not run yet_ | | | | | |
| | | | | | |

`NFR16` is `pass` only when both thresholds passed in that run (k6 exit code `0`).

## How this was measured

One line per row: the machine (CPU/RAM), any `PERF_*` override, whether `./scripts/reset-demo.sh` ran before it, and
the two summary lines from k6 verbatim, e.g. `http_req_duration{kind:read}: p(95)=…` and
`http_req_duration{kind:submit}: p(95)=…`. Paste what the run printed; never fill this in from an estimate or a
previous run.
