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
package com.zw3rk.bean.observability.trace;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Factories for the locli core-subset {@link TraceEvent} payloads (trace-parity report §3.13 and
 * the field tables of §§3.5–3.10).
 *
 * <p>Every payload carries {@code kind}. Where the parity report states the upstream {@code kind}
 * string explicitly, it is used verbatim ({@code AddedToCurrentChain}, {@code TraceForgedBlock}
 * and the other {@code Trace}-prefixed {@code Forge.Loop} kinds, {@code TraceMempoolAddedTx},
 * {@code BlockFetchServer}, {@code ResourceStats}). Where the report lists fields but no kind
 * (ChainSync client, BlockFetch client, TxSubmission inbound, LedgerMetrics, the remaining
 * mempool messages), the kind is the bare constructor/leaf name by upstream convention
 * ({@code DownloadedHeader}, {@code CompletedBlockFetch}, {@code Processed}, …); those strings
 * are convention-derived, not report-read, and are marked ASSUMED below.
 *
 * <p>Only DNormal fields are rendered: DDetailed-only extras ({@code txIds}, {@code deltaq},
 * the condensed {@code tx} object, the {@code headers} list and tip-block hashes on {@code
 * AddedToCurrentChain}) are omitted, exactly as a DNormal upstream node would omit them. The
 * one extra is {@code Mempool.RejectedTx.errdetails}: the mempool's rejection reason rides
 * along because the Phase A reject diagnosis tallies it (the reference stdout renders the key
 * as {@code errdetails}).
 */
public final class TraceEvents {

  private TraceEvents() {}

  private static TraceEvent event(String namespace, Map<String, Object> data) {
    return new TraceEvent(namespace, data);
  }

  /**
   * Severity-explicit shape. Severities are read off the reference node stdout: {@code Debug}
   * for the per-slot forge context ({@code BlockContext}, {@code LedgerState}, {@code
   * LedgerView}, {@code ForgeTickedLedgerState}, {@code ForgingMempoolSnapshot}) and every
   * {@code TxSubmission.TxInbound} line; {@code Notice} for {@code AddedToCurrentChain}; {@code
   * Warning} for {@code Shutdown.Requesting}; {@code Info} everywhere else.
   */
  private static TraceEvent event(String namespace, Map<String, Object> data, String sev) {
    return new TraceEvent(namespace, data, sev);
  }

  private static Map<String, Object> data(Object... keysAndValues) {
    Map<String, Object> data = new TreeMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      data.put((String) keysAndValues[i], keysAndValues[i + 1]);
    }
    return data;
  }

  /**
   * Peer label for ChainSync/BlockFetch client events: {@code {"connectionId": "<local> <remote>"}}.
   */
  public static Map<String, Object> peer(String connectionId) {
    return Map.of("connectionId", connectionId);
  }

  /** Chain tip as slot/block/blockNo keys ({@code block} is {@code "genesis"}, -1 at genesis). */
  public static Map<String, Object> tipKeys(long slot, String block, long blockNo) {
    return data("block", block, "blockNo", blockNo, "slot", slot);
  }

  /** RealPoint shape {@code {"kind":"Point","slot":n,"hash":hex}}. */
  public static Map<String, Object> realPoint(long slot, String hash) {
    return data("hash", hash, "kind", "Point", "slot", slot);
  }

  /** BlockPoint shape {@code {"kind":"BlockPoint","slot":n,"headerHash":hex}}. */
  public static Map<String, Object> blockPoint(long slot, String headerHash) {
    return data("headerHash", headerHash, "kind", "BlockPoint", "slot", slot);
  }

  /** Genesis point shape {@code {"kind":"GenesisPoint"}}. */
  public static Map<String, Object> genesisPoint() {
    return Map.of("kind", "GenesisPoint");
  }

  /** Mempool size {@code {"numTxs","bytes"}}. */
  public static Map<String, Object> mempoolSize(long numTxs, long bytes) {
    return data("bytes", bytes, "numTxs", numTxs);
  }

  // --- Resources / LedgerMetrics (§§3.10, 3.13) ---

  /** Upstream {@code Resources} namespace; bean fields come from {@link TraceResources}. */
  public static TraceEvent resources(Map<String, Object> snapshot) {
    return event("Resources", snapshot);
  }

  /**
   * Separate {@code LedgerMetrics} event: {@code {kind, slot, utxoSize, chainDensity,
   * delegMapSize}} — the reference stdout carries all five keys (locli's interpreter reads
   * {@code slot}, {@code utxoSize} and {@code chainDensity}; namespace and kind are both {@code
   * "LedgerMetrics"}). Production does not wire this factory: the live ledger reports a UTxO
   * count but the fragment has no chain-density definition, and a guessed density would
   * overwrite the MachPerf head.
   */
  public static TraceEvent ledgerMetrics(
      long slot, long utxoSize, double chainDensity, long delegMapSize) {
    return event(
        "LedgerMetrics",
        data(
            "chainDensity", chainDensity,
            "delegMapSize", delegMapSize,
            "kind", "LedgerMetrics",
            "slot", slot,
            "utxoSize", utxoSize));
  }

  // --- Forge.Loop (§3.8; kinds carry the Trace prefix per the report) ---

  /**
   * {@code Forge.Loop.StartLeadershipCheck} leadership-check event ({@code kind
   * TraceStartLeadershipCheck}): {@code slot} is required; {@code utxoSize} and {@code
   * chainDensity} ride along because locli still honours them when positive — they are the
   * residue of the former {@code Forge.Loop.StartLeadershipCheckPlus} namespace (locli's
   * current-namespace key is {@code Forge.Loop.StartLeadershipCheck}; the {@code ...Plus}
   * spelling still parses as legacy). MachPerf overwrites the slot's utxo and density when those
   * values are positive. Production checks use {@link #forgeStartLeadershipCheck(long)}. This
   * overload stays for tests that pin the Plus shape. The per-slot ledger metrics live in {@link
   * #ledgerMetrics}.
   */
  public static TraceEvent forgeStartLeadershipCheck(
      long slot, long utxoSize, double chainDensity) {
    return event(
        "Forge.Loop.StartLeadershipCheck",
        data(
            "chainDensity", chainDensity,
            "kind", "TraceStartLeadershipCheck",
            "slot", slot,
            "utxoSize", utxoSize));
  }

  /**
   * Production {@code Forge.Loop.StartLeadershipCheck}. Haskell writes {@code kind} and {@code
   * slot} only. A missing utxo or density parses as 0 and does not overwrite MachPerf.
   */
  public static TraceEvent forgeStartLeadershipCheck(long slot) {
    return event(
        "Forge.Loop.StartLeadershipCheck",
        data("kind", "TraceStartLeadershipCheck", "slot", slot));
  }

  public static TraceEvent forgeLedgerState(long slot) {
    return event(
        "Forge.Loop.LedgerState", data("kind", "TraceLedgerState", "slot", slot), "Debug");
  }

  public static TraceEvent forgeLedgerView(long slot) {
    return event(
        "Forge.Loop.LedgerView", data("kind", "TraceLedgerView", "slot", slot), "Debug");
  }

  /**
   * {@code BlockContext}: note the key with a space ({@code "current slot"}), present verbatim
   * upstream. Kind ASSUMED by the Trace-prefix rule.
   */
  public static TraceEvent forgeBlockContext(long currentSlot, String tipHashAtSlot, long tipBlockNo) {
    return event(
        "Forge.Loop.BlockContext",
        data(
            "current slot", currentSlot,
            "kind", "TraceBlockContext",
            "tip", tipHashAtSlot,
            "tipBlockNo", tipBlockNo),
        "Debug");
  }

  public static TraceEvent forgeNodeIsLeader(long slot) {
    return event("Forge.Loop.NodeIsLeader", data("kind", "TraceNodeIsLeader", "slot", slot));
  }

  public static TraceEvent forgeNodeNotLeader(long slot) {
    return event("Forge.Loop.NodeNotLeader", data("kind", "TraceNodeNotLeader", "slot", slot));
  }

  /**
   * {@code ForgeTickedLedgerState {slot, prev}}; {@code prev} is the ticked-ledger predecessor
   * reference (ASSUMED {@code "hash@slot"} text like {@code tip}).
   */
  public static TraceEvent forgeTickedLedgerState(long slot, String prev) {
    return event(
        "Forge.Loop.ForgeTickedLedgerState",
        data("kind", "TraceForgeTickedLedgerState", "prev", prev, "slot", slot),
        "Debug");
  }

  /** {@code ForgingMempoolSnapshot {slot, prev, mempoolHash, mempoolSlot}}. */
  public static TraceEvent forgingMempoolSnapshot(
      long slot, String prev, String mempoolHash, long mempoolSlot) {
    return event(
        "Forge.Loop.ForgingMempoolSnapshot",
        data(
            "kind", "TraceForgingMempoolSnapshot",
            "mempoolHash", mempoolHash,
            "mempoolSlot", mempoolSlot,
            "prev", prev,
            "slot", slot),
        "Debug");
  }

  public static TraceEvent forgedBlock(long slot, String block, long blockNo, String blockPrev) {
    return event(
        "Forge.Loop.ForgedBlock",
        data(
            "block", block,
            "blockNo", blockNo,
            "blockPrev", blockPrev,
            "kind", "TraceForgedBlock",
            "slot", slot));
  }

  /**
   * {@code AdoptedBlock {slot, blockHash, blockSize}}; {@code blockSize} is the header-derived
   * estimate, not the wire size. {@code txIds} (DDetailed only) is omitted.
   */
  public static TraceEvent adoptedBlock(long slot, String blockHash, long blockSize) {
    return event(
        "Forge.Loop.AdoptedBlock",
        data(
            "blockHash", blockHash, "blockSize", blockSize, "kind", "TraceAdoptedBlock", "slot", slot));
  }

  public static TraceEvent didntAdoptBlock(long slot) {
    return event("Forge.Loop.DidntAdoptBlock", data("kind", "TraceDidntAdoptBlock", "slot", slot));
  }

  public static TraceEvent forgeNoLedgerState(long slot) {
    return event("Forge.Loop.NoLedgerState", data("kind", "TraceNoLedgerState", "slot", slot));
  }

  public static TraceEvent forgeNoLedgerView(long slot) {
    return event("Forge.Loop.NoLedgerView", data("kind", "TraceNoLedgerView", "slot", slot));
  }

  /** {@code BlockFromFuture {current slot, tip}} with both values as slot numbers. */
  public static TraceEvent blockFromFuture(long currentSlot, long tipSlot) {
    return event(
        "Forge.Loop.BlockFromFuture",
        data("current slot", currentSlot, "kind", "TraceBlockFromFuture", "tip", tipSlot));
  }

  /** {@code SlotIsImmutable {slot, tip, tipBlockNo}}. */
  public static TraceEvent slotIsImmutable(long slot, long tip, long tipBlockNo) {
    return event(
        "Forge.Loop.SlotIsImmutable",
        data("kind", "TraceSlotIsImmutable", "slot", slot, "tip", tip, "tipBlockNo", tipBlockNo));
  }

  public static TraceEvent nodeCannotForge(long slot, String reason) {
    return event(
        "Forge.Loop.NodeCannotForge",
        data("kind", "TraceNodeCannotForge", "reason", reason, "slot", slot));
  }

  public static TraceEvent forgedInvalidBlock(long slot, String reason) {
    return event(
        "Forge.Loop.ForgedInvalidBlock",
        data("kind", "TraceForgedInvalidBlock", "reason", reason, "slot", slot));
  }

  public static TraceEvent forgeStateUpdateError(long slot, String reason) {
    return event(
        "Forge.Loop.ForgeStateUpdateError",
        data("kind", "TraceForgeStateUpdateError", "reason", reason, "slot", slot));
  }

  /** {@code AdoptionThreadDied {slot, blockHash, blockSize}}. */
  public static TraceEvent adoptionThreadDied(long slot, String blockHash, long blockSize) {
    return event(
        "Forge.Loop.AdoptionThreadDied",
        data(
            "blockHash", blockHash,
            "blockSize", blockSize,
            "kind", "TraceAdoptionThreadDied",
            "slot", slot));
  }

  // --- ChainSync (§3.6) ---

  /**
   * {@code ChainSync.Client.DownloadedHeader {peer, slot, block, blockNo}}.
   * Kind ASSUMED bare ({@code "DownloadedHeader"}) by upstream consensus-tracer convention.
   */
  public static TraceEvent downloadedHeader(
      Map<String, Object> peer, long slot, String blockHash, long blockNo) {
    return event(
        "ChainSync.Client.DownloadedHeader",
        data(
            "block", blockHash,
            "blockNo", blockNo,
            "kind", "DownloadedHeader",
            "peer", peer,
            "slot", slot));
  }

  // --- BlockFetch (§3.7) ---

  /**
   * {@code BlockFetch.Client.SendFetchRequest {peer, head, length}} ({@code length} is last
   * minus first header block number plus 1; {@code deltaq} is DDetailed-only and omitted).
   * Kind ASSUMED bare by convention.
   */
  public static TraceEvent sendFetchRequest(Map<String, Object> peer, String head, long length) {
    return event(
        "BlockFetch.Client.SendFetchRequest",
        data("head", head, "kind", "SendFetchRequest", "length", length, "peer", peer));
  }

  /**
   * {@code BlockFetch.Client.CompletedBlockFetch {peer, kind, block, size, delay}}: the listed
   * {@code kind} field IS {@code data.kind} here ({@code "CompletedBlockFetch"}); {@code delay}
   * is seconds as a double, {@code block} may be {@code "Genesis"}.
   */
  public static TraceEvent completedBlockFetch(
      Map<String, Object> peer, String block, long sizeBytes, double delaySeconds) {
    return event(
        "BlockFetch.Client.CompletedBlockFetch",
        data(
            "block", block,
            "delay", delaySeconds,
            "kind", "CompletedBlockFetch",
            "peer", peer,
            "size", sizeBytes));
  }

  /** {@code {peer, kind}}-only client batch messages. Kind ASSUMED bare by convention. */
  public static TraceEvent blockFetchBatchEvent(String leaf, Map<String, Object> peer) {
    return switch (leaf) {
      case "AddedFetchRequest",
          "AcknowledgedFetchRequest",
          "StartedFetchBatch",
          "CompletedFetchBatch",
          "RejectedFetchBatch" ->
          event("BlockFetch.Client." + leaf, data("kind", leaf, "peer", peer));
      default -> throw new IllegalArgumentException("unknown BlockFetch batch event: " + leaf);
    };
  }

  /** {@code BlockFetch.Client.ClientTerminating {peer, outstanding}}. */
  public static TraceEvent blockFetchClientTerminating(Map<String, Object> peer, long outstanding) {
    return event(
        "BlockFetch.Client.ClientTerminating",
        data("kind", "ClientTerminating", "outstanding", outstanding, "peer", peer));
  }

  /**
   * {@code BlockFetch.Decision.PeersFetch}: kind is spelled {@code PeerFetch} upstream;
   * each {@code decisions} element is an opaque decision object (element shape unverified).
   */
  public static TraceEvent peersFetch(List<Map<String, Object>> decisions) {
    return event("BlockFetch.Decision.PeersFetch", data("decisions", decisions, "kind", "PeerFetch"));
  }

  /**
   * {@code BlockFetch.Decision.PeerStarvedUs {peer}}: upstream renders {@code peer} through
   * {@code ToJSON}, whose shape was not read — the {@code connectionId} object is reused here.
   */
  public static TraceEvent peerStarvedUs(Map<String, Object> peer) {
    return event("BlockFetch.Decision.PeerStarvedUs", data("kind", "PeerStarvedUs", "peer", peer));
  }

  /**
   * {@code BlockFetch.Server.SendBlock}: kind is {@code BlockFetchServer} upstream;
   * {@code block} is the header hash hex or {@code "GenesisHash"}.
   */
  public static TraceEvent blockFetchServerSendBlock(Map<String, Object> peer, String block) {
    return event(
        "BlockFetch.Server.SendBlock",
        data("block", block, "kind", "BlockFetchServer", "peer", peer));
  }

  // --- ChainDB (§3.5) ---

  /**
   * Praos tiebreaker select view for {@code AddedToCurrentChain}
   * ({@code blockNo, weightBoost, kind=PraosTiebreakerView, slotNo, issuerHash, issueNo,
   * tieBreakVRF}).
   */
  public static Map<String, Object> praosTiebreakerView(
      long blockNo,
      long weightBoost,
      long slotNo,
      String issuerHash,
      long issueNo,
      String tieBreakVRF) {
    return data(
        "blockNo", blockNo,
        "issueNo", issueNo,
        "issuerHash", issuerHash,
        "kind", "PraosTiebreakerView",
        "slotNo", slotNo,
        "tieBreakVRF", tieBreakVRF,
        "weightBoost", weightBoost);
  }

  /**
   * {@code ChainDB.AddBlockEvent.AddedToCurrentChain}: {@code newtip} is
   * {@code "<hash>@<slot>"} — locli takes its first 64 characters as the tip hash.
   * {@code oldSuffixSelectView} is present only on a real switch; {@code events} only when
   * non-empty. DDetailed-only keys are omitted.
   */
  public static TraceEvent addedToCurrentChain(
      String newTipHashAtSlot,
      Map<String, Object> newSuffixSelectView,
      Map<String, Object> oldSuffixSelectView,
      List<Object> ledgerEvents) {
    Map<String, Object> payload =
        data(
            "kind", "AddedToCurrentChain",
            "newSuffixSelectView", newSuffixSelectView,
            "newtip", newTipHashAtSlot);
    if (oldSuffixSelectView != null) {
      payload.put("oldSuffixSelectView", oldSuffixSelectView);
    }
    if (ledgerEvents != null && !ledgerEvents.isEmpty()) {
      payload.put("events", ledgerEvents);
    }
    return event("ChainDB.AddBlockEvent.AddedToCurrentChain", payload, "Notice");
  }

  /** {@link #addedToCurrentChain(String, Map, Map, List)} without optional keys. */
  public static TraceEvent addedToCurrentChain(
      String newTipHashAtSlot, Map<String, Object> newSuffixSelectView) {
    return addedToCurrentChain(newTipHashAtSlot, newSuffixSelectView, null, null);
  }

  /**
   * Production {@code AddedToCurrentChain}: {@code kind} and {@code newtip} only. {@code newtip}
   * is {@code <64 lowercase hex>@<slot>}. No {@code chainLengthDelta} and no select view. The
   * select-view overloads stay for tests; production adoption does not call them.
   */
  public static TraceEvent addedToCurrentChain(String newTipHashAtSlot) {
    return event(
        "ChainDB.AddBlockEvent.AddedToCurrentChain",
        data("kind", "AddedToCurrentChain", "newtip", newTipHashAtSlot),
        "Notice");
  }

  /**
   * Fork switch. Upstream {@code namespaceFor} is {@code SwitchedToAFork}; the DNormal kind is
   * {@code TraceAddBlockEvent.SwitchedToAFork}. Locli does not map this namespace to adoption.
   * {@code newtip} is the same {@code <64 lowercase hex>@<slot>} string.
   */
  public static TraceEvent switchedToAFork(String newTipHashAtSlot) {
    return event(
        "ChainDB.AddBlockEvent.SwitchedToAFork",
        data("kind", "TraceAddBlockEvent.SwitchedToAFork", "newtip", newTipHashAtSlot));
  }

  /**
   * N2N {@code ChainSync.ServerHeader.Update}, rising edge. {@code addBlock} is {@code <64
   * hex>@<slot>}. {@code blockingRead} is true only for a header taken from {@code
   * awaitNextHeader} after {@code AwaitReply}. {@code tip} is the slot/block/blockNo object.
   * {@code risingEdge: true} is what locli's interpreter requires for the announce ({@code
   * bench/locli/src/Cardano/Unlog/LogObject.hs}: anything else is {@code LAFallingEdge}); the
   * falling-edge twin omits the key (see {@link #serverHeaderFallingEdge}). {@code peer} is
   * {@code {"connectionId": ...}} like every other N2N event (locli ignores it here, but the
   * upstream node always carries it).
   */
  public static TraceEvent serverHeaderUpdate(
      String addBlock,
      boolean blockingRead,
      long tipSlot,
      String tipBlock,
      long tipBlockNo,
      Map<String, Object> peer) {
    return event(
        "ChainSync.ServerHeader.Update",
        data(
            "addBlock", addBlock,
            "blockingRead", blockingRead,
            "kind", "ChainSyncServer.Update",
            "peer", peer,
            "risingEdge", true,
            "tip", tipKeys(tipSlot, tipBlock, tipBlockNo)));
  }

  /**
   * The falling-edge twin of {@link #serverHeaderUpdate}: the same update without {@code
   * risingEdge}, exactly as the upstream node traces each update twice (rising edge at Info, the
   * twin without the key at Debug). locli maps this to {@code LAFallingEdge} and ignores it, but
   * the twin keeps bean's shape identical to the reference trace.
   */
  public static TraceEvent serverHeaderFallingEdge(
      String addBlock,
      boolean blockingRead,
      long tipSlot,
      String tipBlock,
      long tipBlockNo,
      Map<String, Object> peer) {
    return event(
        "ChainSync.ServerHeader.Update",
        data(
            "addBlock", addBlock,
            "blockingRead", blockingRead,
            "kind", "ChainSyncServer.Update",
            "peer", peer,
            "tip", tipKeys(tipSlot, tipBlock, tipBlockNo)));
  }

  // --- TxSubmission inbound (§3.9) ---

  /**
   * {@code TxSubmission.TxInbound.Collected {peer, count}} ({@code txIds} DDetailed-only,
   * omitted). Kind ASSUMED bare by convention.
   */
  public static TraceEvent txInboundCollected(Map<String, Object> peer, long count) {
    return event(
        "TxSubmission.TxInbound.Collected",
        data("count", count, "kind", "TraceTxSubmissionCollected", "peer", peer),
        "Debug");
  }

  /** {@code TxSubmission.TxInbound.Processed {peer, accepted, rejected}}. */
  public static TraceEvent txInboundProcessed(
      Map<String, Object> peer, long accepted, long rejected) {
    return event(
        "TxSubmission.TxInbound.Processed",
        data(
            "accepted", accepted,
            "kind", "TraceTxSubmissionProcessed",
            "peer", peer,
            "rejected", rejected),
        "Debug");
  }

  /** {@code AddedToMempool}/{@code RejectedFromMempool {peer, count, dt}} (dt in seconds). */
  public static TraceEvent txInboundMempoolDecision(
      boolean added, Map<String, Object> peer, long count, double dtSeconds) {
    String leaf = added ? "AddedToMempool" : "RejectedFromMempool";
    return event(
        "TxSubmission.TxInbound." + leaf,
        data("count", count, "dt", dtSeconds, "kind", leaf, "peer", peer),
        "Debug");
  }

  /** {@code CanRequestMoreTxs}/{@code CannotRequestMoreTxs {count}}. */
  public static TraceEvent txInboundRequestMore(boolean canRequest, long count) {
    String leaf = canRequest ? "CanRequestMoreTxs" : "CannotRequestMoreTxs";
    return event(
        "TxSubmission.TxInbound." + leaf, data("count", count, "kind", leaf), "Debug");
  }

  /** {@code TxSubmission.TxInbound.Error {error}}. */
  public static TraceEvent txInboundError(String error) {
    return event(
        "TxSubmission.TxInbound.Error", data("error", error, "kind", "Error"), "Debug");
  }

  /** {@code TxSubmission.TxInbound.Decision {decision}} (decision rendered as text). */
  public static TraceEvent txInboundDecision(String decision) {
    return event(
        "TxSubmission.TxInbound.Decision",
        data("decision", decision, "kind", "Decision"),
        "Debug");
  }

  /** {@code TxSubmission.TxInbound.Terminated} (no fields). */
  public static TraceEvent txInboundTerminated() {
    return event("TxSubmission.TxInbound.Terminated", data("kind", "Terminated"), "Debug");
  }

  // --- Mempool (§3.9) ---

  /**
   * {@code Mempool.AddedTx}: {@code tx} is {@code {txid}} at DNormal (the condensed {@code tx}
   * object appears only at DDetailed and is omitted).
   */
  public static TraceEvent mempoolAddedTx(String txid, long numTxs, long bytes) {
    return event(
        "Mempool.AddedTx",
        data(
            "kind", "TraceMempoolAddedTx",
            "mempoolSize", mempoolSize(numTxs, bytes),
            "tx", Map.of("txid", txid)));
  }

  /**
   * {@code Mempool.RejectedTx}: {@code {tx, errdetails, mempoolSize}}. {@code tx} is {@code
   * {txid}} like {@code AddedTx}; {@code errdetails} carries the mempool's rejection reason text
   * (read off the reference stdout — the key is {@code errdetails}, not {@code err}). Upstream
   * renders the full {@code ApplyTxErr} here; bean has only the reason string, which is what the
   * Phase A diagnosis needs. locli's {@code Mempool.RejectedTx} interpreter ignores the body
   * either way.
   */
  public static TraceEvent mempoolRejectedTx(String txid, String reason, long numTxs, long bytes) {
    return event(
        "Mempool.RejectedTx",
        data(
            "errdetails", reason,
            "kind", "TraceMempoolRejectedTx",
            "mempoolSize", mempoolSize(numTxs, bytes),
            "tx", Map.of("txid", txid)));
  }

  /**
   * {@code Mempool.RemoveTxs}: {@code {txs, mempoolSize}} at DNormal. {@code txs} is the list of
   * {@code {"tx":{"txid"}}} objects exactly as the reference stdout renders it (the earlier bare
   * hex-string list was an assumption the reference disproves).
   */
  public static TraceEvent mempoolRemoveTxs(List<String> txids, long numTxs, long bytes) {
    List<Map<String, Object>> txs = new java.util.ArrayList<>(txids.size());
    for (String txid : txids) {
      txs.add(Map.of("tx", Map.of("txid", txid)));
    }
    return event(
        "Mempool.RemoveTxs",
        data(
            "kind", "TraceMempoolRemoveTxs",
            "mempoolSize", mempoolSize(numTxs, bytes),
            "txs", List.copyOf(txs)));
  }

  /** {@code Mempool.ManuallyRemovedTxs {txsRemoved, txsInvalidated, mempoolSize}}. */
  public static TraceEvent mempoolManuallyRemovedTxs(
      long txsRemoved, long txsInvalidated, long numTxs, long bytes) {
    return event(
        "Mempool.ManuallyRemovedTxs",
        data(
            "kind", "TraceMempoolManuallyRemovedTxs",
            "mempoolSize", mempoolSize(numTxs, bytes),
            "txsInvalidated", txsInvalidated,
            "txsRemoved", txsRemoved));
  }

  /** {@code Mempool.Synced {enclosingTime}}. */
  public static TraceEvent mempoolSynced(long enclosingTime) {
    return event(
        "Mempool.Synced", data("enclosingTime", enclosingTime, "kind", "TraceMempoolSynced"));
  }

  /** {@code Mempool.SyncNotNeeded {tip}} with the tip as a Point object. */
  public static TraceEvent mempoolSyncNotNeeded(Map<String, Object> tip) {
    return event("Mempool.SyncNotNeeded", data("kind", "TraceMempoolSyncNotNeeded", "tip", tip));
  }

  /** {@code Mempool.AttemptAdd {tx}} (ASSUMED bare txid text). */
  public static TraceEvent mempoolAttemptAdd(String txid) {
    return event("Mempool.AttemptAdd", data("kind", "TraceMempoolAttemptAdd", "tx", txid));
  }

  /** {@code Mempool.TipMovedBetweenSTMBlocks} (no fields). */
  public static TraceEvent mempoolTipMovedBetweenSTMBlocks() {
    return event(
        "Mempool.TipMovedBetweenSTMBlocks", data("kind", "TraceMempoolTipMovedBetweenSTMBlocks"));
  }

  // --- Shutdown (healthcheck) ---

  /**
   * {@code Shutdown.Requesting {kind RequestingShutdown, reason}}: the healthcheck's {@code
   * last_shutdown_requesting} matches on namespace plus {@code kind}; {@code reason} is the
   * real trigger text (signal, sync-target hit, operator stop). Severity is {@code Warning} as
   * in the reference workbench runs.
   */
  public static TraceEvent shutdownRequesting(String reason) {
    return event(
        "Shutdown.Requesting",
        data("kind", "RequestingShutdown", "reason", reason),
        "Warning");
  }
}
