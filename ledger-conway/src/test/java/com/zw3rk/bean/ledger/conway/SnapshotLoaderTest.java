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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Validates the snapshot {@code state} walk deterministically on a minimal synthetic ledger state
 * that mirrors the real nesting (each array sized to the target field, interior fields are
 * skippable placeholders).
 */
final class SnapshotLoaderTest {

  @Test
  void walksToProtocolParams() {
    byte[] state =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1) // state = [1, inner]
            .writeArrayHeader(1) // inner = [ledgerState] (headerState omitted; never read)
            .writeArrayHeader(1) // ledgerState telescope = [conwayCurrentEra]
            .writeArrayHeader(2) // current era = [bound, versioned]
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0) // bound (skipped)
            .writeArrayHeader(2)
            .writeUInt(2) // versioned = [2, shelleyLedgerState]
            .writeArrayHeader(2)
            .writeUInt(0) // shelleyLedgerState = [tip(skipped), NewEpochState]
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0) // NewEpochState[0..2] (skipped) ; [3] = EpochState
            .writeArrayHeader(2)
            .writeUInt(0) // EpochState = [accountState(skipped), LedgerState]
            .writeArrayHeader(2)
            .writeUInt(0) // LedgerState = [certState(skipped), UTxOState]
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0) // UTxOState[0..2] (skipped) ; [3] = GovState
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0) // GovState[0..2] (skipped) ; [3] = PParams
            .writeArrayHeader(15) // PParams positional (through coinsPerUTxOByte at idx 14)
            .writeUInt(44) // 0 minFeeA
            .writeUInt(155_381) // 1 minFeeB
            .writeUInt(0) // 2 maxBlockBodySize
            .writeUInt(16_384) // 3 maxTxSize
            .writeUInt(0) // 4 maxBlockHeaderSize
            .writeUInt(2_000_000) // 5 keyDeposit
            .writeUInt(500_000_000) // 6 poolDeposit
            .writeUInt(0) // 7 EMax
            .writeUInt(0) // 8 NOpt
            .writeUInt(0) // 9 A0
            .writeUInt(0) // 10 Rho
            .writeUInt(0) // 11 Tau
            .writeUInt(0) // 12 protocolVersion
            .writeUInt(0) // 13 minPoolCost
            .writeUInt(4_310) // 14 coinsPerUTxOByte
            .toByteArray();

    ProtocolParams pp = SnapshotLoader.loadProtocolParams(state);
    assertEquals(44, pp.minFeeA());
    assertEquals(155_381, pp.minFeeB());
    assertEquals(2_000_000, pp.keyDeposit());
    assertEquals(500_000_000, pp.poolDeposit());
    assertEquals(16_384, pp.maxTxSize());
    assertEquals(4_310, pp.coinsPerUtxoByte());
    assertEquals(44 * 1000 + 155_381, pp.minFee(1000));
    assertEquals((160 + 40) * 4_310, pp.minUtxo(40));
  }

  @Test
  void rawProtocolParamsReturnsThePParamsItemVerbatim() {
    // The PParams item, built independently, must come back byte-for-byte (it is re-served over N2C
    // GetCurrentPParams verbatim). Same state nesting as above, with the PParams embedded as-is.
    byte[] pparams =
        new CborWriter().writeArrayHeader(2).writeUInt(44).writeUInt(155_381).toByteArray();
    byte[] state =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1) // inner = [ledgerState]
            .writeArrayHeader(1) // telescope = [conwayCurrentEra]
            .writeArrayHeader(2) // current era = [bound, versioned]
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0) // bound
            .writeArrayHeader(2)
            .writeUInt(2) // versioned = [2, shelleyLedgerState]
            .writeArrayHeader(2)
            .writeUInt(0) // shelleyLedgerState = [tip, NewEpochState]
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0) // NewEpochState[0..2]; [3] = EpochState
            .writeArrayHeader(2)
            .writeUInt(0) // EpochState = [accountState, LedgerState]
            .writeArrayHeader(2)
            .writeUInt(0) // LedgerState = [certState, UTxOState]
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0) // UTxOState[0..2]; [3] = GovState
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0) // GovState[0..2]; [3] = PParams
            .writeEncoded(pparams) // PParams, embedded verbatim
            .toByteArray();

    assertArrayEquals(pparams, SnapshotLoader.rawProtocolParams(state));
  }

  @Test
  void loadAccountDepositsReadsTheDepositField() {
    // The DState accounts map {cred => [rewards, deposit, pool, drep]} — loadAccountDeposits keeps
    // the deposit (array index 1), NOT the rewards, for the byte-exact GetStakeDelegDeposits reply.
    byte[] credHashA = new byte[28];
    Arrays.fill(credHashA, (byte) 0xA1);
    byte[] credHashB = new byte[28];
    Arrays.fill(credHashB, (byte) 0xB2);
    byte[] state =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1) // inner = [ledgerState]
            .writeArrayHeader(1) // telescope = [conwayCurrentEra]
            .writeArrayHeader(2) // current era = [bound, versioned]
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0) // bound
            .writeArrayHeader(2)
            .writeUInt(2) // versioned = [2, shelleyLedgerState]
            .writeArrayHeader(2)
            .writeUInt(0) // shelleyLedgerState = [tip(skipped), NewEpochState]
            .writeArrayHeader(4)
            .writeUInt(7) // NewEpochState[0] = nesEL (read+discarded)
            .writeUInt(0) // [1] nesBprev (skipped)
            .writeUInt(0) // [2] nesBcur (skipped) ; [3] = EpochState
            .writeArrayHeader(2)
            .writeUInt(0) // EpochState = [accountState(skipped), LedgerState]
            .writeArrayHeader(1) // LedgerState = [CertState]
            .writeArrayHeader(3) // CertState = [VState, PState, DState]
            .writeUInt(0) // VState (skipped)
            .writeUInt(0) // PState (skipped)
            .writeArrayHeader(1) // DState = [dsAccounts]
            .writeMapHeader(2) // dsAccounts = {cred => [rewards, deposit, pool, drep]}
            // entry A: key credential [0, hashA], value [rewards=11, deposit=1_700_000, pool, drep]
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(credHashA)
            .writeArrayHeader(4)
            .writeUInt(11) // rewards (must NOT be served)
            .writeUInt(1_700_000) // deposit
            .writeNull() // pool
            .writeNull() // drep
            // entry B: key credential [1, hashB] (script), value [rewards=22, deposit=2_000_000, …]
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(credHashB)
            .writeArrayHeader(4)
            .writeUInt(22)
            .writeUInt(2_000_000)
            .writeNull()
            .writeNull()
            .toByteArray();

    java.util.Map<Credential, Long> deposits = SnapshotLoader.loadAccountDeposits(state);
    assertEquals(2, deposits.size());
    assertEquals(1_700_000L, deposits.get(Credential.keyHash(credHashA)), "deposit of cred A");
    assertEquals(2_000_000L, deposits.get(Credential.scriptHash(credHashB)), "deposit of cred B");
  }

  @Test
  void loadChainPointReadsConwayAnnTip() {
    byte[] hash = {1, 2, 3, 4};
    LedgerPoint point = SnapshotLoader.loadChainPoint(headerStateWithEra(6, 12345L, hash));
    assertEquals(12345L, point.slot());
    assertArrayEquals(hash, point.hash());
  }

  @Test
  void loadChainTipPreservesTheAuthoritativeAnnTipBlockNumber() {
    byte[] hash = {1, 2, 3, 4};
    SnapshotLoader.ChainTip tip = SnapshotLoader.loadChainTip(headerStateWithEra(6, 12345L, hash));

    assertEquals(12345L, tip.point().slot());
    assertArrayEquals(hash, tip.point().hash());
    assertEquals(99L, tip.blockNo(), "the snapshot AnnTip height is not inferred from its child");
  }

  @Test
  void loadChainPointRejectsNonConwayAnnTip() {
    // A future-era (Dijkstra, ns8 index 7) AnnTip must fail loudly, not parse silently as Conway.
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> SnapshotLoader.loadChainPoint(headerStateWithEra(7, 12345L, new byte[] {1})));
    assertTrue(ex.getMessage().contains("era index 7"), ex.getMessage());
  }

  /**
   * Minimal snapshot {@code state} whose headerState carries an "At" AnnTip in the given era —
   * mirrors the nesting {@code loadChainPoint} walks: {@code [version, [ledgerState, [ [ [era,
   * [slot, hash, blockNo]] ] ]]]}.
   */
  private static byte[] headerStateWithEra(long eraIndex, long slot, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1) // snapshot version
        .writeArrayHeader(2) // [ledgerState, headerState]
        .writeUInt(0) // ledgerState (skipped)
        .writeArrayHeader(1) // headerState = [tip]
        .writeArrayHeader(1) // tip = [annTipPair] (WithOrigin "At" => size 1)
        .writeArrayHeader(2) // [eraIndex, annTip]
        .writeUInt(eraIndex)
        .writeArrayHeader(3) // annTip = [slot, hash, blockNo]
        .writeUInt(slot)
        .writeBytes(hash)
        .writeUInt(99) // blockNo (present for well-formedness; loadChainPoint stops after hash)
        .toByteArray();
  }

  // ---- spsMetadata (the pool metadata anchor, StakePoolState index 7) ----
  // A StakePoolState = [vrf, pledge, cost, margin, accountId, owners, relays, spsMetadata];
  // stakePoolStateMetadata skips fields 0-6 and decodes field 7. The full PState walk is pinned
  // against the real Preview snapshot by SnapshotLoaderIT (277 pools' anchors decoded).

  private static CborWriter stakePoolStatePrefix() {
    return new CborWriter()
        .writeArrayHeader(8)
        .writeBytes(new byte[32]) // 0 spsVrf
        .writeUInt(0) // 1 spsPledge
        .writeUInt(0) // 2 spsCost
        .writeUInt(0) // 3 spsMargin (placeholder; skipped)
        .writeBytes(new byte[28]) // 4 spsAccountId
        .writeArrayHeader(0) // 5 spsOwners
        .writeArrayHeader(0); // 6 spsRelays
  }

  @Test
  void decodesInlinePoolMetadataAnchor() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0xAB);
    byte[] cbor =
        stakePoolStatePrefix()
            .writeArrayHeader(2) // 7 spsMetadata = inline PoolMetadata [url, hash]
            .writeText("https://pool.example/meta.json")
            .writeBytes(hash)
            .toByteArray();
    Cert.PoolRegister.MetadataRef m =
        SnapshotLoader.stakePoolStateMetadata(new CborReader(MemorySegment.ofArray(cbor)));
    assertEquals("https://pool.example/meta.json", m.url());
    assertArrayEquals(hash, m.hash());
  }

  @Test
  void poolWithoutMetadataYieldsNull() {
    byte[] cbor =
        stakePoolStatePrefix().writeNull().toByteArray(); // 7 spsMetadata = SNothing (null)
    assertNull(SnapshotLoader.stakePoolStateMetadata(new CborReader(MemorySegment.ofArray(cbor))));
    byte[] empty = stakePoolStatePrefix().writeArrayHeader(0).toByteArray(); // SNothing as []
    assertNull(SnapshotLoader.stakePoolStateMetadata(new CborReader(MemorySegment.ofArray(empty))));
  }

  // ---- stakePoolStateRawWire (N2C byte-exact relays + metadata, indices 6 + 7) ----

  /** A StakePoolState prefix (fields 0-5) so a test can write its own relays (6) + metadata (7). */
  private static CborWriter stakePoolStateThroughOwners() {
    return new CborWriter()
        .writeArrayHeader(8)
        .writeBytes(new byte[32]) // 0 spsVrf
        .writeUInt(0) // 1 spsPledge
        .writeUInt(0) // 2 spsCost
        .writeUInt(0) // 3 spsMargin (placeholder)
        .writeBytes(new byte[28]) // 4 spsAccountId
        .writeArrayHeader(0); // 5 spsOwners
  }

  @Test
  void rawWireCapturesRelaysVerbatimAndMetadataAsWireForm() {
    // spsRelays (index 6) is captured byte-for-byte; spsMetadata (index 7, here inline [url, hash])
    // is re-encoded to the encodeNullStrictMaybe wire form (the inline 2-array).
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0xCD);
    byte[] relays =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(3) // single_host_name [1, port, dns]
            .writeUInt(1)
            .writeUInt(3001)
            .writeText("relay.example")
            .toByteArray();
    byte[] cbor =
        stakePoolStateThroughOwners()
            .writeEncoded(relays) // 6 spsRelays (verbatim)
            .writeArrayHeader(2) // 7 spsMetadata = inline [url, hash]
            .writeText("https://meta")
            .writeBytes(hash)
            .toByteArray();
    byte[][] raw =
        SnapshotLoader.stakePoolStateRawWire(new CborReader(MemorySegment.ofArray(cbor)));
    assertArrayEquals(relays, raw[0], "relays captured verbatim");
    byte[] expectedMeta =
        new CborWriter()
            .writeArrayHeader(2)
            .writeText("https://meta")
            .writeBytes(hash)
            .toByteArray();
    assertArrayEquals(expectedMeta, raw[1], "metadata in encodeNullStrictMaybe wire form");
  }

  @Test
  void rawWireMetadataSNothingBecomesCborNull() {
    // SNothing (snapshot null) → the wire null (f6), what encodeNullStrictMaybe SNothing emits.
    byte[] cbor =
        stakePoolStateThroughOwners()
            .writeArrayHeader(0) // 6 spsRelays = []
            .writeNull() // 7 spsMetadata = SNothing
            .toByteArray();
    byte[][] raw =
        SnapshotLoader.stakePoolStateRawWire(new CborReader(MemorySegment.ofArray(cbor)));
    assertArrayEquals(new byte[] {(byte) 0x80}, raw[0], "empty relays array []");
    assertArrayEquals(new byte[] {(byte) 0xf6}, raw[1], "SNothing → CBOR null");
  }

  /**
   * Append a tag-30 nonnegative_interval {@code 30([num, den])} — the pparams rational encoding.
   */
  private static CborWriter writeRational(CborWriter w, long num, long den) {
    return w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  @Test
  void decodesExecutionUnitPricesAtIndex16() {
    // Task #59: the Conway PParams decoder must capture idx 16 (ex_unit_prices = [mem_price,
    // step_price], each a tag-30 rational) into priceMem/priceSteps instead of skipping it —
    // deployed mainnet values priceMem = 577/10000 (0.0577), priceSteps = 721/10000000 (0.0000721).
    // Build the full 31-field Conway array (the structured fields — 15 costModels, 16 prices, 17
    // maxTxExUnits, 30 refScriptCost — encoded faithfully; the rest as skippable uints) and decode
    // it via the public bare-array path (protocolParamsFromArray).
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(44); // 0  minFeeA
    w.writeUInt(155_381); // 1  minFeeB
    w.writeUInt(90_112); // 2  maxBlockBodySize
    w.writeUInt(16_384); // 3  maxTxSize
    w.writeUInt(1_100); // 4  maxBlockHeaderSize (skipped)
    w.writeUInt(2_000_000); // 5  keyDeposit
    w.writeUInt(500_000_000); // 6  poolDeposit
    w.writeUInt(18); // 7  eMax (skipped)
    w.writeUInt(500); // 8  nOpt (skipped)
    writeRational(w, 3, 10); // 9  a0 (skipped)
    writeRational(w, 3, 1000); // 10 rho (skipped)
    writeRational(w, 2, 10); // 11 tau (skipped)
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // 12 protocolVersion = [major, minor]
    w.writeUInt(170); // 13 minPoolCost (skipped)
    w.writeUInt(4_310); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels (empty)
    w.writeArrayHeader(2); // 16 prices = [mem_price, step_price]
    writeRational(w, 577, 10_000); // priceMem   = 0.0577
    writeRational(w, 721, 10_000_000); // priceSteps = 0.0000721
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    w.writeUInt(5_000); // 19 maxValSize
    w.writeUInt(150); // 20 collateralPercentage
    w.writeUInt(3); // 21 maxCollateralInputs
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0); // 22 poolVotingThresholds .. 26 govActionLifetime (skipped)
    }
    w.writeUInt(100_000_000_000L); // 27 govActionDeposit
    w.writeUInt(500_000_000); // 28 dRepDeposit (skipped)
    w.writeUInt(20); // 29 dRepActivity (skipped)
    writeRational(w, 15, 1); // 30 minFeeRefScriptCostPerByte
    byte[] pparamsArray = w.toByteArray();

    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(pparamsArray);

    // The new fields — the whole point of #59.
    assertEquals(Ratio.of(577, 10_000), pp.priceMem());
    assertEquals(Ratio.of(721, 10_000_000), pp.priceSteps());
    // The neighbouring positional fields still decode correctly (the price decode did not desync
    // the reader — a regression guard, since prices sit between costModels and maxTxExUnits).
    assertEquals(44, pp.minFeeA());
    assertEquals(4_310, pp.coinsPerUtxoByte());
    assertEquals(90_112, pp.maxBlockBodySize());
    assertEquals(14_000_000, pp.maxTxExUnitsMem());
    assertEquals(10_000_000_000L, pp.maxTxExUnitsSteps());
    assertEquals(62_000_000, pp.maxBlockExUnitsMem());
    assertEquals(20_000_000_000L, pp.maxBlockExUnitsSteps());
    assertEquals(5_000, pp.maxValSize());
    assertEquals(150, pp.collateralPercentage());
    assertEquals(3, pp.maxCollateralInputs());
    assertEquals(100_000_000_000L, pp.govActionDeposit());
    assertEquals(Ratio.of(15, 1), pp.minFeeRefScriptCostPerByte());
  }

  @Test
  void shortPparamsArrayLeavesPricesZero() {
    // A pre-Conway-fee array that stops before idx 30 carries no execution prices — priceMem/
    // priceSteps default to Ratio.ZERO (the "no execution-price info" sentinel), never a bogus
    // value.
    byte[] shortArray =
        new CborWriter()
            .writeArrayHeader(15)
            .writeUInt(44)
            .writeUInt(155_381)
            .writeUInt(0)
            .writeUInt(16_384)
            .writeUInt(0)
            .writeUInt(2_000_000)
            .writeUInt(500_000_000)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(4_310)
            .toByteArray();
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(shortArray);
    assertEquals(Ratio.ZERO, pp.priceMem());
    assertEquals(Ratio.ZERO, pp.priceSteps());
    assertEquals(0, pp.maxBlockBodySize());
    assertEquals(0, pp.maxBlockExUnitsMem());
    assertEquals(0, pp.maxBlockExUnitsSteps());
  }

  // ---- SNAP38-1 (11-field StakePoolState with spsBlsKey at index 1) ----
  // The pinned cardano-ledger StakePoolState is [spsVrf, spsBlsKey, spsPledge, spsCost, spsMargin,
  // spsRewardAccount, spsOwners, spsRelays, spsMetadata, spsDeposit, ...]: every index past the
  // VRF shifts by one against the 10-field Conway row. The (-) tests decode 11-field rows (pre-fix
  // they read the blsKey slot as pledge); the (+) tests pin 10-field compatibility.

  private static final long POOL_PLEDGE = 500_000_000L;
  private static final long POOL_COST = 340_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;

  private static byte[] blsKeyNothing() {
    return new CborWriter().writeArrayHeader(0).toByteArray(); // SNothing
  }

  private static CborWriter poolRowPrefix(int fields) {
    return new CborWriter().writeArrayHeader(fields).writeBytes(new byte[32]); // 0 spsVrf
  }

  /** An 11-field row with the given post-VRF slots ([blsKey, pledge, cost, margin, ...]). */
  private static byte[] elevenFieldPoolState(byte[] blsKeySlot) {
    byte[] relays =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(3) // single_host_name [1, port, dns]
            .writeUInt(1)
            .writeUInt(3001)
            .writeText("relay.example")
            .toByteArray();
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0xAB);
    byte[] metadata =
        new CborWriter()
            .writeArrayHeader(2) // inline PoolMetadata [url, hash]
            .writeText("https://pool.example/meta.json")
            .writeBytes(hash)
            .toByteArray();
    return poolRowPrefix(11)
        .writeEncoded(blsKeySlot) // 1 spsBlsKey
        .writeUInt(POOL_PLEDGE) // 2
        .writeUInt(POOL_COST) // 3
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(50) // 4 spsMargin = 1/50
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(new byte[28]) // 5 spsRewardAccount = [0, hash]
        .writeArrayHeader(0) // 6 spsOwners
        .writeEncoded(relays) // 7
        .writeEncoded(metadata) // 8
        .writeUInt(POOL_DEPOSIT) // 9 spsDeposit
        .writeArrayHeader(0) // 10 future params set (placeholder)
        .toByteArray();
  }

  /** A 10-field Conway row (no spsBlsKey): the pre-SNAP38-1 shape. */
  private static byte[] tenFieldPoolState() {
    return poolRowPrefix(10)
        .writeUInt(POOL_PLEDGE) // 1
        .writeUInt(POOL_COST) // 2
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(50) // 3 spsMargin = 1/50
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(new byte[28]) // 4 spsRewardAccount = [0, hash]
        .writeArrayHeader(0) // 5 spsOwners
        .writeArrayHeader(0) // 6 spsRelays
        .writeNull() // 7 spsMetadata = SNothing
        .writeUInt(POOL_DEPOSIT) // 8 spsDeposit
        .writeArrayHeader(0) // 9 future params set (placeholder)
        .toByteArray();
  }

  @Test
  void elevenFieldRowMetadataReadsShiftedIndex() {
    Cert.PoolRegister.MetadataRef m =
        SnapshotLoader.stakePoolStateMetadata(
            new CborReader(MemorySegment.ofArray(elevenFieldPoolState(blsKeyNothing()))));
    assertEquals("https://pool.example/meta.json", m.url());
  }

  @Test
  void elevenFieldRowRelaysReadShiftedIndex() {
    List<Relay> relays =
        SnapshotLoader.stakePoolStateRelays(
            new CborReader(MemorySegment.ofArray(elevenFieldPoolState(blsKeyNothing()))));
    assertEquals(1, relays.size());
  }

  @Test
  void elevenFieldRowRawWireCapturesShiftedSlots() {
    byte[][] raw =
        SnapshotLoader.stakePoolStateRawWire(
            new CborReader(MemorySegment.ofArray(elevenFieldPoolState(blsKeyNothing()))));
    List<Relay> relays = Relay.decodeList(new CborReader(MemorySegment.ofArray(raw[0])));
    assertEquals(1, relays.size(), "relays captured verbatim from the shifted index");
    Cert.PoolRegister.MetadataRef m =
        SnapshotLoader.stakePoolStateMetadata(
            new CborReader(MemorySegment.ofArray(elevenFieldPoolState(blsKeyNothing()))));
    assertEquals("https://pool.example/meta.json", m.url());
  }

  @Test
  void elevenFieldRowParamsDecodeShiftedPledgeCostMarginAndDeposit() {
    PoolParameters params =
        SnapshotLoader.readStakePoolStateParams(
            new CborReader(MemorySegment.ofArray(elevenFieldPoolState(blsKeyNothing()))));
    assertEquals(POOL_PLEDGE, params.pledge());
    assertEquals(POOL_COST, params.cost());
    assertEquals(Ratio.of(1, 50), params.margin());
    Long deposit =
        SnapshotLoader.readStakePoolDeposit(
            new CborReader(MemorySegment.ofArray(elevenFieldPoolState(blsKeyNothing()))));
    assertEquals(POOL_DEPOSIT, deposit);
  }

  @Test
  void tenFieldRowStillDecodesUnshifted() {
    PoolParameters params =
        SnapshotLoader.readStakePoolStateParams(
            new CborReader(MemorySegment.ofArray(tenFieldPoolState())));
    assertEquals(POOL_PLEDGE, params.pledge());
    assertEquals(POOL_COST, params.cost());
    assertEquals(
        POOL_DEPOSIT,
        SnapshotLoader.readStakePoolDeposit(
            new CborReader(MemorySegment.ofArray(tenFieldPoolState()))));
    assertNull(
        SnapshotLoader.stakePoolStateMetadata(
            new CborReader(MemorySegment.ofArray(tenFieldPoolState()))));
    assertTrue(
        SnapshotLoader.stakePoolStateRelays(
                new CborReader(MemorySegment.ofArray(tenFieldPoolState())))
            .isEmpty());
  }
}
