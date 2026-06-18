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
import com.zw3rk.bean.crypto.Ed25519;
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
 * <p>{@link #verifyBlockSignature} checks the full crypto chain: (a) the delegate signed the block,
 * <em>and</em> (b) the genesis key {@code issuerVK} authorized that delegate via the heavyweight
 * certificate ({@link #verifyCertificate}). The remaining OBFT checks — {@code issuerVK} is a
 * registered genesis delegate, and that delegate is the round-robin slot leader — are the next M8.5
 * layers (they need the Byron genesis). EBBs carry no such signature (deterministic boundary
 * blocks) and verify trivially here.
 */
public final class ByronObft {

  private ByronObft() {}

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
   * Verify a Byron block's OBFT signature. EBBs (tag 0) are unsigned boundary blocks → {@code
   * true}. For a main block, reconstructs the to-sign from the header's verbatim field bytes,
   * prepends the {@code SignBlock(issuerVK)} tag, and checks the delegate's Ed25519 signature.
   * Returns {@code false} on any malformed structure or a bad signature.
   */
  public static boolean verifyBlockSignature(byte[] rawBlock, long protocolMagic) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawBlock));
    if (r.readArrayHeader() != 2) {
      return false;
    }
    long tag = r.readUInt();
    if (tag == 0) {
      return true; // EBB: no block signature
    }
    if (tag != 1) {
      return false;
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
    byte[] slot = bytes(cr.readRawItem());
    cr.readByteString(); // leader pubkey (the delegate; we take it from the cert below)
    byte[] difficulty = bytes(cr.readRawItem());

    Optional<BlockSignature> sig = readHeavyweightSignature(cr);
    if (sig.isEmpty()) {
      return false; // only heavyweight delegation ([2, …]) occurs on real Byron chains
    }
    BlockSignature bs = sig.get();

    // (a) the delegate signed the block (SignBlock(issuerVK) tag over the to-sign)…
    byte[] toSign = concat(new byte[] {(byte) 0x85}, prev, proof, slot, difficulty, extra);
    byte[] blockTag =
        concat(new byte[] {0x30, 0x31}, bs.issuerVk(), new byte[] {0x09}, cborUInt(protocolMagic));
    if (!Ed25519.verify(ed25519Key(bs.delegateVk()), concat(blockTag, toSign), bs.signature())) {
      return false;
    }
    // …and (b) the genesis key (issuerVK) authorized that delegate (the heavyweight cert).
    return verifyCertificate(bs, protocolMagic);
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

  /** Canonical CBOR of an unsigned integer (protocol magic, epoch) — major type 0. */
  private static byte[] cborUInt(long v) {
    if (v < 24) {
      return new byte[] {(byte) v};
    }
    if (v < 256) {
      return new byte[] {0x18, (byte) v};
    }
    if (v < 65536) {
      return new byte[] {0x19, (byte) (v >> 8), (byte) v};
    }
    if (v < 4294967296L) {
      return new byte[] {0x1a, (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }
    return new byte[] {
      0x1b,
      (byte) (v >> 56),
      (byte) (v >> 48),
      (byte) (v >> 40),
      (byte) (v >> 32),
      (byte) (v >> 24),
      (byte) (v >> 16),
      (byte) (v >> 8),
      (byte) v
    };
  }

  /** CBOR byte-string (major type 2): the length header followed by the bytes. */
  private static byte[] cborByteString(byte[] x) {
    return concat(cborByteStringHeader(x.length), x);
  }

  private static byte[] cborByteStringHeader(int n) {
    if (n < 24) {
      return new byte[] {(byte) (0x40 | n)};
    }
    if (n < 256) {
      return new byte[] {0x58, (byte) n};
    }
    return new byte[] {0x59, (byte) (n >> 8), (byte) n};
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
