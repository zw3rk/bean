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
package com.zw3rk.bean.ledger.dijkstra.regression;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A two-level Dijkstra hierarchy whose <em>parent</em> carries certificates: the wire form, the
 * UTxO it spends and the validator that judges it (E3, N9).
 *
 * <p>The parent spends {@link #PARENT_COIN} and pays one output; the single sub-transaction spends
 * {@link #SUB_COIN} into an output of the same coin and carries no certificate, withdrawal or
 * governance. The fee is 0 and the minimum fee is off, so the aggregate balances exactly when the
 * parent's output is its input plus the refunds minus the deposits its certificates declare.
 *
 * <p>Every credential a certificate names is the key hash of the one key that signs both levels, so
 * the witness rule passes and the certificate rule is what the verdict turns on.
 */
final class HierarchyCertificateFixtures {

  private HierarchyCertificateFixtures() {}

  static final long KEY_DEPOSIT = 2_000_000L;
  static final long DREP_DEPOSIT = 500_000_000L;
  static final long PARENT_COIN = 600_000_000L;
  static final long SUB_COIN = 3_000_000L;

  private static final int NETWORK = 0;
  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xB2);

  /** {@code minFee} off; {@code keyDeposit} and {@code dRepDeposit} as on mainnet. */
  private static final ProtocolParams PP =
      new ProtocolParams(
          0,
          0,
          KEY_DEPOSIT,
          0,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          0,
          0,
          0,
          0,
          null,
          Ratio.ZERO,
          Ratio.ZERO,
          0,
          0,
          0,
          DREP_DEPOSIT,
          18);

  static byte[] keyHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  }

  /** The stake credential and DRep every certificate of these fixtures names. */
  static Credential credential() {
    return Credential.keyHash(keyHash());
  }

  /** A validator over the two inputs the hierarchy spends, with no certificate state wired. */
  static DijkstraLedgerValidator validator() {
    Credential payment = Credential.keyHash(keyHash());
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0), new UtxoEntry(PARENT_COIN, payment, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(SUB_COIN, payment, MultiAsset.EMPTY));
    return new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), PP, NETWORK);
  }

  // ---- certificates -----------------------------------------------------------------------------

  /** {@code reg_cert = (7, stake_credential, coin)}. */
  static byte[] regStake(long deposit) {
    return credentialCert(7).writeUInt(deposit).toByteArray();
  }

  /** {@code unreg_cert = (8, stake_credential, coin)}. */
  static byte[] unregStake(long refund) {
    return credentialCert(8).writeUInt(refund).toByteArray();
  }

  /** {@code reg_drep_cert = (16, drep_credential, coin, anchor / nil)}. */
  static byte[] regDRep(long deposit) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(keyHash())
        .writeUInt(deposit)
        .writeNull()
        .toByteArray();
  }

  /** {@code unreg_drep_cert = (17, drep_credential, coin)}. */
  static byte[] unregDRep(long refund) {
    return credentialCert(17).writeUInt(refund).toByteArray();
  }

  /** {@code [tag, [0, keyHash]} of a three-field certificate, the coin still to be written. */
  private static CborWriter credentialCert(int tag) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(tag)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(keyHash());
  }

  // ---- the hierarchy ----------------------------------------------------------------------------

  /**
   * The hierarchy whose parent carries {@code certs} and pays {@link #PARENT_COIN} plus {@code
   * parentOutputDelta} (negative for a deposit, positive for a refund; unsigned arithmetic, so a
   * delta of {@code 2^63} or more is given as its two's complement).
   */
  static byte[] hierarchy(byte[] cert, long parentOutputDelta) {
    return hierarchy(parentOutputDelta, cert);
  }

  static byte[] hierarchy(long parentOutputDelta, byte[]... certs) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    address[0] = (byte) (0x60 | NETWORK);
    byte[] subBody =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SUB_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(SUB_COIN)
            .toByteArray();
    CborWriter parent =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PARENT_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(PARENT_COIN + parentOutputDelta)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeTag(258)
            .writeArrayHeader(certs.length);
    for (byte[] cert : certs) {
      parent.writeEncoded(cert);
    }
    byte[] parentBody =
        parent
            .writeUInt(23)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeEncoded(signed(subBody))
            .toByteArray();
    return signed(parentBody);
  }

  /** {@code [body, {0: [[vkey, signature]]}, nil]}, the signature over the body's hash. */
  private static byte[] signed(byte[] rawBody) {
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(SEED))
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(rawBody)))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(witnesses)
        .writeNull()
        .toByteArray();
  }

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
