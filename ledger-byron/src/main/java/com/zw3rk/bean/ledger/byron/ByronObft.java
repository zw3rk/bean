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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.Sha3;
import java.io.ByteArrayOutputStream;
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
 * <p>{@link #verify} is the full OBFT check: (a) the delegate signed the block, (b) the genesis key
 * {@code issuerVK} authorized that delegate (the heavyweight cert), (c) {@code issuerVK} is a
 * registered genesis delegate, and (d) it is the round-robin slot leader (the genesis key at sorted
 * index {@code absSlot mod N}). {@link #verifyBlockSignature} is the genesis-free subset (a)+(b).
 * EBBs carry no such signature (deterministic boundary blocks) and verify trivially. All four
 * checks confirmed against real preprod Byron main blocks.
 */
public final class ByronObft {

  private ByronObft() {}

  /**
   * The outcome of a Byron OBFT check — the distinct decode/consensus verdicts kept apart rather
   * than collapsed into one boolean: a {@link Malformed} block, a {@link Valid} one (incl. an EBB),
   * an {@link InvalidSignature} chain, or an issuer that is {@link NotSlotLeader}.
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
     * The issuer is not this slot's round-robin genesis slot-leader (or not a genesis delegate).
     */
    record NotSlotLeader() implements ObftResult {}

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

  /** A Byron block parsed for OBFT verification: its to-sign bytes, signature, and epoch/slot. */
  private record Parsed(
      boolean ebb, byte[] toSign, BlockSignature sig, long epoch, long slotInEpoch) {}

  /**
   * Full OBFT verification of a Byron block — the consensus check a from-genesis mainnet sync
   * needs:
   *
   * <ol>
   *   <li>the delegate's block signature is valid (see {@link #verifyBlockSignature});
   *   <li>the heavyweight delegation certificate is valid ({@link #verifyCertificate});
   *   <li>the issuer ({@code dlg.issuer}) is a registered genesis delegate — its key hash {@code
   *       Blake2b224(SHA3-256(CBOR(issuerXPub)))} is in {@code sortedGenesisKeyHashes};
   *   <li>that issuer is the round-robin <b>slot leader</b>: the genesis key at sorted index {@code
   *       absSlot mod N} (ouroboros-consensus PBFT {@code n mod numCoreNodes}).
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
    if (!verifySignatureChain(p, protocolMagic)) {
      return new ObftResult.InvalidSignature();
    }
    byte[] issuerHash = genesisKeyHash(p.sig().issuerVk());
    int n = sortedGenesisKeyHashes.size();
    if (n == 0) {
      // A configuration error (no genesis delegates supplied), NOT a consensus-invalid block: fail
      // loudly rather than silently rejecting every block as if it lost the slot-leader check.
      throw new IllegalArgumentException(
          "no genesis delegate key hashes — Byron OBFT needs at least one");
    }
    long absSlot = p.epoch() * byronSlotsPerEpoch + p.slotInEpoch();
    byte[] leader = sortedGenesisKeyHashes.get((int) Math.floorMod(absSlot, n));
    // (3) issuer is a genesis delegate AND (4) it is this slot's round-robin leader.
    boolean isLeader =
        java.util.Arrays.equals(issuerHash, leader) && contains(sortedGenesisKeyHashes, issuerHash);
    return isLeader ? new ObftResult.Valid() : new ObftResult.NotSlotLeader();
  }

  /**
   * Verify only a Byron block's signature chain — the delegate signed it and the genesis key
   * authorized that delegate — without the genesis (so no membership / slot-leader check). EBBs →
   * {@code true}. Use {@link #verify} for the full OBFT check.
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
    return verifySignatureChain(p, protocolMagic)
        ? new ObftResult.Valid()
        : new ObftResult.InvalidSignature();
  }

  /** (a) the delegate signed the to-sign under SignBlock(issuer), and (b) the cert is valid. */
  private static boolean verifySignatureChain(Parsed p, long protocolMagic) {
    BlockSignature bs = p.sig();
    byte[] blockTag =
        concat(new byte[] {0x30, 0x31}, bs.issuerVk(), new byte[] {0x09}, cborUInt(protocolMagic));
    if (!Ed25519.verify(
        ed25519Key(bs.delegateVk()), concat(blockTag, p.toSign()), bs.signature())) {
      return false;
    }
    return verifyCertificate(bs, protocolMagic);
  }

  /** Parse a Byron block's header into its to-sign, signature, and decoded epoch/slot. */
  private static Optional<Parsed> parse(byte[] rawBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawBlock));
    if (r.readArrayHeader() != 2) {
      return Optional.empty();
    }
    long tag = r.readUInt();
    if (tag == 0) {
      return Optional.of(new Parsed(true, null, null, 0, 0));
    }
    if (tag != 1) {
      return Optional.empty();
    }
    byte[] inner = bytes(r.readRawItem()); // [header, body, extra]
    CborReader ir = new CborReader(MemorySegment.ofArray(inner));
    ir.readArrayHeader();
    byte[] header = bytes(ir.readRawItem());

    // header = [protocolMagic, prevBlock, bodyProof, consensusData, extraData] — verbatim field
    // bytes
    CborReader hr = new CborReader(MemorySegment.ofArray(header));
    hr.readArrayHeader();
    hr.readUInt(); // protocolMagic
    byte[] prev = bytes(hr.readRawItem());
    byte[] proof = bytes(hr.readRawItem());
    byte[] consensus = bytes(hr.readRawItem());
    byte[] extra = bytes(hr.readRawItem());

    // consensusData = [slotid, pubkey, difficulty, blocksig]
    CborReader cr = new CborReader(MemorySegment.ofArray(consensus));
    cr.readArrayHeader();
    byte[] slot = bytes(cr.readRawItem()); // verbatim slotid (for the to-sign)
    cr.readByteString(); // leader pubkey (the delegate; taken from the cert below)
    byte[] difficulty = bytes(cr.readRawItem());
    Optional<BlockSignature> sig = readHeavyweightSignature(cr);
    if (sig.isEmpty()) {
      return Optional.empty(); // only heavyweight delegation ([2, …]) occurs on real Byron chains
    }

    // slotid = [epoch, slot] — decode for the round-robin leader index
    CborReader sr = new CborReader(MemorySegment.ofArray(slot));
    sr.readArrayHeader();
    long epoch = sr.readUInt();
    long slotInEpoch = sr.readUInt();

    byte[] toSign = concat(new byte[] {(byte) 0x85}, prev, proof, slot, difficulty, extra);
    return Optional.of(new Parsed(false, toSign, sig.get(), epoch, slotInEpoch));
  }

  /** The genesis-key hash: {@code Blake2b224(SHA3-256(CBOR(xpub)))} (Byron {@code hashKey}). */
  private static byte[] genesisKeyHash(byte[] xpub) {
    return Blake2b.hash224(Sha3.hash256(cborByteString(xpub)));
  }

  private static boolean contains(java.util.List<byte[]> hashes, byte[] h) {
    for (byte[] x : hashes) {
      if (java.util.Arrays.equals(x, h)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Verify the heavyweight delegation certificate: the issuer (a genesis key) Ed25519-signed, under
   * the {@code SignCertificate} tag, the CBOR byte-string of {@code "00" ‖ delegateXPub ‖
   * CBOR(epoch)} (cardano-ledger {@code Delegation.Certificate.signCertificate} + {@code safeSign},
   * which CBOR-wraps the message before signing). This binds the delegate to a genesis key —
   * without it the block signature alone proves nothing.
   */
  public static boolean verifyCertificate(BlockSignature bs, long protocolMagic) {
    byte[] body = concat(new byte[] {0x30, 0x30}, bs.delegateVk(), cborUInt(bs.delegationEpoch()));
    byte[] certTag = concat(new byte[] {0x0a}, cborUInt(protocolMagic));
    byte[] message = concat(certTag, cborByteString(body));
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
    byte[] issuer = bytes(cr.readByteString());
    byte[] delegate = bytes(cr.readByteString());
    byte[] cert = bytes(cr.readByteString());
    byte[] signature = bytes(cr.readByteString());
    return Optional.of(new BlockSignature(epoch, issuer, delegate, cert, signature));
  }

  /** The Ed25519 verification key — the first 32 bytes of a Byron 64-byte extended public key. */
  private static byte[] ed25519Key(byte[] xpub) {
    byte[] key = new byte[32];
    System.arraycopy(xpub, 0, key, 0, 32);
    return key;
  }

  /** Canonical CBOR of an unsigned integer (protocol magic, epoch), via the shared codec. */
  private static byte[] cborUInt(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** CBOR byte-string (major type 2): minimal length header followed by the bytes. */
  private static byte[] cborByteString(byte[] x) {
    return new CborWriter().writeBytes(x).toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }
}
