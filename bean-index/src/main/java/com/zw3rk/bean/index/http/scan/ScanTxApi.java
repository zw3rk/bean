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
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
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
 * Reshapes a decoded {@link Transaction} (plus its {@link WitnessSet}) into cardanoscan.io's {@code
 * /transaction} JSON. A <b>pure</b> function: the server decodes the tx from its block and supplies
 * an input resolver, so this stays synthetic-testable.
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
   * @param tx the decoded transaction body
   * @param projected the matching owner-neutral transaction and declared-body value projection
   * @param wits the transaction's witness set (for redeemers), or {@code null}
   * @param blockHashHex the containing block's hash, hex
   * @param blockHeight the containing block's height
   * @param slot the containing block's slot
   * @param index the transaction's index within the block
   * @param epoch the block's epoch, or empty when unknown
   * @param scriptDataHash the tx's script-integrity hash (tx_body key 11), or {@code null} when
   *     none
   * @param metadataJson the tx's rendered auxiliary-data (metadata) JSON, or {@code null} when none
   * @param resolveInput resolves a consumed input to its source UTxO (empty when not indexed)
   */
  public static String transaction(
      Transaction tx,
      LedgerIndexingProjection.IndexingView projected,
      WitnessSet wits,
      String blockHashHex,
      long blockHeight,
      long slot,
      int index,
      OptionalLong epoch,
      byte[] scriptDataHash,
      String metadataJson,
      Function<Transaction.Input, Optional<Match>> resolveInput) {
    return transaction(
        tx,
        projected,
        wits,
        blockHashHex,
        blockHeight,
        slot,
        index,
        epoch,
        scriptDataHash,
        metadataJson,
        resolveInput,
        null);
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
      Transaction tx,
      LedgerIndexingProjection.IndexingView projected,
      WitnessSet wits,
      String blockHashHex,
      long blockHeight,
      long slot,
      int index,
      OptionalLong epoch,
      byte[] scriptDataHash,
      String metadataJson,
      Function<Transaction.Input, Optional<Match>> resolveInput,
      SlotClock slotClock) {
    LedgerTransactionProjection.TransactionView transaction = projected.transaction();
    LedgerIndexingProjection.DeclaredBody declared = projected.declared();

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
    ttl(o, "ttl", tx.validityInterval().end());
    ttl(o, "invalidBefore", tx.validityInterval().start());
    o.num("totalCollateral", tx.collateral().total());
    // Script-integrity hash (tx_body key 11), re-parsed from the body CBOR
    // (ConwayTx.scriptDataHash)
    // — null when the tx runs no Plutus scripts, hex otherwise.
    o.str("scriptDataHash", scriptDataHash == null ? null : HEX.formatHex(scriptDataHash));
    signedOrNull(o, "treasuryAmount", tx.currentTreasuryValue());
    o.num("donation", tx.donation());
    signedOrNull(o, "networkId", tx.networkId());

    o.raw("inputs", inputs(tx.inputs(), resolveInput))
        .raw("referenceInputs", inputs(tx.referenceInputs(), resolveInput))
        .raw("collateral", inputs(tx.collateral().inputs(), resolveInput));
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
        .raw("withdrawals", withdrawals(tx.withdrawalEntries()))
        .raw("certificates", certificates(tx.certificates().certs()))
        .raw("redeemers", redeemers(wits))
        .raw("requiredSigners", hexArray(tx.requiredSigners()))
        .raw("governance", governance(tx));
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
      List<Transaction.Input> inputs, Function<Transaction.Input, Optional<Match>> resolveInput) {
    Json.Arr arr = Json.arr();
    for (Transaction.Input in : inputs) {
      arr.raw(resolvedInput(in, resolveInput.apply(in)));
    }
    return arr.build();
  }

  /**
   * A consumed input with its source address+value resolved from the UTxO index (null when absent).
   */
  private static String resolvedInput(Transaction.Input in, Optional<Match> source) {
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

  private static String withdrawals(List<Transaction.Withdrawal> withdrawals) {
    Json.Arr arr = Json.arr();
    for (Transaction.Withdrawal w : withdrawals) {
      arr.raw(
          Json.obj()
              .str("rewardAddress", ScanJson.addressBech32(w.rewardAccount()))
              .num("amount", w.coin())
              .build());
    }
    return arr.build();
  }

  /**
   * A minimal certificate summary — {@code {count, items:[{type}]}} using the sealed {@link Cert}
   * subtype name. The governance/pool reshapers expand each type to its full cardanoscan fields;
   * here we surface the presence + shape so the tx schema is stable.
   */
  private static String certificates(List<Cert> certs) {
    Json.Arr items = Json.arr();
    for (Cert c : certs) {
      items.raw(Json.obj().str("type", c.getClass().getSimpleName()).build());
    }
    return Json.obj().num("count", certs.size()).raw("items", items.build()).build();
  }

  /**
   * Redeemers from the witness set: {@code {purpose, index, mem, cpu}} per redeemer (empty when
   * none).
   */
  private static String redeemers(WitnessSet wits) {
    Json.Arr arr = Json.arr();
    if (wits != null) {
      for (WitnessSet.Redeemer r : wits.redeemers()) {
        arr.raw(
            Json.obj()
                .str("purpose", r.tag().name().toLowerCase())
                .num("index", r.index())
                .num("mem", r.exUnitsMem())
                .num("cpu", r.exUnitsSteps())
                .build());
      }
    }
    return arr.build();
  }

  /**
   * Governance summary — proposal + vote counts; the governance reshaper serves the full detail.
   */
  private static String governance(Transaction tx) {
    int proposals = tx.governance().proposals().size();
    int voters = tx.governance().votes().size();
    return Json.obj().num("proposalCount", proposals).num("voterCount", voters).build();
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
