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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.Sha3;
import java.util.Arrays;

/**
 * A Byron transaction-input witness (genesis-sync M8.5, ledger) — the proof that the spender of an
 * input owns the address it points at. cardano-ledger {@code Cardano.Chain.UTxO.TxWitness} has two
 * forms, both an Ed25519 signature over the transaction:
 *
 * <pre>
 *   witness   = [tag, #6.24(bstr .cbor [key, sig])]
 *   VKWitness    : tag 0, key = 64-byte XPub (Ed25519 pubkey ‖ chain code), sig = 64-byte
 *   RedeemWitness: tag 2, key = 32-byte Ed25519 redeem pubkey,            sig = 64-byte
 * </pre>
 *
 * <p><b>Signed message.</b> Byron signing prefixes a {@code signTag} ({@code
 * Cardano.Crypto.Signing.Tag}) to {@code serialize'(TxSigData)} where {@code TxSigData} is the tx
 * hash:
 *
 * <pre>
 *   VKWitness    : msg = 0x01 ‖ CBOR(protocolMagic) ‖ CBOR(Hash txId)   (signTag SignTx)
 *   RedeemWitness: msg = 0x02 ‖ CBOR(protocolMagic) ‖ CBOR(Hash txId)   (signTag SignRedeemTx)
 *   CBOR(Hash txId) = 0x58 0x20 ‖ txId(32)     (a Byron AbstractHash serializes as a 32-byte bstr)
 * </pre>
 *
 * verified with the 32-byte Ed25519 key (the XPub's key half for VK; the redeem key as-is).
 *
 * <p><b>Address binding.</b> A valid signature is necessary but not sufficient: the witness key
 * must also <em>be</em> the owner of the spent address — i.e. the address derived from the key
 * (with the spent address's own attributes) must equal the spent address. {@link
 * #derivedAddressRoot} computes that address root, so the UTxO replay can reject a correctly-signed
 * witness for the wrong address.
 *
 * <p><b>Cracked + verified against real mainnet:</b> over Byron chunks 0–3 every witness signature
 * verifies under this scheme — 13,162 VKWitness and 9,085 RedeemWitness, zero failures. {@code
 * byte[]} accessors return internal references; treat as read-only.
 */
public record ByronWitness(boolean redeem, byte[] key, byte[] sig) {

  public ByronWitness {
    key = key.clone();
    sig = sig.clone();
  }

  /**
   * The Byron {@code AddrType} this witness's key spends: {@code ATRedeem(2)} or {@code
   * ATVerKey(0)}.
   */
  public int addrType() {
    return redeem ? 2 : 0;
  }

  /**
   * Verify the witness's Ed25519 signature over the transaction, under the network's protocol
   * magic.
   *
   * @param txId the spending transaction's id ({@code Blake2b256(verbatim tx)})
   * @param protocolMagic the network protocol magic (mainnet 764824073, preprod 1, preview 2)
   */
  public boolean verifySignature(byte[] txId, long protocolMagic) {
    if (key == null || sig == null || sig.length != 64 || key.length != (redeem ? 32 : 64)) {
      return false;
    }
    byte[] message =
        concat(
            new byte[] {(byte) (redeem ? 0x02 : 0x01)},
            cborUInt(protocolMagic),
            new byte[] {0x58, 0x20},
            txId);
    return Ed25519.verify(signingKey(), message, sig);
  }

  /**
   * The 32-byte Ed25519 verification key: the redeem key as-is, or the XPub's key half (first 32).
   */
  public byte[] signingKey() {
    return redeem ? key.clone() : Arrays.copyOf(key, 32);
  }

  /**
   * The Byron address root this witness's key derives, given the spent address's attributes —
   * {@code Blake2b224(SHA3-256(CBOR [addrType, spendingData, attrs]))}, where {@code spendingData}
   * is {@code [0, XPub]} (VK) or {@code [2, redeemKey]} (redeem). Equal to the spent address's root
   * iff this key owns that address.
   *
   * @param attributesCbor the verbatim CBOR of the spent address's attribute map (often {@code
   *     0xa0})
   */
  public byte[] derivedAddressRoot(byte[] attributesCbor) {
    // A 24..255-byte key encodes as a 2-byte-header byte string (0x58 ‖ len), so spendingData is
    // [0x82, tag, 0x58, len, key...] (4 + key.length bytes) and Address' = [0x83, addrType,
    // spendingData..., attrs...] assembles directly into 6 + key.length + attrs bytes.
    if (key.length >= 24 && key.length <= 255) {
      byte[] addrPrime = new byte[6 + key.length + attributesCbor.length];
      addrPrime[0] = (byte) 0x83;
      addrPrime[1] = (byte) addrType();
      addrPrime[2] = (byte) 0x82;
      addrPrime[3] = (byte) (redeem ? 0x02 : 0x00);
      addrPrime[4] = (byte) 0x58;
      addrPrime[5] = (byte) key.length;
      System.arraycopy(key, 0, addrPrime, 6, key.length);
      System.arraycopy(attributesCbor, 0, addrPrime, 6 + key.length, attributesCbor.length);
      return Blake2b.hash224(Sha3.hash256(addrPrime));
    }
    // Non-standard key length (a 1- or 3+-byte CBOR header): fall back to generic concatenation.
    // spendingData = [tag, bstr(key)] with tag 0/2 matching the AddrType.
    byte[] spendingData =
        concat(new byte[] {(byte) 0x82, (byte) (redeem ? 0x02 : 0x00)}, cborByteString(key));
    // Address' = [addrType, spendingData, attrs]  (a 3-element array).
    byte[] addrPrime =
        concat(new byte[] {(byte) 0x83, (byte) addrType()}, spendingData, attributesCbor);
    return Blake2b.hash224(Sha3.hash256(addrPrime));
  }

  /**
   * Minimal-form CBOR unsigned integer, encoded directly in one allocation: the exact bytes {@link
   * CborWriter#writeUInt} produced (unsigned comparison, so a high-bit {@code long} still encodes
   * as the 9-byte major-0 form). Package-visible: the Byron helpers ({@link ByronObft}) build the
   * same wire shapes, so they share this one instead of carrying a duplicate.
   */
  static byte[] cborUInt(long v) {
    if (Long.compareUnsigned(v, 24L) < 0) {
      return new byte[] {(byte) v};
    }
    if (Long.compareUnsigned(v, 0xFFL) <= 0) {
      return new byte[] {(byte) 0x18, (byte) v};
    }
    if (Long.compareUnsigned(v, 0xFFFFL) <= 0) {
      return new byte[] {(byte) 0x19, (byte) (v >> 8), (byte) v};
    }
    if (Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0) {
      return new byte[] {
        (byte) 0x1A, (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v
      };
    }
    return new byte[] {
      (byte) 0x1B,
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

  /**
   * Definite-length CBOR byte-string (minimal length header ‖ bytes), encoded directly in one
   * allocation: the exact bytes {@link CborWriter#writeBytes} produced. Package-visible, shared
   * with {@link ByronObft} like {@link #cborUInt}.
   */
  static byte[] cborByteString(byte[] bytes) {
    int n = bytes.length;
    if (n < 24) {
      byte[] out = new byte[1 + n];
      out[0] = (byte) (0x40 | n);
      System.arraycopy(bytes, 0, out, 1, n);
      return out;
    }
    if (n <= 0xFF) {
      byte[] out = new byte[2 + n];
      out[0] = (byte) 0x58;
      out[1] = (byte) n;
      System.arraycopy(bytes, 0, out, 2, n);
      return out;
    }
    if (n <= 0xFFFF) {
      byte[] out = new byte[3 + n];
      out[0] = (byte) 0x59;
      out[1] = (byte) (n >> 8);
      out[2] = (byte) n;
      System.arraycopy(bytes, 0, out, 3, n);
      return out;
    }
    byte[] out = new byte[5 + n];
    out[0] = (byte) 0x5A;
    out[1] = (byte) (n >> 24);
    out[2] = (byte) (n >> 16);
    out[3] = (byte) (n >> 8);
    out[4] = (byte) n;
    System.arraycopy(bytes, 0, out, 5, n);
    return out;
  }

  /** Concatenation. Package-visible, shared with {@link ByronObft} and {@link ByronGenesisUtxo}. */
  static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] p : parts) {
      total += p.length;
    }
    byte[] out = new byte[total];
    int pos = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, pos, p.length);
      pos += p.length;
    }
    return out;
  }
}
