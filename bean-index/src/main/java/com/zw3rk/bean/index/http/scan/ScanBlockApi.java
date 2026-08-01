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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.consensus.ConsensusHeaderProjection;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.SlotClock;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.math.BigInteger;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Reshapes a decoded block into cardanoscan.io's {@code /block} JSON. A <b>pure</b> function over
 * the already-decoded {@link BlockHeader} + the block's owner-neutral transaction projections — the
 * server owns the bytes→{@code BlockView}→header/body decode and hands the pieces here, so this
 * stays synthetic- testable (construct the records, assert the JSON) with no CBOR in the loop.
 *
 * <p>Real fields come from the network-protocols {@code BlockHeader} (hash, previous-block hash,
 * height, slot, body size, protocol version, the block producer's pool id from {@code
 * issuerVkeyHash}, the certified {@code vrfOutput}, the operational-cert counter) and from folding
 * the body ({@code txCount}, {@code assetTxCount}, {@code totalOutput}, {@code totalFees}, the
 * tx-id list).
 *
 * <p>The deep Praos header crypto — {@code vrfVKey}, the operational cert's {@code hotVKey}/{@code
 * kesPeriod}/{@code sigma}, and the {@code leaderVrf}/{@code nonceVrf} split — is decoded from the
 * raw Conway header CBOR via {@link ConsensusHeaderProjection} (available since bean-index gained
 * the downward
 * {@code consensus} edge — ADR-0033's revisit trigger). Praos carries a single certified VRF, so
 * {@code leaderVrf}/{@code nonceVrf} share that proof as their {@code cert} and differ only in the
 * {@code natural}: the {@code "L"}-domain leader value and the {@code "N"}-domain nonce
 * contribution. When the raw header is absent/undecodable (e.g. a synthetic header or a non-Praos
 * era) those fields fall back to {@code null}.
 *
 * <p>The wall-clock {@code timestamp} is the block slot's begin-of-slot instant via the era-aware
 * genesis clock ({@code SlotClock} — uniform on the testnets, Byron-prefix on mainnet,
 * task&nbsp;#64) when one is wired; it stays null-stubbed when no genesis wall-clock is available —
 * see {@link ScanStubs}.
 */
public final class ScanBlockApi {

  private static final HexFormat HEX = HexFormat.of();

  private ScanBlockApi() {}

  /**
   * The cardanoscan block object with no wall-clock wired — the {@code timestamp} stays
   * null-stubbed (see {@link ScanStubs}). Delegates to {@link #block(byte[], BlockHeader, List,
   * OptionalLong, SlotClock)}.
   */
  public static String block(
      byte[] blockHash,
      BlockHeader h,
      List<LedgerIndexingProjection.IndexingView> txs,
      OptionalLong epoch) {
    return block(blockHash, h, txs, epoch, null);
  }

  /**
   * The cardanoscan block object.
   *
   * @param blockHash the block hash (Blake2b-256 of the header CBOR)
   * @param h the decoded block header
   * @param txs the block's transactions, in body order
   * @param epoch the block's epoch, or empty when the epoch→slot map is not wired
   * @param slotClock the genesis-derived era-aware slot→time clock, or {@code null} when no genesis
   *     wall-clock is wired (then {@code timestamp} is null-stubbed — task&nbsp;#64)
   */
  public static String block(
      byte[] blockHash,
      BlockHeader h,
      List<LedgerIndexingProjection.IndexingView> txs,
      OptionalLong epoch,
      SlotClock slotClock) {
    long totalOutput = 0;
    long totalFees = 0;
    int assetTxCount = 0;
    Json.Arr txIds = Json.arr();
    for (LedgerIndexingProjection.IndexingView view : txs) {
      LedgerTransactionProjection.TransactionView tx = view.transaction();
      totalFees += tx.fee();
      // cardanoscan's assetTxCount counts every tx that MOVES a native asset — a mint/burn OR a
      // transfer (an output carrying a multi-asset bundle) — not only txs that mint. Fold the
      // outputs (for totalOutput) and, in the same pass, note whether any output holds native
      // tokens.
      boolean movesAsset = !view.declared().mint().isEmpty();
      for (LedgerIndexingProjection.Output out : view.declared().outputs()) {
        totalOutput += out.value().lovelace();
        if (!out.value().assets().isEmpty()) {
          movesAsset = true;
        }
      }
      if (movesAsset) {
        assetTxCount++;
      }
      txIds.str(HEX.formatHex(tx.txId()));
    }

    // Decode the deep Praos header crypto from the raw Conway header CBOR (empty ⇒ stubbed).
    Optional<ConsensusHeaderProjection> ph = decodePraos(h.eraIndex(), h.rawHeader());
    byte[] prev = h.prevHash();
    Json.Obj o =
        Json.obj()
            .str("hash", HEX.formatHex(blockHash))
            .str("previousBlockHash", ScanJson.hexOrNull(prev))
            .num("blockHeight", h.blockNo())
            .num("slot", h.slot())
            .num("absSlot", h.slot());
    o = (epoch.isPresent() ? o.num("epoch", epoch.getAsLong()) : o.nul("epoch"));
    // Wall-clock timestamp = the slot's begin-of-slot instant via the era-aware clock (task #64);
    // null-stubbed when no genesis wall-clock is wired.
    if (slotClock != null) {
      o.str("timestamp", Instant.ofEpochMilli(posixMillis(slotClock, h.slot())).toString());
    } else {
      ScanStubs.BLOCK.stub(o, "timestamp");
    }
    o.num("txCount", txs.size())
        .num("assetTxCount", assetTxCount)
        .num("totalOutput", totalOutput)
        .num("totalFees", totalFees)
        .num("bodySize", h.bodySize())
        .str("slotLeader", ScanJson.poolBech32(h.issuerVkeyHash()))
        .str("slotLeaderHash", HEX.formatHex(h.issuerVkeyHash()))
        .raw("protocolVersion", protocolVersion(h))
        .str("vrfOutput", ScanJson.hexOrNull(h.vrfOutput()))
        .raw("operationalCert", operationalCert(h, ph));
    // Deep Praos header crypto — decoded through the projection (or null when undecodable).
    emitHeaderCrypto(o, ph);
    return o.raw("transactions", txIds.build()).build();
  }

  /** Begin-of-slot POSIX milliseconds for the canonical two-segment Cardano clock. */
  private static long posixMillis(SlotClock clock, long slot) {
    long byronSlots = Math.min(slot, clock.shelleyFirstSlot());
    long shelleySlots = Math.max(0L, slot - clock.shelleyFirstSlot());
    return clock.systemStartMilliseconds()
        + byronSlots * clock.byronSlotMilliseconds()
        + shelleySlots * clock.shelleySlotMilliseconds();
  }

  /**
   * Decode the raw Conway header CBOR as a Praos header; empty for an absent/undecodable header.
   */
  private static Optional<ConsensusHeaderProjection> decodePraos(
      int telescopeIndex, byte[] rawHeader) {
    if (rawHeader == null || rawHeader.length == 0) {
      return Optional.empty();
    }
    try {
      ConsensusHeaderProjection facts =
          ConsensusHeaderProjection.decodeTelescopeIndex(telescopeIndex, rawHeader);
      return facts.praosCrypto().isPresent() ? Optional.of(facts) : Optional.empty();
    } catch (RuntimeException e) {
      return Optional.empty(); // a synthetic / non-Praos header ⇒ keep the crypto fields null
    }
  }

  /**
   * Emit the block-level Praos header crypto: the block-VRF verification key and the {@code
   * leaderVrf}/{@code nonceVrf} pair. Praos derives both from the <em>single</em> certified VRF
   * output, so each carries that same proof as {@code cert} and differs only in the {@code natural}
   * — the {@code "L"}-domain leader value and the {@code "N"}-domain nonce contribution. Null when
   * the header could not be decoded (see {@link #decodePraos}).
   */
  private static void emitHeaderCrypto(Json.Obj o, Optional<ConsensusHeaderProjection> ph) {
    if (ph.isEmpty()) {
      // Served-when-wired fallback (a synthetic / non-Praos header) — a plain null, not a
      // documented ScanStubs stub (the crypto is served whenever the raw header decodes).
      o.nul("vrfVKey").nul("leaderVrf").nul("nonceVrf");
      return;
    }
    ConsensusHeaderProjection.PraosCrypto crypto =
        ph.orElseThrow().praosCrypto().orElseThrow();
    String certHex = HEX.formatHex(crypto.vrfProof());
    o.str("vrfVKey", HEX.formatHex(crypto.vrfVkey()))
        .raw("leaderVrf", vrfNatCert(crypto.leaderNatural(), certHex))
        .raw("nonceVrf", vrfNatCert(crypto.nonceNatural(), certHex));
  }

  /** A cardanoscan VRF {@code {natural, cert}} object (natural value + the certified proof hex). */
  private static String vrfNatCert(BigInteger natural, String certHex) {
    return Json.obj().num("natural", natural).str("cert", certHex).build();
  }

  private static String protocolVersion(BlockHeader h) {
    return Json.obj().num("major", h.protocolMajor()).num("minor", h.protocolMinor()).build();
  }

  /**
   * The operational cert: the counter (= cardanoscan's {@code sequenceNumber}) always comes from
   * the network-protocols header; the hot vkey / kes period / sigma come from the decoded {@link
   * ConsensusHeaderProjection} when present, else a served-when-wired null fallback.
   */
  private static String operationalCert(
      BlockHeader h, Optional<ConsensusHeaderProjection> ph) {
    Json.Obj o = Json.obj().num("sequenceNumber", h.opcertCounter());
    if (ph.isPresent()) {
      ConsensusHeaderProjection.PraosCrypto crypto =
          ph.orElseThrow().praosCrypto().orElseThrow();
      o.str("hotVKey", HEX.formatHex(crypto.ocertHotVkey()))
          .num("kesPeriod", crypto.ocertKesPeriod())
          .str("sigma", HEX.formatHex(crypto.ocertSigma()));
    } else {
      // Served-when-wired fallback (an undecodable header) — a plain null, not a documented stub.
      o.nul("hotVKey").nul("kesPeriod").nul("sigma");
    }
    return o.build();
  }
}
