---
type: Report
title: "CBOR + MUX findings"
---

# CBOR + MUX findings

Scope: I read the full source of the CBOR codec support files (`CborWriter.java`,
`CborDiagnostic.java`, `CborDecoder.java`, `CborException.java`, `CborUnderflowException.java`) and
the network-mux files not already reviewed by the orchestrator (`MuxChannel.java`, `SduHeader.java`,
`StreamBearer.java`, `MiniProtocolId.java`, `MuxBearer.java`, `MuxException.java`). `CborReader.java`
and `Mux.java` were read only for cross-reference (reachability of `receiveItem`, protocol-id
allow-listing, `MAX_NESTING_DEPTH`) and are NOT re-reported per instructions. I traced the untrusted
`receiveItem()` scan path from the wire (`Mux.ingressLoop` → `MuxChannel.deliver` → the Leios demo
responders that call `receiveItem`).

---

### [HIGH] `MuxChannel.scanItem` is unbounded recursive CBOR — remote StackOverflow DoS on the follow/relay path
- **ID:** MUX-6
- **Location:** `network-mux/.../MuxChannel.java:329` (`scanItem`), `:400` (`scanUntilBreak`), reached
  via `:299` (`receiveItem`) → `:323` (`cborItemLength`). Callers on the untrusted path:
  `network-protocols/.../leios/demo/DemoLeiosNotifyServer.java:59`,
  `.../demo/DemoLeiosFetchServer.java:64`, `.../demo/LeiosEbFollower.java:137/153/182`,
  `node-app/.../NodeFollower.java:516`, `node-app/.../leios/LeiosFollowMain.java:332/397/436`.
- **Category:** wire-parsing/DoS
- **Confidence:** high
- **Description:** `receiveItem()` finds the CBOR item boundary with `scanItem`, a **mutually
  recursive** descent (`scanItem`→arrays/maps/tags→`scanItem`; `scanUntilBreak`→`scanItem`) with
  **no depth limit**. A peer can send a deeply-nested-but-tiny item — e.g. N nested single-element
  arrays, `0x81 0x81 0x81 …` at 1 byte per nesting level, or nested tags `0xC0 0xC0 …` — that fits
  comfortably under the channel's reassembly cap yet drives `scanItem` recursion to N frames. The
  Leios channels (ids 16–19) that use `receiveItem` fall to the default `MAX_MESSAGE_BYTES` = 16 MiB
  cap (`ingressCapFor`, `:74`), so N can be ~16 million levels; a JVM virtual thread's stack blows
  well before that (tens of thousands of frames). This is exactly the failure mode the CborReader
  author already fixed for the `receive()`/`skipValue()` path: `CborReader.skipValue()` was rewritten
  to be *iterative* with a `MAX_NESTING_DEPTH` cap precisely because "a recursive skip blew the JVM
  stack on a hostile deeply-nested structure — a StackOverflowError that, as an Error, escaped the
  `catch (RuntimeException)` guards in the follower/server loops and could kill the node"
  (`CborReader.java:278-286`). `scanItem` is a second, un-hardened copy of that logic still live on
  the wire. The `StackOverflowError` is an `Error`, so it bypasses the `catch (MuxException)` in
  `DemoLeiosNotifyServer.serve` (`:68`) and the `catch (RuntimeException)` in `Mux.ingressLoop`,
  escaping the serving/ingress virtual thread entirely.
- **Impact:** A single N2N peer that reaches a Leios responder (wired in `NodeFollower` and the relay
  `N2nResponders`) can crash the serving thread — and, since the `Error` escapes the ingress catch,
  potentially the mux ingress loop — with a few hundred KB of nested CBOR. Remote, pre-application
  DoS on the relay/follow path. The provisional Leios ids are admitted on N2N bearers today
  (`Mux.N2N_PROTOCOLS` = {…,16,17,18,19}).
- **Recommendation:** Rewrite `scanItem`/`scanUntilBreak` as an iterative scan with an explicit
  heap work-stack and a nesting-depth cap, mirroring `CborReader.skipValue()` (reuse
  `MAX_NESTING_DEPTH`). Alternatively route `receiveItem` through a hardened boundary-finder shared
  with `CborReader`. As a stopgap, add a depth argument to `scanItem` and throw `MuxException` past a
  bound (say 1<<16) so the failure is a catchable teardown, not a StackOverflowError.

---

### [LOW] `scanItem` treats an unsigned 64-bit string length as a signed `long` — can mis-terminate / wedge the Leios channel
- **ID:** MUX-7
- **Location:** `network-mux/.../MuxChannel.java:363-367` (ai==27 → `arg = beLong(b,p,8)`),
  `:372-375` (major 2/3 `long e = p + arg`).
- **Category:** wire-parsing/DoS
- **Confidence:** medium
- **Description:** For a byte/text string whose length is encoded with additional-info 27 (8-byte
  argument), `beLong` returns a *signed* `long`. A length ≥ 2^63 (top bit set, e.g.
  `0xFF_FFFF_FFFF_FFFF_FF`) becomes a negative `arg`, so `e = p + arg` is `< p` (and `< limit`),
  and `scanItem` returns `(int) e` — a value below `readPos`. `cborItemLength` then yields a negative
  length, `receiveItem`'s `len > 0` guard (`:305`) fails, and the channel silently waits forever
  (never completes, never errors). A length in `(Integer.MAX_VALUE, 2^63)` yields a huge positive
  `e > limit`, correctly returning -1 (wait for more), which combined with the reassembly cap is
  benign. So the concrete risk is a wedged Leios channel on a crafted 8-byte length, not memory
  unsafety (the array copy in `receiveItem` never runs on a negative len). Contrast the canonical
  `receive()` path, which uses `CborReader` with proper overflow-safe length handling.
- **Impact:** A malicious/buggy peer can hang a Leios `receiveItem` loop (one serving thread parked
  indefinitely) with a single frame. Bounded to the demo Leios responders; not memory corruption.
- **Recommendation:** In `scanItem`, reject `arg < 0` or `arg > (limit - p)` for string majors with a
  `MuxException` (fatal framing violation → teardown), and generally treat `arg` as unsigned
  (`Long.compareUnsigned`) before using it as a length. Consumers should never map an unsigned
  length onto a signed comparison silently.

---

### [INFO] `append()` grow loop uses `int` doubling (`cap <<= 1`) — safe today, fragile if a cap approaches 2^30
- **ID:** MUX-8
- **Location:** `network-mux/.../MuxChannel.java:441-445`.
- **Category:** wire-parsing/DoS
- **Confidence:** high
- **Description:** The growth loop `while (cap < writePos + len) cap <<= 1;` doubles an `int`. With
  the current caps (max is BlockFetch = 23,068,694; the default is 16 MiB) `cap` peaks at 2^25, far
  inside `int` range, and the subsequent `Math.min(cap, maxMessageBytes)` is always ≥ the needed
  `writePos + len` (because the earlier guard at `:425` bounds `writePos+len ≤ maxMessageBytes` after
  the prefix reclaim), so the code is currently correct and cannot overrun. It is noted only as
  fragility: if any future `ingressCapFor` value exceeds ~2^30, `cap <<= 1` can overflow to a
  negative int and the loop would spin or `Arrays.copyOf` with a negative size. Verified the current
  path is safe.
- **Impact:** None today; latent overflow risk if caps grow.
- **Recommendation:** Compute the new capacity as `Math.min(maxMessageBytes, Math.max(buf.length*2L,
  (long)(writePos + len)))` in `long`, then cast, so it cannot overflow regardless of future caps.

---

### [INFO] `CborDiagnostic.render` iterates a raw definite array/map count on partly-attacker-influenced bytes
- **ID:** CBOR-1
- **Location:** `cbor/.../CborDiagnostic.java:56-73` (`readArrayHeader`/`readMapHeader` then loop `i < n`).
- **Category:** wire-parsing/DoS
- **Confidence:** low
- **Description:** `render` reads a definite-length array/map count `n` and loops `i < n`, recursing
  per element. The recursion itself is bounded (depth cap 16 at `:41`), and every child read on a
  truncated/oversized structure underflows/errors quickly, so a huge `n` does not allocate `n`
  elements up front. The only current caller is the wallet UI (`SendPanel.java:577`) formatting an
  already-received, size-bounded rejection reason — not a hot wire path. Flagged only so a future
  reuse on untrusted, unbounded input is done knowingly (a large `n` with just enough trailing bytes
  could drive many `readRawItem`/hex allocations). No exploitable issue on the current call site.
- **Impact:** None at the present call site; a note against future reuse on unbounded input.
- **Recommendation:** If `CborDiagnostic` is ever wired onto a wire/decode path, bound `n` and total
  rendered length. Leave as-is for the UI use.

---

## Notes / things that looked OK

- **`CborWriter`** is solid: `ensure()` widens to `long` so the capacity check cannot overflow int
  (`:240-249`), rejects >2GB (`:242`), `writeBytes(MemorySegment)` guards `toIntExact` (`:115-118`),
  and `writeInteger` correctly splits uint/nint/bignum with a minimal big-endian magnitude
  (`:72-102`). Canonical shortest-form heads via `Long.compareUnsigned` (`:203-220`) are correct.
  No attacker-controlled allocation (it is an encoder).
- **`SduHeader.decode`** is bounds-checked (`:69`), masks the protocol id to 15 bits and the length to
  16 bits, and the record's compact constructor validates ranges (`:44-49`). `transmissionTimeMicros`
  as a signed int holding all u32 patterns is documented and harmless. No integer/signedness issue.
- **`StreamBearer.readFully`** loops correctly to fill the buffer, distinguishes clean EOF from
  mid-frame truncation, and surfaces the concrete IOException cause (`:39-67`). `close()` best-effort
  closes both streams. No partial-read bug.
- **`MuxChannel.receive`/`deliver`/`closeChannel`** all take the single `ReentrantLock`; the
  reassembly buffer is never touched outside it, so the ingress and protocol threads cannot see a torn
  buffer. The reassembly cap in `append()` (`:425`) is checked before any mutation and correctly
  fails closed (throws → connection teardown via `Mux.ingressLoop`'s MUX-5 catch). The timed
  `receive(decoder, timeoutNanos)` re-arms against an absolute monotonic deadline and preserves the
  uninterruptible contract. `compact()` (`:452`) is correct.
- **Per-protocol `ingressCapFor` caps** (`:66-76`) match the documented ouroboros-network
  `maximumIngressQueue` values; the blanket 16 MiB fallback only applies to N2C + Leios + unknown ids,
  consistent with the design note. (The scan-recursion DoS above is orthogonal to these byte caps.)
- **`CborException`/`CborUnderflowException`/`MuxException`/`MuxBearer`/`MiniProtocolId`** are simple
  and correct; the underflow/malformed split is what lets `receive()` wait-vs-teardown correctly.
