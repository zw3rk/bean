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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The deep validator's live-ledger foundation (#86): resolve over an off-heap UTxO, evolve by a
 * real Conway block (create / spend), idempotency per chain point, and the protocol-params hash.
 * Uses a real captured Preview Conway block as the evolve input so the create/spend paths are
 * exercised against genuine TxOut bytes (not a hand-rolled fixture).
 */
final class LiveLedgerStateTest {

  private static final ProtocolParams PP = new ProtocolParams(44, 155_381);
  private static final byte[] PP_RAW = protocolParamsCbor();

  private static byte[] protocolParamsCbor() {
    CborWriter writer = new CborWriter().writeArrayHeader(15);
    long[] fields = {44, 155_381, 0, 16_384, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    for (long field : fields) {
      writer.writeUInt(field);
    }
    return writer.toByteArray();
  }

  private static byte[] block() throws IOException {
    try (var in =
        LiveLedgerStateTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  private static LsmUtxoStore freshStore(Path dir) throws IOException {
    return LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
  }

  /** The set of inputs (txidHex#ix) every valid tx in the block spends. */
  private static Set<String> spentInBlock(ConwayBlockBody body) {
    Set<String> spent = new HashSet<>();
    HexFormat hex = HexFormat.of();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.valid()) {
        for (Transaction.Input in : bt.tx().inputs()) {
          spent.add(hex.formatHex(in.txId()) + "#" + in.index());
        }
      }
    }
    return spent;
  }

  @Test
  void resolvesAnOutputCreatedByAnAppliedBlock(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    BlockView view = BlockView.decode(raw);
    assertTrue(view.isConway(), "fixture must be a Conway block");
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    Set<String> spent = spentInBlock(body);
    HexFormat hex = HexFormat.of();

    try (LiveLedgerState state = new LiveLedgerState(freshStore(dir), PP, PP_RAW, null)) {
      assertTrue(state.tip().isEmpty(), "no tip before any block is applied");
      state.applyBlock(new LedgerPoint(view.header().slot(), view.headerHash()), raw);
      assertEquals(view.header().slot(), state.tip().orElseThrow().slot());

      // Find an output the block creates but does NOT itself re-spend (a surviving UTxO), and
      // assert
      // it resolves to exactly the entry its raw Conway TxOut bytes decode to.
      boolean checkedOne = false;
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        if (!bt.valid()) {
          continue;
        }
        byte[] txId = ConwayTx.txId(bt.bodyBytes());
        List<byte[]> outs = ConwayTx.rawOutputs(bt.bodyBytes());
        for (int i = 0; i < outs.size(); i++) {
          if (spent.contains(hex.formatHex(txId) + "#" + i)) {
            continue; // spent within the same block — would not survive
          }
          UtxoEntry expected = ConwayTx.decodeTxOutEntry(outs.get(i));
          Optional<UtxoEntry> got = state.resolve(new Transaction.Input(txId, i));
          assertTrue(got.isPresent(), "a surviving created output must resolve");
          assertEquals(
              expected.coin(), got.orElseThrow().coin(), "resolved coin must match the output");
          checkedOne = true;
          break;
        }
        if (checkedOne) {
          break;
        }
      }
      assertTrue(checkedOne, "the fixture block must create at least one surviving output");
    }
  }

  @Test
  void spentInputBecomesUnresolvable(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    BlockView view = BlockView.decode(raw);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());

    // A valid tx's first input — the block will spend it.
    Transaction.Input spentInput = null;
    byte[] someTxOut = null;
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.valid() && !bt.tx().inputs().isEmpty()) {
        spentInput = bt.tx().inputs().get(0);
        someTxOut = ConwayTx.rawOutputs(bt.bodyBytes()).get(0); // a real Conway TxOut to seed with
        break;
      }
    }
    assertTrue(
        spentInput != null && someTxOut != null, "fixture must have a valid tx with an input");

    LsmUtxoStore store = freshStore(dir);
    // Seed the would-be-spent input as a known unspent output (slot 0, before the block).
    store.put(spentInput.txId(), spentInput.index(), someTxOut, 0);
    try (LiveLedgerState state = new LiveLedgerState(store, PP, PP_RAW, null)) {
      assertTrue(state.resolve(spentInput).isPresent(), "seeded input resolves before the spend");
      state.applyBlock(new LedgerPoint(view.header().slot(), view.headerHash()), raw);
      assertTrue(
          state.resolve(spentInput).isEmpty(), "a spent input must not resolve at the new tip");
    }
  }

  @Test
  void absentInputResolvesEmpty(@TempDir Path dir) throws Exception {
    try (LiveLedgerState state = new LiveLedgerState(freshStore(dir), PP, PP_RAW, null)) {
      byte[] txId = new byte[32];
      txId[0] = (byte) 0xAB;
      assertTrue(
          state.resolve(new Transaction.Input(txId, 0)).isEmpty(), "unknown input resolves empty");
    }
  }

  @Test
  void rawLookupAndProtocolParameterSnapshotOwnTheirBytes(@TempDir Path dir) throws Exception {
    byte[] txId = new byte[32];
    txId[0] = 0x35;
    byte[] txOut =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[29])
            .writeUInt(1_000_000)
            .toByteArray();
    byte[] expectedTxOut = txOut.clone();
    byte[] suppliedPparams = PP_RAW.clone();
    LsmUtxoStore store = freshStore(dir);
    store.put(txId, 2, txOut, 0);

    try (LiveLedgerState state = new LiveLedgerState(store, PP, suppliedPparams, null)) {
      txOut[0] ^= 0x7F;
      suppliedPparams[0] ^= 0x7F;
      LedgerDryRun.InputRef input = new LedgerDryRun.InputRef(txId, 2);
      byte[] raw = state.resolveRaw(input).orElseThrow();
      assertArrayEquals(expectedTxOut, raw);
      raw[0] ^= 0x7F;
      assertArrayEquals(
          expectedTxOut, state.resolveRaw(input).orElseThrow(), "raw TxOut lookup must copy");

      LiveLedgerState.ProtocolParamsSnapshot snapshot = state.protocolParamsSnapshot();
      assertArrayEquals(PP_RAW, snapshot.cbor());
      assertEquals(
          HexFormat.of().formatHex(Blake2b.hash256(snapshot.cbor())),
          snapshot.hash(),
          "the raw bytes and hash must come from one paired snapshot");
      snapshot.cbor()[0] ^= 0x7F;
      assertArrayEquals(
          PP_RAW,
          state.protocolParamsSnapshot().cbor(),
          "the active protocol-parameter CBOR must be retained and copied");
    }
  }

  @Test
  void repinUpdatesProtocolParamsAndHash(@TempDir Path dir) throws Exception {
    ProtocolParams pp2 = new ProtocolParams(100, 200);
    byte[] raw2 = PP_RAW.clone();
    raw2[raw2.length - 1] = 1;
    try (LiveLedgerState state = new LiveLedgerState(freshStore(dir), PP, PP_RAW, null)) {
      String before = state.protocolParamsHash();
      state.repin(pp2, raw2); // a governance ParameterChange re-pins the params
      raw2[0] ^= 0x7F;
      assertEquals(pp2, state.protocolParams(), "repin swaps the deployed params");
      assertNotEquals(before, state.protocolParamsHash(), "the verdict's pparams hash follows");
      assertEquals(
          state.protocolParamsSnapshot().hash(),
          state.protocolParamsHash(),
          "decoded parameters, raw CBOR, and hash are swapped as one snapshot");
      assertEquals(
          HexFormat.of().formatHex(Blake2b.hash256(state.protocolParamsSnapshot().cbor())),
          state.protocolParamsHash(),
          "the hash is Blake2b-256 of the retained new pparams CBOR");
    }
  }

  @Test
  void applyIsIdempotentPerChainPoint(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    BlockView view = BlockView.decode(raw);
    long slot = view.header().slot();

    try (LiveLedgerState state = new LiveLedgerState(freshStore(dir), PP, PP_RAW, null)) {
      state.applyBlock(new LedgerPoint(slot, view.headerHash()), raw);
      assertEquals(slot, state.tip().orElseThrow().slot());

      // Re-delivering the same point, and an earlier point, are both no-ops (the tip does not move
      // and nothing is double-applied — a re-apply would otherwise re-spend/re-create).
      state.applyBlock(new LedgerPoint(slot, view.headerHash()), raw);
      state.applyBlock(new LedgerPoint(slot - 1, view.headerHash()), raw);
      assertEquals(slot, state.tip().orElseThrow().slot(), "tip must not regress on re-delivery");
    }
  }

  @Test
  void protocolParamsHashIsStableAndContentAddressed(@TempDir Path dir) throws Exception {
    try (LiveLedgerState a = new LiveLedgerState(freshStore(dir.resolve("a")), PP, PP_RAW, null);
        LiveLedgerState b =
            new LiveLedgerState(freshStore(dir.resolve("b")), PP, new byte[] {9, 9, 9}, null)) {
      String expected = HexFormat.of().formatHex(Blake2b.hash256(PP_RAW));
      assertEquals(expected, a.protocolParamsHash(), "hash is Blake2b-256 of the pparams CBOR");
      assertEquals(a.protocolParamsHash(), a.protocolParamsHash(), "hash is stable");
      assertEquals(PP, a.protocolParams());
      assertNotEquals(
          a.protocolParamsHash(), b.protocolParamsHash(), "different pparams ⇒ different hash");
    }
  }
}
