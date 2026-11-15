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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * M2: a Dijkstra transaction whose only novelty is a script guard in body key 14 ({@code [1,
 * scriptHash]}), with no guarding redeemer and no key 8, used to decode on the Conway path, which
 * drops the element: the guard script was neither required nor run. Upstream requires and runs it
 * (cardano-ledger {@code 9df9f98c} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs}
 * {@code :186-198} {@code GuardingPurpose}; {@code Dijkstra/Rules/Utxow.hs:260, :277, :290,
 * :313-321}). The projection now claims such a body as raw parts, so the block path keeps it
 * undecoded and phase 1 judges it ({@code MissingScriptWitnessesUTXOW} when the script is provided
 * nowhere). A key guard {@code [0, keyHash]} stays on the Conway path.
 */
final class Regression_m2_script_guard_without_redeemer_is_judged {

  /** {@code purposeIsWellformedNoDatum SPlutusV4} (upstream example at {@code 505fa722}). */
  private static final WitnessSet.PlutusScript WELLFORMED =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HexFormat.of()
              .parseHex(
                  "5902700102009800aba3aba0aba1ab9cabd8488888c8a64dd6000c8a4006452003229375800d229001914800c8"
                      + "a4cc03d2004001914800c8a40064526602a9003000c8a4cc05d2006001911919499b8748002400a44004991949"
                      + "9b874800a401244004c99b874801a401244004c99b8748022401244004c99b874802a401244004c99b87480124"
                      + "01244004c99b8748032401244004994800c004d9900491000a4465266ebccdd2a4004660466ea4dd7181100c25"
                      + "eb824cdc4000a40013301f001375801732633021490103505436004994a132993300575a02d24a34a0c800d28d"
                      + "282002933004200130220029250a510dd6801198009000cc07e4012440029bab00a400ca51660024003301f900"
                      + "491000a6eac01900333200922001488c08e600240032001919baf30220020019bac00e40106640124400291499"
                      + "80190009810800c9284c08e600240032001919baf00393758003220024dd600920080452003280098019810800"
                      + "a50021111911801000991800800914800c88ca4c0180066600a00a005323302730080020013300500500218038"
                      + "0152f5c0cc005d4cdd7180ec80148800532980091bab00191ba600191949811000e002002c009300175b237500"
                      + "0329337109000000e00580080090014009375601a8008888c8c0040048a4006526008600d200322001488cc098"
                      + "cdd84801c88008600e0046600a00a00323300400400152f5bded8c040042232230020013230010012290019499"
                      + "baf3005004900191001246600800800324a2a501baa01200132633004491035054350049a930c8c004004888e4"
                      + "006445266e1d2000005994c00401e003003401c66e040152002801a464c6600c92010350543700498931"));

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5B);
  private static final long SLOT = 4_243L;

  /** Spent by the guarded transaction. */
  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB9);

  /** Its collateral. */
  private static final byte[] INPUT_C = DijkstraSubTxWire.filled(32, 0xC9);

  /** Carries the guard script as a reference script. */
  private static final byte[] REF_WELLFORMED = DijkstraSubTxWire.filled(32, 0xE3);

  /** The σ fixture's addresses: the spent output's and the created output's stake. */
  private static final byte[] SPENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x14, 0x74);

  private static final byte[] OUT_ADDRESS = DijkstraSubTxWire.baseAddress(0x15, 0x75);
  private static final Credential SPENT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x74));
  private static final Credential OUT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x75));

  private static final long TWO_ADA = 2_000_000L;
  private static final long OUT = 1_800_000L;
  private static final long FEE = 200_000L;
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  private static final TxLevelProjection W41 = DijkstraTxLevels.of(LeiosPrototype.W42);

  /** The unarmed generation: a replay, tool or test decoding Dijkstra data without --leios. */
  private static final TxLevelProjection UNARMED = DijkstraTxLevels.of(LeiosPrototype.NONE);

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }


  /** (+) A script guard is claimed and judged; a key guard, a bare key hash and none are not. */
  @Test
  void aScriptGuardIsAClaimAndAKeyGuardIsNot() {
    byte[] script = body(guards(1, WELLFORMED.scriptHash()));
    byte[] key = body(guards(0, keyHash()));
    byte[] none = body(null);
    byte[] witness = vkeyOnlyWitness(script);
    assertTrue(W41.claimsRawParts(script, witness), "the fold claims a script guard");
    assertTrue(W41.judgesRawParts(script, witness), "phase 1 judges a script guard");
    assertFalse(W41.claimsRawParts(key, witness), "a key guard stays on the Conway path");
    assertFalse(W41.judgesRawParts(key, witness));
    assertFalse(W41.claimsRawParts(none, witness));
  }

  /** (+) On the block path the script-guard transaction stays raw parts; the key guard decodes. */
  @Test
  void theBlockPathKeepsAScriptGuardUndecodedAndDecodesAKeyGuard() {
    byte[] script = body(guards(1, WELLFORMED.scriptHash()));
    byte[] key = body(guards(0, keyHash()));
    ConwayBlockBody scriptBlock =
        block(List.of(DijkstraSubTxWire.tx3(script, vkeyOnlyWitness(script))));
    ConwayBlockBody keyBlock = block(List.of(DijkstraSubTxWire.tx3(key, vkeyOnlyWitness(key))));
    assertFalse(scriptBlock.transactions().get(0).decoded(), "judged by the Dijkstra path");
    assertTrue(keyBlock.transactions().get(0).decoded(), "the Conway path, unchanged");
  }

  /**
   * (-) The script guard, provided nowhere and with no redeemer, is judged and refused by phase 1.
   * Before M2 the transaction decoded on the Conway path and nothing was reported.
   */
  @Test
  void phaseOneRefusesAScriptGuardWhoseScriptIsNotProvided() {
    byte[] body = body(guards(1, WELLFORMED.scriptHash()));
    byte[] tx = DijkstraSubTxWire.tx3(body, vkeyOnlyWitness(body));
    List<String> divergences = phase1(block(List.of(tx)));
    assertEquals(1, divergences.size(), divergences.toString());
    String id = HexFormat.of().formatHex(Blake2b.hash256(body));
    assertTrue(divergences.get(0).startsWith(id), divergences.get(0));
    assertFalse(divergences.get(0).contains("NOT JUDGED"), divergences.get(0));
  }

  /**
   * (+) The passing case: a native script guard whose script is witnessed (key 1) and signed
   * by the right key is judged and gives zero divergences, like the same body with no guard.
   */
  @Test
  void aWitnessedNativeScriptGuardIsAccepted() {
    byte[] nativeScript =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(keyHash()).toByteArray();
    byte[] preimage = new byte[nativeScript.length + 1];
    System.arraycopy(nativeScript, 0, preimage, 1, nativeScript.length);
    byte[] scriptHash = Blake2b.hash224(preimage);
    byte[] body = body(guards(1, scriptHash));
    byte[] witness =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(nativeScript)
            .toByteArray();
    assertTrue(W41.claimsRawParts(body, witness), "still judged by the Dijkstra path");
    List<String> divergences = phase1(block(List.of(DijkstraSubTxWire.tx3(body, witness))));
    assertEquals(List.of(), divergences, "a properly witnessed script guard is accepted");
    byte[] plain = body(null);
    assertEquals(
        List.of(),
        phase1(block(List.of(DijkstraSubTxWire.tx3(plain, vkeyOnlyWitness(plain))))),
        "the unguarded fold is the same");
  }

  /**
   * (-) FR-M2: the claim did not depend on the generation being W42 only by accident. Unarmed
   * ({@link LeiosPrototype#NONE}) the script guard was dropped on the Conway path; it is claimed
   * and judged in every generation, and a key guard still is not.
   */
  @Test
  void anUnarmedProjectionClaimsAndRefusesAScriptGuardToo() {
    byte[] script = body(guards(1, WELLFORMED.scriptHash()));
    byte[] key = body(guards(0, keyHash()));
    byte[] witness = vkeyOnlyWitness(script);
    assertTrue(UNARMED.claimsRawParts(script, witness), "claimed unarmed");
    assertTrue(UNARMED.judgesRawParts(script, witness), "judged unarmed");
    assertFalse(UNARMED.claimsRawParts(key, vkeyOnlyWitness(key)), "a key guard stays Conway");
    ConwayBlockBody blockBody =
        ConwayBlockBody.decodeNonSegregated(
            blockBody(List.of(DijkstraSubTxWire.tx3(script, witness))), 12, UNARMED);
    assertFalse(blockBody.transactions().get(0).decoded(), "kept undecoded, not dropped");
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(UNARMED);
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
    validator.setLeiosPrototype(LeiosPrototype.NONE);
    List<String> divergences = validator.divergences(SLOT, blockBody);
    assertEquals(1, divergences.size(), divergences.toString());
    String id = HexFormat.of().formatHex(Blake2b.hash256(body(guards(1, WELLFORMED.scriptHash()))));
    assertTrue(divergences.get(0).startsWith(id), divergences.get(0));
    assertFalse(divergences.get(0).contains("NOT JUDGED"), divergences.get(0));
  }

  /** (+) FR-M2: unarmed, a witnessed native-script guard is accepted like the W42 case. */
  @Test
  void anUnarmedWitnessedNativeScriptGuardIsAccepted() {
    byte[] nativeScript =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(keyHash()).toByteArray();
    byte[] preimage = new byte[nativeScript.length + 1];
    System.arraycopy(nativeScript, 0, preimage, 1, nativeScript.length);
    byte[] body = body(guards(1, Blake2b.hash224(preimage)));
    byte[] witness =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(nativeScript)
            .toByteArray();
    ConwayBlockBody blockBody =
        ConwayBlockBody.decodeNonSegregated(
            blockBody(List.of(DijkstraSubTxWire.tx3(body, witness))), 12, UNARMED);
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(UNARMED);
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
    validator.setLeiosPrototype(LeiosPrototype.NONE);
    assertEquals(List.of(), validator.divergences(SLOT, blockBody));
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static List<String> phase1(ConwayBlockBody body) {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(W41);
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
    validator.setLeiosPrototype(LeiosPrototype.W42);
    return validator.divergences(SLOT, body);
  }

  private static byte[] keyHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  }

  /** {@code #6.258([[kind, hash]])}. */
  private static byte[] guards(int kind, byte[] hash) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(kind)
        .writeBytes(hash)
        .toByteArray();
  }

  /** Spends B, pays fee, collateral C, with key 14 = {@code guards} when non-null. */
  private static byte[] body(byte[] guards) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT_B, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), OUT)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_C, 0));
    if (guards != null) {
      fields.put(14, guards);
    }
    return DijkstraSubTxWire.body(fields);
  }

  /** Vkey witness only: no redeemer, no key 8. */
  private static byte[] vkeyOnlyWitness(byte[] body) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
        .toByteArray();
  }

  private static ConwayBlockBody block(List<byte[]> transactions) {
    return ConwayBlockBody.decodeNonSegregated(blockBody(transactions), 12, W41);
  }

  private static byte[] blockBody(List<byte[]> transactions) {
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

  private static byte[] vkeyWitnesses(byte[] bodyId) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** A key-locked enterprise address of {@link #SEED}'s key. */
  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  /** {@code B} and {@code C} at the key address, and the reference input. */
  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    UtxoEntry twoAda = ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA));
    view.put(new Transaction.Input(INPUT_B, 0), twoAda);
    view.put(new Transaction.Input(INPUT_C, 0), twoAda);
    Credential key = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    view.put(
        new Transaction.Input(REF_WELLFORMED, 0),
        new UtxoEntry(TWO_ADA, key, MultiAsset.EMPTY, WELLFORMED));
    return view;
  }
}
