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

import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.NOTHING;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.assertEncodes;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.b;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.constr;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.i;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.just;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.keyCred;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.list;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.map;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.pair;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.scriptCred;
import static com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.value;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilder;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.plutus.DataTrees.D;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TopTxInfoBuilder.LevelInfo;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.ContextError;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Level;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Pointer;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Redeemer;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Tag;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step L4 (J4): the {@code TopTxInfo} a top-level guarding script receives, {@link
 * V4TopTxInfoBuilder}.
 *
 * <p>The rule is cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} (rc-2026w41),
 * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:819-925} ({@code
 * transGuardingTopTxInfo}, below {@code TxInfo.hs}), reached for a guarding purpose at the top
 * level only ({@code :798-807}, {@code withBothTxLevels}), with the sub-transactions' V4 {@code
 * TxInfo}s of {@code mkDijkstraStAnnSubTx} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:134-153, 185-202}), and the bytes of plutus
 * {@code 261766ad} (1.71.0.0) {@code PlutusLedgerApi/V4/Contexts.hs:397-463}. The aggregate folds
 * the sub-transactions in {@code sub_transactions} order, then the top ({@code foldMapBatch},
 * {@code :868-869}; {@code OMap}'s {@code Foldable} is insertion order, {@code
 * libs/cardano-data/src/Data/OMap/Strict.hs:407-410}) with the ledger's semigroups: withdrawals and
 * direct deposits {@code Map.unionWith (<>)} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/
 * Address.hs:984-985, 1001-1002}), the validity interval max of the lower and min of the upper
 * bounds ({@code eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:138-145}), votes {@code
 * Map.unionWith (flip Map.union)}, a later level's vote winning ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:438-440}), mints and burns
 * {@code filterMultiAsset} per level then summed ({@code eras/mary/impl/src/Cardano/Ledger/Mary/
 * Value.hs:174-176, 901-912}).
 *
 * <p>The pin {@code a8202cd7f3} never builds a {@code TopTxInfo} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:843-844} there: {@code GuardingScript ix
 * Nothing}, "TODO TopTxInfo should be set"), nor does the live testnet's {@code d93c6546} ({@code
 * :797-798}); the relays' {@code cardano-ledger-conway-1.22.1.0} stubs V4 purposes ({@code
 * TxInfo.hs:441}). None of them runs a V4 script ({@code eraMaxLanguage = PlutusV3} at {@code
 * d93c6546}, {@code Scripts.hs:469}), and the owner's ruling of 2026-10-14 makes {@code 505fa722}
 * the reference of the W41 generation the builder is gated on.
 *
 * <p>Every expected tree below is written from the specification's table 3.7 and checked by bean's
 * {@code Data} primitives and by plutus's {@code encodeData} ({@link DataTrees}).
 */
final class V4TopTxInfoBuilderTest {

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

  /** The running top-level guard's script hash. */
  private static final byte[] SH_G = filled(28, 0x2a);

  private static final byte[] POLICY_A = filled(28, 0x41);
  private static final byte[] POLICY_B = filled(28, 0x40); // sorts before POLICY_A
  private static final byte[] TXID_1 = filled(32, 0xa1);
  private static final byte[] TXID_2 = filled(32, 0xa2);
  private static final byte[] TXID_REF = filled(32, 0xb1);
  private static final byte[] TXID_GA = filled(32, 0xc1);
  private static final byte[] TOK = ascii("tok");
  private static final byte[] X = ascii("x");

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

  private static byte[] enterprise(byte[] keyHash) {
    return concat(new byte[] {(byte) 0x60}, keyHash);
  }

  private static UtxoEntry keyEntry(long coin, byte[] keyHash) {
    return new UtxoEntry(
        coin, Credential.keyHash(keyHash), null, MultiAsset.EMPTY, null, null, null, null, 0);
  }

  private static UtxoEntry scriptEntry(long coin, byte[] scriptHash) {
    return new UtxoEntry(
        coin, Credential.scriptHash(scriptHash), null, MultiAsset.EMPTY, null, null, null, null, 0);
  }

  private static void writeInput(CborWriter w, byte[] txId, long ix) {
    w.writeArrayHeader(2).writeBytes(txId).writeUInt(ix);
  }

  private static void writeOutput(CborWriter w, byte[] address, long coin) {
    w.writeMapHeader(2).writeUInt(0).writeBytes(address).writeUInt(1).writeUInt(coin);
  }

  private static void writeCred(CborWriter w, boolean script, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(script ? 1 : 0).writeBytes(hash);
  }

  private static void writeGovActionId(CborWriter w, byte[] txId, long ix) {
    w.writeArrayHeader(2).writeBytes(txId).writeUInt(ix);
  }

  /** {@code [vote, nil]}: 0 No, 1 Yes, 2 Abstain. */
  private static void writeVote(CborWriter w, long vote) {
    w.writeArrayHeader(2).writeUInt(vote).writeNull();
  }

  /** {@code reg_cert = [7, stake_credential, coin]} of a key credential. */
  private static void writeRegCert(CborWriter w, byte[] keyHash, long deposit) {
    w.writeArrayHeader(3).writeUInt(7);
    writeCred(w, false, keyHash);
    w.writeUInt(deposit);
  }

  /** An info-action proposal. */
  private static void writeInfoProposal(CborWriter w, long deposit, byte[] account) {
    w.writeArrayHeader(4).writeUInt(deposit).writeBytes(account);
    w.writeArrayHeader(1).writeUInt(6);
    w.writeArrayHeader(2).writeText("https://bean.example/p").writeBytes(filled(32, 0xee));
  }

  private static Redeemer redeemer(Tag tag, long index, long data) {
    return new Redeemer(new Pointer(tag, index), ScriptDataBuilder.i(data));
  }

  private static DijkstraTransaction decode(byte[] body) {
    return DijkstraTx.decodeBody(body, LeiosPrototype.W42);
  }

  /**
   * Sub-transaction 0: a script-locked input and a reference input, validity {@code [1000, 3000)},
   * a key registration, a withdrawal of 10 from the key account A, a mint of 5 {@code A.tok} and a
   * burn of 3 {@code B.x}, the key guard A, two Yes votes of DRep B, a donation of 3, and the
   * required top-level guards {@code G ↦ I 7}, {@code A ↦ nil}.
   */
  private static byte[] sub0Body() {
    CborWriter w = new CborWriter().writeMapHeader(12);
    w.writeUInt(0).writeTag(258).writeArrayHeader(1);
    writeInput(w, TXID_1, 5);
    w.writeUInt(1).writeArrayHeader(1);
    writeOutput(w, enterprise(KH_B), 1_000_000);
    w.writeUInt(3).writeUInt(3000);
    w.writeUInt(4).writeTag(258).writeArrayHeader(1);
    writeRegCert(w, KH_B, 2_000_000);
    w.writeUInt(5).writeMapHeader(1).writeBytes(keyAccount(KH_A)).writeUInt(10);
    w.writeUInt(8).writeUInt(1000);
    w.writeUInt(9).writeMapHeader(2);
    w.writeBytes(POLICY_A).writeMapHeader(1).writeBytes(TOK).writeUInt(5);
    w.writeBytes(POLICY_B).writeMapHeader(1).writeBytes(X).writeInt(-3);
    w.writeUInt(14).writeTag(258).writeArrayHeader(1);
    writeCred(w, false, KH_A);
    w.writeUInt(18).writeTag(258).writeArrayHeader(1);
    writeInput(w, TXID_REF, 3);
    w.writeUInt(19).writeMapHeader(1);
    w.writeArrayHeader(2).writeUInt(2).writeBytes(KH_B).writeMapHeader(2);
    writeGovActionId(w, TXID_GA, 0);
    writeVote(w, 1);
    writeGovActionId(w, TXID_GA, 1);
    writeVote(w, 1);
    w.writeUInt(22).writeUInt(3);
    w.writeUInt(24).writeMapHeader(2);
    writeCred(w, true, SH_G);
    w.writeUInt(7);
    writeCred(w, false, KH_A);
    w.writeNull();
    return w.toByteArray();
  }

  /**
   * Sub-transaction 1: validity from 1500, withdrawals of 5 (key account A) and 20 (script account
   * A), a mint of 2 {@code A.tok}, the script guard B, DRep B votes No on action 0, an info
   * proposal, a treasury value of 9,000,000, a donation of 4, the required top-level guards {@code
   * G ↦ B "s1"}, {@code SH_A ↦ I 5}, and a direct deposit of 6 to the key account B.
   */
  private static byte[] sub1Body() {
    CborWriter w = new CborWriter().writeMapHeader(12);
    w.writeUInt(0).writeTag(258).writeArrayHeader(1);
    writeInput(w, TXID_1, 6);
    w.writeUInt(1).writeArrayHeader(1);
    writeOutput(w, enterprise(KH_B), 2_000_000);
    w.writeUInt(5).writeMapHeader(2);
    w.writeBytes(keyAccount(KH_A)).writeUInt(5);
    w.writeBytes(scriptAccount(SH_A)).writeUInt(20);
    w.writeUInt(8).writeUInt(1500);
    w.writeUInt(9).writeMapHeader(1);
    w.writeBytes(POLICY_A).writeMapHeader(1).writeBytes(TOK).writeUInt(2);
    w.writeUInt(14).writeTag(258).writeArrayHeader(1);
    writeCred(w, true, SH_B);
    w.writeUInt(19).writeMapHeader(1);
    w.writeArrayHeader(2).writeUInt(2).writeBytes(KH_B).writeMapHeader(1);
    writeGovActionId(w, TXID_GA, 0);
    writeVote(w, 0);
    w.writeUInt(20).writeTag(258).writeArrayHeader(1);
    writeInfoProposal(w, 1_000_000, keyAccount(KH_B));
    w.writeUInt(21).writeUInt(9_000_000);
    w.writeUInt(22).writeUInt(4);
    w.writeUInt(24).writeMapHeader(2);
    writeCred(w, true, SH_G);
    w.writeBytes(ascii("s1"));
    writeCred(w, true, SH_A);
    w.writeUInt(5);
    w.writeUInt(25).writeMapHeader(1).writeBytes(keyAccount(KH_B)).writeUInt(6);
    return w.toByteArray();
  }

  /**
   * The top: validity until 2500, the same key registration as sub-transaction 0, a withdrawal of 1
   * from the script account A, a burn of 1 {@code A.tok} and a mint of 1 {@code B.x}, the guards
   * {@code [G, key B]}, DRep B votes Abstain on action 1 and the script committee member A votes
   * Yes on action 0, an info proposal, a treasury value of 8,000,000, a donation of 5, the two
   * sub-transactions, the required top-level guards {@code G ↦ I 99}, {@code A ↦ nil}, direct
   * deposits of 4 (key account B) and 1 (script account B), and the starting balance intervals
   * {@code key A: exactly 50}, {@code script A: [10, 20)}.
   */
  private static byte[] topBody(List<byte[]> subs) {
    CborWriter w = new CborWriter().writeMapHeader(subs.isEmpty() ? 15 : 16);
    w.writeUInt(0).writeTag(258).writeArrayHeader(1);
    writeInput(w, TXID_2, 0);
    w.writeUInt(1).writeArrayHeader(1);
    writeOutput(w, enterprise(KH_B), 3_000_000);
    w.writeUInt(2).writeUInt(200_000);
    w.writeUInt(3).writeUInt(2500);
    w.writeUInt(4).writeTag(258).writeArrayHeader(1);
    writeRegCert(w, KH_B, 2_000_000);
    w.writeUInt(5).writeMapHeader(1).writeBytes(scriptAccount(SH_A)).writeUInt(1);
    w.writeUInt(9).writeMapHeader(2);
    w.writeBytes(POLICY_A).writeMapHeader(1).writeBytes(TOK).writeInt(-1);
    w.writeBytes(POLICY_B).writeMapHeader(1).writeBytes(X).writeUInt(1);
    w.writeUInt(14).writeTag(258).writeArrayHeader(2);
    writeCred(w, true, SH_G);
    writeCred(w, false, KH_B);
    w.writeUInt(19).writeMapHeader(2);
    w.writeArrayHeader(2).writeUInt(2).writeBytes(KH_B).writeMapHeader(1);
    writeGovActionId(w, TXID_GA, 1);
    writeVote(w, 2);
    w.writeArrayHeader(2).writeUInt(1).writeBytes(SH_A).writeMapHeader(1);
    writeGovActionId(w, TXID_GA, 0);
    writeVote(w, 1);
    w.writeUInt(20).writeTag(258).writeArrayHeader(1);
    writeInfoProposal(w, 1_000_000, scriptAccount(SH_A));
    w.writeUInt(21).writeUInt(8_000_000);
    w.writeUInt(22).writeUInt(5);
    if (!subs.isEmpty()) {
      w.writeUInt(23).writeTag(258).writeArrayHeader(subs.size());
      for (byte[] sub : subs) {
        w.writeArrayHeader(3).writeEncoded(sub).writeMapHeader(0).writeNull();
      }
    }
    w.writeUInt(24).writeMapHeader(2);
    writeCred(w, true, SH_G);
    w.writeUInt(99);
    writeCred(w, false, KH_A);
    w.writeNull();
    w.writeUInt(25).writeMapHeader(2);
    w.writeBytes(keyAccount(KH_B)).writeUInt(4);
    w.writeBytes(scriptAccount(SH_B)).writeUInt(1);
    w.writeUInt(27).writeMapHeader(2);
    w.writeBytes(keyAccount(KH_A)).writeUInt(50);
    w.writeBytes(scriptAccount(SH_A)).writeArrayHeader(2).writeUInt(10).writeUInt(20);
    return w.toByteArray();
  }

  private static final byte[] DATUM_X = ScriptDataBuilder.i(9);
  private static final byte[] DATUM_Y = ScriptDataBuilder.b(ascii("x"));

  /** The two-sub-transaction hierarchy, its levels, the UTxO and the script hashes per level. */
  private static final class Hierarchy {
    final byte[] sub0 = sub0Body();
    final byte[] sub1 = sub1Body();
    final byte[] top = topBody(List.of(sub0, sub1));
    final List<DijkstraTxLevels.IndexedLevel> levels = DijkstraTxLevels.indexedLevels(decode(top));
    final Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    final Map<Pointer, byte[]> sub0Hashes = new HashMap<>();
    final Map<Pointer, byte[]> sub1Hashes = new HashMap<>();
    final Map<Pointer, byte[]> topHashes = new HashMap<>();
    List<Redeemer> sub1Redeemers = List.of(redeemer(Tag.GUARDING, 0, 210));

    Hierarchy() {
      utxo.put(new Transaction.Input(TXID_1, 5), scriptEntry(1_000_000, SH_A));
      utxo.put(new Transaction.Input(TXID_1, 6), keyEntry(2_000_000, KH_A));
      utxo.put(new Transaction.Input(TXID_2, 0), keyEntry(3_200_000, KH_A));
      utxo.put(new Transaction.Input(TXID_REF, 3), keyEntry(2_000_000, KH_B));
      sub0Hashes.put(new Pointer(Tag.SPENDING, 0), SH_A);
      sub0Hashes.put(new Pointer(Tag.MINTING, 0), POLICY_B);
      sub1Hashes.put(new Pointer(Tag.GUARDING, 0), SH_B);
      topHashes.put(new Pointer(Tag.WITHDRAWING, 0), SH_A);
      topHashes.put(new Pointer(Tag.GUARDING, 0), SH_G);
    }

    LevelInfo sub0Info() {
      return new LevelInfo(
          Level.of(
              levels.get(0),
              List.of(redeemer(Tag.MINTING, 0, 201), redeemer(Tag.SPENDING, 0, 200)),
              List.of(DATUM_X)),
          sub0Hashes);
    }

    LevelInfo sub1Info() {
      return new LevelInfo(Level.of(levels.get(1), sub1Redeemers, List.of()), sub1Hashes);
    }

    LevelInfo topInfo() {
      return new LevelInfo(
          Level.of(
              levels.get(2),
              List.of(redeemer(Tag.GUARDING, 0, 220), redeemer(Tag.WITHDRAWING, 0, 221)),
              List.of(DATUM_X, DATUM_Y)),
          topHashes);
    }

    PlutusV4Data.TxInfo topTxInfo() {
      LevelInfo top = topInfo();
      return V4TxInfoBuilder.txInfo(top.level(), utxo, SLOTS, top.scriptHashesUsed());
    }

    V4TopTxInfoBuilder.TopTxInfo build(byte[] guardingScriptHash) {
      return V4TopTxInfoBuilder.topTxInfo(
          topInfo(), topTxInfo(), List.of(sub0Info(), sub1Info()), utxo, SLOTS, guardingScriptHash);
    }

    byte[] id0() {
      return Blake2b.hash256(sub0);
    }

    byte[] id1() {
      return Blake2b.hash256(sub1);
    }

    byte[] idTop() {
      return Blake2b.hash256(top);
    }
  }

  // ---- expected trees -----------------------------------------------------------------------

  /** {@code TxOut} at an enterprise key address with ada only and no datum or script. */
  private static D keyOut(byte[] keyHash, long coin) {
    return list(list(keyCred(keyHash), NOTHING), value(coin), constr(0), NOTHING);
  }

  private static D gaid(long ix) {
    return list(b(TXID_GA), i(ix));
  }

  private static final D REG_KEY_B = constr(0, keyCred(KH_B), i(2_000_000));
  private static final D IN_0 =
      list(
          list(b(TXID_1), i(5)),
          list(list(scriptCred(SH_A), NOTHING), value(1_000_000), constr(0), NOTHING));
  private static final D IN_1 = list(list(b(TXID_1), i(6)), keyOut(KH_A, 2_000_000));
  private static final D IN_TOP = list(list(b(TXID_2), i(0)), keyOut(KH_A, 3_200_000));
  private static final D REF_0 = list(list(b(TXID_REF), i(3)), keyOut(KH_B, 2_000_000));
  private static final D DREP_B = constr(1, keyCred(KH_B));
  private static final D CC_SCRIPT_A = constr(0, scriptCred(SH_A));

  /** {@code txInfoData}/{@code ttisData}: one entry per hash, ascending. */
  private static D data(byte[]... datums) {
    List<byte[]> sorted = new ArrayList<>(Arrays.asList(datums));
    sorted.sort(Comparator.comparing(Blake2b::hash256, Arrays::compareUnsigned));
    List<List<D>> pairs = new ArrayList<>();
    for (byte[] d : sorted) {
      pairs.add(pair(b(Blake2b.hash256(d)), d == DATUM_X ? i(9) : b(ascii("x"))));
    }
    return map(pairs);
  }

  /** Sub-transaction 0's V4 {@code TxInfo} (specification 3.3), {@code txInfoSubTxIx = Just 0}. */
  private static D sub0TxInfo(Hierarchy h) {
    return list(
        b(h.id0()),
        just(i(0)),
        list(IN_0),
        list(REF_0),
        list(keyOut(KH_B, 1_000_000)),
        map(pair(b(POLICY_B), map(pair(b(X), i(-3)))), pair(b(POLICY_A), map(pair(b(TOK), i(5))))),
        list(REG_KEY_B),
        map(pair(keyCred(KH_A), i(10))),
        map(),
        map(),
        list(just(i(posix(1000))), just(i(posix(3000)))),
        list(keyCred(KH_A)),
        map(pair(scriptCred(SH_G), just(i(7))), pair(keyCred(KH_A), NOTHING)),
        map(
            pair(constr(1, b(SH_A), list(b(TXID_1), i(5))), i(200)),
            pair(constr(0, b(POLICY_B), b(POLICY_B)), i(201))),
        data(DATUM_X),
        map(pair(DREP_B, map(pair(gaid(0), constr(1)), pair(gaid(1), constr(1))))),
        list(),
        NOTHING,
        i(3));
  }

  /** Sub-transaction 1's V4 {@code TxInfo}, {@code txInfoSubTxIx = Just 1}. */
  private static D sub1TxInfo(Hierarchy h) {
    return list(
        b(h.id1()),
        just(i(1)),
        list(IN_1),
        list(),
        list(keyOut(KH_B, 2_000_000)),
        map(pair(b(POLICY_A), map(pair(b(TOK), i(2))))),
        list(),
        map(pair(scriptCred(SH_A), i(20)), pair(keyCred(KH_A), i(5))),
        map(pair(keyCred(KH_B), i(6))),
        map(),
        list(just(i(posix(1500))), NOTHING),
        list(scriptCred(SH_B)),
        map(pair(scriptCred(SH_A), just(i(5))), pair(scriptCred(SH_G), just(b(ascii("s1"))))),
        map(pair(constr(6, b(SH_B), i(0)), i(210))),
        map(),
        map(pair(DREP_B, map(pair(gaid(0), constr(0))))),
        list(list(i(1_000_000), keyCred(KH_B), constr(6))),
        just(i(9_000_000)),
        i(4));
  }

  /** {@code TopTxInfoSimplified} of the hierarchy (specification 3.7, 18 fields). */
  private static D simplified(Hierarchy h) {
    return list(
        // 0 ids, the top last
        list(b(h.id0()), b(h.id1()), b(h.idTop())),
        // 1-3 concatenations
        list(IN_0, IN_1, IN_TOP),
        list(REF_0),
        list(keyOut(KH_B, 1_000_000), keyOut(KH_B, 2_000_000), keyOut(KH_B, 3_000_000)),
        // 4 mints: 5 + 2 A.tok, 1 B.x; 5 burns: -3 B.x, -1 A.tok (not netted)
        map(pair(b(POLICY_B), map(pair(b(X), i(1)))), pair(b(POLICY_A), map(pair(b(TOK), i(7))))),
        map(pair(b(POLICY_B), map(pair(b(X), i(-3)))), pair(b(POLICY_A), map(pair(b(TOK), i(-1))))),
        // 6 certificates, the repeat kept
        list(REG_KEY_B, REG_KEY_B),
        // 7 withdrawals summed: script A 20 + 1, key A 10 + 5
        map(pair(scriptCred(SH_A), i(21)), pair(keyCred(KH_A), i(15))),
        // 8 direct deposits summed: script B 1, key B 6 + 4
        map(pair(scriptCred(SH_B), i(1)), pair(keyCred(KH_B), i(10))),
        // 9 validity: [max(1000, 1500), min(3000, 2500))
        list(just(i(posix(1500))), just(i(posix(2500)))),
        // 10 guards concatenated
        list(keyCred(KH_A), scriptCred(SH_B), scriptCred(SH_G), keyCred(KH_B)),
        // 11 required top-level guards: the set of keys, Credential order
        list(scriptCred(SH_A), scriptCred(SH_G), keyCred(KH_A)),
        // 12 redeemer script hashes: sorted, without the repeat of SH_A
        list(b(SH_A), b(SH_B), b(SH_G), b(POLICY_B)),
        // 13 datums: the union
        data(DATUM_X, DATUM_Y),
        // 14 votes: DRep B's action 0 is sub 1's No, action 1 the top's Abstain
        map(
            pair(CC_SCRIPT_A, map(pair(gaid(0), constr(1)))),
            pair(DREP_B, map(pair(gaid(0), constr(0)), pair(gaid(1), constr(2))))),
        // 15 proposals concatenated
        list(
            list(i(1_000_000), keyCred(KH_B), constr(6)),
            list(i(1_000_000), scriptCred(SH_A), constr(6))),
        // 16 the first treasury value of the batch (sub 1's), 17 donations summed
        just(i(9_000_000)),
        i(12));
  }

  /** {@code topTxInfoDatums}: {@code txId ↦ datum} of the levels naming the guard, by id. */
  private static D guardDatums(List<List<D>> entries, List<byte[]> ids) {
    List<Integer> order = new ArrayList<>();
    for (int k = 0; k < ids.size(); k++) {
      order.add(k);
    }
    order.sort(Comparator.comparing(ids::get, Arrays::compareUnsigned));
    List<List<D>> pairs = new ArrayList<>();
    for (int k : order) {
      pairs.add(entries.get(k));
    }
    return map(pairs);
  }

  // ---- the two-sub-transaction fixture ------------------------------------------------------

  /**
   * The whole {@code TopTxInfo} of the hierarchy for the running guard {@code G} ({@code
   * TxInfo.hs:919-925}): the two sub-transaction {@code TxInfo}s with {@code Just 0} and {@code
   * Just 1}, the guard datums of the three levels by {@code TxId}, the top's starting balance
   * intervals, and the simplified aggregate.
   */
  @Test
  void theTopTxInfoOfTwoSubTransactionsIsTheTreeOfTheTable() {
    Hierarchy h = new Hierarchy();
    D datums =
        guardDatums(
            List.of(
                pair(b(h.id0()), i(7)),
                pair(b(h.id1()), b(ascii("s1"))),
                pair(b(h.idTop()), i(99))),
            List.of(h.id0(), h.id1(), h.idTop()));
    D starting =
        map(pair(scriptCred(SH_A), constr(2, i(10), i(20))), pair(keyCred(KH_A), constr(3, i(50))));
    D expected = list(list(sub0TxInfo(h), sub1TxInfo(h)), datums, starting, simplified(h));
    assertEncodes(expected, h.build(SH_G).toData());
  }

  /** Each part of the aggregate on its own, so a failure names the rule it breaks. */
  @Nested
  final class TheAggregate {

    private final Hierarchy h = new Hierarchy();
    private final PlutusV4Data.TopTxInfoSimplified s = h.build(SH_G).simplified();

    /**
     * {@code ttisIds = map txInfoId batchTxInfo}, {@code batchTxInfo = subs ++ [top]} ({@code :873,
     * 892}).
     */
    @Test
    void idsListTheSubTransactionsInOrderAndTheTopLast() {
      assertEquals(3, s.ids().size());
      assertArrayEquals(h.id0(), s.ids().get(0));
      assertArrayEquals(h.id1(), s.ids().get(1));
      assertArrayEquals(h.idTop(), s.ids().get(2));
    }

    /**
     * {@code filterMultiAsset (> 0)} and {@code (< 0)} per level, then summed ({@code :880-882}).
     */
    @Test
    void mintsAndBurnsAreSplitPerLevelThenSummed() {
      assertEncodes(
          map(pair(b(POLICY_B), map(pair(b(X), i(1)))), pair(b(POLICY_A), map(pair(b(TOK), i(7))))),
          s.mints());
      assertEncodes(
          map(
              pair(b(POLICY_B), map(pair(b(X), i(-3)))),
              pair(b(POLICY_A), map(pair(b(TOK), i(-1))))),
          s.burns());
    }

    /**
     * {@code Withdrawals} and {@code DirectDeposits}: {@code Map.unionWith (<>)} ({@code
     * :875-876}).
     */
    @Test
    void withdrawalsAndDirectDepositsAreSummedPerAccount() {
      assertEncodes(
          map(pair(scriptCred(SH_A), i(21)), pair(keyCred(KH_A), i(15))),
          ScriptDataBuilder.map(s.withdrawals()));
      assertEncodes(
          map(pair(scriptCred(SH_B), i(1)), pair(keyCred(KH_B), i(10))),
          ScriptDataBuilder.map(s.directDeposits()));
    }

    /**
     * {@code VotingProcedures}: {@code Map.unionWith (flip Map.union)}, the later level's vote
     * wins.
     */
    @Test
    void aLaterLevelsVoteOnTheSameActionWins() {
      assertEncodes(
          map(
              pair(CC_SCRIPT_A, map(pair(gaid(0), constr(1)))),
              pair(DREP_B, map(pair(gaid(0), constr(0)), pair(gaid(1), constr(2))))),
          ScriptDataBuilder.map(s.votes()));
    }

    /**
     * {@code ValidityInterval}: max of the lower bounds, min of the upper bounds ({@code :877}).
     */
    @Test
    void theValidityIntervalIsTheIntersection() {
      assertEncodes(list(just(i(posix(1500))), just(i(posix(2500)))), s.validRange());
    }

    /** {@code Set.toList . Set.fromList} of every purpose's script hash ({@code :905-910}). */
    @Test
    void redeemerHashesAreASortedSet() {
      assertEncodes(
          list(b(SH_A), b(SH_B), b(SH_G), b(POLICY_B)),
          ScriptDataBuilder.list(s.redeemerHashes().stream().map(ScriptDataBuilder::b).toList()));
    }

    /** {@code Map.keysSet} of every level's required guards, unioned ({@code :883, 903-904}). */
    @Test
    void requiredTopLevelGuardsAreTheSetOfKeys() {
      assertEncodes(
          list(scriptCred(SH_A), scriptCred(SH_G), keyCred(KH_A)),
          ScriptDataBuilder.list(s.requiredTopLevelGuards()));
    }

    /**
     * First {@code Just} of the batch ({@code F.asum}, {@code :916}); donations summed ({@code
     * :884}).
     */
    @Test
    void theTreasuryIsTheFirstGivenAndTheDonationsAreSummed() {
      assertEquals(Optional.of(BigInteger.valueOf(9_000_000)), s.currentTreasuryAmount());
      assertEquals(BigInteger.valueOf(12), s.treasuryDonations());
    }
  }

  /**
   * {@code topTxInfoDatums} holds only the levels whose required top-level guards name the RUNNING
   * script hash ({@code lookupRequiredTopLevelGuardDatum}, {@code :836-843, 861-863}): for the
   * guard {@code SH_A}, only sub-transaction 1 names it.
   */
  @Test
  void theGuardDatumsAreThoseOfTheRunningScriptHash() {
    Hierarchy h = new Hierarchy();
    assertEncodes(map(pair(b(h.id1()), i(5))), ScriptDataBuilder.map(h.build(SH_A).datums()));
    assertEncodes(map(), ScriptDataBuilder.map(h.build(SH_B).datums()));
  }

  /**
   * A top-level transaction without sub-transactions: no sub {@code TxInfo}, the aggregate is the
   * top's own fields, the top's guard datum and starting intervals stay.
   */
  @Test
  void aTopWithoutSubTransactionsAggregatesItself() {
    byte[] body = topBody(List.of());
    DijkstraTxLevels.IndexedLevel only = DijkstraTxLevels.indexedLevels(decode(body)).get(0);
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(new Transaction.Input(TXID_2, 0), keyEntry(3_200_000, KH_A));
    Map<Pointer, byte[]> hashes = Map.of(new Pointer(Tag.GUARDING, 0), SH_G);
    LevelInfo top =
        new LevelInfo(Level.of(only, List.of(redeemer(Tag.GUARDING, 0, 220)), List.of()), hashes);
    PlutusV4Data.TxInfo topTxInfo = V4TxInfoBuilder.txInfo(top.level(), utxo, SLOTS, hashes);
    byte[] id = Blake2b.hash256(body);
    D expected =
        list(
            list(),
            map(pair(b(id), i(99))),
            map(
                pair(scriptCred(SH_A), constr(2, i(10), i(20))),
                pair(keyCred(KH_A), constr(3, i(50)))),
            list(
                list(b(id)),
                list(IN_TOP),
                list(),
                list(keyOut(KH_B, 3_000_000)),
                map(pair(b(POLICY_B), map(pair(b(X), i(1))))),
                map(pair(b(POLICY_A), map(pair(b(TOK), i(-1))))),
                list(REG_KEY_B),
                map(pair(scriptCred(SH_A), i(1))),
                map(pair(scriptCred(SH_B), i(1)), pair(keyCred(KH_B), i(4))),
                list(NOTHING, just(i(posix(2500)))),
                list(scriptCred(SH_G), keyCred(KH_B)),
                list(scriptCred(SH_G), keyCred(KH_A)),
                list(b(SH_G)),
                map(),
                map(
                    pair(CC_SCRIPT_A, map(pair(gaid(0), constr(1)))),
                    pair(DREP_B, map(pair(gaid(1), constr(2))))),
                list(list(i(1_000_000), scriptCred(SH_A), constr(6))),
                just(i(8_000_000)),
                i(5)));
    assertEncodes(
        expected,
        V4TopTxInfoBuilder.topTxInfo(top, topTxInfo, List.of(), utxo, SLOTS, SH_G).toData());
  }

  // ---- sub-transaction translation failures -------------------------------------------------

  /**
   * A sub-transaction whose V4 {@code TxInfo} does not translate is {@code SubTxContextError txId
   * err} (Dijkstra context error 17, {@code TxInfo.hs:844-856}; encoded {@code [17, txId, err]},
   * {@code :277}): here sub-transaction 1's input is not in the UTxO.
   */
  @Test
  void aSubTransactionThatDoesNotTranslateIsSubTxContextError() {
    Hierarchy h = new Hierarchy();
    h.utxo.remove(new Transaction.Input(TXID_1, 6));
    ContextError e = assertThrows(ContextError.class, () -> h.build(SH_G));
    assertEquals(ContextError.Reason.SUB_TX_CONTEXT_ERROR, e.reason());
    assertEquals(17, e.reason().dijkstraTag());
    assertArrayEquals(h.id1(), e.subTxId().orElseThrow());
    ContextError inner = e.subTxError().orElseThrow();
    assertEquals(ContextError.Reason.TRANSLATION_LOGIC_MISSING_INPUT, inner.reason());
    assertEquals(16, inner.reason().dijkstraTag());
  }

  /**
   * The sub-transactions are translated in order ({@code forM}, {@code :844-856}): the first wins.
   */
  @Test
  void theFirstSubTransactionThatDoesNotTranslateIsReported() {
    Hierarchy h = new Hierarchy();
    h.utxo.remove(new Transaction.Input(TXID_1, 5));
    h.utxo.remove(new Transaction.Input(TXID_1, 6));
    ContextError e = assertThrows(ContextError.class, () -> h.build(SH_G));
    assertEquals(ContextError.Reason.SUB_TX_CONTEXT_ERROR, e.reason());
    assertArrayEquals(h.id0(), e.subTxId().orElseThrow());
  }

  /**
   * The inner error is the sub-transaction's own: a redeemer whose purpose has no Plutus script in
   * sub-transaction 1 is {@code SubTxContextError} of {@code ScriptHashNotFoundForPurpose} (24).
   */
  @Test
  void aSubTransactionRedeemerWithoutAScriptIsWrappedScriptHashNotFoundForPurpose() {
    Hierarchy h = new Hierarchy();
    h.sub1Hashes.clear();
    ContextError e = assertThrows(ContextError.class, () -> h.build(SH_G));
    assertEquals(ContextError.Reason.SUB_TX_CONTEXT_ERROR, e.reason());
    assertArrayEquals(h.id1(), e.subTxId().orElseThrow());
    assertEquals(
        ContextError.Reason.SCRIPT_HASH_NOT_FOUND_FOR_PURPOSE,
        e.subTxError().orElseThrow().reason());
    assertTrue(e.getMessage().startsWith("SubTxContextError: "), e.getMessage());
  }

  // ---- arguments and the generation gate ----------------------------------------------------

  /** The sub-transactions must be given in {@code sub_transactions} order, each with its index. */
  @Test
  void subTransactionsOutOfOrderAreRefused() {
    Hierarchy h = new Hierarchy();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            V4TopTxInfoBuilder.topTxInfo(
                h.topInfo(),
                h.topTxInfo(),
                List.of(h.sub1Info(), h.sub0Info()),
                h.utxo,
                SLOTS,
                SH_G));
  }

  /** A top level decoded below W42 has no {@code TopTxInfo}: a W41 rule. */
  @Test
  void aTopOfAnEarlierGenerationIsRefused() {
    Hierarchy h = new Hierarchy();
    CborWriter w = new CborWriter().writeMapHeader(3);
    w.writeUInt(0).writeTag(258).writeArrayHeader(1);
    writeInput(w, TXID_2, 0);
    w.writeUInt(1).writeArrayHeader(1);
    writeOutput(w, enterprise(KH_B), 3_000_000);
    w.writeUInt(2).writeUInt(200_000);
    DijkstraTransaction preW42 = DijkstraTx.decodeBody(w.toByteArray(), LeiosPrototype.NONE);
    LevelInfo top =
        new LevelInfo(new Level(preW42, List.of(), List.of(), OptionalLong.empty()), Map.of());
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> V4TopTxInfoBuilder.topTxInfo(top, h.topTxInfo(), List.of(), h.utxo, SLOTS, SH_G));
    assertFalse(e instanceof ContextError);
  }
}
