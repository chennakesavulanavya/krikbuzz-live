# M3 Phase C2 — TF-94 / TF-94b Spike Report: stalled WebSocket peer

> **Correction added during C2 final verification.** §4 experiment 1 and §8 state that `session.close()` freed the blocked writer
> within about 62 ms without any interrupt. That inference is wrong: closing the session ends in `afterConnectionClosed`, which
> called `Subscriber.close()` -> `fail(CLIENT_CLOSED)`, and `fail()` then interrupted the writer unconditionally (pre-C2), which is
> what freed it (and explains the ~60 ms constant seen in all three experiments). After C2's idle-gated interrupt the same
> experiments (TF-94b-1 and -3) show the writer still blocked 10 s after the close, and `StalledPeerGraceIntegrationTest` shows it
> ends only when Tomcat's send timeout fires. The measurements in this report are unchanged; only their interpretation in §4/§8 is
> corrected. See `M3_PHASE_C2_PROTOCOL.md`.

Scope: an investigation only. No terminal frames, no `ErrorCode`/`FailureReason` change, no writer-loop change, no idle-gated interrupt, no closer join/escalation, no `terminal-grace-ms`, no change to C1/M1/M2 or accepted Phase A/B behaviour, no heartbeat, no new dependency. Nothing was staged, committed or pushed.

Labels: **[observed]** printed by a test run in this session · **[inferred]** follows from observations but not directly shown · **[not tested]**.

---

## 1. Git state

| | Initial | Final |
|---|---|---|
| Branch | `main` | `main` |
| HEAD | `37f3f68bf5057e3b63ed151cae515c206dd28142` | unchanged |
| `main` vs `origin/main` | identical | identical |
| Tracked changes | none | `MatchHub.java` (+6), `Subscriber.java` (+2) — the two seams |
| Untracked | the C2 architecture review, the Step 0 audit | those two + this report + four spike test files (below) |
| Staged | 0 | 0 |

Production code touched: **only** the two authorised package-private seams.
- `MatchHub.subscribersOf(String matchId)` — returns the match's subscribers, empty if it has no channel.
- `Subscriber.writerThread()` — returns the writer thread, or `null` before `start()`.

Test files added: `StalledPeer.java` (raw TCP WebSocket peer), `StalledPeerSpikeBase.java` (shared setup, plus a test-only `@TestConfiguration` that sets the Tomcat connector `socket.txBufSize=4096`), `StalledPeerBlockingSendSpikeTest.java` (TF-94), `StalledPeerCloseSpikeTest.java` (TF-94b). No existing test was modified.

## 2. Runtime Tomcat version [observed]

`Apache Tomcat/10.1.50 (number 10.1.50.0)`, read at runtime from `org.apache.catalina.util.ServerInfo` inside the test JVM (the server runs in-process under `@SpringBootTest`). Spring Boot 3.5.9, JDK 21, Windows 11, loopback only.

---

## 3. TF-94 — is `BLOCKING_SEND_TIMEOUT` honoured?

### Setup
- A match with an effectively endless innings (`oversLimit` 1,000,000), **3000 balls pre-recorded** with 900-character commentary (a legitimate field, max 1000) so each ball frame is **1123 bytes** [observed]. Preload rate 415–1047 balls/s on H2 and 135–178 balls/s on PostgreSQL.
- A raw `java.net.Socket` peer: receive buffer requested **1024**, effective **1024** (`getReceiveBufferSize()`), performs the HTTP upgrade by hand, reads the `hello` frame, then **never reads again**. It connects with `since=0`, so the replay generates the output.
- Server connector send buffer reduced by a test-only customizer (`socket.txBufSize=4096`). Its *effective* value was not read back; its effect is inferred from the result below.
- `krikbuzz.ws.send-stall-timeout-ms` = **1500** (this is both the value handed to Tomcat as `BLOCKING_SEND_TIMEOUT` and the application's replay-stall deadline). `outbound-queue-capacity` and `handoff-buffer-capacity` = 100,000.

### Isolating Tomcat from the application's own deadlines
The application's only deadlines are (a) a full outbound queue and (b) a replay or handoff waiting for queue space. With a queue of 100,000 and 3000 balls neither can occur. Corroboration: the failure reason was never `SLOW_CONSUMER` or `SEND_ERROR`. So the failure below is **not** caused by an application deadline.

### Saturation
Reached with the 3000 pre-recorded balls in every run; the live-recording fallback (up to 16,000 balls) was never needed. The blocked writer was identified by a 600 ms run of samples in which the writer thread was parked inside `org.apache.tomcat.websocket`. Observed state **`TIMED_WAITING`** (a timed wait), stack head `Object.wait ← SocketWrapperBase.vectoredOperation ← SocketWrapperBase.write ← WsRemoteEndpointImplServer.doWrite ← WsRemoteEndpointImplBase.writeMessagePart ← sendMessageBlockInternal` [observed, identical in every run].

How much output is needed: the offered volume was an upper bound of 3290 KB, but the peer received only **5–6 frames (5,590–6,708 bytes)** before the server tore the connection down, so the combined effective buffering (peer receive buffer 1 KB + server send path) was about 5–7 KB [observed/inferred]. Production-sized buffers were **not** tested; with autotuned kernel buffers, saturation would need far more data, but that does not change the timeout semantics being measured.

### Results [observed]

| Configured timeout | Runs | Time from the first blocked sample to failure | Subscriber failure | Writer after |
|---|---|---|---|---|
| 1500 ms (H2, focused) | 2 | 1574, 1575 ms | `CLIENT_CLOSED` | terminated |
| 1500 ms (H2, full suite) | 2 | 1571, 1582 ms | `CLIENT_CLOSED` | terminated |
| 1500 ms (PostgreSQL 16.16, full suite) | 2 | 1588, 1554 ms | `CLIENT_CLOSED` | terminated |
| 4000 ms (H2, `-Dspike.timeout=4000`) | 2 | 4041, 4064 ms | `CLIENT_CLOSED` | terminated |

Detection needs a 600 ms window and starts at the first in-send sample, so the true send start is at or slightly before that sample; the 40–90 ms excess over the configured value is consistent with that and with processing time. After failure: `subscribersRegistered=0`, channel removed, and a healthy client on the same match still received 3 new balls in order (the dispatcher was unaffected) in every run.

### Client side after resuming to read [observed]
`end=EOF`, 5 frames (6 in some runs), **no close frame**, no reset exception, observed within 4–15 ms of resuming. The connection was closed without a WebSocket close frame ever reaching the client.

### Conclusion for TF-94
**`BLOCKING_SEND_TIMEOUT` was honoured**, even though the property is set on the native session during `afterConnectionEstablished`, after the session already exists: failure arrives at about the configured value, scales with it (1.5 s → 1.57 s, 4 s → 4.05 s), and is far below Tomcat's own default [observed; the default itself was not looked up]. The writer's timed wait (`TIMED_WAITING`) is consistent with that.

Notable: the application saw **`CLIENT_CLOSED`**, not `SEND_ERROR`. Mechanism [inferred, not shown in a stack trace]: on the timeout, Tomcat tears the session down and our `afterConnectionClosed` runs `Subscriber.close()` before the writer's own exception reaches `writeLoop`, so `CLIENT_CLOSED` wins the first-failure-wins race.

---

## 4. TF-94b — closing a blocked session

### Setup
Same blocked-writer situation, but `send-stall-timeout-ms` = **60,000** so neither our deadline nor Tomcat's timeout can end the send inside the 10 s observation windows. Three separate experiments, each with its own match and peer:

| # | Action |
|---|---|
| 1 | `subscriber.closeSink(...)` alone, on a test virtual thread — what the hub's closer thread runs, **without** `fail()`, so the writer is **not** interrupted |
| 2 | `writerThread().interrupt()` alone — no close |
| 3 | `subscriber.fail(SLOW_CONSUMER)` — today's production path: unconditional writer interrupt + asynchronous close |

### Results [observed; H2 and PostgreSQL agree]

| Question | 1: session close only | 2: interrupt only | 3: `fail()` (today) |
|---|---|---|---|
| Did the action return/block? | `session.close()` **returned after 61–62 ms** (did not block) | interrupt is non-blocking | `fail()` returns immediately |
| Writer terminated? | **yes**, within the 62 ms | **yes**, after 60–62 ms | **yes**, after 60–62 ms |
| Subscriber cleaned up? | yes: unregistered, channel removed | yes | yes |
| Failure reason | `CLIENT_CLOSED` | `CLIENT_CLOSED` | `SLOW_CONSUMER` |
| Client observation | EOF, 5–6 frames, **no close frame** | EOF, 5 frames, **no close frame** | EOF, 5 frames, **no close frame** |
| Dispatcher unaffected? | yes (healthy client got 3 balls) | yes | yes |

In experiment 2 the interrupt did two things: it freed the writer, **and the connection was torn down** (the application then saw `CLIENT_CLOSED`, again from `afterConnectionClosed`, the same inferred mechanism). So **interrupting a writer that is inside a send is not a harmless wake-up: it destroys the connection** — empirical confirmation of risk R1 in the architecture review, and justification for the idle-gated wake-up (never interrupt during a write).

A consistent **≈60 ms** appears in all three experiments (61–63 ms for the action, writer end at 60–62 ms). Its cause was not investigated [unexplained].

---

## 5. Writer-thread lifecycle observations
- A virtual writer thread can be inspected with `getState()` and `getStackTrace()` through the new accessor; this worked for parked virtual threads in every run. `Thread.getAllStackTraces()` was not used.
- A blocked writer sits in a **timed** wait inside Tomcat's blocking write path; the timed wait is what enforces the send timeout.
- `Object.wait` there is interruptible: an interrupt ends the writer in about 60 ms.
- In every experiment the writer terminated. After each test's cleanup (peer socket closed, subscriber closed) no writer remained alive within the 8 s limit; the test asserts this (`leaked blocked writer thread`), and it never fired.

## 6. Client-side closure observations
In every observation of a stalled, torn-down connection (TF-94 and TF-94b, H2 and PostgreSQL) the client saw **EOF with no WebSocket close frame**; none showed a reset exception or a still-open connection. Whether the server *attempted* a close frame is not observable from the peer, but none arrived — even in experiment 1, where `session.close()` was called while the peer was not reading.

## 7. Was `BLOCKING_SEND_TIMEOUT` honoured?
**Yes** [observed], at Tomcat 10.1.50, loopback, with the property set after session establishment. See §3.

## 8. Did session closure release a blocked writer?
**Yes** [observed]. `session.close()` returned in about 62 ms and the blocked writer ended within that time, without any interrupt. (Interrupting the writer also freed it, and `fail()` — interrupt plus close — behaved the same.)

---

## 9. Limitations, variability, unresolved questions
- **One environment:** Windows 11, JDK 21, Tomcat 10.1.50, loopback. Linux and real networks were not tested; socket-buffer behaviour differs.
- **Small buffers by construction:** receive buffer 1 KB and a connector send buffer set to 4 KB. The effective server send-buffer size was not read back. Default kernel buffers would need far more data to saturate.
- **Fully stalled peer only.** A slow-but-reading peer, or a peer that stops reading mid-frame, was not tested. A terminal frame or close frame to a *healthy* peer was not exercised (nothing like it exists yet).
- **Mechanism inferences** (`CLIENT_CLOSED` ordering, why interrupt tears the connection down) come from outcomes, not from stack traces or Tomcat source.
- **The ≈60 ms constant** is unexplained.
- **Variability:** failure time 1554–1588 ms for a 1500 ms setting and 4041–4064 ms for 4000 ms; the stalled client received 5 or 6 frames (5,590 or 6,708 bytes) depending on the run. Outcomes (honoured, writer ends, EOF without close frame, dispatcher unaffected) were identical in all runs.
- **Blocked-writer detection** is a sampling heuristic (parked in `org.apache.tomcat.websocket` for 600 ms). It identified the situation consistently and the run always ended in a failure after the expected time, but it is not a proof of a particular frame boundary.
- **Cost:** the five spike tests add about 55 s to the suite (more on PostgreSQL because of the preload: 135–178 balls/s).
- The system property `-Dspike.timeout` exists only for the control run; the default is 1500.

## 10. Recommendations for C2's grace and escalation design (evidence-based)

1. **Idle-gated wake-up is justified.** Interrupting a writer that is inside a send tears the connection down with no close frame (§4, experiment 2). Keep D2: never interrupt during a write. This is the strongest finding.
2. **The closer's escalation can be `session.close()` alone.** It returns promptly (~62 ms here) and frees a blocked writer. The extra writer interrupt in the design is unnecessary and, if it happens mid-write, abrupt; drop it or keep it strictly after the close.
3. **A stuck writer is already bounded by the Tomcat send timeout**, and the property is honoured. So a leaked writer is bounded by `send-stall-timeout-ms` (5000 in production) and the writer-leak risk (Q1) is smaller than feared for a fully stalled peer.
4. **`terminal-grace-ms` default 1000 is safe.** Since `close()` cannot hang on a blocked writer, the grace only protects the "terminal frame before close" ordering for a *healthy* writer. It must stay well below `send-stall-timeout-ms`; 500–1000 ms is reasonable. Not measured: how long a terminal write to a healthy peer takes, which is expected to be microseconds to milliseconds.
5. **A terminal frame to a genuinely stalled peer is undeliverable** — not even a close frame arrived — and a stalled peer eventually shows up as `CLIENT_CLOSED` via Tomcat's own teardown. This confirms the D1 stance: terminal frames are advisory and the close code is authoritative; the `CLIENT_CLOSED`-means-no-frame mapping already covers this path.
6. **Do not rely on `SEND_ERROR` for stalled peers.** In every observed case the failure arrived as `CLIENT_CLOSED` (or `SLOW_CONSUMER` when our own deadline fired). Tests for C2 should not expect `SEND_ERROR` for a stalled TCP peer.
7. **Q1 is answered:** the property is honoured and `close()` frees a blocked writer. Treat the 4000 ms control run as a one-off confirmation, and re-run these tests if the Tomcat version changes.
8. **Housekeeping decision for you:** keep the five spike tests in the regular suite (about 55 s) or move them behind a profile or tag later.

---

## 11. Regression results (actual)

| Run | Result |
|---|---|
| `StalledPeerBlockingSendSpikeTest` (focused, H2) | 2/2 pass |
| `StalledPeerBlockingSendSpikeTest` with `-Dspike.timeout=4000` (H2) | 2/2 pass |
| `StalledPeerCloseSpikeTest` (focused, H2) | 3/3 pass |
| Full H2 `mvn verify` | **124 tests, 0 failures, 0 errors, 0 skipped**, `BUILD SUCCESS` |
| Full PostgreSQL 16.16 (fresh `krikbuzz_test`), `mvn test` | **124 tests, 0 failures, 0 errors, 0 skipped**, `BUILD SUCCESS` |

124 = the previous 119 + 5 new spike tests; the 119 existing tests were not modified.

## 12. Confirmation
No terminal-frame, `ErrorCode`, `FailureReason`, writer-loop, closer, configuration, C1/M1/M2, heartbeat or dependency change was made; nothing was staged, committed or pushed.
