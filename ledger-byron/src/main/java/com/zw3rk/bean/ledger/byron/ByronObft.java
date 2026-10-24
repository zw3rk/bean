/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.byron;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.Sha3;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Optional;

/**
 * Byron OBFT block-signature verification (genesis-sync M8.5) — the precision-critical crypto that
 * a from-genesis mainnet sync needs for its first ~208 epochs. A Byron main block is signed by a
 * slot leader's <em>delegate</em> key under a heavyweight delegation certificate (a genesis key
 * delegated its block-signing right). This checks that the delegate's Ed25519 signature over the
 * block's "to-sign" is valid.
 *
 * <p><b>The signed message</b> (cardano-ledger {@code
 * Cardano.Chain.Block.Header.recoverSignedBytes} + {@code Cardano.Crypto.Signing.Tag}):
 *
 * <pre>
 *   msg     = signTag ‖ toSign
 *   toSign  = 0x85 ‖ verbatim(prevHash) ‖ verbatim(bodyProof) ‖ verbatim(slotid)
 *                 ‖ verbatim(difficulty) ‖ verbatim(extraData)        ; the header's own field bytes
 *   signTag = 0x30 0x31 ‖ issuerXPub(64) ‖ 0x09 ‖ CBOR(protocolMagic)  ; SignBlock(issuerVK)
 * </pre>
 *
 * and {@code Ed25519.verify(delegateXPub[0:32], msg, sig)} (Byron extended keys: the 64-byte XPub
 * is a 32-byte Ed25519 key ‖ 32-byte chain code; only the key half signs/verifies). Cracked +
 * confirmed {@code true} against real preprod Byron main blocks.
 *
 * <p>{@link #verify} is the full OBFT check: (a) the header's genesis key matches the carried
 * certificate's issuer and the certificate is not future-dated, (b) the delegate signed the block,
 * (c) the genesis key authorized that delegate (the heavyweight cert), (d) the genesis key is a
 * registered genesis delegate, and (e) it is the round-robin slot leader (the genesis key at sorted
 * index {@code absSlot mod N}). {@link #verifyBlockSignature} is the genesis-free subset
 * (a)+(b)+(c). EBBs carry no such signature (deterministic boundary blocks) and verify trivially.
 * All of these checks are confirmed against real preprod Byron main blocks.
 *
 * <p>The genesis key is taken from the <b>header's own</b> {@code consensusData} field ({@code
 * headerGenesisKey}), which is also what the {@code SignBlock} tag is built from — the block merely
 * <em>carries</em> the certificate, so reading the issuer out of the certificate and signing under
 * that would let a header name one genesis key while the signature is checked against another.
 *
 * <p><b>Limitation — ledger delegation state is not tracked.</b> This class validates the
 * delegation certificate the block itself carries; it does not consult a delegation map folded from
 * the chain. A Byron heavyweight certificate is superseded when the same genesis key issues a later
 * one, and nothing here can observe that: a block from before a re-delegation, whose certificate is
 * still cryptographically valid, verifies here forever, while a validator carrying the delegation
 * map rejects it because the {@code (genesis, delegate)} pair is no longer in the map. The two
 * parts of that rule that need no such state are enforced — the header genesis key must equal the
 * certificate's issuer, and the certificate's epoch must not be later than the block's epoch (a
 * certificate takes effect from its own epoch, so it cannot authorize an earlier block). Folding
 * every delegation payload from genesis into a map and checking the pair against it is the
 * remaining work; until then {@link #verify} must not be relied on to reject a re-delegated genesis
 * key's superseded history — which matters when serving or evaluating a hostile alternate history
 * during a from-genesis sync.
 */
public final class ByronObft {

  private ByronObft() {}

  /**
   * The outcome of a Byron OBFT check — the distinct decode/consensus verdicts kept apart rather
   * than collapsed into one boolean: a {@link Malformed} block, a {@link Valid} one (incl. an EBB),
   * an {@link InvalidSignature} chain, an {@link InvalidDelegation} certificate binding, or an
   * issuer that is {@link NotSlotLeader}.
   */
  public sealed interface ObftResult {
    /**
     * OBFT-valid: the signature chain and (for {@link #verify}) the slot-leader check pass, or EBB.
     */
    record Valid() implements ObftResult {}

    /** The bytes could not be parsed as a Byron main/boundary block. */
    record Malformed() implements ObftResult {}

    /** The delegate signature or the heavyweight delegation certificate is invalid. */
    record InvalidSignature() implements ObftResult {}

    /**
     * The carried heavyweight certificate does not authorize this header: its issuer is not the
     * genesis key the header names, or its epoch is later than the block's (a certificate cannot
     * authorize a block from before it takes effect). Kept apart from {@link InvalidSignature}
     * because the cryptography can be perfectly valid while the binding is wrong.
     */
    record InvalidDelegation() implements ObftResult {}

    /**
     * The issuer is not this slot's round-robin genesis slot-leader (or not a genesis delegate).
     */
    record NotSlotLeader() implements ObftResult {}

    /**
     * The header's {@code protocolMagic} is not this network's (BEAN-AR-20260818-27) — the block
     * belongs to a different chain.
     *
     * <p>Kept distinct from {@link InvalidSignature} for the reason upstream keeps {@code
     * ChainValidationProtocolMagicMismatch} distinct: the magic is <b>not</b> part of the signed
     * bytes, so the cryptography can verify perfectly on a block from another network. Only an
     * explicit comparison rejects it, which is why upstream's {@code updateBlock} performs one
     * before anything else.
     */
    record WrongProtocolMagic() implements ObftResult {}

    /**
     * True iff this is {@link Valid} — the boolean projection for callers that only need pass/fail.
     */
    default boolean isValid() {
      return this instanceof Valid;
    }
  }

  /**
   * A Byron main block's heavyweight-delegation block signature (the {@code [2, [dlg, sig]]} arm).
   */
  public record BlockSignature(
      long delegationEpoch,
      byte[] issuerVk,
      byte[] delegateVk,
      byte[] certificate,
      byte[] signature) {}

  /**
   * A Byron block parsed for OBFT verification: its to-sign bytes, the genesis key the header
   * itself names, the carried signature, and the epoch/slot.
   */
  private record Parsed(
      boolean ebb,
      byte[] toSign,
      byte[] headerGenesisKey,
      BlockSignature sig,
      long epoch,
      long slotInEpoch,
      /** The header's own protocolMagic — checked, not assumed (BEAN-AR-20260818-27). */
      long headerProtocolMagic) {}

  /** A Byron extended public key: 32-byte Ed25519 key ‖ 32-byte chain code. */
  private static final int XPUB_BYTES = 64;

  /**
   * Full OBFT verification of a Byron block — the consensus check a from-genesis mainnet sync
   * needs:
   *
   * <ol>
   *   <li>the carried certificate authorizes this header: its issuer is the genesis key the header
   *       names, and its epoch is not later than the block's (see {@link #verifyBlockSignature});
   *   <li>the delegate's block signature is valid (see {@link #verifyBlockSignature});
   *   <li>the heavyweight delegation certificate is valid ({@link #verifyCertificate});
   *   <li>the header's genesis key is the round-robin <b>slot leader</b>: its key hash {@code
   *       Blake2b224(SHA3-256(CBOR(genesisXPub)))} equals {@code sortedGenesisKeyHashes} at index
   *       {@code absSlot mod N} (ouroboros-consensus PBFT {@code n mod numCoreNodes}). This
   *       subsumes "is a registered genesis delegate": the compared hash is drawn from that list,
   *       so matching it is membership.
   * </ol>
   *
   * EBBs (tag 0) are deterministic boundary blocks with no leader signature → {@code true}.
   *
   * @param sortedGenesisKeyHashes the genesis delegate key hashes, <b>sorted ascending</b> (the
   *     bootStakeholders / heavyDelegation keys from the Byron genesis), indexed for the
   *     round-robin
   * @param byronSlotsPerEpoch Byron slots per epoch (10·k; 21600 on mainnet/preprod)
   */
  public static ObftResult verify(
      byte[] rawBlock,
      long protocolMagic,
      java.util.List<byte[]> sortedGenesisKeyHashes,
      long byronSlotsPerEpoch) {
    Optional<Parsed> parsed = parse(rawBlock);
    if (parsed.isEmpty()) {
      return new ObftResult.Malformed();
    }
    Parsed p = parsed.get();
    if (p.ebb()) {
      return new ObftResult.Valid();
    }
    ObftResult chain = checkSignatureChain(p, protocolMagic);
    if (!chain.isValid()) {
      return chain;
    }
    byte[] issuerHash = genesisKeyHash(p.headerGenesisKey());
    int n = sortedGenesisKeyHashes.size();
    if (n == 0) {
      // A configuration error (no genesis delegates supplied), NOT a consensus-invalid block: fail
      // loudly rather than silently rejecting every block as if it lost the slot-leader check.
      throw new IllegalArgumentException(
          "no genesis delegate key hashes — Byron OBFT needs at least one");
    }
    byte[] leader =
        sortedGenesisKeyHashes.get(leaderIndex(p.epoch(), p.slotInEpoch(), byronSlotsPerEpoch, n));
    // Matching the slot's leader also settles membership: `leader` was drawn from the list, so
    // equality with it *is* the "registered genesis delegate" check — a separate `contains` call
    // could never fail once this one passed, and the version that made it a second conjunct only
    // looked like a defence in depth.
    return java.util.Arrays.equals(issuerHash, leader)
        ? new ObftResult.Valid()
        : new ObftResult.NotSlotLeader();
  }

  /**
   * The round-robin genesis-delegate index for a Byron header's {@code (epoch, slotInEpoch)}:
   * {@code absSlot mod n}, computed the way upstream computes it.
   *
   * <p>Both header fields are unbounded CBOR uints — cardano-ledger decodes them straight into
   * {@code Word64} with no range check ({@code EpochNumber}/{@code SlotCount} {@code DecCBOR}
   * instances, cardano-ledger 9edd1c664054803348e5f9edfa13529e4e844284) — and flattens them with
   * plain, silently wrapping {@code Word64} arithmetic:
   *
   * <pre>
   *   toSlotNumber es eas          = SlotNumber $ pastSlots + slots
   *   flattenEpochNumber es (EpochNumber i) = SlotNumber $ i * unEpochSlots es
   * </pre>
   *
   * <p>Java's {@code long} multiply/add wrap identically (two's complement is mod 2^64), so the
   * flattening below reproduces upstream's absolute slot bit for bit — including its wrap. What did
   * <em>not</em> match was the reduction: {@code Math.floorMod} reads the flattened value as a
   * <b>signed</b> long, so for any absolute slot ≥ 2^63 it picks a different delegate than the
   * unsigned {@code mod} upstream performs. {@link Long#remainderUnsigned} is the faithful one, and
   * is non-negative for {@code n > 0} (the caller rejects {@code n == 0}), so it indexes safely.
   * Real Byron never left epoch 208, so this is a hardening of an unreachable corner, not a fix to
   * a live verdict.
   */
  static int leaderIndex(long epoch, long slotInEpoch, long byronSlotsPerEpoch, int n) {
    long absSlot = epoch * byronSlotsPerEpoch + slotInEpoch; // mod 2^64, exactly as upstream
    return (int) Long.remainderUnsigned(absSlot, n);
  }

  /**
   * Verify only a Byron block's signature chain — the certificate authorizes this header, the
   * delegate signed it, and the genesis key authorized that delegate — without the genesis (so no
   * membership / slot-leader check). EBBs → {@link ObftResult.Valid}. Use {@link #verify} for the
   * full OBFT check.
   */
  public static ObftResult verifyBlockSignature(byte[] rawBlock, long protocolMagic) {
    Optional<Parsed> parsed = parse(rawBlock);
    if (parsed.isEmpty()) {
      return new ObftResult.Malformed();
    }
    Parsed p = parsed.get();
    if (p.ebb()) {
      return new ObftResult.Valid();
    }
    return checkSignatureChain(p, protocolMagic);
  }

  /**
   * (a) the carried certificate authorizes this header, (b) the delegate signed the to-sign under
   * {@code SignBlock(headerGenesisKey)}, and (c) the certificate itself is valid.
   */
  private static ObftResult checkSignatureChain(Parsed p, long protocolMagic) {
    // BEAN-AR-20260818-27: the header's protocolMagic must be THIS network's. bean read the field
    // and discarded it. Upstream checks it first thing in Block/Validation.hs `updateBlock`
    // (ChainValidationProtocolMagicMismatch) and must, because the magic is not covered by the
    // block signature: a block from another Byron network can carry perfectly valid cryptography,
    // so nothing downstream would reject it.
    if (p.headerProtocolMagic() != protocolMagic) {
      return new ObftResult.WrongProtocolMagic();
    }
    BlockSignature bs = p.sig();
    // The header names its genesis key; the block only carries a certificate. A certificate issued
    // by some other genesis key says nothing about this header, and building the SignBlock tag from
    // the certificate would verify the mismatch and then attribute the block to the wrong key.
    if (!java.util.Arrays.equals(p.headerGenesisKey(), bs.issuerVk())) {
      return new ObftResult.InvalidDelegation();
    }
    // A certificate takes effect from its own epoch, so it cannot authorize an earlier block.
    // Unsigned comparison: both epochs come from an unbounded CBOR uint.
    if (Long.compareUnsigned(bs.delegationEpoch(), p.epoch()) > 0) {
      return new ObftResult.InvalidDelegation();
    }
    byte[] blockTag =
        ByronWitness.concat(
            new byte[] {0x30, 0x31},
            p.headerGenesisKey(),
            new byte[] {0x09},
            ByronWitness.cborUInt(protocolMagic));
    if (!Ed25519.verify(
        ed25519Key(bs.delegateVk()), ByronWitness.concat(blockTag, p.toSign()), bs.signature())) {
      return new ObftResult.InvalidSignature();
    }
    return verifyCertificate(bs, protocolMagic)
        ? new ObftResult.Valid()
        : new ObftResult.InvalidSignature();
  }

  /** Copy a verbatim raw-item slice into {@code dst} at {@code pos}, returning past the end. */
  private static int copyRaw(MemorySegment seg, int len, byte[] dst, int pos) {
    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0, dst, pos, len);
    return pos + len;
  }

  /** Parse a Byron block's header into its to-sign, signature, and decoded epoch/slot. */
  private static Optional<Parsed> parse(byte[] rawBlock) {
    // AR4-13: a malformed CBOR blob must map to the Malformed verdict (Optional.empty), not throw
    // past every caller and kill the follow thread — the defect class already fixed for Conway in
    // HeaderValidator.decodeHeader. Any decode fault here means "not a parseable Byron header".
    try {
      return parseUnchecked(rawBlock);
    } catch (RuntimeException malformed) {
      return Optional.empty();
    }
  }

  private static Optional<Parsed> parseUnchecked(byte[] rawBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawBlock));
    if (r.readArrayHeader() != 2) {
      return Optional.empty();
    }
    long tag = r.readUInt();
    if (tag == 0) {
      return Optional.of(new Parsed(true, null, null, null, 0, 0, 0));
    }
    if (tag != 1) {
      return Optional.empty();
    }
    MemorySegment inner = r.readRawItem(); // [header, body, extra]
    CborReader ir = new CborReader(inner);
    ir.readArrayHeader();
    MemorySegment header = ir.readRawItem();

    // header = [protocolMagic, prevBlock, bodyProof, consensusData, extraData] — verbatim field
    // bytes
    CborReader hr = new CborReader(header);
    hr.readArrayHeader();
    long headerProtocolMagic = hr.readUInt(); // checked in checkSignatureChain (-27)
    MemorySegment prev = hr.readRawItem();
    MemorySegment proof = hr.readRawItem();
    MemorySegment consensus = hr.readRawItem();
    MemorySegment extra = hr.readRawItem();

    // consensusData = [slotid, genesisKey, difficulty, blocksig]. The second field is the genesis
    // key this header claims to be led by — not the delegate, which comes from the certificate.
    CborReader cr = new CborReader(consensus);
    cr.readArrayHeader();
    MemorySegment slot = cr.readRawItem(); // verbatim slotid (for the to-sign)
    byte[] headerGenesisKey = CborSegments.bytes(cr.readByteString());
    MemorySegment difficulty = cr.readRawItem();
    Optional<BlockSignature> sig = readHeavyweightSignature(cr);
    if (sig.isEmpty()) {
      return Optional.empty(); // only heavyweight delegation ([2, …]) occurs on real Byron chains
    }
    if (headerGenesisKey.length != XPUB_BYTES
        || sig.get().issuerVk().length != XPUB_BYTES
        || sig.get().delegateVk().length != XPUB_BYTES) {
      // A short key is not a Byron verification key at all; reject it as malformed rather than let
      // the 32-byte extraction below run off the end of the array.
      return Optional.empty();
    }

    // slotid = [epoch, slot] — decode for the round-robin leader index
    CborReader sr = new CborReader(slot);
    sr.readArrayHeader();
    long epoch = sr.readUInt();
    long slotInEpoch = sr.readUInt();

    // The to-sign is the 5-element header array head (0x85) followed by the five verbatim
    // field encodings: assemble it directly from the raw-item slices, without converting each
    // one to a byte[] first.
    int prevLen = Math.toIntExact(prev.byteSize());
    int proofLen = Math.toIntExact(proof.byteSize());
    int slotLen = Math.toIntExact(slot.byteSize());
    int diffLen = Math.toIntExact(difficulty.byteSize());
    int extraLen = Math.toIntExact(extra.byteSize());
    byte[] toSign = new byte[1 + prevLen + proofLen + slotLen + diffLen + extraLen];
    toSign[0] = (byte) 0x85;
    int pos = 1;
    pos = copyRaw(prev, prevLen, toSign, pos);
    pos = copyRaw(proof, proofLen, toSign, pos);
    pos = copyRaw(slot, slotLen, toSign, pos);
    pos = copyRaw(difficulty, diffLen, toSign, pos);
    copyRaw(extra, extraLen, toSign, pos);
    return Optional.of(
        new Parsed(
            false, toSign, headerGenesisKey, sig.get(), epoch, slotInEpoch, headerProtocolMagic));
  }

  /** The genesis-key hash: {@code Blake2b224(SHA3-256(CBOR(xpub)))} (Byron {@code hashKey}). */
  private static byte[] genesisKeyHash(byte[] xpub) {
    return Blake2b.hash224(Sha3.hash256(ByronWitness.cborByteString(xpub)));
  }

  /**
   * Verify the heavyweight delegation certificate: the issuer (a genesis key) Ed25519-signed, under
   * the {@code SignCertificate} tag, the CBOR byte-string of {@code "00" ‖ delegateXPub ‖
   * CBOR(epoch)} (cardano-ledger {@code Delegation.Certificate.signCertificate} + {@code safeSign},
   * which CBOR-wraps the message before signing). This binds the delegate to a genesis key —
   * without it the block signature alone proves nothing.
   */
  public static boolean verifyCertificate(BlockSignature bs, long protocolMagic) {
    byte[] body =
        ByronWitness.concat(
            new byte[] {0x30, 0x30}, bs.delegateVk(), ByronWitness.cborUInt(bs.delegationEpoch()));
    byte[] certTag = ByronWitness.concat(new byte[] {0x0a}, ByronWitness.cborUInt(protocolMagic));
    byte[] message = ByronWitness.concat(certTag, ByronWitness.cborByteString(body));
    return Ed25519.verify(ed25519Key(bs.issuerVk()), message, bs.certificate());
  }

  /**
   * Read a {@code blocksig = [2, [dlg, sig]]} heavyweight delegation signature, if that's the arm.
   */
  private static Optional<BlockSignature> readHeavyweightSignature(CborReader cr) {
    if (cr.readArrayHeader() != 2) {
      return Optional.empty();
    }
    if (cr.readUInt() != 2) {
      return Optional.empty(); // [0, sig] direct / [1, lwdlgsig] lightweight — not on real chains
    }
    cr.readArrayHeader(); // dlgsig = [dlg, signature]
    cr.readArrayHeader(); // dlg = [epoch, issuer, delegate, certificate]
    long epoch = cr.readUInt();
    byte[] issuer = CborSegments.bytes(cr.readByteString());
    byte[] delegate = CborSegments.bytes(cr.readByteString());
    byte[] cert = CborSegments.bytes(cr.readByteString());
    byte[] signature = CborSegments.bytes(cr.readByteString());
    return Optional.of(new BlockSignature(epoch, issuer, delegate, cert, signature));
  }

  /** The Ed25519 verification key — the first 32 bytes of a Byron 64-byte extended public key. */
  private static byte[] ed25519Key(byte[] xpub) {
    byte[] key = new byte[32];
    System.arraycopy(xpub, 0, key, 0, 32);
    return key;
  }
}
