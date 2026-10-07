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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.BlockBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CBD T2-B, the follow seam. A valid Conway block whose transaction spells a fixed-arity record as
 * an indefinite-length array (cardano-ledger reads it with {@code decodeRecordNamed}, which takes
 * either spelling: {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:
 * 644-699} at {@code a8202cd7f3}) is adopted by the production follow path, its transaction
 * decodes, its outputs are created and a child block that spends them is adopted under the default
 * enforce posture. Modelled on {@code Regression_ws75_recd_quirk_block_path}. Hand-built; mirrors
 * the shape of the dataset samples {@code conway:transaction_input/valid/00004-9de5383c16eeb192}
 * and {@code dijkstra:transaction_witness_set}.
 *
 * <p>Two shapes: an indefinite {@code transaction_input} (block A), and a witness set whose
 * indefinite {@code vkeywitness} record sits before a native script (a reader that leaves the
 * break unread would end the witness set early and drop the script). Each is run beside its
 * definite twin. A third case: the redeemer map value spelled indefinite is refused at the fetch
 * boundary of a Conway block, as decoder version 9 refuses it (the block cannot be decoded).
 *
 * <p>The production sink is the sigma fold ({@code LedgerStateTracker}) plus the production UTxO
 * forward diff ({@code UtxoBlockDiff.of(ConwayShapedBody.of(view))}, the value {@code
 * SnapshotUtxoLsm.applyBlock} applies) folded into the map the validator reads.
 */
final class Regression_cbd_indefinite_record_block_path {

  private static final HexFormat HEX = HexFormat.of();

  static byte[] bytes(int b, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) {
      n += p.length;
    }
    byte[] out = new byte[n];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
  }

  private static final byte[] PAY_SECRET = bytes(5, Ed25519.SECRET_KEY_SIZE);
  private static final byte[] PAY_VKEY = Ed25519.derivePublicKey(PAY_SECRET);
  private static final byte[] ADDRESS = concat(new byte[] {0x60}, Blake2b.hash224(PAY_VKEY));
  private static final byte[] U0_TXID = bytes(7, 32);

  /** {@code [tx_id, index]} with a definite header. */
  private static byte[] definiteInput(byte[] txId, long index) {
    return new CborWriter().writeArrayHeader(2).writeBytes(txId).writeUInt(index).toByteArray();
  }

  /** {@code [tx_id, index]} as {@code 9f <tx_id> <index> ff}. */
  private static byte[] indefiniteInput(byte[] txId, long index) {
    return concat(
        new byte[] {(byte) 0x9f},
        new CborWriter().writeBytes(txId).writeUInt(index).toByteArray(),
        new byte[] {(byte) 0xff});
  }

  private static byte[] output(long coin) {
    return new CborWriter().writeArrayHeader(2).writeBytes(ADDRESS).writeUInt(coin).toByteArray();
  }

  /** {@code {0: [input], 1: [[address, coin]], 2: fee}} and its vkey witness. */
  private static RawTx signedTx(byte[] input, long coin, long fee) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeEncoded(input)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output(coin))
            .writeUInt(2)
            .writeUInt(fee)
            .toByteArray();
    byte[] witnessSet =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PAY_VKEY)
            .writeBytes(Ed25519.sign(PAY_SECRET, Blake2b.hash256(body)))
            .toByteArray();
    return new RawTx(body, witnessSet, null, true);
  }

  record Forged(byte[] header, byte[] raw) {}

  /** A Conway block {@code [7, block]} carrying {@code tx}, KES-signed header. */
  static Forged conwayBlock(long blockNo, long slot, byte[] prevHash, RawTx tx) {
    Sum6Kes.SignKey kesKey = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, bytes(4, 32), vrf.secretKey());
    BlockBody body = BlockForge.body(List.of(tx));
    int bodySize =
        body.transactionBodies().length
            + body.transactionWitnessSets().length
            + body.auxiliaryDataSet().length
            + body.invalidTransactions().length;
    byte[] headerBody =
        BlockForge.headerBody(
            blockNo,
            slot,
            prevHash,
            coldVkey,
            vrf.verificationKey(),
            cert,
            bodySize,
            BlockForge.bodyHash(body),
            opcert,
            10,
            0);
    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, 0);
    byte[] block = BlockForge.assembleBlock(header, body);
    return new Forged(
        header,
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeEncoded(block)
            .toByteArray());
  }

  /** The production σ fold and the production UTxO diff, folded into the validator's view. */
  private static final class ProbeSink implements BlockSink {
    final LedgerStateTracker tracker = new LedgerStateTracker();
    final Map<Transaction.Input, UtxoEntry> live;
    final List<String> diffs = new ArrayList<>();

    ProbeSink(Map<Transaction.Input, UtxoEntry> live) {
      this.live = live;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      tracker.applyBlock(point, rawBlock);
      Map<UtxoKey, UtxoLookup> diff =
          UtxoBlockDiff.of(ConwayShapedBody.of(BlockView.decode(rawBlock)));
      StringBuilder d = new StringBuilder("slot " + point.slot() + " diff{");
      for (Map.Entry<UtxoKey, UtxoLookup> e : diff.entrySet()) {
        Transaction.Input in = new Transaction.Input(e.getKey().txId(), e.getKey().ix());
        if (e.getValue() instanceof UtxoLookup.Present p) {
          live.put(in, ConwayTx.decodeTxOutEntry(p.value()));
          d.append(" +").append(name(in));
        } else {
          live.remove(in);
          d.append(" -").append(name(in));
        }
      }
      diffs.add(d.append(" }").toString());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      tracker.rollbackTo(point);
    }
  }

  private static String name(Transaction.Input in) {
    String id = HEX.formatHex(in.txId());
    return (Arrays.equals(in.txId(), U0_TXID) ? "U0" : "tx:" + id.substring(0, 8))
        + "#"
        + in.index();
  }

  private static Point pointOf(BlockView v) {
    return Point.at(v.header().slot(), v.header().headerHash());
  }

  /** Run blocks A (spends U0) and B (spends A's output) through the follow seam, enforcing. */
  private static void adoptsBothBlocks(Path dir, boolean indefinite) {
    RawTx t1 =
        signedTx(
            indefinite ? indefiniteInput(U0_TXID, 0) : definiteInput(U0_TXID, 0),
            9_800_000,
            200_000);
    byte[] t1Id = Blake2b.hash256(t1.body());
    RawTx t2 = signedTx(definiteInput(t1Id, 0), 9_600_000, 200_000);
    byte[] t2Id = Blake2b.hash256(t2.body());
    Forged a = conwayBlock(7, 2000, bytes(6, 32), t1);
    BlockView viewA = BlockView.decode(a.raw());
    Forged b = conwayBlock(8, 2001, viewA.headerHash(), t2);
    BlockView viewB = BlockView.decode(b.raw());

    Transaction.Input u0 = new Transaction.Input(U0_TXID, 0);
    Transaction.Input t1Out = new Transaction.Input(t1Id, 0);
    Transaction.Input t2Out = new Transaction.Input(t2Id, 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(u0, ConwayTx.decodeTxOutEntry(output(10_000_000)));
    BlockValidator validator = new BlockValidator(live, null, -1, true);
    ProbeSink sink = new ProbeSink(live);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable-" + indefinite)), 2160);
    try {
      NodeFollower.DecodedBlock decodedA =
          NodeFollower.validateFetchedBlock(0L, a.raw(), viewA.header(), pointOf(viewA), validator);
      assertTrue(decodedA.body().transactions().get(0).decoded(), "block A transaction decodes");
      NodeFollower.adoptDecodedBlock(
          0L, chainDb, sink, null, validator, a.header(), decodedA, StageTimer.NOOP);
      assertTrue(chainDb.tip().map(t -> Arrays.equals(t.hash(), viewA.headerHash())).orElse(false));
      assertTrue(!live.containsKey(u0) && live.containsKey(t1Out), "A spends U0, creates T1#0");
      assertEquals(0, sink.tracker.sigmaFoldCensus().total(), "no transaction was skipped");
      assertTrue(sink.tracker.sigmaFoldCensus().clean(), "the sigma fold read the block cleanly");

      NodeFollower.DecodedBlock decodedB =
          NodeFollower.validateFetchedBlock(0L, b.raw(), viewB.header(), pointOf(viewB), validator);
      assertTrue(decodedB.body().transactions().get(0).decoded());
      NodeFollower.adoptDecodedBlock(
          0L, chainDb, sink, null, validator, b.header(), decodedB, StageTimer.NOOP);
      assertTrue(chainDb.tip().map(t -> Arrays.equals(t.hash(), viewB.headerHash())).orElse(false));
      assertTrue(!live.containsKey(t1Out) && live.containsKey(t2Out), "B spends T1#0");
    } finally {
      chainDb.close();
    }
  }

  @Test
  void aBlockWithAnIndefiniteInputIsAdoptedAndItsChildToo(@TempDir Path dir) {
    adoptsBothBlocks(dir, true);
  }

  @Test
  void theDefiniteTwinIsAdoptedAndItsChildToo(@TempDir Path dir) {
    adoptsBothBlocks(dir, false);
  }

  /**
   * T spends a native-script-locked output; its witness set is {@code {_ 0: [_ vkeywitness], 1:
   * [native_script]}}. The indefinite vkeywitness record must be read to its own break, else the
   * list's break closes the map and the native script is lost.
   */
  private static void adoptsWitnessSetBlock(Path dir, boolean indefinite) {
    byte[] script =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(Blake2b.hash224(PAY_VKEY))
            .toByteArray();
    byte[] scriptHash = Blake2b.hash224(concat(new byte[] {0x00}, script));
    byte[] scriptAddress = concat(new byte[] {0x70}, scriptHash);
    byte[] lockedTxId = bytes(8, 32);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeEncoded(definiteInput(lockedTxId, 0))
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output(9_800_000))
            .writeUInt(2)
            .writeUInt(200_000)
            .toByteArray();
    byte[] fields =
        new CborWriter()
            .writeBytes(PAY_VKEY)
            .writeBytes(Ed25519.sign(PAY_SECRET, Blake2b.hash256(body)))
            .toByteArray();
    byte[] vkeyWitness =
        indefinite
            ? concat(new byte[] {(byte) 0x9f}, fields, new byte[] {(byte) 0xff})
            : concat(new byte[] {(byte) 0x82}, fields);
    byte[] witnessSet =
        concat(
            new byte[] {(byte) 0xbf, 0x00, (byte) 0x9f},
            vkeyWitness,
            new byte[] {(byte) 0xff, 0x01, (byte) 0x81},
            script,
            new byte[] {(byte) 0xff});
    Forged a = conwayBlock(7, 2000, bytes(6, 32), new RawTx(body, witnessSet, null, true));
    BlockView viewA = BlockView.decode(a.raw());

    Transaction.Input locked = new Transaction.Input(lockedTxId, 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(
        locked,
        ConwayTx.decodeTxOutEntry(
            new CborWriter()
                .writeArrayHeader(2)
                .writeBytes(scriptAddress)
                .writeUInt(10_000_000)
                .toByteArray()));
    BlockValidator validator = new BlockValidator(live, null, -1, true);
    ProbeSink sink = new ProbeSink(live);
    ChainDb chainDb =
        new ChainDb(new ImmutableDb(dir.resolve("immutable-witness-" + indefinite)), 2160);
    try {
      NodeFollower.DecodedBlock decodedA =
          NodeFollower.validateFetchedBlock(0L, a.raw(), viewA.header(), pointOf(viewA), validator);
      ConwayBlockBody.BlockTransaction bt = decodedA.body().transactions().get(0);
      assertTrue(bt.decoded());
      assertEquals(1, bt.witnessSet().vkeyWitnesses().size());
      assertEquals(1, bt.witnessSet().nativeScripts().size(), "the native script is kept");
      NodeFollower.adoptDecodedBlock(
          0L, chainDb, sink, null, validator, a.header(), decodedA, StageTimer.NOOP);
      assertTrue(chainDb.tip().map(t -> Arrays.equals(t.hash(), viewA.headerHash())).orElse(false));
      assertTrue(!live.containsKey(locked), "the locked output is spent");
    } finally {
      chainDb.close();
    }
  }

  @Test
  void aWitnessSetWithAnIndefiniteVkeyWitnessKeepsItsNativeScript(@TempDir Path dir) {
    adoptsWitnessSetBlock(dir, true);
  }

  @Test
  void theDefiniteWitnessSetTwinKeepsItsNativeScript(@TempDir Path dir) {
    adoptsWitnessSetBlock(dir, false);
  }

  /**
   * The redeemer map value {@code [data, ex_units]} spelled indefinite: decoder version 9 refuses
   * it ({@code decodeTuple}, {@code DecCBOR.hs:289-295}), so the Conway block cannot be decoded and
   * is refused as a block, not adopted with the transaction left undecoded. The definite twin
   * decodes.
   */
  private static byte[] blockWithRedeemerValue(byte[] value) {
    RawTx signed = signedTx(definiteInput(U0_TXID, 0), 9_800_000, 200_000);
    byte[] vkeyWitness =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(PAY_VKEY)
            .writeBytes(Ed25519.sign(PAY_SECRET, Blake2b.hash256(signed.body())))
            .toByteArray();
    byte[] witnessSet =
        concat(
            new byte[] {(byte) 0xa2, 0x00, (byte) 0x81},
            vkeyWitness,
            new byte[] {0x05, (byte) 0xa1, (byte) 0x82, 0x00, 0x00},
            value);
    return conwayBlock(7, 2000, bytes(6, 32), new RawTx(signed.body(), witnessSet, null, true))
        .raw();
  }

  private static final byte[] INDEFINITE_VALUE = {
    (byte) 0x9f, 0x00, (byte) 0x82, 0x01, 0x02, (byte) 0xff
  };
  private static final byte[] DEFINITE_VALUE = {(byte) 0x82, 0x00, (byte) 0x82, 0x01, 0x02};

  @Test
  void aConwayBlockWithAnIndefiniteRedeemerValueIsRefusedAsABlock() {
    byte[] block = blockWithRedeemerValue(INDEFINITE_VALUE);
    assertThrows(RuntimeException.class, () -> BlockView.decode(block));
  }

  @Test
  void theDefiniteRedeemerValueTwinDecodesAsABlock() {
    BlockView view = BlockView.decode(blockWithRedeemerValue(DEFINITE_VALUE));
    assertTrue(view.bodyHashMatches(view.header().bodyHash()));
  }
}
