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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Comparator;
import java.util.TreeMap;

/**
 * Re-encode a UTxO-HD MemPack {@code TxOut} (a value in the snapshot's {@code tables} map) as a
 * Conway CBOR {@code TxOut} {@code {0: address, 1: value}}, so the UTxO loaded from a snapshot can
 * be served over N2C {@code GetUTxOByAddress}/{@code GetUTxOByTxIn} to a {@code cardano-cli} that
 * expects the era's on-the-wire TxOut. The MemPack constructor tag (the first byte) selects the
 * layout (verified against a real Preview snapshot — see {@code MithrilSnapshotLoadTest}):
 *
 * <ul>
 *   <li>0,1,4,5 — a {@code CompactAddr} (VarLen-prefixed raw CIP-19 bytes) then a {@code
 *       CompactValue}; tag 1 also carries a datum hash, 4 an inline datum, 5 a reference script.
 *   <li>2,3 — the compact ada-only base-address form: a staking {@code Credential} (1-byte tag +
 *       28-byte hash), an {@code Addr28Extra} (the packed payment hash) and a {@code CompactForm
 *       Coin}; tag 3 also a datum hash.
 * </ul>
 *
 * <p>The address and value are reproduced exactly; datum/script options (tags 1/3/4/5) are
 * <b>omitted</b> — enough for {@code query utxo} display and balancing non-script {@code
 * transaction build} inputs (the pool-registration path), not for spending a script output. The
 * {@code networkId} (0 testnet / 1 mainnet) fills the reconstructed base-address header for tags
 * 2/3, whose compact form drops it.
 */
public final class MemPackTxOut {

  private MemPackTxOut() {}

  private static final int BASE_ADDRESS_LEN = 57; // header + 28-byte payment + 28-byte stake

  /** Conway canonical map-key order: shorter byte strings first, then unsigned-lexicographic. */
  private static final Comparator<byte[]> CANONICAL =
      Comparator.<byte[]>comparingInt(b -> b.length).thenComparing(Arrays::compareUnsigned);

  /**
   * The full CIP-19 address of a MemPack TxOut — for filtering {@code GetUTxOByAddress} without
   * re-encoding the whole output.
   */
  public static byte[] addressOf(MemorySegment v, int networkId) {
    long[] pos = {0};
    int tag = u8(v, pos);
    return switch (tag) {
      case 0, 1, 4, 5 -> {
        long addrLen = varLen(v, pos);
        yield slice(v, pos[0], (int) addrLen);
      }
      case 2, 3 -> reconstructBaseAddress(v, pos, networkId);
      default -> throw new IllegalStateException("unknown MemPack TxOut tag " + tag);
    };
  }

  /** Re-encode a MemPack TxOut as a Conway CBOR {@code {0: address, 1: value}} item. */
  public static byte[] toConwayTxOut(MemorySegment v, int networkId) {
    long[] pos = {0};
    int tag = u8(v, pos);
    byte[] address;
    Transaction.Value value;
    switch (tag) {
      case 0, 1, 4, 5 -> {
        long addrLen = varLen(v, pos);
        address = slice(v, pos[0], (int) addrLen);
        pos[0] += addrLen;
        value = MaryCompactValue.decodeValue(v, pos);
      }
      case 2, 3 -> {
        address =
            reconstructBaseAddress(v, pos, networkId); // advances pos past stake + Addr28Extra
        u8(v, pos); // CompactForm Coin tag (0x00)
        value = Transaction.Value.ada(varLen(v, pos));
      }
      default -> throw new IllegalStateException("unknown MemPack TxOut tag " + tag);
    }
    CborWriter w = new CborWriter();
    w.writeMapHeader(2);
    w.writeUInt(0).writeBytes(address);
    w.writeUInt(1);
    writeValue(w, value);
    return w.toByteArray();
  }

  /**
   * Reconstruct the 57-byte CIP-19 base address from a tag-2/3 compact form, advancing {@code pos}
   * past the staking credential (tag + 28-byte hash) and the 32-byte {@code Addr28Extra}. The
   * payment credential (hash + key/script bit) comes from the Addr28Extra; the staking credential's
   * key/script bit from its leading tag; the network id is supplied (the compact form omits it).
   */
  private static byte[] reconstructBaseAddress(MemorySegment v, long[] pos, int networkId) {
    // MemPack Credential tag = the constructor index of `data Credential = ScriptHashObj |
    // KeyHashObj` (cardano-ledger Credential.hs): 0 = ScriptHashObj (script), 1 = KeyHashObj (key)
    // —
    // NOT 0=key. Getting this backwards set the address's stake-script header bit (0x20) on
    // key-stake
    // outputs, so query utxo returned a wrong address (type 2 vs the node's type 0). Caught by the
    // live cardano-node soak cross-check (the offline test missed it — loadUtxo skips the stake
    // cred).
    int stakeTag = u8(v, pos);
    boolean stakeIsScript = stakeTag == 0;
    byte[] stakeHash = slice(v, pos[0], 28);
    pos[0] += 28;
    Credential payment = Addresses.fromAddr28Extra(v, pos[0]);
    pos[0] += 32;
    int header = (stakeIsScript ? 0x20 : 0) | (payment.isScript() ? 0x10 : 0) | (networkId & 0x0F);
    byte[] addr = new byte[BASE_ADDRESS_LEN];
    addr[0] = (byte) header;
    System.arraycopy(payment.hash(), 0, addr, 1, 28);
    System.arraycopy(stakeHash, 0, addr, 29, 28);
    return addr;
  }

  /** Conway output value: a bare coin, or {@code [coin, {policy => {name => amount}}]}. */
  private static void writeValue(CborWriter w, Transaction.Value value) {
    if (value.multiAsset().isEmpty()) {
      w.writeUInt(value.coin());
      return;
    }
    w.writeArrayHeader(2);
    w.writeUInt(value.coin());
    writeMultiAsset(w, value.multiAsset());
  }

  /**
   * Group {@code {AssetId => amount}} into {@code {policy => {name => amount}}} in canonical order.
   */
  private static void writeMultiAsset(CborWriter w, MultiAsset multiAsset) {
    TreeMap<byte[], TreeMap<byte[], BigInteger>> byPolicy = new TreeMap<>(CANONICAL);
    multiAsset
        .quantities()
        .forEach(
            (id, amount) ->
                byPolicy
                    .computeIfAbsent(id.policyId(), k -> new TreeMap<>(CANONICAL))
                    .put(id.assetName(), amount));
    w.writeMapHeader(byPolicy.size());
    byPolicy.forEach(
        (policy, assets) -> {
          w.writeBytes(policy);
          w.writeMapHeader(assets.size());
          assets.forEach(
              (name, amount) -> {
                w.writeBytes(name);
                if (amount.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                  // Amount exceeds uint64 range for writeUInt — encode as positive bignum (tag 2).
                  byte[] bigEndian = amount.toByteArray();
                  w.writeTag(2);
                  w.writeBytes(bigEndian);
                } else {
                  w.writeUInt(amount.longValue());
                }
              });
        });
  }

  private static byte[] slice(MemorySegment seg, long offset, int length) {
    byte[] out = new byte[length];
    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, out, 0, length);
    return out;
  }

  private static int u8(MemorySegment seg, long[] pos) {
    return seg.get(ValueLayout.JAVA_BYTE, pos[0]++) & 0xFF;
  }

  /** MemPack VarLen: base-128 big-endian varint, high bit continues. */
  private static long varLen(MemorySegment seg, long[] pos) {
    long value = 0;
    int b;
    do {
      b = u8(seg, pos);
      value = (value << 7) | (b & 0x7F);
    } while ((b & 0x80) != 0);
    return value;
  }
}
