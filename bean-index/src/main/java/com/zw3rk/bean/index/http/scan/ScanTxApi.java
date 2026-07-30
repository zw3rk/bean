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

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.kalxas.adapter.LedgerValueAdapter;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.SlotClock;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * Reshapes an owner-neutral transaction projection into cardanoscan.io's {@code /transaction} JSON.
 * A <b>pure</b> function: the server projects the transaction from its block and supplies an input
 * resolver, so this stays synthetic-testable.
 *
 * <p>The bean-index edge over a stateless decoder: transaction <b>inputs are resolved</b> to their
 * source address + value via the UTxO index (the {@code resolveInput} function), which a block-only
 * decoder cannot do (the amounts live in the spent outputs, not the block). Fee, outputs, mint,
 * withdrawals, validity interval, collateral, reference inputs, required signers,
 * treasury/donation, and the redeemers (from the witness set) are all real. The {@code
 * scriptDataHash} (the script-integrity hash — tx_body key 11, re-parsed from the body CBOR by
 * {@code ConwayTx.scriptDataHash} since the decoded {@code Transaction} does not model it) and the
 * per-tx {@code metadata} (the tx's auxiliary-data label map, from the {@code
 * TxMetadataProjection}) are now served; both are {@code null} when the transaction declares none.
 * The wall-clock {@code timestamp} is the containing block slot's begin-of-slot instant via the
 * era-aware genesis clock ({@code SlotClock}, task&nbsp;#64) when one is wired, else null-stubbed
 * (see {@link ScanStubs}); certificates and governance procedures are summarised here (type +
 * count) and fully typed by the governance reshaper.
 */
public final class ScanTxApi {

  private static final HexFormat HEX = HexFormat.of();

  private ScanTxApi() {}

  /**
   * The cardanoscan transaction object.
   *
   * @param projected the owner-neutral transaction, body-fact, and indexing projection
   * @param blockHashHex the containing block's hash, hex
   * @param blockHeight the containing block's height
   * @param slot the containing block's slot
   * @param index the transaction's index within the block
   * @param epoch the block's epoch, or empty when unknown
   * @param metadataJson the tx's rendered auxiliary-data (metadata) JSON, or {@code null} when none
   * @param resolveInput resolves a consumed input to its source UTxO (empty when not indexed)
   */
  public static String transaction(
      LedgerIndexingProjection.IndexingView projected,
      String blockHashHex,
      long blockHeight,
      long slot,
      int index,
      OptionalLong epoch,
      String metadataJson,
      Function<LedgerTransactionProjection.Input, Optional<Match>> resolveInput) {
    return transaction(
        projected, blockHashHex, blockHeight, slot, index, epoch, metadataJson, resolveInput, null);
  }

  /**
   * The cardanoscan transaction object with the genesis wall-clock ({@code slotClock}) — the {@code
   * timestamp} is the containing block slot's begin-of-slot instant (task&nbsp;#64), or
   * null-stubbed when {@code slotClock} is {@code null}.
   *
   * @param slotClock the genesis-derived era-aware slot→time clock, or {@code null} when no genesis
   *     wall-clock is wired
   */
  public static String transaction(
      LedgerIndexingProjection.IndexingView projected,
      String blockHashHex,
      long blockHeight,
      long slot,
      int index,
      OptionalLong epoch,
      String metadataJson,
      Function<LedgerTransactionProjection.Input, Optional<Match>> resolveInput,
      SlotClock slotClock) {
    LedgerTransactionProjection.TransactionView transaction = projected.transaction();
    LedgerIndexingProjection.DeclaredBody declared = projected.declared();
    LedgerIndexingProjection.BodyFacts facts = projected.bodyFacts();

    Json.Obj block =
        Json.obj()
            .str("hash", blockHashHex)
            .num("height", blockHeight)
            .num("slot", slot)
            .num("absSlot", slot)
            .num("index", index);
    block = (epoch.isPresent() ? block.num("epoch", epoch.getAsLong()) : block.nul("epoch"));

    Json.Obj o =
        Json.obj()
            .str("hash", HEX.formatHex(transaction.txId()))
            .raw("block", block.build())
            .bool("status", transaction.phase2Valid())
            .num("fees", transaction.fee());
    // Wall-clock timestamp = the containing block slot's begin-of-slot instant via the era-aware
    // clock (task #64); null-stubbed when no genesis wall-clock is wired.
    if (slotClock != null) {
      o.str("timestamp", Instant.ofEpochMilli(posixMillis(slotClock, slot)).toString());
    } else {
      ScanStubs.TRANSACTION.stub(o, "timestamp");
    }
    ttl(o, "ttl", facts.validityEnd());
    ttl(o, "invalidBefore", facts.validityStart());
    o.num("totalCollateral", facts.totalCollateral());
    // Script-integrity hash (tx_body key 11), re-parsed from the body CBOR
    // (ConwayTx.scriptDataHash)
    // — null when the tx runs no Plutus scripts, hex otherwise.
    o.str(
        "scriptDataHash",
        facts.scriptDataHash() == null ? null : HEX.formatHex(facts.scriptDataHash()));
    signedOrNull(o, "treasuryAmount", facts.currentTreasuryValue());
    o.num("donation", facts.donation());
    signedOrNull(o, "networkId", facts.networkId());

    o.raw("inputs", inputs(transaction.inputs(), resolveInput))
        .raw("referenceInputs", inputs(transaction.referenceInputs(), resolveInput))
        .raw("collateral", inputs(facts.collateralInputs(), resolveInput));
    o =
        (declared.collateralReturn().isEmpty()
            ? o.nul("collateralOutput")
            : o.raw("collateralOutput", output(declared.collateralReturn().orElseThrow())));

    o.raw("outputs", outputs(declared.outputs()))
        .raw(
            "mint",
            ScanJson.tokens(
                LedgerValueAdapter.multiAsset(
                    new LedgerTransactionProjection.Value(0, declared.mint()))))
        .raw("withdrawals", withdrawals(facts.withdrawals()))
        .raw("certificates", certificates(facts.certificateTypes()))
        .raw("redeemers", redeemers(projected.artifacts().redeemers()))
        .raw("requiredSigners", hexArray(facts.requiredSigners()))
        .raw("governance", governance(facts));
    // Per-tx auxiliary-data (metadata) from the TxMetadataProjection — null when the tx carries no
    // (integer-labelled) metadata, or the projection is not wired on this index.
    if (metadataJson == null) {
      ScanStubs.TRANSACTION.stub(o, "metadata");
    } else {
      o.raw("metadata", metadataJson);
    }
    return o.build();
  }

  /** Begin-of-slot POSIX milliseconds for the canonical two-segment Cardano clock. */
  private static long posixMillis(SlotClock clock, long slot) {
    long byronSlots = Math.min(slot, clock.shelleyFirstSlot());
    long shelleySlots = Math.max(0L, slot - clock.shelleyFirstSlot());
    return clock.systemStartMilliseconds()
        + byronSlots * clock.byronSlotMilliseconds()
        + shelleySlots * clock.shelleySlotMilliseconds();
  }

  private static String inputs(
      List<LedgerTransactionProjection.Input> inputs,
      Function<LedgerTransactionProjection.Input, Optional<Match>> resolveInput) {
    Json.Arr arr = Json.arr();
    for (LedgerTransactionProjection.Input in : inputs) {
      arr.raw(resolvedInput(in, resolveInput.apply(in)));
    }
    return arr.build();
  }

  /**
   * A consumed input with its source address+value resolved from the UTxO index (null when absent).
   */
  private static String resolvedInput(
      LedgerTransactionProjection.Input in, Optional<Match> source) {
    Json.Obj o = Json.obj().str("txId", HEX.formatHex(in.txId())).num("index", in.index());
    if (source.isPresent()) {
      Match m = source.get();
      o.str("address", ScanJson.addressBech32(m.address()))
          .raw("value", ScanJson.value(m.coin(), m.assets()));
    } else {
      o.nul("address").nul("value");
    }
    return o.build();
  }

  private static String outputs(List<LedgerIndexingProjection.Output> outputs) {
    Json.Arr arr = Json.arr();
    outputs.forEach(out -> arr.raw(output(out)));
    return arr.build();
  }

  private static String output(LedgerIndexingProjection.Output out) {
    Json.Obj o =
        Json.obj()
            .str("address", ScanJson.addressBech32(out.address()))
            .raw(
                "value",
                ScanJson.value(out.value().lovelace(), LedgerValueAdapter.multiAsset(out.value())));
    if (out.datum().isEmpty()) {
      o.nul("datumHash").nul("inlineDatum");
    } else {
      LedgerIndexingProjection.OutputDatum datum = out.datum().orElseThrow();
      switch (datum) {
        case LedgerIndexingProjection.InlineDatum inline ->
            o.nul("datumHash").str("inlineDatum", ScanJson.hexOrNull(inline.cbor()));
        case LedgerIndexingProjection.DatumHash hash ->
            o.str("datumHash", ScanJson.hexOrNull(hash.hash())).nul("inlineDatum");
      }
    }
    return o.str("referenceScriptHash", ScanJson.hexOrNull(out.referenceScriptHash())).build();
  }

  private static String withdrawals(List<LedgerIndexingProjection.Withdrawal> withdrawals) {
    Json.Arr arr = Json.arr();
    for (LedgerIndexingProjection.Withdrawal w : withdrawals) {
      arr.raw(
          Json.obj()
              .str("rewardAddress", ScanJson.addressBech32(w.rewardAccount()))
              .num("amount", w.coin())
              .build());
    }
    return arr.build();
  }

  /**
   * A minimal certificate summary — {@code {count, items:[{type}]}} using provider-supplied stable
   * type names. The governance/pool reshapers expand each type to its full cardanoscan fields.
   */
  private static String certificates(List<String> certificateTypes) {
    Json.Arr items = Json.arr();
    for (String type : certificateTypes) {
      items.raw(Json.obj().str("type", type).build());
    }
    return Json.obj().num("count", certificateTypes.size()).raw("items", items.build()).build();
  }

  /**
   * Redeemers from the witness set: {@code {purpose, index, mem, cpu}} per redeemer (empty when
   * none).
   */
  private static String redeemers(List<LedgerIndexingProjection.Redeemer> redeemers) {
    Json.Arr arr = Json.arr();
    for (LedgerIndexingProjection.Redeemer redeemer : redeemers) {
      arr.raw(
          Json.obj()
              .str("purpose", redeemer.purpose().name().toLowerCase())
              .num("index", redeemer.index())
              .num("mem", redeemer.memory())
              .num("cpu", redeemer.steps())
              .build());
    }
    return arr.build();
  }

  /**
   * Governance summary — proposal + vote counts; the governance reshaper serves the full detail.
   */
  private static String governance(LedgerIndexingProjection.BodyFacts facts) {
    return Json.obj()
        .num("proposalCount", facts.governanceProposalCount())
        .num("voterCount", facts.governanceVoterCount())
        .build();
  }

  private static String hexArray(List<byte[]> items) {
    Json.Arr arr = Json.arr();
    items.forEach(b -> arr.str(HEX.formatHex(b)));
    return arr.build();
  }

  private static void ttl(Json.Obj o, String field, OptionalLong v) {
    if (v.isPresent()) {
      o.num(field, v.getAsLong());
    } else {
      o.nul(field);
    }
  }

  /**
   * Emit a declared-optional field that uses {@code -1} as its absent sentinel as a number or null.
   */
  private static void signedOrNull(Json.Obj o, String field, long v) {
    if (v < 0) {
      o.nul(field);
    } else {
      o.num(field, v);
    }
  }
}
