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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.byron.ByronTxRules;
import com.zw3rk.bean.ledger.byron.ByronTxRules.AddressFacts;
import com.zw3rk.bean.ledger.byron.ByronTxRules.Context;
import com.zw3rk.bean.ledger.byron.ByronTxRules.FeePolicy;
import com.zw3rk.bean.ledger.byron.ByronTxRules.NetworkMagicSetting;
import com.zw3rk.bean.ledger.byron.ByronTxRules.Verdict;
import com.zw3rk.bean.ledger.byron.ByronWitness;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC12 (c): the Byron transaction rules a UTxO fold can judge besides inputs and value, at
 * cardano-ledger a8202cd7f3 (identical at c3a0e07e89), {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs}:
 *
 * <ul>
 *   <li>{@code validateTxAux} {@code :183-234}: {@code txSize <= ppMaxTxSize} ({@code :191-193},
 *       the size of the {@code [tx, witnesses]} bytes, {@code :224-225}) and {@code fee >= a +
 *       ceiling(b * size)} ({@code :196-199, :217, :229-234}; {@code
 *       Chain/Common/TxSizeLinear.hs:81-86}), zero for a transaction of redeem inputs only ({@code
 *       isRedeemUTxO}, {@code Chain/UTxO/UTxO.hs:190-194});
 *   <li>{@code validateTx} {@code :241-259}: unknown transaction attributes under 128 bytes ({@code
 *       :249-251}), and {@code validateTxOutNM} {@code :281-295}: unknown address attributes under
 *       128 bytes, the network magic of every output the network's.
 * </ul>
 *
 * Before this change the fold judged none of these: a Byron transaction was refused only for a
 * dangling input, a coin out of range or outputs above its inputs. {@link ByronTxRules} is new, so
 * every negative below would have been accepted.
 */
final class Regression_hc12_byron_txaux_rules {

  private static final long MAINNET_MAGIC = 764824073L;
  private static final long PREPROD_MAGIC = 1L;
  // Both networks' Byron genesis blockVersionData: maxTxSize 4096, 155381 + 43.946 * size.
  private static final FeePolicy GENESIS_FEE =
      new FeePolicy(155_381L, BigInteger.valueOf(43_946_000_000L));

  private static Context context(long magic, NetworkMagicSetting setting) {
    return new Context(new ByronTxRules.Genesis(magic, 4096, GENESIS_FEE), setting);
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_hc12_byron_txaux_rules.class.getResourceAsStream("/byron/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + name);
      }
      return in.readAllBytes();
    }
  }

  // ------------------------------------------------------------------ fixture builders

  /** An attribute map {@code {key: value}} (keys ascending). */
  private static byte[] attributes(long[] keys, byte[][] values) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (int i = 0; i < keys.length; i++) {
      w.writeUInt(keys[i]).writeBytes(values[i]);
    }
    return w.toByteArray();
  }

  private static byte[] noAttributes() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** The CBOR of a canonical {@code Word32}, as attribute 2 carries it. */
  private static byte[] word32(long magic) {
    return new CborWriter().writeUInt(magic).toByteArray();
  }

  private static byte[] address(byte[] attributesCbor, int addrType) {
    return ByronAddress.encode(new byte[28], attributesCbor, addrType);
  }

  private static byte[] addressWithMagic(long magic) {
    return address(attributes(new long[] {2}, new byte[][] {word32(magic)}), 0);
  }

  /** A Byron block carrying one {@code tx} with no witnesses and the update payload {@code upd}. */
  private static byte[] block(byte[] tx, byte[] upd) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeUInt(0) // header (opaque here)
        .writeArrayHeader(4)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeEncoded(tx)
        .writeArrayHeader(0) // witnesses
        .writeUInt(0) // ssc
        .writeUInt(0) // dlg
        .writeEncoded(upd)
        .writeArrayHeader(1) // extra: [{}], the empty ExtraBodyData (HC49)
        .writeMapHeader(0)
        .toByteArray();
  }

  private static byte[] emptyUpdate() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  /** {@code [[txin], [txout...], attributes]} spending {@code (0^32, 0)}. */
  private static byte[] tx(List<byte[]> outputAddresses, long coin, byte[] txAttributes) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(new byte[32]).writeUInt(0).toByteArray();
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeCborInCbor(outRef)
            .writeArrayHeader(outputAddresses.size());
    for (byte[] a : outputAddresses) {
      w.writeArrayHeader(2).writeEncoded(a).writeUInt(coin);
    }
    return w.writeEncoded(txAttributes).toByteArray();
  }

  private static ByronTx decodeOne(byte[] tx) {
    return ByronTx.decodeBlock(block(tx, emptyUpdate())).txs().get(0);
  }

  private static List<AddressFacts> facts(ByronTx tx) {
    List<AddressFacts> out = new ArrayList<>();
    for (ByronTx.Output o : tx.outputs()) {
      out.add(ByronTxRules.addressFacts(o.address()));
    }
    return out;
  }

  private static ByronTxRules.Judgement judge(
      Context c, ByronTx tx, long fee, Boolean allInputsRedeem) {
    return ByronTxRules.judge(c, tx, facts(tx), BigInteger.valueOf(fee), allInputsRedeem);
  }

  private static long minimumFee(int size) {
    // 155381 + ceiling(size * 43.946)
    return 155_381L + (size * 43_946L + 999) / 1000;
  }

  private static ByronTx preprodTx() {
    return decodeOne(tx(List.of(addressWithMagic(PREPROD_MAGIC)), 1_000_000, noAttributes()));
  }

  // ------------------------------------------------------------------ positive controls

  @Test
  void realMainnetRedeemTransactionsPassWithTheGenesisParameters() throws IOException {
    // Three real mainnet Byron transactions, each signed by a redeem witness: an AVVM redemption.
    List<ByronTx> txs = ByronTx.decodeBlock(resource("mainnet-byron-block-multitx.cbor")).txs();
    Context mainnet = context(MAINNET_MAGIC, NetworkMagicSetting.REQUIRES_NO_MAGIC);
    assertEquals(3, txs.size());
    for (ByronTx tx : txs) {
      assertTrue(tx.witnesses().stream().allMatch(ByronWitness::redeem));
      assertTrue(tx.auxSize() > 0 && tx.auxSize() <= 4096);
      assertEquals(0, tx.unknownAttributesLength());
      assertEquals(Verdict.PASS, judge(mainnet, tx, 0, true).verdict(), "a redemption pays no fee");
      // The redeem exemption carries the verdict: the same transaction from a non-redeem input
      // pays less than the minimum fee.
      assertEquals(Verdict.FAIL, judge(mainnet, tx, 0, false).verdict());
    }
  }

  @Test
  void theMinimumFeeIsTheBoundary() {
    ByronTx tx = preprodTx();
    Context preprod = context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC);
    long min = minimumFee(tx.auxSize());
    assertEquals(Verdict.PASS, judge(preprod, tx, min, false).verdict());
    ByronTxRules.Judgement below = judge(preprod, tx, min - 1, false);
    assertEquals(Verdict.FAIL, below.verdict());
    assertTrue(below.failure().startsWith("TxValidationFeeTooSmall"), below.failure());
  }

  @Test
  void theSizeIsTheWholeTxAuxItem() {
    byte[] txBytes = tx(List.of(addressWithMagic(PREPROD_MAGIC)), 1, noAttributes());
    // [tx, []]: a 1-byte array header, the tx, a 1-byte empty witness list.
    assertEquals(txBytes.length + 2, decodeOne(txBytes).auxSize());
  }

  // ------------------------------------------------------------------ negatives, one per check

  @Test
  void aTransactionAboveMaxTxSizeIsRefused() {
    List<byte[]> outs = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      outs.add(addressWithMagic(PREPROD_MAGIC));
    }
    ByronTx big = decodeOne(tx(outs, 1_000_000, noAttributes()));
    assertTrue(big.auxSize() > 4096, "fixture: " + big.auxSize());
    ByronTxRules.Judgement j =
        judge(context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC), big, 10_000_000, false);
    assertEquals(Verdict.FAIL, j.verdict());
    assertTrue(j.failure().startsWith("TxValidationTxTooLarge"), j.failure());
  }

  @Test
  void unknownTransactionAttributesOf128BytesAreRefused() {
    Context c = context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC);
    byte[] out = addressWithMagic(PREPROD_MAGIC);
    ByronTx under =
        decodeOne(tx(List.of(out), 1, attributes(new long[] {9}, new byte[][] {new byte[127]})));
    ByronTx at =
        decodeOne(tx(List.of(out), 1, attributes(new long[] {9}, new byte[][] {new byte[128]})));
    assertEquals(127, under.unknownAttributesLength());
    assertEquals(Verdict.PASS, judge(c, under, 10_000_000, false).verdict());
    ByronTxRules.Judgement j = judge(c, at, 10_000_000, false);
    assertEquals(Verdict.FAIL, j.verdict());
    assertTrue(j.failure().startsWith("TxValidationUnknownAttributes"), j.failure());
  }

  @Test
  void unknownAddressAttributesOf128BytesAreRefused() {
    Context c = context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC);
    byte[] magic = word32(PREPROD_MAGIC);
    byte[] under = address(attributes(new long[] {2, 7}, new byte[][] {magic, new byte[127]}), 0);
    byte[] at = address(attributes(new long[] {2, 7}, new byte[][] {magic, new byte[128]}), 0);
    // Attribute 1 (the derivation path) is known: its length does not count. Its value is the CBOR
    // of one canonical byte string (300 bytes in all), as upstream decodes it (HC49).
    byte[] longPath =
        address(
            attributes(
                new long[] {1, 2},
                new byte[][] {new CborWriter().writeBytes(new byte[297]).toByteArray(), magic}),
            0);
    assertEquals(
        Verdict.PASS,
        judge(c, decodeOne(tx(List.of(under), 1, noAttributes())), 10_000_000, false).verdict());
    assertEquals(
        Verdict.PASS,
        judge(c, decodeOne(tx(List.of(longPath), 1, noAttributes())), 10_000_000, false).verdict());
    ByronTxRules.Judgement j =
        judge(c, decodeOne(tx(List.of(at), 1, noAttributes())), 10_000_000, false);
    assertEquals(Verdict.FAIL, j.verdict());
    assertTrue(j.failure().startsWith("TxValidationUnknownAddressAttributes"), j.failure());
  }

  @Test
  void anOutputOfAnotherNetworkIsRefused() {
    byte[] noMagic = address(noAttributes(), 0);
    byte[] preprod = addressWithMagic(PREPROD_MAGIC);
    byte[] other = addressWithMagic(2);
    byte[] nonCanonical = address(attributes(new long[] {2}, new byte[][] {{0x18, 0x01}}), 0);
    Context magic = context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC);
    Context none = context(MAINNET_MAGIC, NetworkMagicSetting.REQUIRES_NO_MAGIC);
    Context unknown = context(PREPROD_MAGIC, null);

    assertEquals(Verdict.PASS, verdictFor(magic, preprod));
    assertEquals(Verdict.FAIL, verdictFor(magic, noMagic));
    assertEquals(Verdict.FAIL, verdictFor(magic, other));
    // HC49: by default the decode itself refuses this address (cardano.bean.byron.address.enforce,
    // on since 2026-11-15); under the count-only escape hatch the network rule refuses it (HC12).
    assertThrows(
        CborException.class, () -> decodeOne(tx(List.of(nonCanonical), 1, noAttributes())));
    System.setProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY, "false");
    try {
      assertEquals(Verdict.FAIL, verdictFor(magic, nonCanonical));
    } finally {
      System.clearProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY);
    }
    assertEquals(Verdict.PASS, verdictFor(none, noMagic));
    assertEquals(Verdict.FAIL, verdictFor(none, addressWithMagic(MAINNET_MAGIC)));
    // The node configuration's setting unknown: refuse only what both settings refuse.
    assertEquals(Verdict.ABSTAIN, verdictFor(unknown, preprod));
    assertEquals(Verdict.ABSTAIN, verdictFor(unknown, noMagic));
    assertEquals(Verdict.FAIL, verdictFor(unknown, other));
  }

  @Test
  void theKnownNetworksSettingsAreTheirNodeConfigurations() {
    // HC12-L1: mainnet-config.json RequiresNoMagic; the preprod/preview configurations
    // RequiresMagic; any other network is not known.
    assertEquals(
        NetworkMagicSetting.REQUIRES_NO_MAGIC, NetworkMagicSetting.ofKnownNetwork(MAINNET_MAGIC));
    assertEquals(NetworkMagicSetting.REQUIRES_MAGIC, NetworkMagicSetting.ofKnownNetwork(1));
    assertEquals(NetworkMagicSetting.REQUIRES_MAGIC, NetworkMagicSetting.ofKnownNetwork(2));
    assertEquals(null, NetworkMagicSetting.ofKnownNetwork(164));
    assertEquals(NetworkMagicSetting.REQUIRES_MAGIC, NetworkMagicSetting.parse("RequiresMagic"));
  }

  private static Verdict verdictFor(Context c, byte[] outputAddress) {
    return judge(c, decodeOne(tx(List.of(outputAddress), 1, noAttributes())), 10_000_000, false)
        .verdict();
  }

  // ------------------------------------------------------------------ abstain paths

  @Test
  void withoutTheGenesisParametersTheParameterChecksAbstain() {
    ByronTx tx = preprodTx();
    assertEquals(Verdict.ABSTAIN, judge(null, tx, 0, false).verdict());
    // A parameter-free check still refuses.
    ByronTx attrs =
        decodeOne(
            tx(
                List.of(addressWithMagic(PREPROD_MAGIC)),
                1,
                attributes(new long[] {9}, new byte[][] {new byte[200]})));
    assertEquals(Verdict.FAIL, judge(null, attrs, 10_000_000, false).verdict());
  }

  @Test
  void aFeeBelowTheMinimumAbstainsWhenTheInputsMayBeRedeem() {
    ByronTx tx = preprodTx();
    Context c = context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC);
    assertEquals(Verdict.ABSTAIN, judge(c, tx, 0, null).verdict());
    assertEquals(Verdict.PASS, judge(c, tx, 0, true).verdict());
  }

  // HC12 (c) round 3: the candidate-superset behaviour these three tests pinned (a proposed value
  // made its check abstain; a second proposal widened the set) is replaced by real adoption
  // tracking (Regression_hc12c_byron_update_adoption). A genesis without the update system's facts
  // (this file's three-argument Genesis) cannot follow adoptions: its parameters stand until a
  // block carries a proposal or a vote, and are unknown from then on.

  /** Take a block through the context the way the fold does. */
  private static void apply(Context c, byte[] block) {
    ByronTx.Body body = ByronTx.decodeBlock(block);
    c.leaveBlock(c.enterBlock(block), block, body.updatePayload());
  }

  @Test
  void withoutTheUpdateSystemAProposalForgetsTheParameters() {
    Context c = context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC);
    apply(
        c,
        block(
            tx(List.of(addressWithMagic(PREPROD_MAGIC)), 1, noAttributes()),
            update(65_536L, new BigInteger[] {BigInteger.ZERO, BigInteger.ZERO})));
    assertFalse(c.parametersKnown(), c.describe());
    assertTrue(c.describe().contains("lacks the update system"), c.describe());
    assertEquals(Verdict.ABSTAIN, judge(c, preprodTx(), 0, false).verdict());
  }

  @Test
  void anUnreadableUpdatePayloadForgetsTheParameters() {
    Context c = context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC);
    apply(
        c,
        block(
            tx(List.of(addressWithMagic(PREPROD_MAGIC)), 1, noAttributes()),
            new CborWriter().writeUInt(0).toByteArray()));
    assertFalse(c.parametersKnown());
    assertTrue(c.describe().contains("parameters=unknown"), c.describe());
    assertEquals(Verdict.ABSTAIN, judge(c, preprodTx(), 0, false).verdict());
  }

  @Test
  void anEmptyUpdatePayloadChangesNothing() {
    Context c = context(PREPROD_MAGIC, NetworkMagicSetting.REQUIRES_MAGIC);
    apply(c, block(tx(List.of(addressWithMagic(PREPROD_MAGIC)), 1, noAttributes()), emptyUpdate()));
    assertTrue(c.parametersKnown());
    assertEquals(Verdict.FAIL, judge(c, preprodTx(), 0, false).verdict());
  }

  /** An update payload with one proposal naming {@code maxTxSize} and/or a fee policy. */
  private static byte[] update(Long maxTxSize, BigInteger[] feeNano) {
    CborWriter ppu = new CborWriter().writeArrayHeader(14);
    for (int field = 0; field < 14; field++) {
      if (field == 4 && maxTxSize != null) {
        ppu.writeArrayHeader(1).writeUInt(maxTxSize);
      } else if (field == 12 && feeNano != null) {
        byte[] linear =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(feeNano[0].longValueExact())
                .writeUInt(feeNano[1].longValueExact())
                .toByteArray();
        ppu.writeArrayHeader(1).writeArrayHeader(2).writeUInt(0).writeCborInCbor(linear);
      } else {
        ppu.writeArrayHeader(0);
      }
    }
    byte[] proposal =
        new CborWriter()
            .writeArrayHeader(7)
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeUInt(0)
            .writeUInt(0) // protocol version
            .writeEncoded(ppu.toByteArray())
            .writeArrayHeader(2)
            .writeText("cardano-sl")
            .writeUInt(1) // software version
            .writeMapHeader(0) // metadata
            .writeMapHeader(0) // attributes
            .writeBytes(new byte[64]) // issuer
            .writeBytes(new byte[64]) // signature
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(1)
        .writeEncoded(proposal)
        .writeArrayHeader(0) // votes
        .toByteArray();
  }
}
