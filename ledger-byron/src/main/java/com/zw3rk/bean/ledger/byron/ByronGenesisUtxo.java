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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Sha3;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * The Byron <b>genesis UTxO</b> derivation (genesis-sync M8.5, ledger). Mainnet's entire starting
 * balance is the AVVM (Ada Voucher Vending Machine) distribution — 14,505 <i>redeem</i> outputs,
 * each owned by a 32-byte Ed25519 redeem public key from the byron-genesis {@code avvmDistr} map.
 * cardano-ledger ({@code Cardano.Chain.UTxO.GenesisUTxO}) builds the genesis UTxO as, per balance,
 * {@code (TxInUtxo (txId addr) 0, TxOut addr coin)} where {@code addr = makeRedeemAddress pk} and
 * {@code txId = serializeCborHash addr = Blake2b256(CBOR addr)}.
 *
 * <p>A Byron <b>redeem address</b> ({@code Cardano.Chain.Common.Address}) is built from the
 * spending data and an empty attribute set:
 *
 * <pre>
 *   spendingData = RedeemASD pk            = [2, bstr32(pk)]          ; AddrSpendingData tag 2
 *   addrType     = ATRedeem                = 2
 *   Address'     = [addrType, spendingData, attrs]                   ; the hashed pre-image
 *   addrRoot     = Blake2b224(SHA3-256(CBOR Address'))               ; the double-hash address root
 *   address      = encodeCrcProtected (addrRoot, attrs, addrType)
 *                = [ #6.24(bstr .cbor [addrRoot, attrs, addrType]), crc32 ]
 * </pre>
 *
 * For a mainnet redeem address the attribute set is empty ({@code 0xa0}, an empty CBOR map) — no HD
 * derivation path and no network-magic attribute (mainnet is {@code NetworkMainOrStage}).
 *
 * <p><b>Mainnet only by construction — a real bound, not a stylistic note.</b> Upstream's {@code
 * makeRedeemAddress :: NetworkMagic -> RedeemVerificationKey -> Address} takes the magic and puts
 * it in the attributes (cardano-ledger 9edd1c664054803348e5f9edfa13529e4e844284, {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrAttributes.hs}):
 *
 * <pre>
 *   NetworkMainOrStage -&gt; []                                    ; attribute OMITTED =&gt; a0
 *   NetworkTestnet x   -&gt; [(2, \_ -&gt; serialize byronProtVer x)]  ; key 2, Word32    =&gt; a1 02 45 1a XXXXXXXX
 * </pre>
 *
 * <p>{@link #redeemAddress} hardcodes the {@code a0} arm, so on a network with a non-zero {@code
 * protocolMagic} it would derive the wrong address root, hence the wrong address and the wrong
 * genesis {@code TxId} — silently, with no decode left to fail. Nothing exercises that today:
 * mainnet is the only Cardano network with a non-empty {@code avvmDistr} (preview's is {@code {}}),
 * and non-AVVM genesis balances go through {@link #addressEntry(ByronAddress, long)}, which takes
 * an already-decoded address and therefore carries whatever attributes it really has. A genesis
 * with both a testnet magic and AVVM entries would need the magic threaded in from the caller —
 * only the caller knows it — so that fix belongs at the {@code GenesisUtxo.fromByronGenesis} seam,
 * not here.
 *
 * <p><b>Verified against real mainnet data:</b> seeding a UTxO set with the {@code (redeemTxId, 0)}
 * of all 14,505 AVVM keys and replaying every Byron transaction in mainnet immutable chunks 0–80
 * (811,102 txs) leaves <b>zero dangling inputs</b> — every spent input resolves either to a prior
 * tx or to a genesis AVVM output. That no-dangling invariant pins this derivation byte-for-byte.
 *
 * <p>All methods are pure and side-effect free. {@code byte[]} returns are fresh arrays.
 */
public final class ByronGenesisUtxo {

  private ByronGenesisUtxo() {}

  /**
   * The verbatim CBOR bytes of the Byron <b>redeem address</b> for a 32-byte Ed25519 redeem public
   * key (an {@code avvmDistr} entry). This is the {@code address} that appears in the genesis
   * {@code TxOut}; hashing it ({@link #redeemTxId}) gives the genesis input's tx id.
   *
   * @param redeemPubKey the 32-byte Ed25519 redeem verification key
   * @return the CRC-protected Byron address CBOR ({@code [#6.24(...), crc32]})
   */
  public static byte[] redeemAddress(byte[] redeemPubKey) {
    if (redeemPubKey.length != 32) {
      throw new IllegalArgumentException(
          "redeem public key must be 32 bytes: " + redeemPubKey.length);
    }
    // Address' = [addrType=2, spendingData=[2, bstr32(pk)], attrs={}]  (a canonical 3-element
    // array).
    byte[] addrPrime =
        ByronWitness.concat(
            new byte[] {(byte) 0x83, 0x02, (byte) 0x82, 0x02, 0x58, 0x20},
            redeemPubKey,
            new byte[] {(byte) 0xa0});
    // addrRoot = Blake2b224(SHA3-256(Address')) — the Byron double-hash address root (28 bytes).
    byte[] root = Blake2b.hash224(Sha3.hash256(addrPrime));
    // The CRC-protected pre-image: [addrRoot(bstr28), attrs={}, addrType=2].
    byte[] inner =
        ByronWitness.concat(
            new byte[] {(byte) 0x83, 0x58, 0x1c}, root, new byte[] {(byte) 0xa0, 0x02});
    CRC32 crc = new CRC32();
    crc.update(inner);
    long crcValue = crc.getValue();
    // address = [ #6.24(bstr inner), crc32 ].  inner is < 256 bytes, so a one-byte bstr length
    // form. The whole 40-byte address is framed in one allocation instead of three concats.
    byte[] address = new byte[1 + 4 + inner.length + 5];
    int pos = 0;
    address[pos++] = (byte) 0x82;
    address[pos++] = (byte) 0xd8;
    address[pos++] = 0x18;
    address[pos++] = 0x58;
    address[pos++] = (byte) inner.length;
    System.arraycopy(inner, 0, address, pos, inner.length);
    pos += inner.length;
    address[pos++] = 0x1a;
    address[pos++] = (byte) (crcValue >>> 24);
    address[pos++] = (byte) (crcValue >>> 16);
    address[pos++] = (byte) (crcValue >>> 8);
    address[pos] = (byte) crcValue;
    return address;
  }

  /**
   * The genesis input tx id for a redeem address: {@code Blake2b256(CBOR address)} (cardano-ledger
   * {@code serializeCborHash addr}). The genesis {@code TxIn} is {@code (redeemTxId, 0)}.
   *
   * @param redeemPubKey the 32-byte Ed25519 redeem verification key
   * @return the 32-byte Blake2b-256 genesis transaction id
   */
  public static byte[] redeemTxId(byte[] redeemPubKey) {
    return txIdOfAddress(redeemAddress(redeemPubKey));
  }

  /** The genesis tx id of an already-built Byron address: {@code Blake2b256(CBOR address)}. */
  private static byte[] txIdOfAddress(byte[] address) {
    return Blake2b.hash256(address);
  }

  /**
   * The genesis UTxO entry for one AVVM balance: the {@link ByronTx.Input} {@code (redeemTxId, 0)}
   * and the {@link ByronTx.Output} {@code (redeemAddress, coin)} it funds.
   *
   * @param redeemPubKey the 32-byte Ed25519 redeem verification key
   * @param coin the lovelace balance assigned to this key in {@code avvmDistr}
   */
  public static GenesisEntry avvmEntry(byte[] redeemPubKey, long coin) {
    byte[] address = redeemAddress(redeemPubKey);
    return addressEntry(address, coin);
  }

  /**
   * The genesis UTxO entry for one non-AVVM balance whose CRC-validated Byron address is already
   * decoded. Its input uses the same empirically pinned {@code Blake2b256(CBOR address)} derivation
   * as an AVVM redeem output.
   */
  public static GenesisEntry addressEntry(ByronAddress address, long coin) {
    Objects.requireNonNull(address, "address");
    return addressEntry(address.toCbor(), coin);
  }

  private static GenesisEntry addressEntry(byte[] address, long coin) {
    return new GenesisEntry(
        new ByronTx.Input(txIdOfAddress(address), 0), new ByronTx.Output(address, coin));
  }

  /** A genesis UTxO entry: the unspent {@link ByronTx.Input} and the {@link ByronTx.Output}. */
  public record GenesisEntry(ByronTx.Input input, ByronTx.Output output) {}
}
