---
type: Report
title: "Orchestrator manual findings (folded in while fan-out was blocked)"
---

# Orchestrator manual findings (folded in while fan-out was blocked)

Scope read directly: cbor/CborReader.java, network-mux/Mux.java, relay/{RelayAuth,RelayAuthCert,
DiskBodyStore,RelayUpstreamListener,RelayPeerRegistry,SwarmBodyFetcher}.java.

### [MEDIUM] Relay-auth cert counter is never enforced — no revocation of a leaked relay-auth key
- **ID:** RELAY-M1
- **Location:** node-app/.../relay/RelayAuthCert.java:75-77 (verify), RelayAuth.java:139-159 (verify/challengeAndVerify), RelayUpstreamListener.java:199-205
- **Category:** auth/trust-boundary
- **Confidence:** high
- **Description:** RelayAuthCert carries a `counter` field modeled on a Praos operational-cert counter, and the cold key signs `DOMAIN ‖ authVKey ‖ counter`. But `verify(coldVKey)` only checks the cold signature; nothing ever reads/persists a monotonic high-water counter. The relay accepts ANY validly-cold-signed cert regardless of counter, and has no store of "highest counter seen."
- **Impact:** Cert rotation provides no revocation. If a relay-auth (hot) key leaks, an attacker holding it can authenticate to the relay's upstream-listen port (400x) forever — issuing a new cert with a higher counter does not invalidate the old one, because the old counter is still accepted. A successful impostor can push a chain into the relay swarm / DoS the producer's diffusion path. (Mitigated by: relay is crypto-free and the producer validates; still, the auth gate is the only thing keeping impostors off 400x.)
- **Recommendation:** Persist the highest accepted counter for the pool cold vkey and reject any cert with counter < high-water (mirror opcert counter semantics), or drop the counter field and document that rotation requires cold-key re-issue + relay redeploy.

### [LOW] SwarmBodyFetcher returns a swarm-peer body without checking it matches the requested point
- **ID:** RELAY-L1
- **Location:** node-app/.../relay/SwarmBodyFetcher.java:57-75
- **Category:** consensus-correctness (data integrity)
- **Confidence:** medium
- **Description:** `fetch(point)` pulls a block via BlockFetch from an intra-swarm peer and returns the first block bytes with no check that the body hashes to `point`'s header hash. The relay is crypto-free by design (producer/public peers validate), so this is not a direct consensus break, but a malicious/buggy swarm peer can seed a wrong body for a header hash into the window, which is then cached and served to downstream public peers under that header.
- **Impact:** Cache poisoning of the body window; wasted downstream fetch+reject. Bounded by the trust model (everyone downstream validates), so impact is DoS-ish, not fund loss.
- **Recommendation:** Cheaply verify the returned block's Blake2b-256 header hash equals `point.hash()` before caching (a hash, not full validation — keeps the relay crypto-free of *consensus* but adds integrity). Document explicitly if intentionally omitted.

### [LOW] DiskBodyStore re-put leaves dead bytes in the active segment (disk amplification)
- **ID:** RELAY-L2
- **Location:** node-app/.../relay/DiskBodyStore.java:107-129
- **Category:** resource-exhaustion
- **Confidence:** low
- **Description:** `put` always appends; a re-put of an existing hash writes the full body again and only decrements the *prior* segment's live count. The active segment accumulates dead bytes until it rolls at `segmentBytes` (64 MiB). If any caller can be driven to repeatedly re-put the same body (refetch loop), disk use of the active segment inflates.
- **Impact:** Bounded disk amplification (one active segment of dead bytes at most before roll), only if a re-put loop exists. Verify callers `get`-dedup before `put`.
- **Recommendation:** Skip the write when `index` already holds the hash with an identical length, or track dead-byte bytes per segment and compact.

### Notes / things that looked OK
- CborReader.java: well-hardened. `advance()` avoids `pos+n` overflow; array/map counts with high bit set are rejected (CBOR-2/4); iterative `skipValue` with MAX_NESTING_DEPTH (1<<16) prevents stack overflow; indefinite strings bounded by input. No new finding.
- Mux.java: MUX-1/A2 protocol-id allowlist bounds pre-auth channel allocation; per-protocol SDU cap (MUX-A1) bounds payload alloc; egress write watchdog (MUX-W1); read timeout backstop. Well-hardened. No new finding.
- RelayAuth challenge-response: fresh 32-byte SecureRandom nonce per connection + domain-separated signable → replay-safe; decode bounded by mux cap; 10s handshake/auth socket timeout bounds slow-loris. Design is sound apart from RELAY-M1.
- RelayUpstreamListener: authenticates BEFORE following (good); bounded handshake/auth timeout; activeMuxes torn down on close. Sound.
- RelayPeerRegistry: all maps keyed by hostKey, bounded by live connections, guarded by `lock`; drops on disconnect. No unbounded growth. hostKey/parsePort string parsing is defensive (no throw).
