# Review evidence

[Documentation index](../README.md) · [PARITY.md](../../PARITY.md)

Recorded outputs of the validation tools. Each file describes the commit that
added or last changed it; CI produces fresh copies as run artifacts.

| File | Produced by | Contents |
| --- | --- | --- |
| [ParitySummary.json](ParitySummary.json) | `python3 scripts/check-parity-contracts.py --strict --junit '*/build/test-results/**/*.xml' --summary …` after a full `./gradlew test` | Inventory status counts, certified rows, contract and test counts, the number of distinct tests that passed and that failed or were skipped in the JUnit reports (a parameterized test counts once). The only source of the numbers in PARITY.md |
| [CoverageSummary.json](CoverageSummary.json) | The `coverage-summary.json` artifact of a CI run (`scripts/coverage-summary.py`) | Line, branch and method coverage: JVM modules across every JVM suite including end-to-end, and `socketio-android` under Robolectric. The tables below quote it |
| [ApiParitySummary.json](ApiParitySummary.json) | `python3 scripts/check-api-parity.py --upstream <socket.io checkout> --summary …` | How the public JavaScript API maps to Kotlin, per surface and status. The tables below quote it |
| [JavaUpstreamTriage-Stage1-2026-09-25.csv](JavaUpstreamTriage-Stage1-2026-09-25.csv), [JavaUpstreamTriage-Stage2-2026-09-25.csv](JavaUpstreamTriage-Stage2-2026-09-25.csv) | The Jev runs described in [the triage report](../UpstreamIssueTriage-2026-09-25.md) | Jev's classification of every socket.io-client-java / engine.io-client-java issue and PR, and its evaluation of 350 candidates and fork changes against this client. Model estimates, not proof |
| [DecoderDifferential.json](DecoderDifferential.json) | `bash scripts/test-parser-parity.sh <socket.io checkout> …` | Pinned JavaScript parser vs. this codec: 5,000 valid packets, 29 malformed or non-canonical headers, 1,000 packets in each encode direction, and every difference found |

The live validator inputs are
[JavaScriptTestInventory.csv](../JavaScriptTestInventory.csv) and
[JavaScriptParityContracts.json](../JavaScriptParityContracts.json); CI checks them
on every run, so they cannot drift from the tests.

## Coverage in numbers

From the validators and coverage reports of CI run
[52488402613](https://github.com/kaeferfreund/socket.io-client-kotlin/actions/runs/52488402613).
CI regenerates them on every run; coverage varies by a few lines between runs.

### Code coverage (Kover)

| Scope | Lines | Branches | Methods |
| --- | ---: | ---: | ---: |
| JVM modules, every JVM suite including end-to-end | 97.4&nbsp;% (3 695/3 795) | 84.4&nbsp;% (2 703/3 203) | 92.7&nbsp;% (870/939) |
| `socketio-android` under Robolectric | 92.1&nbsp;% (281/305) | 74.7&nbsp;% (121/162) | 87.1&nbsp;% (81/93) |

The Android numbers leave out the emulator tests, which Kover cannot measure. Most
uncovered branches are defensive: nullable fallbacks, copy-builder defaults and
cases the parser already rules out.

### JavaScript coverage

| What | Covered | Evidence |
| --- | --- | --- |
| Upstream runtime tests (`socket.io-client`, `engine.io-client`, both parsers) | **252 of 297** ported with passing Kotlin tests; the other 45 are browser/Node-only (33), WebTransport (11) or a JavaScript-only API (1) | [PARITY.md](../../PARITY.md), [ParitySummary.json](ParitySummary.json) |
| Public JavaScript API (`io()`, `Socket`, `Manager`, Emitter methods, all options) | **99 of 100** applicable members: 76 with the same name, 23 in a Kotlin form; missing: a custom `parser`. 5 members are Node/browser-only or deliberately left out (`rejectUnauthorized`) | [JavaScriptApiMapping.json](../JavaScriptApiMapping.json), [ApiParitySummary.json](ApiParitySummary.json) |
| Parser behaviour | 0 differences to the pinned JavaScript parser over 5,000 valid, 29 malformed and 2 × 1,000 encoded packets | [DecoderDifferential.json](DecoderDifferential.json) |
