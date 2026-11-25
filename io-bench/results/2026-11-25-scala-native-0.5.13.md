# io-bench: Scala Native 0.5.13 against 0.5.12 and the nightly, with and without the setjmp override

- branch: `async-io-kqueue-basepoint` at `bfa70ab0`, kqueue backend, release-fast
- machine: Apple M3 Max, Darwin 27.2.0
- date: 2026-11-25

Microseconds per op, lower is better. Five binaries from the same source: `plain` is built without
`io-poller/native/src/main/resources/scala-native/setjmp_override.S`, `override` with it. `nightly` is
0.5.13-20261114-143517b-SNAPSHOT, what the bench was linked with until now. Each binary was run 7 times at scale 1.0
for each worker count, the binaries interleaved; the figure is the median of the runs that completed, whose count is
in braces. The ratio column is 0.5.13 plain over nightly with the override; spread is (max - min) / median of 0.5.13
plain's runs.

Runs that failed, all on 0.5.12 with 4 workers: 4 of 7 without the override, 1 of 7 with it. None on the nightly or
0.5.13.

`udg-pingpong` with 4 workers has two modes on every binary, about 8 and about 14: 0.5.13 was in the slow one in 5 of
7 runs, the nightly and 0.5.12 in 2 or 3.


## 1 worker {'sn0512-plain': 7, 'sn0512-override': 7, 'nightly-override': 7, 'sn0513-override': 7, 'sn0513-plain': 7}
| scenario | sn0512-plain | sn0512-override | nightly-override | sn0513-override | sn0513-plain | 0513plain/nightly | spread% 0513plain |
|---|---:|---:|---:|---:|---:|---:|---:|
| pipe-pingpong | 3.29 | 2.86 | 2.68 | 2.15 | 2.15 | 0.80 | 9 |
| pipe-concurrent | 3.09 | 2.70 | 2.40 | 1.98 | 2.05 | 0.85 | 11 |
| pipe-stream | 5.67 | 5.33 | 5.12 | 4.62 | 4.56 | 0.89 | 14 |
| tcp-pingpong | 23.02 | 22.18 | 21.48 | 20.97 | 21.16 | 0.99 | 4 |
| tcp-concurrent | 9.33 | 8.91 | 9.04 | 7.99 | 7.95 | 0.88 | 23 |
| tcp-stream | 8.00 | 8.61 | 8.18 | 8.38 | 7.89 | 0.96 | 21 |
| tcp-connect | 62.74 | 60.91 | 60.17 | 58.59 | 58.87 | 0.98 | 16 |
| tcp-realistic | 12.04 | 11.59 | 11.04 | 10.22 | 10.25 | 0.93 | 14 |
| tcp-realistic-bulk | 2.59 | 2.56 | 2.77 | 2.49 | 2.52 | 0.91 | 14 |
| tcp-realistic-gather | 3.07 | 3.00 | 2.92 | 2.77 | 2.78 | 0.95 | 15 |
| work-realistic | 1.46 | 1.43 | 1.54 | 1.44 | 1.49 | 0.96 | 8 |
| unix-pingpong | 3.39 | 2.98 | 2.73 | 2.26 | 2.26 | 0.83 | 10 |
| unix-concurrent | 3.22 | 2.90 | 2.65 | 2.15 | 2.18 | 0.82 | 14 |
| unix-stream | 25.43 | 22.71 | 21.16 | 17.02 | 17.06 | 0.81 | 6 |
| unix-connect | 9.41 | 8.89 | 8.41 | 7.54 | 7.77 | 0.92 | 6 |
| udp-pingpong | 29.16 | 28.38 | 28.12 | 27.77 | 27.60 | 0.98 | 6 |
| udp-concurrent | 17.47 | 16.73 | 16.45 | 15.83 | 15.46 | 0.94 | 8 |
| udp-connected | 21.78 | 21.24 | 22.39 | 22.70 | 22.44 | 1.00 | 4 |
| udg-pingpong | 9.54 | 8.93 | 8.13 | 7.80 | 7.49 | 0.92 | 6 |
| udg-concurrent | 9.25 | 8.78 | 7.98 | 7.41 | 7.37 | 0.92 | 6 |
| fifo-pingpong | 5.59 | 5.02 | 4.84 | 4.28 | 4.26 | 0.88 | 5 |
| file-read | 5.37 | 4.71 | 4.24 | 3.91 | 3.84 | 0.91 | 12 |
| file-write | 14.26 | 13.14 | 12.53 | 12.02 | 12.01 | 0.96 | 22 |
| file-concurrent | 2.07 | 1.88 | 1.67 | 1.24 | 1.24 | 0.74 | 24 |
| file-open | 21.31 | 20.50 | 19.80 | 19.61 | 19.51 | 0.99 | 6 |
| blocking | 4.95 | 4.36 | 4.28 | 4.11 | 4.11 | 0.96 | 14 |
| blocking-concurrent | 1.70 | 1.69 | 1.87 | 2.04 | 2.00 | 1.07 | 55 |
| resolve | 1.04 | 1.12 | 1.04 | 0.91 | 1.00 | 0.96 | 73 |
| timer-zero | 1.30 | 1.14 | 1.06 | 0.81 | 0.81 | 0.77 | 5 |
| timers | 1.07 | 1.09 | 1.11 | 1.11 | 1.11 | 1.00 | 2 |
geomean ratio 0.913
sn0513-plain / sn0513-override geomean 1.001
sn0513-plain / sn0512-override geomean 0.881
sn0513-plain / sn0512-plain geomean 0.832


## 4 workers {'sn0512-plain': 3, 'sn0512-override': 6, 'nightly-override': 7, 'sn0513-override': 7, 'sn0513-plain': 7}
| scenario | sn0512-plain | sn0512-override | nightly-override | sn0513-override | sn0513-plain | 0513plain/nightly | spread% 0513plain |
|---|---:|---:|---:|---:|---:|---:|---:|
| pipe-pingpong | 3.52 | 3.00 | 2.67 | 2.24 | 2.17 | 0.81 | 7 |
| pipe-concurrent | 1.65 | 1.44 | 1.25 | 1.36 | 1.25 | 1.01 | 26 |
| pipe-stream | 6.33 | 5.39 | 5.16 | 4.82 | 4.56 | 0.88 | 5 |
| tcp-pingpong | 22.66 | 22.31 | 21.59 | 20.66 | 21.03 | 0.97 | 7 |
| tcp-concurrent | 7.22 | 6.28 | 6.31 | 6.36 | 6.39 | 1.01 | 12 |
| tcp-stream | 9.39 | 8.64 | 9.00 | 7.90 | 7.93 | 0.88 | 10 |
| tcp-connect | 64.53 | 63.06 | 60.14 | 57.34 | 58.59 | 0.97 | 11 |
| tcp-realistic | 6.94 | 6.46 | 6.19 | 6.11 | 6.08 | 0.98 | 15 |
| tcp-realistic-bulk | 0.72 | 0.70 | 0.73 | 0.74 | 0.69 | 0.94 | 7 |
| tcp-realistic-gather | 0.89 | 0.82 | 0.84 | 0.83 | 0.79 | 0.94 | 4 |
| work-realistic | 1.43 | 1.43 | 1.53 | 1.46 | 1.45 | 0.95 | 5 |
| unix-pingpong | 3.52 | 3.03 | 2.73 | 2.31 | 2.25 | 0.83 | 4 |
| unix-concurrent | 1.80 | 1.16 | 1.21 | 1.26 | 1.15 | 0.95 | 78 |
| unix-stream | 27.28 | 22.60 | 21.47 | 16.84 | 17.05 | 0.79 | 22 |
| unix-connect | 9.98 | 9.05 | 8.61 | 7.69 | 8.04 | 0.93 | 8 |
| udp-pingpong | 29.24 | 28.61 | 27.80 | 28.17 | 27.77 | 1.00 | 25 |
| udp-concurrent | 6.44 | 6.46 | 6.40 | 6.10 | 6.08 | 0.95 | 40 |
| udp-connected | 24.11 | 23.55 | 22.41 | 22.79 | 22.85 | 1.02 | 5 |
| udg-pingpong | 16.20 | 9.23 | 8.72 | 13.13 | 13.64 | 1.56 | 50 |
| udg-concurrent | 4.00 | 3.50 | 3.60 | 3.24 | 3.15 | 0.88 | 58 |
| fifo-pingpong | 10.44 | 10.13 | 9.81 | 10.71 | 10.77 | 1.10 | 10 |
| file-read | 5.28 | 4.66 | 4.28 | 3.94 | 3.98 | 0.93 | 14 |
| file-write | 14.87 | 16.80 | 12.95 | 11.90 | 12.42 | 0.96 | 11 |
| file-concurrent | 1.17 | 1.13 | 1.30 | 1.35 | 1.33 | 1.02 | 15 |
| file-open | 21.88 | 20.53 | 20.34 | 19.73 | 19.80 | 0.97 | 35 |
| blocking | 5.05 | 4.46 | 4.41 | 4.21 | 4.29 | 0.97 | 50 |
| blocking-concurrent | 0.96 | 0.89 | 0.94 | 0.72 | 0.81 | 0.86 | 41 |
| resolve | 1.00 | 1.06 | 1.08 | 1.02 | 1.06 | 0.98 | 40 |
| timer-zero | 1.35 | 1.20 | 1.07 | 0.82 | 0.82 | 0.77 | 8 |
| timers | 1.16 | 1.15 | 1.16 | 1.13 | 1.13 | 0.97 | 11 |
geomean ratio 0.952
sn0513-plain / sn0513-override geomean 0.996
sn0513-plain / sn0512-override geomean 0.927
sn0513-plain / sn0512-plain geomean 0.841
