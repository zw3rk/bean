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
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * T14 on the block path: a single-level transaction of a Dijkstra block whose native script has a
 * {@code script_require_guard = (6, credential)} arm is judged against that transaction's own
 * guards (body key 14).
 *
 * <p>The rule, the same at the pin, at the Leios testnet's {@code d93c6546} and at the relays'
 * {@code cardano-ledger-conway-1.22.1.0}: {@code evalDijkstraNativeScript} answers {@code
 * RequireGuard cred -> cred `OSet.member` guards} (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:598}; relays {@code :496}), and {@code
 * validateDijkstraNativeScript} evaluates it with the guards of the transaction being judged,
 * {@code tx ^. bodyTxL . guardsTxBodyL} ({@code Dijkstra/Tx.hs:343-352}; relays {@code :304-312}).
 * BBODY applies that rule to every transaction of the block ({@code Dijkstra/Rules/Bbody.hs:344}).
 *
 * <p>The follow decodes a Dijkstra block's witness sets at version 12, where the arm types as
 * {@link NativeScript.RequireGuard}. A single-level transaction is not a hierarchy, so {@link
 * BlockHierarchyJudge} does not claim it and the leg's Conway validator judges it. That validator
 * was never handed the transaction's guards, so a chain-valid transaction whose arm names one of
 * its guards was a phase-1 divergence, which an enforcing follower refuses. Each case mints one
 * token under a policy that is the guard script, so a failure names the script hash.
 */
final class Regression_t14_block_path_reads_the_guards {

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5A);
  private static final byte[] OTHER_SEED = DijkstraSubTxWire.filled(32, 0x24);
  private static final long SLOT = 4_242L;

  /** The one input every case spends: 2 ada at the key-locked address of {@link #SEED}. */
  private static final byte[] INPUT = DijkstraSubTxWire.filled(32, 0xA8);

  private static final long TWO_ADA = 2_000_000L;
  private static final long OUT = 1_800_000L;
  private static final long FEE = 200_000L;

  @BeforeEach
  void armTheDijkstraProjection() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
    Era.enableDijkstra(true);
  }

  // ---- (+) the defect --------------------------------------------------------------------------

  /** (+) The arm names the transaction's one guard: no divergence, and the block is taken. */
  @Test
  void aGuardArmWhoseCredentialIsAGuardIsNoDivergence() {
    ConwayBlockBody body = rankingBlockBody(minting(requireGuard(keyHash(SEED)), keyHash(SEED)));
    assertTrue(body.transactions().get(0).decoded(), "a single level: the Conway decoder reads it");
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    assertEquals(List.of(), validator.divergences(SLOT, body));
    assertTrue(validator.check(SLOT, body), "an enforcing validator takes the block");
  }

  /**
   * (+) The same through the fetch path: block bytes, {@code BlockView}, {@code ConwayShapedBody}.
   */
  @Test
  void theFetchedBlockPathReadsTheGuards() {
    byte[] block = dijkstraBlock(minting(requireGuard(keyHash(SEED)), keyHash(SEED)));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    BlockView view = BlockView.decode(block);
    assertTrue(
        validator.check(
            SLOT,
            view.header().headerHash(),
            ConwayShapedBody.of(view, false, DijkstraTxLevels.INSTANCE)));
  }

  // ---- (−) the valid neighbours ----------------------------------------------------------------

  /**
   * (−) The arm names another key, which signs too, while the one guard is {@link #SEED}'s: one
   * divergence, naming the script, and an enforcing validator refuses the block.
   */
  @Test
  void aGuardArmWhoseCredentialIsNoGuardIsOneDivergenceNamingTheScript() {
    byte[] script = requireGuard(keyHash(OTHER_SEED));
    ConwayBlockBody body = rankingBlockBody(minting(script, keyHash(SEED), SEED, OTHER_SEED));

    List<String> divergences =
        new BlockValidator(seededView(), null, -1, false).divergences(SLOT, body);

    assertEquals(1, divergences.size(), divergences.toString());
    String divergence = divergences.get(0);
    assertTrue(divergence.startsWith(hex(body.transactions().get(0).tx().txId())), divergence);
    assertTrue(divergence.contains("native script not satisfied"), divergence);
    assertTrue(divergence.contains(hex(NativeScript.hashOf(script))), divergence);
    assertThrows(
        ValidationException.class,
        () -> new BlockValidator(seededView(), null, -1, true).check(SLOT, body));
  }

  /** (−) The transaction carries no guards at all: the arm is not satisfied. */
  @Test
  void aGuardArmOfATransactionWithoutGuardsIsOneDivergence() {
    byte[] script = requireGuard(keyHash(SEED));
    ConwayBlockBody body = rankingBlockBody(minting(script, null));

    List<String> divergences =
        new BlockValidator(seededView(), null, -1, false).divergences(SLOT, body);

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains(hex(NativeScript.hashOf(script))), divergences.get(0));
  }

  /**
   * (−) The arm on a body the Conway decoder reads and the Dijkstra decoder refuses (certificate
   * tag 0, {@code stake_registration}, which Dijkstra removed): its guards cannot be read, so it is
   * not judged, and an enforcing validator refuses the block. At the base the same block was
   * refused at decode: the witness set did not type, and the Dijkstra decoder, asked in its place,
   * refused the body.
   */
  @Test
  void aGuardArmOnABodyTheDijkstraDecoderRefusesIsNotJudged() {
    byte[] tx =
        minting(requireGuard(keyHash(SEED)), keyHash(SEED), Map.of(4, stakeRegistration()), SEED);
    ConwayBlockBody body = rankingBlockBody(tx);
    assertTrue(body.transactions().get(0).decoded(), "the Conway decoder reads it");

    List<String> divergences =
        new BlockValidator(seededView(), null, -1, false).divergences(SLOT, body);

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("NOT JUDGED"), divergences.get(0));
    assertThrows(
        ValidationException.class,
        () -> new BlockValidator(seededView(), null, -1, true).check(SLOT, body));
  }

  // ---- wire builders ---------------------------------------------------------------------------

  /** {@code 258([[0, [0, keyHash(SEED)]]])}: one Shelley {@code stake_registration}. */
  private static byte[] stakeRegistration() {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(keyHash(SEED))
        .toByteArray();
  }

  /** {@code [6, [0, keyHash]]}: satisfied when that key-hash credential is a guard. */
  private static byte[] requireGuard(byte[] keyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(keyHash)
        .toByteArray();
  }

  /** As {@link #minting(byte[], byte[], Map, byte[]...)}, signed by {@link #SEED} alone. */
  private static byte[] minting(byte[] script, byte[] guardKeyHash) {
    return minting(script, guardKeyHash, SEED);
  }

  /** As {@link #minting(byte[], byte[], Map, byte[]...)}, with no other body field. */
  private static byte[] minting(byte[] script, byte[] guardKeyHash, byte[]... seeds) {
    return minting(script, guardKeyHash, Map.of(), seeds);
  }

  /**
   * A single-level transaction spending {@link #INPUT} and minting one token under the policy
   * {@code script}, whose witness set provides it; {@code guardKeyHash} is its one guard (body key
   * 14, as a key-hash credential), or it has none when null; {@code extra} are further body fields.
   * Signed by each of {@code seeds}.
   */
  private static byte[] minting(
      byte[] script, byte[] guardKeyHash, Map<Integer, byte[]> extra, byte[]... seeds) {
    byte[] policy = NativeScript.hashOf(script);
    Map<Integer, byte[]> fields = new HashMap<>(extra);
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT, 0));
    fields.put(1, DijkstraSubTxWire.outputs(tokenOut(policy)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(9, oneToken(policy));
    if (guardKeyHash != null) {
      fields.put(
          14,
          new CborWriter()
              .writeTag(258)
              .writeArrayHeader(1)
              .writeArrayHeader(2)
              .writeUInt(0)
              .writeBytes(guardKeyHash)
              .toByteArray());
    }
    byte[] body = DijkstraSubTxWire.body(fields);
    CborWriter witnesses =
        new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(seeds.length);
    for (byte[] seed : seeds) {
      witnesses
          .writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(seed))
          .writeBytes(Ed25519.sign(seed, Blake2b.hash256(body)));
    }
    witnesses.writeUInt(1).writeTag(258).writeArrayHeader(1).writeEncoded(script);
    return DijkstraSubTxWire.tx3(body, witnesses.toByteArray());
  }

  /** {@code {policy: {h'': 1}}}. */
  private static byte[] oneToken(byte[] policy) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeBytes(policy)
        .writeMapHeader(1)
        .writeBytes(new byte[0])
        .writeUInt(1)
        .toByteArray();
  }

  /** {@code {0: address, 1: [1.8 ada, {policy: {h'': 1}}]}}. */
  private static byte[] tokenOut(byte[] policy) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address())
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(OUT)
        .writeEncoded(oneToken(policy))
        .toByteArray();
  }

  private static byte[] keyHash(byte[] seed) {
    return Blake2b.hash224(Ed25519.derivePublicKey(seed));
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  /** {@code prototype-2026w35} {@code block_body = [nil, [* transaction], nil, nil]}. */
  private static byte[] w35BlockBody(List<byte[]> transactions) {
    CborWriter txs = new CborWriter().writeArrayHeader(transactions.size());
    for (byte[] tx : transactions) {
      txs.writeEncoded(tx);
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull()
        .writeEncoded(txs.toByteArray())
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  /** The ranking block body as the follow decodes a Dijkstra block: at major 12. */
  private static ConwayBlockBody rankingBlockBody(byte[]... transactions) {
    return ConwayBlockBody.decodeNonSegregated(
        w35BlockBody(List.of(transactions)), 12, DijkstraTxLevels.INSTANCE);
  }

  /** A CIP-176 Dijkstra block {@code [8, [header, block_body]]}. */
  private static byte[] dijkstraBlock(byte[]... transactions) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.DIJKSTRA_BLOCK)
        .writeArrayHeader(2)
        .writeEncoded(DijkstraSubTxWire.praosHeader(SLOT, DijkstraSubTxWire.ISSUER_VKEY))
        .writeEncoded(w35BlockBody(List.of(transactions)))
        .toByteArray();
  }

  /** The key-locked enterprise address of {@link #SEED} (testnet, {@code 0x60}). */
  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(keyHash(SEED), 0, addr, 1, 28);
    return addr;
  }

  /** {@link #INPUT}: 2 ada at {@link #address()}. */
  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(
        new Transaction.Input(INPUT, 0),
        ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA)));
    return view;
  }
}
