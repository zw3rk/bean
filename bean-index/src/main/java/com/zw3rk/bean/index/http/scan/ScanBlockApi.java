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

import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;

/**
 * Reshapes a decoded block into cardanoscan.io's {@code /block} JSON. A <b>pure</b> function over
 * the already-decoded {@link BlockHeader} + the block's {@link Transaction} list — the server owns
 * the bytes→{@code BlockView}→header/body decode and hands the pieces here, so this stays
 * synthetic- testable (construct the records, assert the JSON) with no CBOR in the loop.
 *
 * <p>Real fields come from the network-protocols {@code BlockHeader} (hash, previous-block hash,
 * height, slot, body size, protocol version, the block producer's pool id from {@code
 * issuerVkeyHash}, the certified {@code vrfOutput}, the operational-cert counter) and from folding
 * the body ({@code txCount}, {@code assetTxCount}, {@code totalOutput}, {@code totalFees}, the
 * tx-id list). The deep Praos header crypto ({@code vrfVKey}, the leader/nonce VRF split, the
 * operational cert's hot-vkey/kes-period/sigma) and the wall-clock {@code timestamp} are
 * null-stubbed — see {@link ScanStubs}.
 */
public final class ScanBlockApi {

  private static final HexFormat HEX = HexFormat.of();

  private ScanBlockApi() {}

  /**
   * The cardanoscan block object.
   *
   * @param blockHash the block hash (Blake2b-256 of the header CBOR)
   * @param h the decoded block header
   * @param txs the block's transactions, in body order
   * @param epoch the block's epoch, or empty when the epoch→slot map is not wired
   */
  public static String block(
      byte[] blockHash, BlockHeader h, List<Transaction> txs, OptionalLong epoch) {
    long totalOutput = 0;
    long totalFees = 0;
    int assetTxCount = 0;
    Json.Arr txIds = Json.arr();
    for (Transaction tx : txs) {
      totalFees += tx.fee();
      // cardanoscan's assetTxCount counts every tx that MOVES a native asset — a mint/burn OR a
      // transfer (an output carrying a multi-asset bundle) — not only txs that mint. Fold the
      // outputs (for totalOutput) and, in the same pass, note whether any output holds native
      // tokens.
      boolean movesAsset = !tx.mint().isEmpty();
      for (Transaction.Output out : tx.outputs()) {
        totalOutput += out.value().coin();
        if (out.value().hasMultiAsset()) {
          movesAsset = true;
        }
      }
      if (movesAsset) {
        assetTxCount++;
      }
      txIds.str(HEX.formatHex(tx.txId()));
    }

    byte[] prev = h.prevHash();
    Json.Obj o =
        Json.obj()
            .str("hash", HEX.formatHex(blockHash))
            .str("previousBlockHash", ScanJson.hexOrNull(prev))
            .num("blockHeight", h.blockNo())
            .num("slot", h.slot())
            .num("absSlot", h.slot());
    o = (epoch.isPresent() ? o.num("epoch", epoch.getAsLong()) : o.nul("epoch"));
    ScanStubs.nul(o, "timestamp");
    o.num("txCount", txs.size())
        .num("assetTxCount", assetTxCount)
        .num("totalOutput", totalOutput)
        .num("totalFees", totalFees)
        .num("bodySize", h.bodySize())
        .str("slotLeader", ScanJson.poolBech32(h.issuerVkeyHash()))
        .str("slotLeaderHash", HEX.formatHex(h.issuerVkeyHash()))
        .raw("protocolVersion", protocolVersion(h))
        .str("vrfOutput", ScanJson.hexOrNull(h.vrfOutput()))
        .raw("operationalCert", operationalCert(h));
    // Deep Praos header crypto — needs consensus.PraosHeader; stubbed (ScanStubs).
    ScanStubs.nul(o, "vrfVKey");
    ScanStubs.nul(o, "leaderVrf");
    ScanStubs.nul(o, "nonceVrf");
    return o.raw("transactions", txIds.build()).build();
  }

  private static String protocolVersion(BlockHeader h) {
    return Json.obj().num("major", h.protocolMajor()).num("minor", h.protocolMinor()).build();
  }

  /**
   * The operational cert, with the one real field the network-protocols header carries (the counter
   * = cardanoscan's {@code sequenceNumber}); the hot vkey / kes period / sigma need the full Praos
   * header and are stubbed.
   */
  private static String operationalCert(BlockHeader h) {
    Json.Obj o = Json.obj().num("sequenceNumber", h.opcertCounter());
    ScanStubs.nul(o, "hotVKey");
    ScanStubs.nul(o, "kesPeriod");
    ScanStubs.nul(o, "sigma");
    return o.build();
  }
}
