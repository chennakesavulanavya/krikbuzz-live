# M3 Phase C2 — Terminal error frames and safe subscriber termination

Scope: structured, best-effort terminal `error` frames before a server-initiated WebSocket close, plus bounded,
race-free termination of a failed subscriber. C1 (`since_ahead`) is unchanged. No heartbeat (C3).

## Public error frames

Always `{"type":"error","code":…,"message":…,"retry":…,"closeCode":…}`, exactly in this field order:

| code | message (fixed) | retry | closeCode | internal reasons |
|---|---|---|---|---|
| `slow_consumer` | client is not keeping up with the feed | true | 1013 | `SLOW_CONSUMER`, `BUFFER_OVERFLOW` |
| `feed_error` | the live feed is temporarily unavailable | true | 1011 | `FEED_ERROR` (dispatcher death) |
| `server_shutdown` | server is shutting down | true | 1001 | `SHUTDOWN` (hub shutdown, replay-thread interruption) |
| `internal_error` | internal server error | true | 1011 | `INTERNAL`, `START_FAILED` |
| `since_ahead` (C1, unchanged) | since is ahead of the server's last sequence | false | 4409 | n/a (sent by the handshake handler, adds `serverLastSeq`) |

`invalid_message` is not emitted: inbound 1009/1003/transport-error closes stay close-only.
Messages are constants; no exception text, SQL, paths or identifiers are ever included.

Close frames are unchanged: `BUFFER_OVERFLOW` still closes `1013 overflow`; `SLOW_CONSUMER` `1013 slow_consumer`;
`SEND_ERROR`/`FEED_ERROR`/`INTERNAL`/`START_FAILED` `1011 internal`; `SHUTDOWN` `1001 server_shutdown`.
`SEND_ERROR` (a real socket-write failure) and `CLIENT_CLOSED` carry **no** frame: the socket is broken or gone.
`hello` is still the first frame; no `ball` follows a terminal frame.

## Semantics (best effort)

* The frame is advisory. A client must treat the close code as authoritative and its own `since` cursor as the recovery path.
* **Writer-owned.** Only the subscriber's single writer thread ever calls `sink.write`, including the terminal frame
  (C1's frame is the one exception: no writer exists yet, so the handler sends it directly).
* **First failure wins.** `fail()` is idempotent under the subscriber lock: one terminal frame, one failure callback,
  one closer action, one unregister/channel-removal (done before the closer starts, so a throwing close cannot skip it).
* **Idle-gated wake-up.** The writer sets `idle` under the lock before `take()` and clears it (then clears any stale
  interrupt) right after. `fail()` interrupts the writer only while `idle`, decided under the same lock, so an interrupt is never
  delivered during `sink.write`. Interrupting a send mid-flight destroys the connection with no close frame (TF-94b).
* **Terminal slot.** `fail()` stores the pre-encoded frame before publishing `FAILED`. The writer, after leaving its loop,
  writes it once unless its last write already failed. A failing terminal write is logged and swallowed: no second failure
  callback, closing proceeds.
* **Close escalation.** The closer thread waits for the writer at most `terminal-grace-ms` (only if the writer `isAlive()`;
  a never-started writer is never joined), then calls `session.close()`. The writer is **never interrupted after the
  grace expires**. Closing the session does *not* free a writer that is parked inside a blocking send: that writer ends
  when Tomcat's send timeout (`send-stall-timeout-ms`) fires. Its lifetime after a stall is therefore bounded by
  `send-stall-timeout-ms` (default 5000), not by the grace. The subscriber itself is unregistered and its channel
  removed immediately, independent of the writer.
* An unexpected external interrupt of an idle writer (state not `FAILED`) fails the subscriber as `INTERNAL`.
  Interruption of the *replay* thread remains `SHUTDOWN`.

## Configuration

`krikbuzz.ws.terminal-grace-ms` (default 1000). Valid: `0` or `0 < grace < send-stall-timeout-ms`; otherwise startup
fails with an `IllegalStateException` naming the property. `0` preserves the pre-C2 behaviour exactly: unconditional
writer interrupt, no terminal frame, no join, immediate close. Binding is through the canonical record constructor
(`@ConstructorBinding`), verified under the real Spring context (`TerminalGrace*BindingTest`); the old 7-argument
constructor remains and yields the default.

## Evidence and limits (Tomcat 10.1.50, Windows 11, JDK 21, loopback; TF-94/TF-94b, see `M3_PHASE_C2_TF94_SPIKE_REPORT.md`)

* `BLOCKING_SEND_TIMEOUT` is honoured; the writer of a stalled peer sits in `TIMED_WAITING` inside `SocketWrapperBase.vectoredOperation`.
* A stalled peer usually shows up as `CLIENT_CLOSED` (Tomcat tears the session down first), **not** `SEND_ERROR`.
* **Correction (C2 verification).** The spike originally concluded that `session.close()` frees a blocked writer in about
  62 ms. That was confounded: closing the session triggers `afterConnectionClosed`, then `Subscriber.close()`, then the
  pre-C2 unconditional writer interrupt, which is what freed the writer. With C2's idle-gated interrupt, a real session
  close leaves a blocked writer in place until the send timeout (`StalledPeerGraceIntegrationTest`: session closed at
  585 ms for a 500 ms grace, writer still blocked, writer ended about 3.1 s after the failure when the 4000 ms send
  timeout fired, no interrupt observed). `session.close()` itself returns promptly (about 60 ms).
* **A stalled peer is not promised a terminal or close frame**; it may see only EOF. Only a fully stalled peer on loopback was tested.

## Tests

`ErrorFrameTest` (exact envelopes, mapping, close-code compatibility, C1 byte compatibility),
`WsPropertiesTerminalGraceTest`, `TerminalGrace{Default,Override}BindingTest`, `TerminalFrameTest` (writer-only writes,
one frame under 8-way concurrent failures, no write on an interrupted thread, take/interrupt race, grace 0 legacy,
grace expiry without interrupt, never-joined NEW writer, failed terminal write, isolation, leak checks),
`ShutdownFrameIntegrationTest` (real socket: `server_shutdown` frame then close 1001).
Added in the final verification: `HubShutdownStuckWriterTest` (real `MatchHub`, a writer that stays stuck and a sink
that ignores `close()`: close after the grace, no interrupt, immediate unregistration, unrelated subscribers and matches
unaffected, `hub.shutdown()` returns promptly, `server_shutdown` frame then 1001 for healthy subscribers),
`StalledPeerGraceIntegrationTest` (real Tomcat session and stalled peer: the application closes the session after the
grace, the writer is not interrupted, no assertion about what the peer receives), `HubStartFailureTest` (`START_FAILED`
through the real subscribe path: a writer that cannot start is never joined, a replay thread that cannot be created gives
an `internal_error` frame, no orphan subscriber, channel or dispatcher, a healthy subscriber of the same match is
untouched) and `WsThreadLeakSuiteTest` (runs last; asserts no `ws-sub-*`, `ws-close-*` or `ws-dispatch-*` thread remains,
using a JDK thread dump because virtual threads are invisible to `Thread.getAllStackTraces()`).

## Limitations
* A writer blocked in a send to a stalled peer stays blocked until `send-stall-timeout-ms` (see above). The architecture
  decision not to interrupt after the grace is kept; shortening the send timeout shortens that window.
* Only a fully stalled loopback peer on Windows 11 / Tomcat 10.1.50 / JDK 21 was tested; a slow-but-reading peer and
  other platforms were not.
* The stalled-peer test needs the socket buffers to saturate (about 20 s of setup) and skips nothing: it fails loudly if
  they cannot be saturated.
