# cardano-bean — Code Excerpts

Eight presentation-friendly excerpts that show the real engineering: the wire
format meeting Java, the consensus math, the forge, and the bugs that "should
not have worked but did." Every excerpt is verbatim from the source; line ranges
and introducing commits are cited. (Repo: 1185 commits, 2026-06-07 → 2026-06-20.)

---

### Excerpt: The forge loop — how a block gets born, step by step

- **File:** `consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java:174-274`
- **Commit introduced:** `8ac517c3` (2026-06-10) — extracted into the dedicated `consensus` module (ADR-0009)
- **Why it's cool/important:** This single `synchronized` method *is* block production. VRF leadership → KES window → chain position → body → KES-signed header → era-wrap → tip-linked append, with per-stage telemetry. The comment at step 6 is the M3.5 gotcha that made a stock cardano-node accept our blocks: hash the **full header CBOR**, not just the header_body.

```java
  public synchronized Optional<Forged> forgeSlot(
      long slot, byte[] epochNonce, Ratio sigma, Ratio activeSlotCoeff, List<RawTx> bodyTxs) {
    long t0 = System.nanoTime(); // forge-stage telemetry: split slot→bytes into vrf/kes/enc/append
    // 1. Leadership: evaluate the slot VRF and test the leader value against the stake threshold.
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, epochNonce, vrf.secretKey());
    if (!BlockForge.isLeader(cert, sigma, activeSlotCoeff)) {
      return Optional.empty();
    }
    // 2. KES window: the slot's period must lie within the opcert's evolution window ...
    long blockKesPeriod = Math.floorDiv(slot, slotsPerKesPeriod);
    long keyPeriod = blockKesPeriod - opcert.kesPeriod();
    if (keyPeriod < kesKeyPeriod || keyPeriod >= maxKesEvolutions) {
      return Optional.empty();
    }
    evolveTo((int) keyPeriod);
    // 3. Chain position from the current tip: next block number, and the parent's hash ...
    Optional<StoredBlock> tip = chainDb.tip();
    long blockNo = tip.map(b -> b.blockNo() + 1).orElse(0L);
    byte[] parentHash = tip.map(StoredBlock::hash).orElse(null);
    // 4. Body from the supplied transactions (empty list ⇒ empty block) ...
    BlockBody body = BlockForge.body(bodyTxs);
    byte[] bodyHash = BlockForge.bodyHash(body);
    // 5. Assemble and KES-sign the header_body at the key's (now evolved) period, then the block.
    byte[] headerBody =
        BlockForge.headerBody(blockNo, slot, parentHash, issuerColdVkey, vrf.verificationKey(),
            cert, body.size(), bodyHash, opcert, protocolMajor, protocolMinor);
    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, kesKeyPeriod);
    byte[] block = BlockForge.assembleBlock(header, body);
    // 6. The block's identity hash is Blake2b-256 over the *full* header CBOR ([header_body,
    // kes_signature]) ... Hashing only header_body here would keep our own chain self-consistent
    // but trip a real node's UnexpectedPrevHash check.
    byte[] hash = Blake2b.hash256(header);
```

---

### Excerpt: The 8-byte mux SDU header — big-endian, M-bit, in 14 lines

- **File:** `network-mux/src/main/java/com/zw3rk/bean/network/mux/SduHeader.java:53-80`
- **Commit introduced:** `96784eeb` (2026-06-07) — day one
- **Why it's cool:** The whole Ouroboros multiplexing layer rests on this 8-byte frame. The `responder` flag is the high bit of the protocol-id field (`M-bit << 15`); the transmission time is a u32 that Java's `int` happily holds as a negative number — and that's *fine*, every 32-bit pattern is valid (note in the record's Javadoc). A `record` with `encode()`/`decode()` is the whole codec.

```java
  /** Encode to a fresh 8-byte array. */
  public byte[] encode() {
    byte[] out = new byte[SIZE];
    int conv = (responder ? 0x8000 : 0) | (protocolId & 0x7FFF);
    out[0] = (byte) (transmissionTimeMicros >>> 24);
    out[1] = (byte) (transmissionTimeMicros >>> 16);
    out[2] = (byte) (transmissionTimeMicros >>> 8);
    out[3] = (byte) transmissionTimeMicros;
    out[4] = (byte) (conv >>> 8);
    out[5] = (byte) conv;
    out[6] = (byte) (length >>> 8);
    out[7] = (byte) length;
    return out;
  }

  /** Decode from {@code src} starting at {@code off}; requires 8 bytes. */
  public static SduHeader decode(byte[] src, int off) {
    if (src.length - off < SIZE) {
      throw new MuxException("SDU header needs " + SIZE + " bytes");
    }
    int ts = ((src[off] & 0xFF) << 24) | ((src[off + 1] & 0xFF) << 16)
           | ((src[off + 2] & 0xFF) << 8) | (src[off + 3] & 0xFF);
    int conv = ((src[off + 4] & 0xFF) << 8) | (src[off + 5] & 0xFF);
    int len = ((src[off + 6] & 0xFF) << 8) | (src[off + 7] & 0xFF);
    return new SduHeader(ts, conv & 0x7FFF, (conv & 0x8000) != 0, len);
  }
```

---

### Excerpt: N2N handshake — propose versions, and "I also serve"

- **File:** `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/Handshake.java:89-116`
- **Commit introduced:** `9d034e4e` (2026-06-07) — day one
- **Why it's important:** The first conversation with any peer. `propose = [0, {versionNumber => versionData}]` with map keys in ascending order (canonical CBOR). The `initiatorOnly` flag carries a subtle, load-bearing meaning: an outbound connection that proposes `initiatorOnly=false` is telling the peer "I also serve" — which is what lets a peer pull our **forged blocks** back over the same connection (the DIFF-1 fix; without it forged blocks never reached the relays we dialed).

```java
  public static byte[] proposeVersions(
      long networkMagic, int minVersion, int maxVersion, boolean initiatorOnly, int peerSharing) {
    if (minVersion < MIN_VERSION || maxVersion < minVersion) {
      throw new IllegalArgumentException("invalid version range " + minVersion + ".." + maxVersion);
    }
    VersionData self = new VersionData(networkMagic, initiatorOnly, peerSharing, false);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(TAG_PROPOSE); // MsgProposeVersions tag
    w.writeMapHeader(maxVersion - minVersion + 1);
    for (int v = minVersion; v <= maxVersion; v++) { // ascending => canonical map keys
      w.writeUInt(v);
      writeVersionData(w, v, self);
    }
    return w.toByteArray();
  }

  /** Encode one version's data, choosing the arity that matches the version. */
  public static void writeVersionData(CborWriter w, int version, VersionData data) {
    if (version >= PEER_SHARING_FROM) {          // v≥11: [magic, initiatorOnly, peerSharing, query]
      w.writeArrayHeader(4)
          .writeUInt(data.networkMagic()).writeBool(data.initiatorOnly())
          .writeUInt(data.peerSharing()).writeBool(data.query());
    } else {                                      // v≤10: [magic, initiatorOnly]
      w.writeArrayHeader(2).writeUInt(data.networkMagic()).writeBool(data.initiatorOnly());
    }
  }
```

---

### Excerpt: CBOR-in-CBOR tag 24 — preserve the bytes, never re-encode

- **File:** `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:231-242`
- **Commit introduced:** `f8491a2e` (2026-06-07) — day one
- **Why it's important (Cardano spec meets Java reality):** Cardano wraps headers and blocks in CBOR tag 24 (`#6.24(bstr .cbor ...)`), and **block/header hashes are computed over exactly those wrapped bytes**. If you decode-then-re-encode (even canonically), the bytes — and the hash — change, and a real node rejects you. So the reader returns a **zero-copy `MemorySegment` slice** of the original bytes. This one decision is why decode leniency elsewhere can never corrupt a hash.

```java
  /**
   * Read a CBOR-in-CBOR item — tag 24 wrapping a byte string — and return the inner encoded bytes
   * as a zero-copy slice. The original bytes are preserved (never re-encoded), which is essential:
   * Cardano block/header hashes are computed over exactly these bytes.
   */
  public MemorySegment readCborInCbor() {
    long tag = readTag();
    if (tag != 24) {
      throw new CborException("expected CBOR-in-CBOR tag 24 but found tag " + tag);
    }
    return readByteString();
  }
```

Paired writer (`CborWriter.java:182-190`): `writeCborInCbor` stores the inner bytes **verbatim** so a consumer can hash them exactly — `writeTag(24); writeBytes(innerCbor);`.

---

### Excerpt: Praos leader election — the σ≤0-before-f≥1 ordering

- **File:** `consensus/src/main/java/com/zw3rk/bean/consensus/LeaderElection.java:58-89`
- **Commit introduced:** `8a035003` (2026-06-07) — day one
- **Why it's cool/subtle:** A pool with stake σ leads slot s iff `leaderValue/2^256 < 1 − (1−f)^σ`, an *irrational* threshold decided exactly in the ledger's `FixedPoint` substrate via `taylorExpCmp` — bit-for-bit with `cardano-ledger checkLeaderNatValue`, even in the razor-thin boundary band. The funny/important detail: the two early-return guards **must** be in this order. Probability `p = 1−(1−f)^σ` is 0 when σ≤0 (zero stake never leads, even at f=1) but 1 when f≥1 with positive stake. Swap the guards and a zero-stake pool would "lead" every slot at f=1.

```java
  /** The leader value: {@code bytesToNatural(Blake2b256("L" ‖ vrfOutput))}. */
  public static BigInteger leaderValue(byte[] vrfOutput) {
    byte[] tagged = new byte[1 + vrfOutput.length];
    tagged[0] = LEADER_TAG;
    System.arraycopy(vrfOutput, 0, tagged, 1, vrfOutput.length);
    return new BigInteger(1, Blake2b.hash256(tagged)); // unsigned 256-bit
  }

  public static boolean isLeader(BigInteger leaderValue, Ratio sigma, Ratio f) {
    if (sigma.compareTo(Ratio.ZERO) <= 0) {
      return false;                         // σ ≤ 0 ⇒ p = 0, never leads — even at f = 1
    }
    if (f.compareTo(Ratio.ONE) >= 0) {
      return true;                          // f ≥ 1 with σ > 0 ⇒ p = 1, always leads
    }
    // c = ln(1 − f) < 0;  x = −σ·c > 0
    FixedPoint c =
        NonIntegral.ln(FixedPoint.ONE.subtract(FixedPoint.ofRational(f.numerator(), f.denominator())));
    FixedPoint x =
        FixedPoint.ofRational(sigma.numerator(), sigma.denominator()).negate().multiply(c);
    FixedPoint recipQ = FixedPoint.ofRational(CERT_NAT_MAX, CERT_NAT_MAX.subtract(leaderValue));
    return NonIntegral.taylorExpCmp(TAYLOR_BOUND, recipQ, x) == NonIntegral.CompareResult.BELOW;
  }
```

---

### Excerpt: KES signs the header_body — forward-secure Sum6KES over Ed25519

- **File:** `consensus/src/main/java/com/zw3rk/bean/consensus/BlockForge.java:139-186` (with `crypto/.../Sum6Kes.java:110`)
- **Commit introduced:** `49b71a19` (2026-06-07) for `BlockForge`; `f2acfbad` (2026-06-07) for `Sum6Kes`
- **Why it's important:** The header is `[header_body, kes_signature]`, and the KES key signs the **CBOR bytes of the 10-field header_body array** (`Praos/Header.hs`). `Sum6Kes` is *our composition* (the MMM sum-tree over BouncyCastle Ed25519, 448B sig) — never a hand-rolled primitive (rule 10). Note the exact field order of `vrf_cert = [output, proof]` and `operational_cert = [hot_vkey, seq, kes_period, cold_sig]`; byte-exact agreement with a stock node is the M3.5 devnet cross-check.

```java
  /** Encode the 10-field Conway {@code header_body} — the bytes the KES key signs. */
  public static byte[] headerBody(long blockNumber, long slot, byte[] prevHash, byte[] issuerVkey,
      byte[] vrfVkey, VrfCert vrf, long blockBodySize, byte[] blockBodyHash,
      OperationalCert opcert, int protocolMajor, int protocolMinor) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(10);
    w.writeUInt(blockNumber);
    w.writeUInt(slot);
    if (prevHash == null || prevHash.length == 0) { w.writeNull(); } else { w.writeBytes(prevHash); }
    w.writeBytes(issuerVkey);
    w.writeBytes(vrfVkey);
    w.writeArrayHeader(2).writeBytes(vrf.output()).writeBytes(vrf.proof());      // vrf_cert
    w.writeUInt(blockBodySize);
    w.writeBytes(blockBodyHash);
    w.writeArrayHeader(4)                                                        // operational_cert
        .writeBytes(opcert.hotKesVKey()).writeUInt(opcert.counter())
        .writeUInt(opcert.kesPeriod()).writeBytes(opcert.coldSignature());
    w.writeArrayHeader(2).writeUInt(protocolMajor).writeUInt(protocolMinor);     // [protocol_version]
    return w.toByteArray();
  }

  /** Forge the header: KES-sign the {@code headerBody} and assemble {@code [header_body, kes_signature]}. */
  public static byte[] forgeHeader(byte[] headerBody, Sum6Kes.SignKey kesKey, int kesPeriod) {
    byte[] kesSignature = Sum6Kes.sign(kesKey, kesPeriod, headerBody);
    return new CborWriter().writeArrayHeader(2)
        .writeEncoded(headerBody).writeBytes(kesSignature).toByteArray();
  }
```

---

### Excerpt: "Should not have worked but did" #1 — the nonce double-fold guard

- **File:** `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:264-272` (state at `:113`, set at `:427`)
- **Commit introduced:** `d2ddc509` (2026-06-17) — the G1 root-cause fix
- **Why it's the best war story:** For weeks the live producer's epoch nonce η was wrong *the instant it crossed a live epoch boundary* (~82% header divergences, 0 forges) — and it was **invisible** to every offline test, because those replayed blocks strictly in order. The math was all correct. The bug: the follow loop **re-delivers** blocks (catch-up→live overlap, batch re-fetch), and each redelivery **double-folded** the same VRF output into the evolving/candidate nonce, corrupting the next epoch's η. The fix is *one line of state and a three-line guard* — skip any header at or before the last folded slot. A live producer was needed to reproduce it.

```java
    // Idempotency guard: the follow loop can re-deliver a block already folded (catch-up→live
    // overlap, batch re-fetch). Re-folding would double-count this header's VRF contribution into
    // the evolving/candidate nonce and corrupt the next epoch nonce η — so skip a header at or
    // before the last folded slot. (The block was already validated on its first delivery; no re-log.)
    if (slot <= lastFoldedSlot) {
      return true;
    }
```

…and after a header is folded into the nonces (`HeaderMonitor.java:427`):

```java
    lastFoldedSlot = slot;
```

Regression: `Regression_nonce_duplicate_block_double_fold` (boundary, red→green).

---

### Excerpt: "Should not have worked but did" #2 — 1-based de Bruijn, invisible to the textual corpus

- **File:** `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:111-137`
- **Commit introduced:** `72423490` (2026-06-12) — the flat-decode 1-based fix
- **Why it's a great bug:** Cardano's flat wire format and the PluC reference use **1-based** de Bruijn indices (innermost binder = 1; index 0 = a free variable, which is *invalid*). A prior 0-based CEK lookup mis-resolved every flat-decoded real script by one — yet the UPLC conformance corpus is **textual with named variables**, so it never exercised the index path and stayed green. The bug only showed up decoding real on-chain scripts. The fix bakes the convention into the environment lookup itself: index 0 returns `null` (free var), index 1 is the head.

```java
  public record CekEnvironment(CekValue head, CekEnvironment tail) {

    /** Extend the environment with a new value bound at de Bruijn index 1. */
    public CekEnvironment extend(CekValue value) {
      return new CekEnvironment(value, this);
    }

    /**
     * Look up a value by its 1-based de Bruijn index. Index 1 is the innermost (head of the
     * environment); index 0 denotes a free variable. Returns {@code null} if out of bounds.
     */
    public CekValue lookup(int deBruijnIndex) {
      if (deBruijnIndex <= 0) {
        return null;                              // index 0 = free variable (invalid)
      }
      CekEnvironment cur = this;
      for (int i = 1; i < deBruijnIndex && cur != null; i++) {
        cur = cur.tail();
      }
      return cur != null ? cur.head() : null;
    }
    public static final CekEnvironment EMPTY = null;
  }
```

---

### Bonus excerpt: decode leniency to match the ledger, not the CDDL (empty multiasset)

- **File:** `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayOutputCodec.java:263-278`
- **Commit introduced:** `bddd7fbd` (2026-06-19)
- **Why it's a good "spec meets reality":** The canonical encoding of an ada-only value is the bare coin, but some encoders emit `[coin, {}]` (an empty multiasset map), and the Haskell ledger **accepts** it — such outputs are on-chain (Preview slot 114551628). Reject it and the follower wedges on a real block. So bean decodes it as ada-only. The rule from the project memory: *loosen over-strict decode to match the ledger's leniency; don't assume the chain is wrong.* (Safe precisely because hashes are over the preserved tag-24 bytes — see the CBOR-in-CBOR excerpt.)

```java
  private static Transaction.Value decodeValue(CborReader r, boolean preConway) {
    if (r.peekMajorType() == 0) {
      return Transaction.Value.ada(r.readUInt()); // ada-only
    }
    r.readArrayHeader(); // [coin, multiasset]
    long coin = r.readUInt();
    MultiAsset multiAsset = decodeMultiAsset(r, false, preConway);
    if (multiAsset.isEmpty()) {
      // Canonically an ada-only value is the bare coin, but some encoders emit the [coin, {}] form
      // with an empty multiasset map — and the Haskell ledger accepts it (such outputs are on-chain,
      // e.g. Preview slot 114551628). Decode it as ada-only rather than rejecting the whole block.
      return Transaction.Value.ada(coin);
    }
    return new Transaction.Value(coin, multiAsset);
  }
```
