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
package com.zw3rk.bean.ledger.dijkstra.plutus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilder;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.ContextError;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Level;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Pointer;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Redeemer;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Tag;
import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step L3 (J4): the V4 {@code TxInfo} of one level, {@link V4TxInfoBuilder}.
 *
 * <p>The rule is cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} (rc-2026w41),
 * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:574-629} ({@code toPlutusTxInfo}
 * for {@code 'PlutusV4}), its helpers at {@code :631-771, 958-1058}, and the bytes of plutus {@code
 * 261766ad} (1.71.0.0) {@code PlutusLedgerApi/V4/Contexts.hs:349-369}. The pin {@code a8202cd7f3}
 * has an older {@code PV4.TxInfo} ({@code TxInfo.hs:610-672} there: a fee field, {@code
 * txInfoSubTxIx = Nothing -- TODO}), and the relays' {@code cardano-ledger-conway-1.22.1.0} hands a
 * V4 script a V3 {@code TxInfo} whose purposes are a stub ({@code TxInfo.hs:438-480}, {@code
 * toPlutusScriptPurpose _ = error "stub: PlutusV4 not yet implemented"}). Neither carries a V4
 * script on any network bean follows, and the owner's ruling of 2026-10-14 makes {@code 505fa722}
 * the reference of the W41 generation this builder is gated on.
 *
 * <p>Ported: upstream's {@code Test/Cardano/Ledger/Dijkstra/TxInfoSpec.hs:83-262} at {@code
 * 505fa722} ("PlutusV4": the sub-transaction index, a pointer output, a Byron output, the first
 * error kind, the output order, the full translation of a spending purpose), and the first case of
 * {@code Imp/UtxowSpec.hs:295-323} (an extra redeemer at a key-locked certificate). The
 * "PlutusV1-V3" part of {@code TxInfoSpec.hs} (refusals 19-23) is the V1-V3 context's, Plutus V4
 * step L5. Every expected {@code Data} tree below is written from the field table of the
 * specification's section 3.3 and checked by two routes: bean's {@code Data} primitives, and
 * plutus's {@code encodeData} ({@code plutus-core/plutus-core/src/PlutusCore/Data.hs:146-197}) of
 * the tree against bean's {@code serialiseData} of the builder's bytes.
 */
final class V4TxInfoBuilderTest {

  // ---- Data trees and the two routes ----------------------------------------------------------

  private sealed interface D permits C, L, M, I, B {}

  private record C(long tag, List<D> fields) implements D {}

  private record L(List<D> items) implements D {}

  private record M(List<List<D>> pairs) implements D {}

  private record I(BigInteger value) implements D {}

  private record B(byte[] bytes) implements D {}

  private static D constr(long tag, D... fields) {
    return new C(tag, List.of(fields));
  }

  private static D list(D... items) {
    return new L(List.of(items));
  }

  private static D list(List<D> items) {
    return new L(items);
  }

  private static List<D> pair(D key, D value) {
    return List.of(key, value);
  }

  @SafeVarargs
  private static D map(List<D>... pairs) {
    return new M(List.of(pairs));
  }

  private static D i(long value) {
    return new I(BigInteger.valueOf(value));
  }

  private static D b(byte[] bytes) {
    return new B(bytes);
  }

  private static final D NOTHING = constr(1);

  private static D just(D d) {
    return constr(0, d);
  }

  private static D keyCred(byte[] hash) {
    return constr(0, b(hash));
  }

  private static D scriptCred(byte[] hash) {
    return constr(1, b(hash));
  }

  /** A {@code Value} with its ada entry first, then the given policy maps. */
  @SafeVarargs
  private static D value(long coin, List<D>... policies) {
    List<List<D>> pairs = new ArrayList<>();
    pairs.add(pair(b(new byte[0]), map(pair(b(new byte[0]), i(coin)))));
    pairs.addAll(List.of(policies));
    return new M(pairs);
  }

  private static byte[] bean(D d) {
    return switch (d) {
      case C c -> ScriptDataBuilder.constr(c.tag(), c.fields().stream().map(f -> bean(f)).toList());
      case L l -> ScriptDataBuilder.list(l.items().stream().map(x -> bean(x)).toList());
      case M m ->
          ScriptDataBuilder.map(
              m.pairs().stream().map(p -> new byte[][] {bean(p.get(0)), bean(p.get(1))}).toList());
      case I n -> ScriptDataBuilder.iBig(n.value());
      case B bs -> ScriptDataBuilder.b(bs.bytes());
    };
  }

  private static byte[] plutus(D d) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    plutus(d, out);
    return out.toByteArray();
  }

  private static void plutus(D d, ByteArrayOutputStream out) {
    switch (d) {
      case C c -> {
        if (c.tag() >= 0 && c.tag() < 7) {
          head(out, 6, 121 + c.tag());
        } else if (c.tag() >= 7 && c.tag() < 128) {
          head(out, 6, 1280 + (c.tag() - 7));
        } else {
          throw new IllegalArgumentException("tag-102 Constr is not used here");
        }
        plutusList(c.fields(), out);
      }
      case L l -> plutusList(l.items(), out);
      case M m -> {
        head(out, 5, m.pairs().size());
        for (List<D> p : m.pairs()) {
          plutus(p.get(0), out);
          plutus(p.get(1), out);
        }
      }
      case I n -> {
        if (n.value().bitLength() >= 64) {
          throw new IllegalArgumentException("bignum is not used here");
        }
        long v = n.value().longValueExact();
        if (v >= 0) {
          head(out, 0, v);
        } else {
          head(out, 1, -1 - v);
        }
      }
      case B bs -> {
        if (bs.bytes().length > 64) {
          throw new IllegalArgumentException("chunked bytestring is not used here");
        }
        head(out, 2, bs.bytes().length);
        out.writeBytes(bs.bytes());
      }
    }
  }

  private static void plutusList(List<D> items, ByteArrayOutputStream out) {
    if (items.isEmpty()) {
      out.write(0x80);
      return;
    }
    out.write(0x9f);
    for (D item : items) {
      plutus(item, out);
    }
    out.write(0xff);
  }

  private static void head(ByteArrayOutputStream out, int major, long n) {
    int m = major << 5;
    if (n < 24) {
      out.write(m | (int) n);
    } else if (n < 0x100) {
      out.write(m | 24);
      out.write((int) n);
    } else if (n < 0x10000) {
      out.write(m | 25);
      out.write((int) (n >> 8));
      out.write((int) n);
    } else if (n < 0x1_0000_0000L) {
      out.write(m | 26);
      for (int s = 24; s >= 0; s -= 8) {
        out.write((int) (n >> s));
      }
    } else {
      out.write(m | 27);
      for (int s = 56; s >= 0; s -= 8) {
        out.write((int) (n >> s));
      }
    }
  }

  private static byte[] serialiseData(byte[] data) {
    UplcAst.Const result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(new UplcAst.Const.DataValue(data)));
    return ((UplcAst.Const.ByteStringValue) result).bytes();
  }

  /** {@code actual} is the {@code expected} tree, by both routes. */
  private static void assertEncodes(D expected, byte[] actual) {
    HexFormat hex = HexFormat.of();
    assertArrayEquals(
        bean(expected), actual, () -> "route one (bean primitives): got " + hex.formatHex(actual));
    byte[] canonical = serialiseData(actual);
    assertArrayEquals(
        plutus(expected),
        canonical,
        () -> "route two (plutus encodeData): got " + hex.formatHex(canonical));
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private static byte[] filled(int n, int v) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) v);
    return a;
  }

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static final byte[] KH_A = filled(28, 0x11);
  private static final byte[] KH_B = filled(28, 0x12);
  private static final byte[] SH_A = filled(28, 0x21);
  private static final byte[] SH_B = filled(28, 0x22);
  private static final byte[] POOL = filled(28, 0x33);
  private static final byte[] POLICY_A = filled(28, 0x41);
  private static final byte[] POLICY_B = filled(28, 0x40); // sorts before POLICY_A
  private static final byte[] TXID_1 = filled(32, 0xa1);
  private static final byte[] TXID_2 = filled(32, 0xa2);
  private static final byte[] TXID_REF = filled(32, 0xb1);
  private static final byte[] TXID_GA = filled(32, 0xc1);
  private static final byte[] DATUM_HASH_IN = filled(32, 0xd1);
  private static final byte[] DATUM_HASH_OUT = filled(32, 0xd2);
  private static final byte[] TOK = ascii("tok");

  /** The respun magic-164 schedule: 1 s slots from 2026-07-01T00:00:00Z. */
  private static final SlotTime SLOTS = SlotTime.of(1_782_864_000_000L, 0);

  private static long posix(long slot) {
    return 1_782_864_000_000L + slot * 1000;
  }

  private static byte[] keyAccount(byte[] keyHash) {
    return concat(new byte[] {(byte) 0xe0}, keyHash);
  }

  private static byte[] scriptAccount(byte[] scriptHash) {
    return concat(new byte[] {(byte) 0xf0}, scriptHash);
  }

  /** An enterprise address (testnet) of a key or a script. */
  private static byte[] enterprise(boolean script, byte[] hash) {
    return concat(new byte[] {(byte) (script ? 0x70 : 0x60)}, hash);
  }

  /** A pointer address (testnet, key payment): header 0x40, the hash, then slot, txIx, certIx. */
  private static byte[] pointerAddress(byte[] keyHash) {
    return concat(new byte[] {0x40}, keyHash, new byte[] {0x05, 0x01, 0x02});
  }

  /** A bootstrap address: the leading CBOR array byte {@code 0x82} sets the Byron header bit. */
  private static byte[] byronAddress(int fill) {
    return concat(new byte[] {(byte) 0x82, (byte) 0xd8, 0x18}, filled(40, fill));
  }

  private static UtxoEntry keyEntry(long coin, byte[] keyHash) {
    return new UtxoEntry(
        coin, Credential.keyHash(keyHash), null, MultiAsset.EMPTY, null, null, null, null, 0);
  }

  private static void writeInput(CborWriter w, byte[] txId, long ix) {
    w.writeArrayHeader(2).writeBytes(txId).writeUInt(ix);
  }

  private static void writeCred(CborWriter w, boolean script, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(script ? 1 : 0).writeBytes(hash);
  }

  private static void writeGovActionId(CborWriter w, byte[] txId, long ix) {
    w.writeArrayHeader(2).writeBytes(txId).writeUInt(ix);
  }

  private static void writeProposal(
      CborWriter w, long deposit, byte[] account, Consumer<CborWriter> action) {
    w.writeArrayHeader(4).writeUInt(deposit).writeBytes(account);
    action.accept(w);
    w.writeArrayHeader(2).writeText("https://bean.example/p").writeBytes(filled(32, 0xee));
  }

  private static DijkstraTransaction decode(byte[] body) {
    return DijkstraTx.decodeBody(body, LeiosPrototype.W42);
  }

  /** A W41 level built in memory, as upstream's {@code TxInfoSpec} builds its transactions. */
  private static DijkstraTransaction inMemory(
      List<Transaction.Input> inputs, List<Transaction.Output> outputs) {
    Transaction tx =
        new Transaction(
            new byte[32],
            inputs,
            outputs,
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            0,
            0L,
            List.of(),
            List.of(),
            List.of(),
            false,
            Governance.TxGovernance.EMPTY,
            false,
            List.of());
    return new DijkstraTransaction(
        filled(32, 0x99),
        tx,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        LeiosPrototype.W42);
  }

  private static Level top(DijkstraTransaction body, List<Redeemer> redeemers) {
    return new Level(body, redeemers, List.of(), OptionalLong.empty());
  }

  private static Redeemer redeemer(Tag tag, long index, long data) {
    return new Redeemer(new Pointer(tag, index), ScriptDataBuilder.i(data));
  }

  private static ContextError contextError(Level level, Map<Transaction.Input, UtxoEntry> utxo) {
    return contextError(level, utxo, Map.of());
  }

  private static ContextError contextError(
      Level level, Map<Transaction.Input, UtxoEntry> utxo, Map<Pointer, byte[]> hashes) {
    return assertThrows(
        ContextError.class, () -> V4TxInfoBuilder.txInfo(level, utxo, SLOTS, hashes));
  }

  /** The 19 fields of a level that carries only inputs and outputs (section 3.3). */
  private static D plainLevel(byte[] id, D subTxIx, List<D> inputs, List<D> outputs) {
    return list(
        b(id),
        subTxIx,
        list(inputs),
        list(),
        list(outputs),
        map(),
        list(),
        map(),
        map(),
        map(),
        list(NOTHING, NOTHING),
        list(),
        map(),
        map(),
        map(),
        map(),
        list(),
        NOTHING,
        i(0));
  }

  /** {@code TxOut} at an enterprise key address with ada only and no datum or script. */
  private static D keyOut(byte[] keyHash, long coin) {
    return list(list(keyCred(keyHash), NOTHING), value(coin), constr(0), NOTHING);
  }

  // ---- TxInfoSpec.hs, "PlutusV4" ----------------------------------------------------------------

  /** {@code TxInfoSpec.hs} ("PlutusV4") at {@code 505fa722}, ported. */
  @Nested
  final class UpstreamTxInfoSpec {

    /**
     * "Threads the sub-transaction index into txInfoSubTxIx" ({@code :93-102}): a sub-transaction
     * at {@code i} has {@code Just i} ({@code TxInfo.hs:615-618}).
     */
    @Test
    void threadsTheSubTransactionIndexIntoTxInfoSubTxIx() {
      for (long ix : new long[] {0, 1, 7, 65_535}) {
        Level level =
            new Level(inMemory(List.of(), List.of()), List.of(), List.of(), OptionalLong.of(ix));
        byte[] data = V4TxInfoBuilder.txInfo(level, Map.of(), SLOTS, Map.of()).toData();
        assertEncodes(plainLevel(filled(32, 0x99), just(i(ix)), List.of(), List.of()), data);
      }
    }

    /**
     * PLT37-1: pre-Conway {@code genesis_key_delegation} (tag 5) and {@code
     * move_instantaneous_rewards} (tag 6) are not Dijkstra certificates ({@code DijkstraTxCert} has
     * no such constructors), so a V4 context over a transaction carrying one is refused.
     */
    @Test
    void rejectsPreConwayGenesisDelegAndMirCerts() {
      for (Cert cert : List.of(new Cert.GenesisDelegCert(), new Cert.MirCert())) {
        Transaction tx =
            new Transaction(
                new byte[32],
                List.of(),
                List.of(),
                0L,
                0L,
                0L,
                new Certificates(0, 0, false, 0, 0, List.of(cert)),
                Transaction.Collateral.NONE,
                List.of(),
                Transaction.ValidityInterval.ALWAYS,
                MultiAsset.EMPTY,
                List.of(),
                0,
                0L,
                List.of(),
                List.of(),
                List.of(),
                false,
                Governance.TxGovernance.EMPTY,
                false,
                List.of());
        DijkstraTransaction body =
            new DijkstraTransaction(
                filled(32, 0x99),
                tx,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                LeiosPrototype.W42);
        Level level = new Level(body, List.of(), List.of(), OptionalLong.empty());
        assertThrows(
            IllegalStateException.class,
            () -> V4TxInfoBuilder.txInfo(level, Map.of(), SLOTS, Map.of()),
            cert.getClass().getSimpleName() + " is not a Dijkstra certificate (V4 rejects it)");
      }
    }

    /**
     * "Fails translation when Ptr present in outputs" ({@code :103-125}): {@code
     * PointerPresentInOutput (TxOutFromOutput 0)}, Dijkstra context error 18 ({@code
     * TxInfo.hs:676-683}).
     */
    @Test
    void failsTranslationWhenPtrPresentInOutputs() {
      Transaction.Input in = new Transaction.Input(TXID_1, 0);
      DijkstraTransaction body =
          inMemory(
              List.of(in),
              List.of(new Transaction.Output(pointerAddress(KH_A), Transaction.Value.ada(5))));
      ContextError e = contextError(top(body, List.of()), Map.of(in, keyEntry(9, KH_B)));
      assertEquals(ContextError.Reason.POINTER_PRESENT_IN_OUTPUT, e.reason());
      assertEquals(18, e.reason().dijkstraTag());
      assertTrue(e.getMessage().endsWith("TxOutFromOutput 0"), e.getMessage());
    }

    /**
     * "Fails translation when Byron addresses present in outputs" ({@code :126-142}): {@code
     * ByronTxOutInContext (TxOutFromOutput 0)}, a Conway error under tag 16.
     */
    @Test
    void failsTranslationWhenByronAddressesPresentInOutputs() {
      DijkstraTransaction body =
          inMemory(
              List.of(),
              List.of(
                  new Transaction.Output(byronAddress(0x01), Transaction.Value.ada(1)),
                  new Transaction.Output(enterprise(false, KH_A), Transaction.Value.ada(2)),
                  new Transaction.Output(byronAddress(0x02), Transaction.Value.ada(3))));
      ContextError e = contextError(top(body, List.of()), Map.of());
      assertEquals(ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT, e.reason());
      assertEquals(16, e.reason().dijkstraTag());
      assertTrue(e.getMessage().endsWith("TxOutFromOutput 0"), e.getMessage());
    }

    /**
     * "Reports the first error kind when Ptr and Byron outputs are mixed" ({@code :143-162}): the
     * outputs are translated in order and the first failure is the result.
     */
    @Test
    void reportsTheFirstErrorKindWhenPtrAndByronOutputsAreMixed() {
      DijkstraTransaction body =
          inMemory(
              List.of(),
              List.of(
                  new Transaction.Output(pointerAddress(KH_A), Transaction.Value.ada(1)),
                  new Transaction.Output(byronAddress(0x03), Transaction.Value.ada(2)),
                  new Transaction.Output(pointerAddress(KH_B), Transaction.Value.ada(3))));
      ContextError e = contextError(top(body, List.of()), Map.of());
      assertEquals(ContextError.Reason.POINTER_PRESENT_IN_OUTPUT, e.reason());
      assertTrue(e.getMessage().endsWith("TxOutFromOutput 0"), e.getMessage());
    }

    /**
     * "Translates outputs in the order they appear in the TxBody" ({@code :163-183}): each address
     * is {@code [Credential, Nothing]} for an enterprise address, in body order.
     */
    @Test
    void translatesOutputsInTheOrderTheyAppearInTheTxBody() {
      DijkstraTransaction body =
          inMemory(
              List.of(),
              List.of(
                  new Transaction.Output(enterprise(false, KH_B), Transaction.Value.ada(1)),
                  new Transaction.Output(enterprise(true, SH_A), Transaction.Value.ada(2)),
                  new Transaction.Output(enterprise(false, KH_A), Transaction.Value.ada(3))));
      PlutusV4Data.TxInfo info =
          V4TxInfoBuilder.txInfo(top(body, List.of()), Map.of(), SLOTS, Map.of());
      List<D> outputs =
          List.of(
              keyOut(KH_B, 1),
              list(list(scriptCred(SH_A), NOTHING), value(2), constr(0), NOTHING),
              keyOut(KH_A, 3));
      assertEquals(3, info.outputs().size());
      for (int k = 0; k < 3; k++) {
        assertEncodes(outputs.get(k), info.outputs().get(k));
      }
    }

    /**
     * "toPlutusTxInfo succeeds when purpose points at a script hash" ({@code :184-262}): the whole
     * {@code TxInfo} of a top-level spend of a script-locked input. Every field upstream's expected
     * record lists: no withdrawals, votes, certificates, reference inputs, proposals, mint, data,
     * guards, deposits or intervals; {@code POSIXTimeRange Nothing Nothing}; {@code
     * txInfoTreasuryDonation = 0} (plain, not {@code Maybe}); {@code txInfoSubTxIx = Nothing}; the
     * redeemer keyed by {@code Spending [scriptHash, ref]}.
     */
    @Test
    void succeedsWhenPurposePointsAtAScriptHash() {
      Transaction.Input in = new Transaction.Input(TXID_1, 4);
      DijkstraTransaction body =
          inMemory(
              List.of(in),
              List.of(
                  new Transaction.Output(
                      concat(new byte[] {0x00}, KH_A, KH_B), Transaction.Value.ada(11))));
      UtxoEntry locked =
          new UtxoEntry(
              22, Credential.scriptHash(SH_A), null, MultiAsset.EMPTY, null, null, null, null, 0);
      Level level = top(body, List.of(redeemer(Tag.SPENDING, 0, 42)));
      byte[] data =
          V4TxInfoBuilder.txInfo(
                  level, Map.of(in, locked), SLOTS, Map.of(new Pointer(Tag.SPENDING, 0), SH_A))
              .toData();
      D ref = list(b(TXID_1), i(4));
      assertEncodes(
          list(
              b(filled(32, 0x99)),
              NOTHING,
              list(list(ref, list(list(scriptCred(SH_A), NOTHING), value(22), constr(0), NOTHING))),
              list(),
              list(list(list(keyCred(KH_A), just(keyCred(KH_B))), value(11), constr(0), NOTHING)),
              map(),
              list(),
              map(),
              map(),
              map(),
              list(NOTHING, NOTHING),
              list(),
              map(),
              map(pair(constr(1, b(SH_A), ref), i(42))),
              map(),
              map(),
              list(),
              NOTHING,
              i(0)),
          data);
    }
  }

  // ---- Imp/UtxowSpec.hs, "PlutusV4"
  // ---------------------------------------------------------------

  /**
   * "Extra redeemer for a key-locked certificate fails" ({@code Imp/UtxowSpec.hs:295-323}): a
   * redeemer that resolves to a certificate with no Plutus script translates to {@code
   * ScriptHashNotFoundForPurpose} (tag 24, {@code TxInfo.hs:972-975}). Since the redeemers are a
   * field of the {@code TxInfo}, the context of every other purpose of the level fails with it.
   */
  @Test
  void anExtraRedeemerAtAKeyLockedCertificateIsScriptHashNotFoundForPurpose() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(TXID_1)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(1000)
            .writeUInt(4)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(7)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(KH_B)
            .writeUInt(2_000_000)
            .toByteArray();
    Transaction.Input in = new Transaction.Input(TXID_1, 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        in,
        new UtxoEntry(
            5, Credential.scriptHash(SH_A), null, MultiAsset.EMPTY, null, null, null, null, 0));
    Level level =
        top(decode(body), List.of(redeemer(Tag.SPENDING, 0, 1), redeemer(Tag.CERTIFYING, 0, 2)));
    ContextError e = contextError(level, utxo, Map.of(new Pointer(Tag.SPENDING, 0), SH_A));
    assertEquals(ContextError.Reason.SCRIPT_HASH_NOT_FOUND_FOR_PURPOSE, e.reason());
    assertEquals(24, e.reason().dijkstraTag());
    assertTrue(e.getMessage().contains("CERTIFYING 0"), e.getMessage());

    // The valid neighbour: without the extra redeemer the level translates.
    Level valid = top(decode(body), List.of(redeemer(Tag.SPENDING, 0, 1)));
    V4TxInfoBuilder.txInfo(valid, utxo, SLOTS, Map.of(new Pointer(Tag.SPENDING, 0), SH_A));
  }

  // ---- the guarding arm (specification 4.1) -----------------------------------------------------

  /**
   * The guarding purpose ({@code TxInfo.hs:988}): {@code Guarding [B sh, I ix]}, {@code ix} the
   * position in the body's guards counting key-hash guards too; a pointer at a key-hash guard, or
   * past the last guard, resolves to nothing ({@code GuardsScriptHashView}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1261-1273, 1316-1317}).
   */
  @Nested
  final class Guarding {

    private DijkstraTransaction guarded() {
      CborWriter w = new CborWriter().writeMapHeader(4);
      w.writeUInt(0).writeTag(258).writeArrayHeader(1);
      writeInput(w, TXID_1, 0);
      w.writeUInt(1).writeArrayHeader(0);
      w.writeUInt(2).writeUInt(1000);
      w.writeUInt(14).writeTag(258).writeArrayHeader(2);
      writeCred(w, false, KH_A);
      writeCred(w, true, SH_B);
      return decode(w.toByteArray());
    }

    private final Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(new Transaction.Input(TXID_1, 0), keyEntry(5, KH_B));

    @Test
    void aGuardingRedeemerAtAScriptGuardIsGuardingWithItsHashAndIndex() {
      PlutusV4Data.TxInfo info =
          V4TxInfoBuilder.txInfo(
              top(guarded(), List.of(redeemer(Tag.GUARDING, 1, 3))),
              utxo,
              SLOTS,
              Map.of(new Pointer(Tag.GUARDING, 1), SH_B));
      assertEquals(1, info.redeemers().size());
      assertEncodes(constr(6, b(SH_B), i(1)), info.redeemers().get(0)[0]);
      assertEncodes(i(3), info.redeemers().get(0)[1]);
      assertEquals(2, info.guards().size());
      assertEncodes(keyCred(KH_A), info.guards().get(0));
      assertEncodes(scriptCred(SH_B), info.guards().get(1));
    }

    @Test
    void aGuardingRedeemerAtAKeyHashGuardPointsToNothing() {
      ContextError e =
          contextError(
              top(guarded(), List.of(redeemer(Tag.GUARDING, 0, 3))),
              utxo,
              Map.of(new Pointer(Tag.GUARDING, 0), SH_B));
      assertEquals(ContextError.Reason.REDEEMER_POINTER_POINTS_TO_NOTHING, e.reason());
    }

    @Test
    void aGuardingRedeemerPastTheLastGuardPointsToNothing() {
      ContextError e =
          contextError(
              top(guarded(), List.of(redeemer(Tag.GUARDING, 2, 3))),
              utxo,
              Map.of(new Pointer(Tag.GUARDING, 2), SH_B));
      assertEquals(ContextError.Reason.REDEEMER_POINTER_POINTS_TO_NOTHING, e.reason());
    }

    @Test
    void aScriptGuardWithNoPlutusScriptIsScriptHashNotFoundForPurpose() {
      ContextError e =
          contextError(top(guarded(), List.of(redeemer(Tag.GUARDING, 1, 3))), utxo, Map.of());
      assertEquals(ContextError.Reason.SCRIPT_HASH_NOT_FOUND_FOR_PURPOSE, e.reason());
    }
  }

  // ---- inputs
  // ------------------------------------------------------------------------------------

  /**
   * The input side of {@code transTxInInfoV4} ({@code TxInfo.hs:631-647}) and the order of checks.
   */
  @Nested
  final class Inputs {

    @Test
    void anInputMissingFromTheUtxoIsTranslationLogicMissingInput() {
      Transaction.Input in = new Transaction.Input(TXID_1, 0);
      ContextError e = contextError(top(inMemory(List.of(in), List.of()), List.of()), Map.of());
      assertEquals(ContextError.Reason.TRANSLATION_LOGIC_MISSING_INPUT, e.reason());
      assertEquals(16, e.reason().dijkstraTag());
    }

    @Test
    void anInputAtAPointerAddressIsPointerPresentInOutputFromTheInput() {
      Transaction.Input in = new Transaction.Input(TXID_1, 0);
      UtxoEntry pointer =
          new UtxoEntry(
              5,
              Credential.keyHash(KH_A),
              null,
              MultiAsset.EMPTY,
              null,
              null,
              null,
              null,
              0,
              new Addresses.PaymentAddress.Shelley(
                  Credential.keyHash(KH_A), new Addresses.StakePointer(5, 1, 2)));
      ContextError e =
          contextError(top(inMemory(List.of(in), List.of()), List.of()), Map.of(in, pointer));
      assertEquals(ContextError.Reason.POINTER_PRESENT_IN_OUTPUT, e.reason());
      assertTrue(e.getMessage().contains("TxOutFromInput " + in), e.getMessage());
    }

    @Test
    void aByronInputIsByronTxOutInContext() {
      Transaction.Input in = new Transaction.Input(TXID_1, 0);
      ContextError e =
          contextError(
              top(inMemory(List.of(in), List.of()), List.of()), Map.of(in, UtxoEntry.ofCoin(5)));
      assertEquals(ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT, e.reason());
    }

    /** The inputs are translated before the outputs ({@code TxInfo.hs:588-595}). */
    @Test
    void anInputFailureComesBeforeAnOutputFailure() {
      Transaction.Input in = new Transaction.Input(TXID_1, 0);
      DijkstraTransaction body =
          inMemory(
              List.of(in),
              List.of(new Transaction.Output(pointerAddress(KH_A), Transaction.Value.ada(5))));
      assertEquals(
          ContextError.Reason.TRANSLATION_LOGIC_MISSING_INPUT,
          contextError(top(body, List.of()), Map.of()).reason());
    }

    /**
     * An input that is also a reference input ({@code
     * Conway.checkReferenceInputsNotDisjointFromInputs}, run by the V4 translation at every
     * version, {@code TxInfo.hs:590}).
     */
    @Test
    void anInputThatIsAlsoAReferenceInputIsRefused() {
      CborWriter w = new CborWriter().writeMapHeader(4);
      w.writeUInt(0).writeTag(258).writeArrayHeader(1);
      writeInput(w, TXID_1, 0);
      w.writeUInt(1).writeArrayHeader(0);
      w.writeUInt(2).writeUInt(1000);
      w.writeUInt(18).writeTag(258).writeArrayHeader(1);
      writeInput(w, TXID_1, 0);
      Transaction.Input in = new Transaction.Input(TXID_1, 0);
      ContextError e =
          contextError(top(decode(w.toByteArray()), List.of()), Map.of(in, keyEntry(5, KH_A)));
      assertEquals(ContextError.Reason.REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS, e.reason());
    }
  }

  // ---- generation gate
  // ----------------------------------------------------------------------------

  /** A level decoded under {@code prototype-2026w36} is not translated: V4 is a W41 rule. */
  @Test
  void aLevelOfAnEarlierGenerationIsRefused() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(1000)
            .toByteArray();
    Level w36 = top(DijkstraTx.decodeBody(body, LeiosPrototype.W36), List.of());
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> V4TxInfoBuilder.txInfo(w36, Map.of(), SLOTS, Map.of()));
    assertFalse(e instanceof ContextError);
  }

  // ---- the level index
  // ----------------------------------------------------------------------------

  /**
   * The level index of a decoded hierarchy ({@link DijkstraTxLevels#indexedLevels}): the
   * sub-transaction at position {@code i} of {@code sub_transactions} is {@code Just i}, the top is
   * {@code Nothing}, and each level's id is its own body's ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:134-139}, {@code TxInfo.hs:608, 615-618}).
   */
  @Test
  void subTransactionIGivesJustIAndTheTopGivesNothing() {
    byte[] sub0 = subBody(5, 1_000_000);
    byte[] sub1 = subBody(6, 2_000_000);
    CborWriter w = new CborWriter().writeMapHeader(4);
    w.writeUInt(0).writeTag(258).writeArrayHeader(1);
    writeInput(w, TXID_2, 0);
    w.writeUInt(1).writeArrayHeader(1);
    w.writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(enterprise(false, KH_B))
        .writeUInt(1)
        .writeUInt(3_000_000);
    w.writeUInt(2).writeUInt(200_000);
    w.writeUInt(23).writeTag(258).writeArrayHeader(2);
    for (byte[] sub : List.of(sub0, sub1)) {
      w.writeArrayHeader(3).writeEncoded(sub).writeMapHeader(0).writeNull();
    }
    byte[] topBody = w.toByteArray();
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(TXID_1, 5), keyEntry(1_000_000, KH_A));
    utxo.put(new Transaction.Input(TXID_1, 6), keyEntry(2_000_000, KH_A));
    utxo.put(new Transaction.Input(TXID_2, 0), keyEntry(3_200_000, KH_A));

    List<DijkstraTxLevels.IndexedLevel> levels = DijkstraTxLevels.indexedLevels(decode(topBody));
    assertEquals(3, levels.size());
    D inputOf5 = list(list(b(TXID_1), i(5)), keyOut(KH_A, 1_000_000));
    D inputOf6 = list(list(b(TXID_1), i(6)), keyOut(KH_A, 2_000_000));
    D topInput = list(list(b(TXID_2), i(0)), keyOut(KH_A, 3_200_000));
    List<D> expected =
        List.of(
            plainLevel(
                Blake2b.hash256(sub0),
                just(i(0)),
                List.of(inputOf5),
                List.of(keyOut(KH_B, 1_000_000))),
            plainLevel(
                Blake2b.hash256(sub1),
                just(i(1)),
                List.of(inputOf6),
                List.of(keyOut(KH_B, 2_000_000))),
            plainLevel(
                Blake2b.hash256(topBody),
                NOTHING,
                List.of(topInput),
                List.of(keyOut(KH_B, 3_000_000))));
    for (int k = 0; k < 3; k++) {
      Level level = Level.of(levels.get(k), List.of(), List.of());
      assertEncodes(expected.get(k), V4TxInfoBuilder.txInfo(level, utxo, SLOTS, Map.of()).toData());
    }
    assertTrue(levels.get(0).subTransaction().isPresent());
    assertTrue(levels.get(2).subTransaction().isEmpty());
  }

  private static byte[] subBody(long inputIx, long coin) {
    CborWriter w = new CborWriter().writeMapHeader(2);
    w.writeUInt(0).writeTag(258).writeArrayHeader(1);
    writeInput(w, TXID_1, inputIx);
    w.writeUInt(1).writeArrayHeader(1);
    w.writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(enterprise(false, KH_B))
        .writeUInt(1)
        .writeUInt(coin);
    return w.toByteArray();
  }

  // ---- a level with every field populated -------------------------------------------------------

  /**
   * A hand-built top level whose body carries every field of the V4 {@code TxInfo}, decoded under
   * W41, against the 19-field tree written from the specification's table 3.3 ({@code
   * TxInfo.hs:574-629}). Each {@code Map} and {@code Set} field is given in an order the ledger's
   * does not keep, so the tree pins the ledger's order: inputs by {@code TxIn}, policies by id,
   * withdrawals, deposits and intervals by {@code AccountAddress} (script credential first),
   * required guards and committee members by {@code Credential}, voters by {@code Voter}, actions
   * by {@code GovActionId}, redeemers by (tag, index), datums by hash. Lists keep body order:
   * outputs, certificates, guards, proposals.
   */
  @Test
  void aLevelWithEveryFieldPopulatedIsTheTreeOfTheTable() {
    byte[] inlineOut = ScriptDataBuilder.i(7);
    byte[] inlineRef = ScriptDataBuilder.i(3);
    CborWriter w = new CborWriter().writeMapHeader(17);
    // 0 inputs: wire order TXID_2#0, TXID_1#1
    w.writeUInt(0).writeTag(258).writeArrayHeader(2);
    writeInput(w, TXID_2, 0);
    writeInput(w, TXID_1, 1);
    // 1 outputs: a base address with an asset and an inline datum; a script enterprise address
    w.writeUInt(1).writeArrayHeader(2);
    w.writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(concat(new byte[] {0x00}, KH_A, KH_B))
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(5_000_000)
        .writeMapHeader(1)
        .writeBytes(POLICY_A)
        .writeMapHeader(1)
        .writeBytes(TOK)
        .writeUInt(2)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeTag(24)
        .writeBytes(inlineOut);
    w.writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(enterprise(true, SH_A))
        .writeUInt(1)
        .writeUInt(3_000_000)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(DATUM_HASH_OUT);
    // 2 fee, 3 ttl
    w.writeUInt(2).writeUInt(200_000);
    w.writeUInt(3).writeUInt(2000);
    // 4 certificates: reg (7), reg_drep (16), stake_vote_deleg (10) to always-no-confidence
    w.writeUInt(4).writeTag(258).writeArrayHeader(3);
    w.writeArrayHeader(3).writeUInt(7);
    writeCred(w, false, KH_B);
    w.writeUInt(2_000_000);
    w.writeArrayHeader(4).writeUInt(16);
    writeCred(w, true, SH_B);
    w.writeUInt(500_000_000).writeNull();
    w.writeArrayHeader(4).writeUInt(10);
    writeCred(w, false, KH_A);
    w.writeBytes(POOL).writeArrayHeader(1).writeUInt(3);
    // 5 withdrawals: the key account first on the wire
    w.writeUInt(5).writeMapHeader(2);
    w.writeBytes(keyAccount(KH_A)).writeUInt(10);
    w.writeBytes(scriptAccount(SH_A)).writeUInt(20);
    // 8 validity start
    w.writeUInt(8).writeUInt(1000);
    // 9 mint: POLICY_A first on the wire
    w.writeUInt(9).writeMapHeader(2);
    w.writeBytes(POLICY_A).writeMapHeader(1).writeBytes(TOK).writeUInt(5);
    w.writeBytes(POLICY_B).writeMapHeader(1).writeBytes(ascii("x")).writeInt(-3);
    // 14 guards: a key hash, then a script hash
    w.writeUInt(14).writeTag(258).writeArrayHeader(2);
    writeCred(w, false, KH_A);
    writeCred(w, true, SH_B);
    // 18 reference inputs
    w.writeUInt(18).writeTag(258).writeArrayHeader(1);
    writeInput(w, TXID_REF, 3);
    // 19 votes: the DRep script voter first on the wire, its actions out of order
    w.writeUInt(19).writeMapHeader(2);
    w.writeArrayHeader(2).writeUInt(3).writeBytes(SH_A).writeMapHeader(2);
    writeGovActionId(w, TXID_GA, 1);
    w.writeArrayHeader(2).writeUInt(2).writeNull();
    writeGovActionId(w, TXID_GA, 0);
    w.writeArrayHeader(2).writeUInt(1).writeNull();
    w.writeArrayHeader(2).writeUInt(0).writeBytes(KH_B).writeMapHeader(1);
    writeGovActionId(w, TXID_GA, 1);
    w.writeArrayHeader(2).writeUInt(0).writeNull();
    // 20 proposals: info, parameter change, update committee
    w.writeUInt(20).writeTag(258).writeArrayHeader(3);
    writeProposal(w, 1_000_000, keyAccount(KH_B), g -> g.writeArrayHeader(1).writeUInt(6));
    writeProposal(
        w,
        1_000_000,
        scriptAccount(SH_A),
        g -> {
          g.writeArrayHeader(4).writeUInt(0);
          writeGovActionId(g, TXID_GA, 2);
          g.writeMapHeader(1).writeUInt(0).writeUInt(44).writeBytes(SH_B);
        });
    writeProposal(
        w,
        1_000_000,
        keyAccount(KH_A),
        g -> {
          g.writeArrayHeader(5).writeUInt(4).writeNull().writeTag(258).writeArrayHeader(2);
          writeCred(g, false, KH_B);
          writeCred(g, true, SH_A);
          g.writeMapHeader(2);
          writeCred(g, false, KH_A);
          g.writeUInt(100);
          writeCred(g, true, SH_B);
          g.writeUInt(90);
          g.writeTag(30).writeArrayHeader(2).writeUInt(2).writeUInt(4);
        });
    // 21 current treasury value, 22 donation
    w.writeUInt(21).writeUInt(9_000_000);
    w.writeUInt(22).writeUInt(7);
    // 24 required top-level guards: the key hash first on the wire
    w.writeUInt(24).writeMapHeader(2);
    writeCred(w, false, KH_A);
    w.writeNull();
    writeCred(w, true, SH_A);
    w.writeUInt(24);
    // 25 direct deposits
    w.writeUInt(25).writeMapHeader(1).writeBytes(keyAccount(KH_B)).writeUInt(5);
    // 26 account balance intervals: [lower, upper] for the key account, exact for the script one
    w.writeUInt(26).writeMapHeader(2);
    w.writeBytes(keyAccount(KH_A)).writeArrayHeader(2).writeUInt(10).writeUInt(20);
    w.writeBytes(scriptAccount(SH_A)).writeUInt(7);
    byte[] rawBody = w.toByteArray();

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(TXID_1, 1),
        new UtxoEntry(
            10_000_000,
            Credential.keyHash(KH_A),
            Credential.keyHash(KH_B),
            MultiAsset.EMPTY,
            null,
            null,
            SH_B,
            null,
            0));
    utxo.put(
        new Transaction.Input(TXID_2, 0),
        new UtxoEntry(
            4_000_000,
            Credential.scriptHash(SH_A),
            null,
            new MultiAsset(Map.of(new AssetId(POLICY_A, TOK), BigInteger.ONE)),
            null,
            null,
            null,
            new Transaction.Output.OutputDatum(DATUM_HASH_IN, null),
            0));
    utxo.put(
        new Transaction.Input(TXID_REF, 3),
        new UtxoEntry(
            2_000_000,
            Credential.keyHash(KH_B),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            null,
            new Transaction.Output.OutputDatum(null, inlineRef),
            0));

    byte[] datumX = ScriptDataBuilder.i(9);
    byte[] datumY = ScriptDataBuilder.b(ascii("x"));
    List<Redeemer> redeemers =
        List.of(
            redeemer(Tag.GUARDING, 1, 107),
            redeemer(Tag.SPENDING, 1, 101),
            redeemer(Tag.WITHDRAWING, 0, 104),
            redeemer(Tag.PROPOSING, 1, 106),
            redeemer(Tag.MINTING, 0, 102),
            redeemer(Tag.VOTING, 1, 105),
            redeemer(Tag.CERTIFYING, 1, 103));
    Map<Pointer, byte[]> hashes = new HashMap<>();
    hashes.put(new Pointer(Tag.SPENDING, 1), SH_A);
    hashes.put(new Pointer(Tag.MINTING, 0), POLICY_B);
    hashes.put(new Pointer(Tag.CERTIFYING, 1), SH_B);
    hashes.put(new Pointer(Tag.WITHDRAWING, 0), SH_A);
    hashes.put(new Pointer(Tag.VOTING, 1), SH_A);
    hashes.put(new Pointer(Tag.PROPOSING, 1), SH_B);
    hashes.put(new Pointer(Tag.GUARDING, 1), SH_B);
    Level level =
        new Level(
            decode(rawBody), redeemers, List.of(datumX, datumY, datumX), OptionalLong.empty());

    // ---- the tree, field by field (specification 3.3) ----
    D in1 =
        list(
            list(b(TXID_1), i(1)),
            list(
                list(keyCred(KH_A), just(keyCred(KH_B))),
                value(10_000_000),
                constr(0),
                just(b(SH_B))));
    D in2 =
        list(
            list(b(TXID_2), i(0)),
            list(
                list(scriptCred(SH_A), NOTHING),
                value(4_000_000, pair(b(POLICY_A), map(pair(b(TOK), i(1))))),
                constr(1, b(DATUM_HASH_IN)),
                NOTHING));
    D ref =
        list(
            list(b(TXID_REF), i(3)),
            list(list(keyCred(KH_B), NOTHING), value(2_000_000), constr(2, i(3)), NOTHING));
    D out0 =
        list(
            list(keyCred(KH_A), just(keyCred(KH_B))),
            value(5_000_000, pair(b(POLICY_A), map(pair(b(TOK), i(2))))),
            constr(2, i(7)),
            NOTHING);
    D out1 =
        list(
            list(scriptCred(SH_A), NOTHING),
            value(3_000_000),
            constr(1, b(DATUM_HASH_OUT)),
            NOTHING);
    D mint =
        map(
            pair(b(POLICY_B), map(pair(b(ascii("x")), i(-3)))),
            pair(b(POLICY_A), map(pair(b(TOK), i(5)))));
    D regDRep = constr(4, scriptCred(SH_B), i(500_000_000));
    D certs =
        list(
            constr(0, keyCred(KH_B), i(2_000_000)),
            regDRep,
            constr(2, keyCred(KH_A), constr(2, b(POOL), constr(2))));
    D gaid0 = list(b(TXID_GA), i(0));
    D gaid1 = list(b(TXID_GA), i(1));
    D drepScriptVoter = constr(1, scriptCred(SH_A));
    D votes =
        map(
            pair(constr(0, keyCred(KH_B)), map(pair(gaid1, constr(0)))),
            pair(drepScriptVoter, map(pair(gaid0, constr(1)), pair(gaid1, constr(2)))));
    D parameterChange =
        list(
            i(1_000_000),
            scriptCred(SH_A),
            constr(0, just(list(b(TXID_GA), i(2))), map(pair(i(0), i(44))), just(b(SH_B))));
    D proposals =
        list(
            list(i(1_000_000), keyCred(KH_B), constr(6)),
            parameterChange,
            list(
                i(1_000_000),
                keyCred(KH_A),
                constr(
                    4,
                    NOTHING,
                    list(scriptCred(SH_A), keyCred(KH_B)),
                    map(pair(scriptCred(SH_B), i(90)), pair(keyCred(KH_A), i(100))),
                    list(i(1), i(2)))));
    D redeemerMap =
        map(
            pair(constr(1, b(SH_A), list(b(TXID_2), i(0))), i(101)),
            pair(constr(0, b(POLICY_B), b(POLICY_B)), i(102)),
            pair(constr(3, b(SH_B), i(1), regDRep), i(103)),
            pair(constr(2, b(SH_A), scriptCred(SH_A)), i(104)),
            pair(constr(4, b(SH_A), drepScriptVoter), i(105)),
            pair(constr(5, b(SH_B), i(1), parameterChange), i(106)),
            pair(constr(6, b(SH_B), i(1)), i(107)));
    byte[] hashX = Blake2b.hash256(datumX);
    byte[] hashY = Blake2b.hash256(datumY);
    List<D> entryX = pair(b(hashX), i(9));
    List<D> entryY = pair(b(hashY), b(ascii("x")));
    // One entry per hash (the witness set carries datumX twice), ascending by hash.
    D data = Arrays.compareUnsigned(hashX, hashY) < 0 ? map(entryX, entryY) : map(entryY, entryX);
    D expected =
        list(
            b(Blake2b.hash256(rawBody)),
            NOTHING,
            list(in1, in2),
            list(ref),
            list(out0, out1),
            mint,
            certs,
            map(pair(scriptCred(SH_A), i(20)), pair(keyCred(KH_A), i(10))),
            map(pair(keyCred(KH_B), i(5))),
            map(
                pair(scriptCred(SH_A), constr(3, i(7))),
                pair(keyCred(KH_A), constr(2, i(10), i(20)))),
            list(just(i(posix(1000))), just(i(posix(2000)))),
            list(keyCred(KH_A), scriptCred(SH_B)),
            map(pair(scriptCred(SH_A), just(i(24))), pair(keyCred(KH_A), NOTHING)),
            redeemerMap,
            data,
            votes,
            proposals,
            just(i(9_000_000)),
            i(7));
    assertEncodes(expected, V4TxInfoBuilder.txInfo(level, utxo, SLOTS, hashes).toData());
  }
}
