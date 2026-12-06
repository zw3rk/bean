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
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.StorageException;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS77 (WS75-REVIEW F6) — a stored block that an earlier build accepted but this build refuses
 * fails every boot and read path LOUDLY: the block number, slot and hash, the reason, and the
 * remedy, never a silent skip.
 *
 * <p>The block: a Conway block whose auxiliary-data value is the ordinary indefinite list {@code 9f
 * a0 80 ff}. Before WS75 bean split the segment structurally and adopted it; upstream refuses it at
 * decoder version 9 ({@code RecD}, cardano-ledger {@code a8202cd7f3} {@code Coders.hs:482}; {@code
 * Alonzo/TxAuxData.hs:245-252}), and so does bean now. Its header commits to its body, so only the
 * decoder, not the identity check, refuses it: the case the old refusal text ("the stored bytes do
 * not match the identity", "media decay / torn write") misdescribed, without the hash or the
 * reason.
 */
final class Regression_ws77_stored_refused_block_fails_loud {

  private static final HexFormat HEX = HexFormat.of();

  /** A Conway body with one transaction whose aux value an earlier build split as one item. */
  private static final List<byte[]> REFUSED_BODY =
      List.of(
          HEX.parseHex(
              "81a300d90102818258201111111111111111111111111111111111111111111111111111111111111111"
                  + "0001800200"), // [{0: {txin}, 1: [], 2: 0}]
          HEX.parseHex("81a0"), // [{}]
          HEX.parseHex("a1009fa080ff"), // {0: 9f {} [] ff} — ordinary indefinite aux list
          HEX.parseHex("80"));

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xa0},
          new byte[] {(byte) 0x80});

  /** The text of the reason the decoder gives (TxPartGrammar). */
  private static final String REASON = "Excess terms in array";

  /**
   * A Conway block at {@code blockNo}/{@code slot} under {@code prev} carrying {@code segments}.
   */
  static ChainDb.Block block(long blockNo, long slot, byte[] prev, List<byte[]> segments) {
    byte[] bareHeader = bareHeader(blockNo, slot, prev, bodyHash(segments));
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeCborInCbor(bareHeader)
            .toByteArray();
    CborWriter body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(bareHeader);
    segments.forEach(body::writeEncoded);
    BlockHeader decoded = BlockHeader.decode(ns8Header);
    return new ChainDb.Block(
        decoded.blockNo(),
        decoded.slot(),
        decoded.headerHash(),
        decoded.prevHash(),
        ns8Header,
        body.toByteArray());
  }

  private static byte[] bareHeader(long blockNo, long slot, byte[] prev, byte[] bodyHash) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeArrayHeader(10);
    w.writeUInt(blockNo).writeUInt(slot);
    if (prev.length == 0) {
      w.writeNull();
    } else {
      w.writeBytes(prev);
    }
    return w.writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(bodyHash)
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] bodyHash(List<byte[]> segments) {
    byte[] concatenated = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concatenated, i * 32, 32);
    }
    return Blake2b.hash256(concatenated);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  /** Blocks 0..n-1 from origin; block {@code refusedAt} carries {@link #REFUSED_BODY}. */
  private static List<ChainDb.Block> chain(int n, int refusedAt) {
    List<ChainDb.Block> chain = new ArrayList<>();
    byte[] prev = new byte[0];
    for (int i = 0; i < n; i++) {
      ChainDb.Block b = block(i, 10L * i + 1, prev, i == refusedAt ? REFUSED_BODY : EMPTY_BODY);
      chain.add(b);
      prev = b.hash();
    }
    return chain;
  }

  private static void settle(Path store, List<ChainDb.Block> chain) {
    // Written as an earlier build stored them: no content verifier on the write path.
    try (ImmutableDb db = new ImmutableDb(store)) {
      for (ChainDb.Block b : chain) {
        db.append(b.blockNo(), b.slotNo(), b.hash(), b.header(), b.body());
      }
    }
  }

  private static ImmutableDb openVerified(Path store) {
    return new ImmutableDb(store, FullNodeSettledVerificationTestSupport.verifier());
  }

  /** The block's number, slot and hash, the decoder's reason, and the remedy. */
  private static void assertNamesBlockReasonAndRemedy(String text, ChainDb.Block refused) {
    assertTrue(text.contains("block " + refused.blockNo()), "names the block number:\n" + text);
    assertTrue(text.contains("slot " + refused.slotNo()), "names the slot:\n" + text);
    assertTrue(text.contains(HEX.formatHex(refused.hash())), "names the block hash:\n" + text);
    assertTrue(text.contains(REASON), "names the decoder's reason:\n" + text);
    assertTrue(text.contains("re-sync"), "names the remedy:\n" + text);
  }

  private static String stderrOf(Runnable call) {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      call.run();
    } finally {
      System.setErr(saved);
    }
    return err.toString();
  }

  @Test
  void aSettledReadOfTheBlockFailsNamingItTheReasonAndTheRemedy(@TempDir Path dir) {
    List<ChainDb.Block> chain = chain(2, 1);
    settle(dir, chain);
    try (ImmutableDb db = openVerified(dir)) {
      StorageException refused = assertThrows(StorageException.class, () -> db.atNumber(1));
      assertNamesBlockReasonAndRemedy(refused.getMessage(), chain.get(1));
    }
  }

  @Test
  void bootFailsLoudlyWhenTheSettledTipIsTheBlock(@TempDir Path dir) {
    List<ChainDb.Block> chain = chain(2, 1);
    settle(dir.resolve("immutable"), chain);
    StorageException refused =
        assertThrows(
            StorageException.class,
            () -> {
              try (ChainDb db =
                  new ChainDb(
                      openVerified(dir.resolve("immutable")),
                      2,
                      dir.resolve("volatile-fragment"),
                      FullNodeMain::validateRecoveredVolatileBlock)) {
                db.tip();
              }
            });
    assertNamesBlockReasonAndRemedy(refused.getMessage(), chain.get(1));
  }

  @Test
  void theRestartReplayStopsAtTheBlockAndLogsItTheReasonAndTheRemedy(@TempDir Path dir) {
    List<ChainDb.Block> chain = chain(3, 1);
    settle(dir.resolve("immutable"), chain);
    List<byte[]> applied = new ArrayList<>();
    BlockSink sink =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {
            applied.add(rawBlock);
          }

          @Override
          public void rollbackTo(LedgerPoint point) {
            throw new UnsupportedOperationException();
          }
        };
    long[] folded = {-1};
    String log;
    try (ChainDb db =
        new ChainDb(
            openVerified(dir.resolve("immutable")),
            2,
            dir.resolve("volatile-fragment"),
            FullNodeMain::validateRecoveredVolatileBlock)) {
      log =
          stderrOf(
              () ->
                  folded[0] =
                      SettledSinkReplay.rebuild(db, sink, new LedgerPoint(0L, new byte[32])));
    }
    assertEquals(1L, folded[0], "the good prefix folds; the replay stops at the refused block");
    assertEquals(1, applied.size());
    assertNamesBlockReasonAndRemedy(log, chain.get(1));
  }

  @Test
  void aVolatileReloadKeepsTheValidPrefixLoggingTheBlockAndTheReason(@TempDir Path dir) {
    // k = 2: blocks 0 and 1 settle, blocks 2 and 3 stay volatile and go to the sidecar at close.
    List<ChainDb.Block> chain = chain(4, 3);
    Supplier<ChainDb> open =
        () ->
            new ChainDb(
                new ImmutableDb(dir.resolve("immutable")),
                2,
                dir.resolve("volatile-fragment"),
                FullNodeMain::validateRecoveredVolatileBlock);
    try (ChainDb db = open.get()) {
      chain.forEach(b -> assertTrue(db.addBlock(b)));
      db.awaitSettled();
    }
    String[] log = {null};
    ChainDb[] resumed = {null};
    try {
      log[0] = stderrOf(() -> resumed[0] = open.get());
      // CN70: the validated block before the refused one (block 2) is kept; the refused block and
      // anything after it are dropped and re-followed from the network.
      assertEquals(
          2L, resumed[0].tip().orElseThrow().blockNo(), "the valid volatile prefix is kept");
    } finally {
      if (resumed[0] != null) {
        resumed[0].close();
      }
    }
    ChainDb.Block refused = chain.get(3);
    assertTrue(log[0].contains("block " + refused.blockNo()), log[0]);
    assertTrue(log[0].contains("slot " + refused.slotNo()), log[0]);
    assertTrue(log[0].contains(HEX.formatHex(refused.hash())), log[0]);
    assertTrue(log[0].contains(REASON), log[0]);
    assertTrue(log[0].contains("re-followed from the network"), log[0]);
  }
}
