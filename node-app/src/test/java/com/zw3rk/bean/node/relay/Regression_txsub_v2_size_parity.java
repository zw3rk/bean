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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tx-submission V2 size parity (Leios rc-2026w44 turns {@code TxSubmissionLogicV2} on).
 *
 * <p>A V2 inbound peer compares the size we advertise in {@code MsgReplyTxIds} with the size it
 * computes for the body we deliver in {@code MsgReplyTxs}, and kills the connection with {@code
 * ProtocolErrorTxSizeError} when they differ by more than {@code const_MAX_TX_SIZE_DISCREPANCY =
 * 32} (ouroboros-network {@code 2f1c154f}, {@code Inbound/V2.hs:432-452}, {@code
 * V2/Types.hs:128-129}). The size it computes is consensus {@code txWireSize} of the decoded {@code
 * GenTx} (consensus {@code 2416493b}, {@code Network/NodeToNode.hs:563}):
 *
 * <ul>
 *   <li>HFC: the era arm, {@code 2} for an era index up to 23 ({@code HardFork/Combinator/
 *       Mempool.hs:342-354});
 *   <li>Shelley-based eras: {@code wrapCBORinCBOROverhead (tx ^. wireSizeTxF)} ({@code
 *       Shelley/Ledger/Mempool.hs:550-563, 966, 987}), the tag-24 head plus the canonical
 *       byte-string head plus the payload;
 *   <li>{@code wireSizeTxF} is the length of {@code encCBOR} of the decoded tx (cardano-ledger
 *       {@code 9df9f98c}, {@code Core.hs:677-690}): a definite record over the memoized body,
 *       witness set and auxiliary data. Dijkstra is {@code [body, wits, aux/nil]} with the flag
 *       omitted ({@code Dijkstra/Tx.hs:500-520}); a legacy {@code [body, wits, true, aux]} decodes
 *       ({@code :152-169}) and re-encodes as three. Conway is {@code [body, wits, is_valid, aux]}.
 * </ul>
 *
 * <p>This test admits real transactions through the production path (mempool admission, {@link
 * MempoolTxProvider}, {@link TxSubmission2#encode}), reads the advertised size back from the
 * encoded {@code MsgReplyTxIds}, and recomputes upstream's size from the encoded {@code
 * MsgReplyTxs} with an oracle written from the rules above, not from bean's helpers. It pins two
 * facts: the delivered payload is already upstream's re-encoding (so {@code wireSizeTxF} equals our
 * length), and the advertised size equals the size the peer computes, byte for byte (delta 0; w44:
 * bean advertises the HFC-level size, era arm included, as cardano-node does, {@code
 * NodeKernel.hs:1117-1123}). Until w44 bean left the 2-byte arm out.
 */
final class Regression_txsub_v2_size_parity {

  /** {@code const_MAX_TX_SIZE_DISCREPANCY} at ouroboros-network {@code 2f1c154f}. */
  private static final long V2_TOLERANCE = 32;

  private static final HexFormat HEX = HexFormat.of();

  private static final Path RB_67555 =
      Path.of("src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor");
  private static final Path DIJKSTRA_GOLDEN =
      Path.of("../ledger-dijkstra/src/test/resources/golden/dijkstra-tx-w41.cbor");
  private static final Path REAL_PLUTUS_TXS =
      Path.of("../ledger-conway/src/test/resources/script-integrity/real-txs.tsv");
  private static final Path LARGE_PREPROD_TX =
      Path.of("src/test/resources/com/zw3rk/bean/node/preprod-133883340.tx3.cbor");

  // ----- upstream oracle -------------------------------------------------------------------

  /** One item of a {@code MsgReplyTxs}, as the V2 inbound sees it before decoding the tx. */
  private record WireTx(int eraIndex, byte[] payload) {}

  /** The verbatim parts of a standalone transaction, as upstream's memoized fields keep them. */
  private record Parts(byte[] body, byte[] wits, byte[] aux, Boolean flag) {}

  /** Ledger {@code wrapCBORinCBOROverhead}: tag 24 (2) + the shortest byte-string head. */
  private static long upstreamWrapOverhead(long n) {
    return 2 + (n <= 0x17 ? 1 : n <= 0xFF ? 2 : n <= 0xFFFF ? 3 : 5);
  }

  /** Split a standalone tx into its parts: definite or indefinite, 3 or 4 elements. */
  private static Parts upstreamDecode(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    long n = r.readArrayHeader();
    byte[] body = bytes(r.readRawItem());
    byte[] wits = bytes(r.readRawItem());
    Boolean flag = r.atBool() ? r.readBool() : null;
    byte[] aux = bytes(r.readRawItem());
    if (n < 0) {
      assertTrue(r.tryReadBreak(), "indefinite envelope ends on the break");
    }
    assertTrue(!r.hasRemaining(), "no trailing bytes");
    return new Parts(body, wits, aux, flag);
  }

  /** {@code encCBOR} of the decoded tx: a definite record over the verbatim parts. */
  private static byte[] upstreamEncCbor(Parts p, boolean dijkstra) {
    CborWriter w = new CborWriter().writeArrayHeader(dijkstra ? 3 : 4);
    w.writeEncoded(p.body()).writeEncoded(p.wits());
    if (!dijkstra) {
      w.writeBool(p.flag() == null || p.flag());
    }
    return w.writeEncoded(p.aux()).toByteArray();
  }

  /** Consensus {@code txWireSize} of the {@code HardForkBlock} {@code GenTx} a V2 peer decodes. */
  private static long upstreamReceivedSize(WireTx item) {
    boolean dijkstra = item.eraIndex() == Era.DIJKSTRA.telescopeIndex();
    long wireSizeTxF = upstreamEncCbor(upstreamDecode(item.payload()), dijkstra).length;
    long hfc = item.eraIndex() <= 23 ? 2 : 3;
    return hfc + upstreamWrapOverhead(wireSizeTxF) + wireSizeTxF;
  }

  /** Parse {@code [3, [_ [era, #6.24(bstr)] …]]} as it goes on the wire. */
  private static List<WireTx> parseReplyTxs(byte[] wire) {
    CborReader r = new CborReader(MemorySegment.ofArray(wire));
    assertEquals(2, r.readArrayHeader());
    assertEquals(3, r.readUInt(), "MsgReplyTxs tag");
    long n = r.readArrayHeader();
    List<WireTx> out = new ArrayList<>();
    while (n < 0 ? !r.tryReadBreak() : out.size() < n) {
      assertEquals(2, r.readArrayHeader(), "HFC era arm");
      int era = (int) r.readUInt();
      assertEquals(24, r.readTag(), "CBOR-in-CBOR");
      out.add(new WireTx(era, bytes(r.readByteString())));
    }
    return out;
  }

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }

  // ----- the production path ---------------------------------------------------------------

  /** What a V2 peer measures for one served transaction. */
  private record Measured(long advertised, long upstreamReceived, byte[] delivered, Parts parts) {}

  /**
   * Admit {@code submitted} into a fresh relaxed mempool and serve it through {@link
   * MempoolTxProvider}. {@code null} when this mempool refuses the bytes (it has no ledger, so it
   * refuses every Plutus transaction: phase 2 needs the UTxO).
   */
  private static TxProvider.Entry admittedAndServed(byte[] submitted, boolean dijkstraTip) {
    Mempool mempool = Mempool.witnessesValid(1 << 22);
    if (dijkstraTip) {
      mempool.setDijkstraTip(() -> true);
    }
    if (!(mempool.admit(submitted, /* localOrigin= */ true) instanceof Mempool.Accepted)) {
      return null;
    }
    List<TxProvider.Entry> served = MempoolTxProvider.unsafeAllowRelaxed(mempool).entriesFrom(0, 4);
    assertEquals(1, served.size(), "one admitted tx is announced");
    return served.get(0);
  }

  /**
   * The entry {@link MempoolTxProvider#entriesFrom} builds for a held tx, for transactions no
   * ledger-less mempool can hold: admission and {@link Mempool#add} both refuse Plutus without a
   * UTxO ({@code Mempool.validatePhase2}). It takes the provider's steps: decode, the tip era's
   * canonical envelope ({@code Mempool.asCanonicalShape}, which admission and every rebuild apply),
   * and {@code TxSubmission2.advertisedTxSize} of it ({@code MempoolTxProvider.java:247-256}).
   * {@link #theHeldPathIsTheProvidersWhereBothApply} pins it to the provider.
   */
  private static TxProvider.Entry heldAndServed(byte[] submitted, boolean dijkstraTip) {
    Mempool.Tx tx =
        dijkstraTip
            ? Mempool.Tx.decode(submitted, 12, DijkstraTxAdmission.of(LeiosPrototype.W42))
            : Mempool.Tx.decode(submitted, 10);
    byte[] standalone = tx.asCanonicalShape(dijkstraTip).standaloneCbor().orElseThrow();
    return new TxProvider.Entry(
        tx.transaction().txId(), TxSubmission2.advertisedTxSize(standalone.length), standalone);
  }

  /**
   * Encode {@code MsgReplyTxIds} and {@code MsgReplyTxs} for {@code e} with the tip's era arm, as
   * {@code TxSubmission2Client} does, and measure both sides as a V2 peer would.
   */
  private static Measured measure(TxProvider.Entry e, boolean dijkstraTip) {
    int arm = (dijkstraTip ? Era.DIJKSTRA : Era.CONWAY).telescopeIndex();
    byte[] replyTxIds =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(new TxSubmission2Message.TxIdAndSize(e.txId(), e.size()))),
            arm);
    var decodedIds =
        (TxSubmission2Message.ReplyTxIds)
            TxSubmission2.decode(new CborReader(MemorySegment.ofArray(replyTxIds)));
    long advertised = decodedIds.txIds().get(0).size();

    List<WireTx> items =
        parseReplyTxs(
            TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(e.tx())), arm));
    assertEquals(1, items.size());
    WireTx item = items.get(0);
    assertEquals(arm, item.eraIndex(), "served under the tip's era arm");
    return new Measured(
        advertised, upstreamReceivedSize(item), item.payload(), upstreamDecode(item.payload()));
  }

  /** Assert V2 parity for one served entry ({@code null}: not admitted) and return it. */
  private static Measured assertParity(String label, TxProvider.Entry e, boolean dijkstraTip) {
    if (e == null) {
      return null;
    }
    Measured m = measure(e, dijkstraTip);
    // The delivered payload is upstream's own re-encoding, so wireSizeTxF == its length.
    assertArrayEquals(
        upstreamEncCbor(m.parts(), dijkstraTip),
        m.delivered(),
        label + ": delivered bytes are upstream's encCBOR of the decoded tx");
    long delta = m.advertised() - m.upstreamReceived();
    assertEquals(
        0,
        delta,
        label + ": advertised = the HardFork GenTx txWireSize the peer computes, byte-exact");
    assertTrue(
        Math.abs(delta) <= V2_TOLERANCE,
        label + ": |advertised - received| " + Math.abs(delta) + " within " + V2_TOLERANCE);
    return m;
  }

  // ----- fixtures --------------------------------------------------------------------------

  /** A standalone tx in each envelope a client may submit, from its verbatim parts. */
  private static List<byte[]> envelopes(Parts p) {
    byte[] aux = p.aux();
    return List.of(
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(p.body())
            .writeEncoded(p.wits())
            .writeEncoded(aux)
            .toByteArray(),
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(p.body())
            .writeEncoded(p.wits())
            .writeBool(true)
            .writeEncoded(aux)
            .toByteArray(),
        new CborWriter()
            .beginIndefiniteArray()
            .writeEncoded(p.body())
            .writeEncoded(p.wits())
            .writeBool(true)
            .writeEncoded(aux)
            .writeBreak()
            .toByteArray());
  }

  /**
   * A block transaction as mempool parts: {@code [body, wits, aux/nil]} (W35, flag in the body's
   * {@code invalid_transactions}) or {@code [body, wits, aux/nil, is_valid]} (W36 on).
   */
  private static Parts blockTxParts(byte[] blockTx) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockTx));
    long n = r.readArrayHeader();
    assertTrue(n == 3 || n == 4, "block transaction arity " + n);
    byte[] body = bytes(r.readRawItem());
    byte[] wits = bytes(r.readRawItem());
    byte[] aux = bytes(r.readRawItem());
    Boolean valid = n == 4 ? r.readBool() : null;
    return new Parts(body, wits, aux, valid);
  }

  private static List<byte[]> realPlutusTxs() throws Exception {
    List<byte[]> out = new ArrayList<>();
    for (String line : Files.readString(REAL_PLUTUS_TXS, StandardCharsets.US_ASCII).split("\n")) {
      if (!line.isBlank()) {
        out.add(HEX.parseHex(line.split("\t", -1)[3]));
      }
    }
    return out;
  }

  /** Shape coverage of one tx: Plutus scripts in the witnesses, reference inputs/scripts. */
  private record Shape(boolean plutusWitness, boolean referenceInputs, boolean referenceScript) {}

  private static Shape shapeOf(Parts p) {
    boolean plutus = false;
    CborReader w = new CborReader(MemorySegment.ofArray(p.wits()));
    long wn = w.readMapHeader();
    for (long i = 0; i < wn; i++) {
      long k = w.readUInt();
      plutus |= k == 3 || k == 6 || k == 7;
      w.skipValue();
    }
    boolean refInputs = false;
    boolean refScript = false;
    CborReader b = new CborReader(MemorySegment.ofArray(p.body()));
    long bn = b.readMapHeader();
    for (long i = 0; i < bn; i++) {
      long k = b.readUInt();
      if (k == 18) {
        refInputs = true;
        b.skipValue();
      } else if (k == 1) {
        if (b.peekMajorType() == 6) {
          b.readTag(); // a tagged set
        }
        long on = b.readArrayHeader();
        for (long o = 0; on < 0 ? !b.tryReadBreak() : o < on; o++) {
          if (b.peekMajorType() == 5) {
            long fields = b.readMapHeader();
            for (long f = 0; f < fields; f++) {
              refScript |= b.readUInt() == 3;
              b.skipValue();
            }
          } else {
            b.skipValue(); // legacy array output: no script_ref
          }
        }
      } else {
        b.skipValue();
      }
    }
    return new Shape(plutus, refInputs, refScript);
  }

  /** {@link #heldAndServed}, or {@code null} when the era's decoder refuses the bytes. */
  private static TxProvider.Entry heldOrNull(byte[] submitted, boolean dijkstraTip) {
    try {
      return heldAndServed(submitted, dijkstraTip);
    } catch (RuntimeException refused) {
      return null;
    }
  }

  // ----- tests -----------------------------------------------------------------------------

  /** Real magic-164 Dijkstra txs, each submitted as 3-element, legacy 4-element and indefinite. */
  @Test
  void realMagic164DijkstraTxsInEverySubmittedEnvelopeAdvertiseUpstreamSize() throws Exception {
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(Files.readAllBytes(RB_67555)));
    assertTrue(view.isNonSegregatedDijkstra());
    List<byte[]> blockTxs =
        NonSegregatedBlockBody.decode(view.bodySegments().get(0)).transactions();
    assertEquals(330, blockTxs.size());
    int checked = 0;
    for (int i = 0; i < blockTxs.size(); i++) {
      List<byte[]> shapes = envelopes(blockTxParts(blockTxs.get(i)));
      for (int s = 0; s < shapes.size(); s++) {
        String label = "rb-67555 tx " + i + " envelope " + s;
        if (assertParity(label, admittedAndServed(shapes.get(s), true), true) != null) {
          checked++;
        }
      }
    }
    assertEquals(330 * 3, checked, "every block tx is admitted and served in every envelope");
  }

  /**
   * The cardano-ledger Dijkstra golden tx (every body field, sub-transactions included), through
   * the W42 Dijkstra decoder and the held-tx path.
   */
  @Test
  void dijkstraGoldenTxAdvertisesUpstreamSize() throws Exception {
    byte[] golden = Files.readAllBytes(DIJKSTRA_GOLDEN);
    Measured m = assertParity("dijkstra golden", heldAndServed(golden, true), true);
    Shape shape = shapeOf(m.parts());
    System.out.printf("[txsub-v2-size] dijkstra golden: %d B, %s%n", m.delivered().length, shape);
  }

  /**
   * Real mainnet/preprod/preview Plutus txs (V1/V2 scripts, datums, redeemers, reference inputs),
   * on a Conway tip and, where the Dijkstra decoder still reads them, on a Dijkstra tip.
   */
  @Test
  void realPlutusTxsAdvertiseUpstreamSizeInBothEras() throws Exception {
    List<byte[]> txs = realPlutusTxs();
    assertEquals(19, txs.size());
    int conway = 0;
    int dijkstra = 0;
    boolean plutus = false;
    boolean refInputs = false;
    boolean refScript = false;
    for (int i = 0; i < txs.size(); i++) {
      Measured c =
          assertParity("real-txs " + i + " (Conway tip)", heldOrNull(txs.get(i), false), false);
      if (c != null) {
        conway++;
        Shape shape = shapeOf(c.parts());
        plutus |= shape.plutusWitness();
        refInputs |= shape.referenceInputs();
        refScript |= shape.referenceScript();
      }
      if (assertParity("real-txs " + i + " (Dijkstra tip)", heldOrNull(txs.get(i), true), true)
          != null) {
        dijkstra++;
      }
    }
    System.out.printf(
        "[txsub-v2-size] real-txs served: conway=%d dijkstra=%d plutus=%s refInputs=%s"
            + " refScript=%s%n",
        conway, dijkstra, plutus, refInputs, refScript);
    assertTrue(conway >= 17, "real Plutus txs reach the provider on a Conway tip: " + conway);
    assertTrue(plutus, "coverage: a Plutus witness script");
    assertTrue(refInputs, "coverage: reference inputs");
  }

  /** A real 16 kB preprod tx: the 3-byte byte-string head of the tag-24 wrapper. */
  @Test
  void largeRealTxAdvertisesUpstreamSize() throws Exception {
    byte[] tx = Files.readAllBytes(LARGE_PREPROD_TX);
    assertTrue(tx.length > 0xFFF, "a large tx (" + tx.length + " B, 3-byte bstr head)");
    Measured conway =
        assertParity("preprod 133883340 tx3 (Conway tip)", admittedAndServed(tx, false), false);
    Measured dijkstra =
        assertParity("preprod 133883340 tx3 (Dijkstra tip)", admittedAndServed(tx, true), true);
    assertTrue(conway != null && dijkstra != null, "the large tx is admitted in both eras");
  }

  /**
   * The held path restates the provider; on every tx both can serve (admitted without Plutus) it
   * must give the provider's entry exactly: txid, advertised size and bytes.
   */
  @Test
  void theHeldPathIsTheProvidersWhereBothApply() throws Exception {
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(Files.readAllBytes(RB_67555)));
    List<byte[]> blockTxs =
        NonSegregatedBlockBody.decode(view.bodySegments().get(0)).transactions();
    List<byte[]> samples = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      samples.addAll(envelopes(blockTxParts(blockTxs.get(i))));
    }
    int compared = 0;
    for (byte[] tx : samples) {
      compared += sameEntry(admittedAndServed(tx, true), heldAndServed(tx, true));
    }
    byte[] large = Files.readAllBytes(LARGE_PREPROD_TX);
    compared += sameEntry(admittedAndServed(large, false), heldAndServed(large, false));
    compared += sameEntry(admittedAndServed(large, true), heldAndServed(large, true));
    assertEquals(92, compared, "30 block txs in three envelopes, and the large tx in both eras");
  }

  private static int sameEntry(TxProvider.Entry provider, TxProvider.Entry held) {
    assertArrayEquals(provider.txId(), held.txId());
    assertEquals(provider.size(), held.size());
    assertArrayEquals(provider.tx(), held.tx());
    return 1;
  }
}
