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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.GenesisKeysFixture;
import com.zw3rk.bean.ledger.conway.api.PreConwayUpdateFold.Tx;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>T6</b>): a pre-Conway parameter update has the authority of the genesis
 * delegates' signatures and of nothing else.
 *
 * <p>The Haskell rules, cardano-ledger {@code a8202cd7f3}, with the lines of {@code
 * cardano-ledger-conway-1.22.1.0} second:
 *
 * <ul>
 *   <li>every proposer is a genesis key: {@code NonGenesisUpdatePPUP}, {@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:163-168}; {@code :166-171};
 *   <li>the delegate of every proposing genesis key signed the transaction: {@code
 *       witsVKeyNeededGenDelegs}, {@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:188-201}; {@code :200-213}; checked by
 *       {@code validateNeededWitnesses} and {@code validateVerifiedWits}, {@code
 *       Shelley/Rules/Utxow.hs:402-434}; {@code :400-432};
 *   <li>a genesis key names a new delegate with a certificate it signs itself ({@code
 *       genesisKeyHashWitness}, {@code Shelley/TxCert.hs:310-311, :597}; {@code :309-310, :593}),
 *       which {@code DELEG} accepts only for a genesis key and a delegate and VRF key no other
 *       genesis key has ({@code Shelley/Rules/Deleg.hs:343-369}; {@code :308-334}), and which signs
 *       from {@code slot + stabilityWindow} on ({@code adoptGenesisDelegs}, {@code
 *       Shelley/Rules/Tick.hs:111-139}; {@code :112-140}).
 * </ul>
 *
 * <p>Every test folds blocks through {@code apply(Block, List)} with the witness sets of their
 * transactions. The fixture ({@link PreConwayUpdateFold}) has seven genesis keys, a quorum of five,
 * a stability window of 1200 slots and epochs of 86400: an update of slot 10 to 83999 of epoch 0 is
 * voted on in epoch 0 and enacted by the first block of epoch 1.
 */
final class Regression_t6_preconway_update_authority {

  private static final long VOTED_MIN_FEE_A = 99L;

  /** The key number genesis key 0 re-delegates to in these tests. */
  private static final int NEW_DELEGATE = 21;

  // ---- the valid neighbours ------------------------------------------------------------------

  /** Five genesis keys propose, their five delegates sign: the boundary enacts the update. */
  @Test
  void aQuorumSignedByTheDelegatesIsEnacted() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5));

    fold(fold, 10L, update, PreConwayUpdateFold.delegates(5));
    assertEquals(PreConwayUpdateFold.GENESIS_MIN_FEE_A, fold.minFeeA(), "voted, not yet enacted");
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);

    assertEquals(VOTED_MIN_FEE_A, fold.minFeeA(), "the boundary enacts what the quorum signed");
  }

  /** A witness of a key that proposes nothing does not disturb the update beside it. */
  @Test
  void aSignedQuorumIsEnactedWhateverElseSignedTheTransaction() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(7));

    fold(fold, 10L, update, 200, 1, 2, 3, 4, 5, 6, 7);
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);

    assertEquals(VOTED_MIN_FEE_A, fold.minFeeA());
  }

  /** Four signed votes are four votes: the fold counts what it is given, and five is the quorum. */
  @Test
  void fewerSignedVotesThanTheQuorumEnactNothing() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(4));

    fold(fold, 10L, update, PreConwayUpdateFold.delegates(4));
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);

    assertEquals(PreConwayUpdateFold.GENESIS_MIN_FEE_A, fold.minFeeA());
  }

  // ---- fail before the fix -------------------------------------------------------------------

  /** Keys that sign for themselves are still no genesis keys. */
  @Test
  void aProposalOfAKeyThatIsNoGenesisKeyIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    String[] strangers = new String[5];
    for (int index = 0; index < strangers.length; index++) {
      strangers[index] = GenesisKeysFixture.keyHash(50 + index);
    }
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, strangers);

    IllegalArgumentException refusal = refused(fold, 10L, update, 50, 51, 52, 53, 54);

    assertTrue(refusal.getMessage().contains("is no genesis key"), refusal.getMessage());
    assertEnactsNothing(fold);
  }

  /** One stranger among genesis keys refuses the whole update: the transaction is invalid. */
  @Test
  void oneProposerThatIsNoGenesisKeyRefusesTheWholeUpdate() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    String[] proposers = PreConwayUpdateFold.genesisKeys(6);
    proposers[5] = GenesisKeysFixture.keyHash(50);
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, proposers);

    refused(fold, 10L, update, 1, 2, 3, 4, 5, 50);

    assertEnactsNothing(fold);
  }

  /** Five genesis keys are named and four delegates sign: the fifth vote has no authority. */
  @Test
  void aProposalWithoutItsDelegatesSignatureIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5));

    IllegalArgumentException refusal = refused(fold, 10L, update, 1, 2, 3, 4);

    assertTrue(refusal.getMessage().contains("holds no witness of that key"), refusal.getMessage());
    assertTrue(refusal.getMessage().contains(GenesisKeysFixture.keyHash(5)), refusal.getMessage());
    assertEnactsNothing(fold);
  }

  /** The genesis keys themselves signing is not their delegates signing. */
  @Test
  void aProposalSignedByTheGenesisKeysAndNotTheirDelegatesIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5));

    refused(fold, 10L, update, 101, 102, 103, 104, 105);

    assertEnactsNothing(fold);
  }

  /** The fifth delegate's key is in the witness set under a signature of another transaction. */
  @Test
  void aProposalWithAWrongSignatureIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5));
    byte[] otherTransaction = Blake2b.hash256(new byte[] {1, 2, 3});
    CborWriter witnesses = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(5);
    for (int delegate = 1; delegate <= 5; delegate++) {
      byte[] seed = GenesisKeysFixture.secret(delegate);
      witnesses
          .writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(seed))
          .writeBytes(
              Ed25519.sign(seed, delegate == 5 ? otherTransaction : update.transactionId()));
    }

    IllegalArgumentException refusal = refusedWith(fold, 10L, update, witnesses.toByteArray());

    assertTrue(refusal.getMessage().contains("does not verify"), refusal.getMessage());
    assertEnactsNothing(fold);
  }

  /**
   * A signed update whose witness sets the caller withholds is refused, and the refusal says so.
   */
  @Test
  void aSignedUpdateFoldedWithoutItsWitnessSetIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx update = fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5));
    LedgerAccountingProvider.Block block = fold.block(10L, update);

    IllegalArgumentException refusal =
        assertThrows(IllegalArgumentException.class, () -> fold.provider.apply(block));

    assertTrue(refusal.getMessage().contains("no witness set was supplied"), refusal.getMessage());
    // The same block with its witness set folds.
    fold.provider.apply(
        block, List.of(GenesisKeysFixture.witnessSet(update.transactionId(), 1, 2, 3, 4, 5)));
    fold.applied(block, update);
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);
    assertEquals(VOTED_MIN_FEE_A, fold.minFeeA());
  }

  // ---- re-delegation -------------------------------------------------------------------------

  /**
   * Genesis key 0 names a new delegate at slot 10. It signs from slot 1210 on, and from then on the
   * old delegate does not: neither signature counts in the other's time.
   */
  @Test
  void afterAReDelegationTheNewDelegateSignsAndTheOldOneDoesNot() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    fold(
        fold,
        10L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(NEW_DELEGATE),
            GenesisKeysFixture.vrfHash(NEW_DELEGATE)),
        PreConwayUpdateFold.FIRST_GENESIS_KEY);
    String[] proposers = PreConwayUpdateFold.genesisKeys(5);

    // Slot 1209: the re-delegation is still pending.
    IllegalArgumentException early =
        refused(
            fold, 1_209L, fold.update(0L, VOTED_MIN_FEE_A, proposers), NEW_DELEGATE, 2, 3, 4, 5);
    assertTrue(early.getMessage().contains(GenesisKeysFixture.keyHash(1)), early.getMessage());

    // Slot 1210 = 10 + stability window: adopted by this block's tick.
    IllegalArgumentException stale =
        refused(fold, 1_210L, fold.update(0L, VOTED_MIN_FEE_A, proposers), 1, 2, 3, 4, 5);
    assertTrue(
        stale.getMessage().contains(GenesisKeysFixture.keyHash(NEW_DELEGATE)), stale.getMessage());

    fold(fold, 1_211L, fold.update(0L, VOTED_MIN_FEE_A, proposers), NEW_DELEGATE, 2, 3, 4, 5);
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);
    assertEquals(VOTED_MIN_FEE_A, fold.minFeeA(), "the new delegate's signature is the vote");
  }

  /** Until the re-delegation takes effect the old delegate still signs. */
  @Test
  void beforeAReDelegationTakesEffectTheOldDelegateStillSigns() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    fold(
        fold,
        10L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(NEW_DELEGATE),
            GenesisKeysFixture.vrfHash(NEW_DELEGATE)),
        PreConwayUpdateFold.FIRST_GENESIS_KEY);

    fold(
        fold,
        1_209L,
        fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5)),
        1,
        2,
        3,
        4,
        5);
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);

    assertEquals(VOTED_MIN_FEE_A, fold.minFeeA());
  }

  /** A certificate the genesis key did not sign re-delegates nothing. */
  @Test
  void aReDelegationTheGenesisKeyDidNotSignIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx certificate =
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(NEW_DELEGATE),
            GenesisKeysFixture.vrfHash(NEW_DELEGATE));

    // Signed by the delegate it names and by the delegate it replaces, not by the genesis key.
    IllegalArgumentException refusal = refused(fold, 10L, certificate, NEW_DELEGATE, 1);
    assertTrue(
        refusal.getMessage().contains("the genesis key of a genesis delegation certificate"),
        refusal.getMessage());
    LedgerAccountingProvider.Block unwitnessed = fold.block(11L, certificate);
    assertThrows(IllegalArgumentException.class, () -> fold.provider.apply(unwitnessed));

    // The key it named signs for nothing, however late.
    refused(
        fold,
        5_000L,
        fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5)),
        NEW_DELEGATE,
        2,
        3,
        4,
        5);
    assertEnactsNothing(fold);
  }

  /** A key that is no genesis key cannot make itself one by delegating. */
  @Test
  void aReDelegationOfAKeyThatIsNoGenesisKeyIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx certificate =
        fold.delegation(
            GenesisKeysFixture.keyHash(50),
            GenesisKeysFixture.keyHash(51),
            GenesisKeysFixture.vrfHash(51));

    IllegalArgumentException refusal = refused(fold, 10L, certificate, 50, 51);

    assertTrue(refusal.getMessage().contains("is no genesis key"), refusal.getMessage());
  }

  /** One delegate, or one VRF key, cannot come to sign for two genesis keys. */
  @Test
  void aReDelegationToAnotherGenesisKeysDelegateIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    int genesisKeyZero = PreConwayUpdateFold.FIRST_GENESIS_KEY;

    // To the delegate genesis key 1 holds.
    refused(
        fold,
        10L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(2),
            GenesisKeysFixture.vrfHash(NEW_DELEGATE)),
        genesisKeyZero);
    // With the VRF key genesis key 1 holds.
    refused(
        fold,
        11L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(NEW_DELEGATE),
            GenesisKeysFixture.vrfHash(2)),
        genesisKeyZero);
    // To the delegate genesis key 1 awaits.
    fold(
        fold,
        12L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(1),
            GenesisKeysFixture.keyHash(NEW_DELEGATE),
            GenesisKeysFixture.vrfHash(NEW_DELEGATE)),
        genesisKeyZero + 1);
    refused(
        fold,
        13L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(NEW_DELEGATE),
            GenesisKeysFixture.vrfHash(30)),
        genesisKeyZero);
    // Its own delegate again, and a key nobody has: both are fine.
    fold(
        fold,
        14L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(1),
            GenesisKeysFixture.vrfHash(1)),
        genesisKeyZero);
    fold(
        fold,
        15L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(30),
            GenesisKeysFixture.vrfHash(30)),
        genesisKeyZero);
  }

  // ---- rollback and checkpoint ---------------------------------------------------------------

  /** A rolled-back re-delegation never happened: the old delegate signs on. */
  @Test
  void aRolledBackReDelegationIsForgotten() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    PreConwayUpdateFold.Position before = fold.position();
    byte[] checkpointBefore = fold.provider.checkpoint();
    fold(
        fold,
        10L,
        fold.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(NEW_DELEGATE),
            GenesisKeysFixture.vrfHash(NEW_DELEGATE)),
        PreConwayUpdateFold.FIRST_GENESIS_KEY);

    fold.rollbackTo(before);

    assertArrayEquals(checkpointBefore, fold.provider.checkpoint());
    fold(
        fold,
        2_000L,
        fold.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5)),
        1,
        2,
        3,
        4,
        5);
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);
    assertEquals(VOTED_MIN_FEE_A, fold.minFeeA());
  }

  /**
   * A checkpoint keeps the genesis delegations, pending and adopted: the restored provider refuses
   * and accepts the same signatures as the one it was written from.
   */
  @Test
  void aRestoredCheckpointJudgesAnUpdateByTheSameDelegations() {
    PreConwayUpdateFold original = PreConwayUpdateFold.fromGenesis();
    Tx certificate =
        original.delegation(
            PreConwayUpdateFold.genesisKey(0),
            GenesisKeysFixture.keyHash(NEW_DELEGATE),
            GenesisKeysFixture.vrfHash(NEW_DELEGATE));
    fold(original, 10L, certificate, PreConwayUpdateFold.FIRST_GENESIS_KEY);
    byte[] pending = original.provider.checkpoint();

    // Restored while the re-delegation is pending: the new delegate signs from slot 1210 on.
    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(original.identity, pending);
    assertArrayEquals(pending, restored.checkpoint());
    Tx update = original.update(0L, VOTED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(5));
    LedgerAccountingProvider.Block block = original.block(1_210L, update);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            restored.apply(
                block,
                List.of(GenesisKeysFixture.witnessSet(update.transactionId(), 1, 2, 3, 4, 5))));
    List<byte[]> signed =
        List.of(GenesisKeysFixture.witnessSet(update.transactionId(), NEW_DELEGATE, 2, 3, 4, 5));
    restored.apply(block, signed);
    original.provider.apply(block, signed);
    original.applied(block, update);
    assertArrayEquals(original.provider.checkpoint(), restored.checkpoint());

    // Restored after the adoption: the same.
    LedgerAccountingProvider adopted =
        LedgerAccountingProvider.restore(original.identity, restored.checkpoint());
    Tx second = original.update(0L, VOTED_MIN_FEE_A + 1L, PreConwayUpdateFold.genesisKeys(5));
    LedgerAccountingProvider.Block secondBlock = original.block(1_300L, second);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            adopted.apply(
                secondBlock,
                List.of(GenesisKeysFixture.witnessSet(second.transactionId(), 1, 2, 3, 4, 5))));
    adopted.apply(
        secondBlock,
        List.of(GenesisKeysFixture.witnessSet(second.transactionId(), NEW_DELEGATE, 2, 3, 4, 5)));
  }

  /**
   * A pre-Conway state of the format that held no genesis delegations is refused, and the refusal
   * says what to do; so are the genesis seed and the provider checkpoint that embed one.
   */
  @Test
  void aCheckpointOfTheFormatWithoutGenesisDelegationsIsRefused() {
    LedgerAccountingProvider.GenesisInputs inputs = PreConwayUpdateFold.genesisInputs(7);
    LedgerAccountingGenesisSeed.Seeded seeded =
        LedgerAccountingGenesisSeed.seed(
            "BYRON",
            inputs.byronJson(),
            inputs.shelleyJson(),
            inputs.alonzoJson(),
            inputs.conwayJson(),
            LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
            new LedgerAccountingPreConwayState.EpochSchedule(
                0L, 0L, PreConwayUpdateFold.EPOCH_SLOTS, PreConwayUpdateFold.EPOCH_SLOTS));
    byte[] current = seeded.preConway().encode();
    assertArrayEquals(current, LedgerAccountingPreConwayState.decode(current).encode());

    byte[] formatOne = current.clone();
    CborReader reader = new CborReader(MemorySegment.ofArray(formatOne));
    reader.readArrayHeader();
    reader.readTextString();
    int versionOffset = Math.toIntExact(reader.position());
    assertEquals(4, formatOne[versionOffset], "the current format (4: the redeem stash and MIR)");
    formatOne[versionOffset] = 1;

    IllegalStateException refusal =
        assertThrows(
            IllegalStateException.class, () -> LedgerAccountingPreConwayState.decode(formatOne));
    assertTrue(refusal.getMessage().contains("holds no genesis delegations"), refusal.getMessage());
    assertTrue(refusal.getMessage().contains("fold again from genesis"), refusal.getMessage());

    // The genesis seed carries the state as a byte string.
    byte[] seed = LedgerAccountingGenesisSeed.encode(seeded);
    assertArrayEquals(
        seed, LedgerAccountingGenesisSeed.encode(LedgerAccountingGenesisSeed.decode(seed)));
    byte[] seedOfFormatOne = seed.clone();
    seedOfFormatOne[indexOf(seed, current) + versionOffset] = 1;
    IllegalStateException seedRefusal =
        assertThrows(
            IllegalStateException.class, () -> LedgerAccountingGenesisSeed.decode(seedOfFormatOne));
    assertTrue(
        seedRefusal.getMessage().contains("holds no genesis delegations"),
        seedRefusal.getMessage());

    // A provider checkpoint carries it too, its own and the one of its genesis seed.
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    byte[] payload =
        LedgerAccountingCheckpointCodec.unwrap(
                LedgerAccountingProvider.fromGenesis(
                        identity,
                        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                        inputs)
                    .checkpoint())
            .payload();
    byte[] payloadOfFormatOne = payload.clone();
    payloadOfFormatOne[indexOf(payload, current) + versionOffset] = 1;
    IllegalStateException providerRefusal =
        assertThrows(
            IllegalStateException.class,
            () ->
                LedgerAccountingProvider.restore(
                    identity, LedgerAccountingCheckpointCodec.wrap(payloadOfFormatOne)));
    assertTrue(
        providerRefusal.getMessage().contains("holds no genesis delegations"),
        providerRefusal.getMessage());
  }

  /** The offset of the first occurrence of {@code part} in {@code whole}. */
  private static int indexOf(byte[] whole, byte[] part) {
    for (int offset = 0; offset + part.length <= whole.length; offset++) {
      if (java.util.Arrays.equals(whole, offset, offset + part.length, part, 0, part.length)) {
        return offset;
      }
    }
    throw new AssertionError("the pre-Conway state is not embedded");
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** Folds the block at {@code slot} that carries {@code tx}, witnessed by {@code signers}. */
  private static void fold(PreConwayUpdateFold fold, long slot, Tx tx, int... signers) {
    LedgerAccountingProvider.Block block = fold.block(slot, tx);
    fold.provider.apply(block, List.of(GenesisKeysFixture.witnessSet(tx.transactionId(), signers)));
    fold.applied(block, tx);
  }

  private static void foldEmpty(PreConwayUpdateFold fold, long slot) {
    LedgerAccountingProvider.Block block = fold.block(slot);
    fold.provider.apply(block);
    fold.applied(block);
  }

  /** The refusal of the block at {@code slot} that carries {@code tx} signed by {@code signers}. */
  private static IllegalArgumentException refused(
      PreConwayUpdateFold fold, long slot, Tx tx, int... signers) {
    return refusedWith(fold, slot, tx, GenesisKeysFixture.witnessSet(tx.transactionId(), signers));
  }

  /** As {@link #refused}; the provider is left exactly as it was. */
  private static IllegalArgumentException refusedWith(
      PreConwayUpdateFold fold, long slot, Tx tx, byte[] witnessSet) {
    byte[] before = fold.provider.checkpoint();
    LedgerAccountingProvider.Block block = fold.block(slot, tx);
    IllegalArgumentException refusal =
        assertThrows(
            IllegalArgumentException.class, () -> fold.provider.apply(block, List.of(witnessSet)));
    assertArrayEquals(before, fold.provider.checkpoint(), "a refused block changes nothing");
    return refusal;
  }

  /** The first block of epoch 1 enacts what epoch 0 voted: nothing. */
  private static void assertEnactsNothing(PreConwayUpdateFold fold) {
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);
    assertEquals(PreConwayUpdateFold.GENESIS_MIN_FEE_A, fold.minFeeA());
  }
}
