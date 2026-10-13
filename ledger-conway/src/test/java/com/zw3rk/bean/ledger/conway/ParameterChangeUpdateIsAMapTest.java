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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockDecoded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockRefused;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireAccepted;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireRefused;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * The {@code protocol_param_update} of a parameter-change action is a map for every reader of a
 * transaction body, the readers of a <b>bare</b> body included: the folds, the replays and the
 * Endorser-Block closure entries decode a body that the grammar walk ({@code TxPartGrammar}) has
 * not typed.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: arm 0 of {@code DecCBOR (GovAction era)}
 * reads the update with {@code From} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:931-936}; from decoder
 * version 12 {@code ppu <- decCBOR}, {@code :949-953}), that is {@code DecCBOR (PParamsUpdate era)}
 * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267}). Both of its arms
 * open with {@code decodeMapLenOrIndef}: {@code decodeSparse} below decoder version 12 ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:552-553}) and {@code
 * decodeSparseKeyed} from 12 ({@code Decoding/Decoder.hs:1234-1237}). An item of any other major
 * type fails the decode of the transaction, and of a block that carries it. The encoder writes a
 * map ({@code encodeMapLen}, {@code Core/PParams.hs:249-250}), and a stored action is read back by
 * the same decoders ({@code DecCBOR (GovActionState era)}, {@code Procedures.hs:333-334}), so no
 * state a stock node holds carries another item.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Procedures.hs:855-862}; {@code
 * Core/PParams.hs:245-251}, {@code :233-234}; {@code Decoding/Coders.hs:552-553}; {@code
 * Procedures.hs:314-315}. Hand-built.
 */
final class ParameterChangeUpdateIsAMapTest {

  private static final String RULE =
      "Core/PParams.hs:262-267, Decoding/Coders.hs:552-553 (decodeMapLenOrIndef)";

  /** An item that is not a map, one of each other major type. */
  private record NotAMap(String name, String hex) {}

  private static final List<NotAMap> NOT_MAPS =
      List.of(
          new NotAMap("an empty array", "80"),
          new NotAMap("an array of one key and one value", "82101903e8"),
          new NotAMap("an unsigned integer", "00"),
          new NotAMap("a negative integer", "20"),
          new NotAMap("a byte string", "40"),
          new NotAMap("a text string", "60"),
          new NotAMap("a tagged map", "d81ea0"),
          new NotAMap("null", "f6"));

  /** {@code [0, nil, update, nil]}: no parent action, no guardrails script. */
  private static byte[] parameterChange(byte[] update) {
    return cat(hex("8400f6"), update, hex("f6"));
  }

  /** A body of one proposal, the parameter change whose update is {@code update}. */
  private static TailFieldFixtures.Case bodyOf(String name, byte[] update) {
    return new TailFieldFixtures.Case(
        "parameter change whose update is " + name,
        RULE,
        proposal(parameterChange(update), GOOD_ANCHOR),
        hex("a0"));
  }

  /** The {@code proposal_procedure} of {@link #bodyOf}, as a snapshot's action state holds it. */
  private static byte[] procedureOf(byte[] update) {
    return cat(
        hex("8400"),
        ConwayCborDatasetWrappers.rewardAccount(),
        parameterChange(update),
        GOOD_ANCHOR);
  }

  private static void assertNotAMap(Executable read, String what) {
    TxFieldRefused refusal = assertThrows(TxFieldRefused.class, read, what);
    assertTrue(
        refusal.getMessage().contains("protocol_param_update is not a map"),
        what + ": refused for the update, was: " + refusal.getMessage());
  }

  /**
   * The readers of a bare body refuse the transaction: nothing tables the action, so no later tally
   * reads an update that is not a map.
   */
  @Test
  void aBareBodyWhoseUpdateIsNotAMapIsRefused() {
    for (NotAMap item : NOT_MAPS) {
      TailFieldFixtures.Case c = bodyOf(item.name(), hex(item.hex()));
      byte[] body = c.body();
      assertNotAMap(() -> ConwayTx.decodeBody(body), c.name() + ": decodeBody(body)");
      assertNotAMap(
          () -> ConwayTx.decodeBody(body, false), c.name() + ": decodeBody(body, preConway)");
      assertNotAMap(
          () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL),
          c.name() + ": decodeBody(body, preConway, level)");
    }
  }

  /**
   * The governance readers that the folds, the archive and the snapshot loader call refuse it too.
   */
  @Test
  void theGovernanceReadersRefuseAnUpdateThatIsNotAMap() {
    for (NotAMap item : NOT_MAPS) {
      byte[] update = hex(item.hex());
      TailFieldFixtures.Case c = bodyOf(item.name(), update);
      byte[] body = c.body();
      assertNotAMap(() -> Governance.fromTxBody(body), c.name() + ": fromTxBody");
      assertNotAMap(() -> Governance.fromTxBodyWithRaw(body), c.name() + ": fromTxBodyWithRaw");
      byte[] procedure = procedureOf(update);
      assertNotAMap(
          () ->
              Governance.decodeProposalProcedure(new CborReader(MemorySegment.ofArray(procedure))),
          c.name() + ": decodeProposalProcedure");
      byte[] procedures = ConwayCborDatasetWrappers.list1(procedure);
      assertNotAMap(
          () ->
              Governance.decodeProposalProcedures(
                  new CborReader(MemorySegment.ofArray(procedures))),
          c.name() + ": decodeProposalProcedures");
    }
  }

  /** The update of the one proposal a bare body tables, as the lenient reader keeps it. */
  private static GovAction.ParameterChange tabledBy(byte[] body) {
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(1, tx.governanceProposals().size());
    return (GovAction.ParameterChange) tx.governanceProposals().get(0).action();
  }

  /**
   * The valid neighbours: a map of either length form, empty or not, is read from a bare body and
   * kept byte for byte. An empty map decodes; the ledger refuses it later ({@code ppuWellFormed}).
   */
  @Test
  void aBareBodyWhoseUpdateIsAMapStillDecodes() {
    for (String map : List.of("a0", "a1101903e8", "a2101903e8081901f4", "bfff", "bf101903e8ff")) {
      byte[] update = hex(map);
      byte[] body = bodyOf("the map " + map, update).body();
      GovAction.ParameterChange change = tabledBy(body);
      assertArrayEquals(update, change.protocolParamUpdate(), "the map " + map + " as written");
      assertEquals(Optional.empty(), change.prevActionId(), "the map " + map);
      assertEquals(Optional.empty(), change.guardrailScriptHash(), "the map " + map);
      GovAction.ParameterChange archived =
          (GovAction.ParameterChange) Governance.fromTxBody(body).proposals().get(0).action();
      assertArrayEquals(update, archived.protocolParamUpdate(), "the map " + map + " (archive)");
      Governance.TxGovernanceWithRaw raw = Governance.fromTxBodyWithRaw(body);
      assertArrayEquals(procedureOf(update), raw.rawProcedures().get(0), "the map " + map);
    }
  }

  /**
   * The verdict readers, unchanged: the grammar walk refuses the update on the wire in both eras
   * and in a block (the block is refused, the transaction is not contained), and reads a map.
   */
  @Test
  void theWireAndTheBlockRefuseItAndReadAMapAsBefore() {
    for (NotAMap item : NOT_MAPS) {
      TailFieldFixtures.Case c = bodyOf(item.name(), hex(item.hex()));
      assertWireRefused(c, CONWAY);
      assertWireRefused(c, DIJKSTRA);
      assertBlockRefused(c);
    }
    TailFieldFixtures.Case ok = bodyOf("the map a1101903e8", hex("a1101903e8"));
    assertWireAccepted(ok, CONWAY);
    assertWireAccepted(ok, DIJKSTRA);
    assertBlockDecoded(ok);
  }
}
