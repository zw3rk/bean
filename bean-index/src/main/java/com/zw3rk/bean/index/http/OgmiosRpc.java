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
package com.zw3rk.bean.index.http;

import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.leios.EbRecord;
import com.zw3rk.bean.index.leios.EbTxRefs;
import com.zw3rk.bean.index.leios.LeiosEbIndex;
import com.zw3rk.bean.index.leios.OnChainLeiosIndex;
import com.zw3rk.bean.index.leios.VoteRecord;
import com.zw3rk.bean.index.node.ConwayGenTx;
import com.zw3rk.bean.index.node.TxSubmitter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The Ogmios JSON-RPC 2.0 request/response dispatch (ADR-0011), shared by the HTTP bridge ({@link
 * OgmiosServer}) and the WebSocket bridge ({@link OgmiosWebSocketServer}) — Ogmios serves identical
 * JSON-RPC bodies on both transports, so the method handling lives here, transport-agnostic. It
 * answers the methods the index can serve from its own state ({@code queryNetwork/tip}, {@code
 * queryLedgerState/utxo}, {@code queryLedgerState/governanceProposals}) and, with a {@link
 * TxSubmitter} wired, {@code submitTransaction} (proxied to a node's LocalTxSubmission). The
 * chain-sync firehose ({@code nextBlock}) is transport-specific and handled by the WebSocket
 * server.
 */
final class OgmiosRpc {

  private static final HexFormat HEX = HexFormat.of();

  private final QueryIndex index;
  private final LedgerProjection projection; // nullable: governance/pool queries need Tier-2
  private final TxSubmitter submitter; // nullable: submitTransaction proxies to a node when set
  private final LeiosEbIndex
      leios; // nullable: queryLeios/{endorserBlocks,…} need the --leios EB follower
  private final OnChainLeiosIndex
      onChainLeios; // nullable: on-chain cert index (always-on when set)

  OgmiosRpc(QueryIndex index, LedgerProjection projection, TxSubmitter submitter) {
    this(index, projection, submitter, null);
  }

  OgmiosRpc(
      QueryIndex index, LedgerProjection projection, TxSubmitter submitter, LeiosEbIndex leios) {
    this(index, projection, submitter, leios, null);
  }

  OgmiosRpc(
      QueryIndex index,
      LedgerProjection projection,
      TxSubmitter submitter,
      LeiosEbIndex leios,
      OnChainLeiosIndex onChainLeios) {
    this.index = Objects.requireNonNull(index, "index");
    this.projection = projection;
    this.submitter = submitter;
    this.leios = leios;
    this.onChainLeios = onChainLeios;
  }

  QueryIndex index() {
    return index;
  }

  /** Parse a JSON-RPC request body and produce the JSON-RPC response (result or error). */
  @SuppressWarnings("unchecked")
  String handleRequest(String body) {
    Object parsed;
    try {
      parsed = JsonParser.parse(body);
    } catch (RuntimeException parseError) {
      return error(null, null, -32700, "parse error: " + parseError.getMessage()); // invalid JSON
    }
    if (!(parsed instanceof Map<?, ?>)) {
      // valid JSON but not a request object (e.g. a batch array) — Invalid Request, not parse
      // (H7/H8)
      return error(null, null, -32600, "Invalid Request: expected a JSON-RPC object");
    }
    Map<String, Object> request = (Map<String, Object>) parsed;
    Object idValue = request.get("id");
    String method = (String) request.get("method");
    try {
      Map<String, Object> params =
          request.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
      // Each index-reading handler takes the read lock itself (tip/utxo). governanceProposals reads
      // the lock-free LedgerProjection and submitTransaction forwards to the node, so neither holds
      // the index lock — a blocking N2C submit must not stall the ingest writer or other reads.
      String result = dispatch(method, params);
      if (result == null) {
        // a generic JSON-RPC RpcError carries no `method` (H6 — the schema forbids it there).
        return error(null, idValue, -32601, "method not found: " + method);
      }
      return Json.obj()
          .str("jsonrpc", "2.0")
          .str("method", method)
          .raw("result", result)
          .raw("id", idJson(idValue))
          .build();
    } catch (JsonRpcError e) {
      // a method-specific failure (e.g. a tx rejection) — the response echoes its method.
      return error(method, idValue, e.code, e.getMessage(), e.dataJson);
    } catch (RuntimeException bad) {
      return error(null, idValue, -32603, "internal error: " + bad.getMessage());
    }
  }

  /** Whether {@code method} is one this RPC answers (vs. a transport-specific firehose method). */
  static boolean isQueryMethod(String method) {
    return switch (method == null ? "" : method) {
      case "queryNetwork/tip",
          "queryLedgerState/utxo",
          "queryLedgerState/governanceProposals",
          "submitTransaction",
          "queryLeios/endorserBlocks",
          "queryLeios/votes",
          "queryLeios/voterParticipation",
          "queryLeios/ebTxRefs",
          "queryLeios/onchainCerts" ->
          true;
      default -> false;
    };
  }

  /** A JSON-RPC error a handler raises (e.g. a tx rejection) — mapped to the error object. */
  static final class JsonRpcError extends RuntimeException {
    final int code;
    final String dataJson; // nullable: a pre-built JSON fragment for the error's typed `data`

    JsonRpcError(int code, String message) {
      this(code, message, null);
    }

    JsonRpcError(int code, String message, String dataJson) {
      super(message);
      this.code = code;
      this.dataJson = dataJson;
    }
  }

  /** Returns the JSON result fragment, or null if the method is unknown. */
  private String dispatch(String method, Map<String, Object> params) {
    return switch (method == null ? "" : method) {
      case "queryNetwork/tip" -> tip();
      case "queryLedgerState/utxo" -> utxo(params);
      case "queryLedgerState/governanceProposals" -> governanceProposals();
      case "submitTransaction" -> submitTransaction(params);
      case "queryLeios/endorserBlocks" -> leiosEndorserBlocks(params);
      case "queryLeios/votes" -> leiosVotes(params);
      case "queryLeios/voterParticipation" -> leiosVoterParticipation(params);
      case "queryLeios/ebTxRefs" -> leiosEbTxRefs(params);
      case "queryLeios/onchainCerts" -> leiosOnChainCerts(params);
      default -> null;
    };
  }

  String tip() {
    // Read the tip under the index read lock. This method is called both under the dispatch read
    // lock (reentrant — fine) and directly by the Ogmios health route + the WebSocket firehose,
    // which previously read index.tip() with no lock at all (a latent race on the tip field).
    return index.read(
        () ->
            index
                .tip()
                .map(t -> Json.obj().num("slot", t.slot()).str("id", t.hashHex()).build())
                .orElse(Json.string("origin")));
  }

  private String utxo(Map<String, Object> params) {
    return index.read(() -> utxoUnderLock(params));
  }

  private String utxoUnderLock(Map<String, Object> params) {
    Json.Arr arr = Json.arr();
    if (params.get("addresses") instanceof List<?> addresses) {
      for (Object a : addresses) {
        byte[] address = Bech32.decode(String.valueOf(a)).data();
        for (Match m : index.matchesByAddress(address)) {
          if (m.isUnspent()) {
            arr.raw(utxoEntry(m));
          }
        }
      }
      return arr.build();
    }
    if (params.get("outputReferences") instanceof List<?> refs) {
      for (Object r : refs) {
        if (r instanceof Map<?, ?> rm
            && rm.get("transaction") instanceof Map<?, ?> txm
            && txm.get("id") instanceof String txid
            && rm.get("index") instanceof Number ix) {
          final OutputRef ref;
          try {
            ref = new OutputRef(HEX.parseHex(txid), ix.longValue());
          } catch (RuntimeException bad) {
            throw new JsonRpcError(-32602, "invalid outputReference: " + bad.getMessage());
          }
          index.getMatch(ref).filter(Match::isUnspent).ifPresent(m -> arr.raw(utxoEntry(m)));
        }
      }
      return arr.build();
    }
    // The whole-UTxO query (no params) is unbounded at chain scale; bean serves utxo by address or
    // by output reference only. Fail explicitly rather than silently return [] — which a client
    // reads as "the UTxO is empty" instead of "unsupported" (H4).
    throw new JsonRpcError(
        -32601,
        "queryLedgerState/utxo: provide 'addresses' or 'outputReferences'; the whole-UTxO query is"
            + " not served by bean-index");
  }

  private static String utxoEntry(Match m) {
    return Json.obj()
        .raw("transaction", Json.obj().str("id", m.ref().txIdHex()).build())
        .num("index", m.ref().index())
        .str("address", CardanoAddress.toBech32(m.address()))
        .raw("value", value(m.coin(), m.assets().quantities()))
        .build();
  }

  private static String value(long coin, Map<AssetId, BigInteger> assets) {
    Json.Obj v = Json.obj().raw("ada", Json.obj().num("lovelace", coin).build());
    Map<String, Json.Obj> byPolicy = new LinkedHashMap<>();
    for (Map.Entry<AssetId, BigInteger> e : assets.entrySet()) {
      byPolicy
          .computeIfAbsent(HEX.formatHex(e.getKey().policyId()), p -> Json.obj())
          .num(HEX.formatHex(e.getKey().assetName()), e.getValue());
    }
    byPolicy.forEach((policy, obj) -> v.raw(policy, obj.build()));
    return v.build();
  }

  /**
   * Ogmios {@code queryLedgerState/governanceProposals} → an <b>array</b> of {@code
   * GovernanceProposalState}. bean-index tracks the count + rationale anchors, not the full state
   * (deposit / returnAccount / votes / since+until epochs need ledger governance state this index
   * does not retain). So: an empty array when nothing is tabled (conformant and correct), and an
   * honest error when proposals exist that we cannot render fully — never the old wrong-shaped
   * {@code {proposalCount}} object that broke every client iterating the result (H3).
   */
  private String governanceProposals() {
    int count = projection == null ? 0 : projection.tabledProposalCount();
    if (count == 0) {
      return Json.arr().build(); // conformant: no proposals tabled
    }
    throw new JsonRpcError(
        -32601,
        "queryLedgerState/governanceProposals: full proposal state is not tracked by bean-index"
            + " (only a count + rationale anchors)");
  }

  // --- queryLeios/* (the off-chain EB-layer index, plan §5 B.4) ------------------------------

  /**
   * {@code queryLeios/endorserBlocks} — the EBs first observed at a slot ({@code params.slot}).
   * Each EB renders as {@code {ebHash, slot, refCount, totalTxBytes, firstSeenSlot, votes,
   * decodedTxs?, totalTxs?}}; {@code decodedTxs/totalTxs} appear only once the EB's tx bodies were
   * fetched.
   */
  private String leiosEndorserBlocks(Map<String, Object> params) {
    LeiosEbIndex idx = requireLeios();
    long slot = longParam(params, "slot");
    Json.Arr arr = Json.arr();
    for (EbRecord eb : idx.endorserBlocksAt(slot)) {
      arr.raw(ebJson(idx, eb));
    }
    return arr.build();
  }

  /**
   * {@code queryLeios/votes} — the committee votes recorded for an EB ({@code params.ebHash} hex),
   * deduped by voter. Each vote renders as {@code {voterId, slot, sigValidShape, signature}}.
   */
  private String leiosVotes(Map<String, Object> params) {
    LeiosEbIndex idx = requireLeios();
    byte[] ebHash = hashParam(params, "ebHash");
    Json.Arr arr = Json.arr();
    for (VoteRecord v : idx.votesFor(ebHash)) {
      arr.raw(
          Json.obj()
              .num("voterId", v.voterId())
              .num("slot", v.slot())
              .bool("sigValidShape", v.sigValidShape())
              .str("signature", HEX.formatHex(v.signature()))
              .build());
    }
    return arr.build();
  }

  /**
   * {@code queryLeios/voterParticipation} — over {@code [params.from, params.to]} (inclusive), the
   * per-voter count of distinct in-range EBs voted for, as {@code [{voterId, ebsVoted}, …]}.
   */
  private String leiosVoterParticipation(Map<String, Object> params) {
    LeiosEbIndex idx = requireLeios();
    long from = longParam(params, "from");
    long to = longParam(params, "to");
    Json.Arr arr = Json.arr();
    idx.voterParticipation(from, to)
        .forEach(
            (voterId, count) ->
                arr.raw(Json.obj().num("voterId", voterId).num("ebsVoted", count).build()));
    return arr.build();
  }

  /**
   * {@code queryLeios/ebTxRefs} — an EB's referenced transaction hashes in reference order ({@code
   * params.ebHash} hex), as {@code {ebHash, txHashes:[…]}}; an unknown EB yields {@code null}.
   */
  private String leiosEbTxRefs(Map<String, Object> params) {
    LeiosEbIndex idx = requireLeios();
    byte[] ebHash = hashParam(params, "ebHash");
    Optional<EbTxRefs> refs = idx.ebTxRefs(ebHash);
    if (refs.isEmpty()) {
      return "null";
    }
    Json.Arr hashes = Json.arr();
    for (byte[] h : refs.get().txHashes()) {
      hashes.str(HEX.formatHex(h));
    }
    return Json.obj().str("ebHash", HEX.formatHex(ebHash)).raw("txHashes", hashes.build()).build();
  }

  /**
   * {@code queryLeios/onchainCerts} — the on-chain {@link OnChainLeiosIndex} (Phase&nbsp;C): over
   * {@code [params.from, params.to]} (inclusive slots), the slots of the Dijkstra ranking blocks
   * whose body carries a present {@code leios_cert}. Renders as {@code {certifyingSlots:[…]}}; each
   * RB also surfaces its {@code blockNo} + {@code perasCertPresent} + raw {@code leiosCertHex}.
   * Joining the cert to a certified EB hash is deferred — TODO(plan §6 C.1) — so only presence +
   * raw bytes are returned. Always available (the index is built independently of {@code --leios}).
   */
  private String leiosOnChainCerts(Map<String, Object> params) {
    OnChainLeiosIndex idx = requireOnChainLeios();
    long from = longParam(params, "from");
    long to = longParam(params, "to");
    Json.Arr slots = Json.arr();
    Json.Arr certs = Json.arr();
    for (long slot : idx.certifyingRbs(from, to)) {
      slots.raw(Long.toString(slot));
      idx.certifyingRbAt(slot)
          .ifPresent(
              rb -> {
                Json.Obj o =
                    Json.obj()
                        .num("slot", rb.slot())
                        .num("blockNo", rb.blockNo())
                        .bool("perasCertPresent", rb.perasCertPresent());
                rb.leiosCert().ifPresent(b -> o.str("leiosCertHex", HEX.formatHex(b)));
                certs.raw(o.build());
              });
    }
    return Json.obj().raw("certifyingSlots", slots.build()).raw("certs", certs.build()).build();
  }

  /** Render an EB record (with its vote count + gated decode rate, if fetched). */
  private static String ebJson(LeiosEbIndex idx, EbRecord eb) {
    Json.Obj o =
        Json.obj()
            .str("ebHash", HEX.formatHex(eb.ebHash()))
            .num("slot", eb.slot())
            .num("refCount", eb.refCount())
            .num("totalTxBytes", eb.totalTxBytes())
            .num("firstSeenSlot", eb.firstSeenSlot())
            .num("votes", idx.votesFor(eb.ebHash()).size());
    idx.decodeRate(eb.ebHash())
        .ifPresent(r -> o.num("decodedTxs", r.decodedTxs()).num("totalTxs", r.totalTxs()));
    return o.build();
  }

  /**
   * The wired {@link LeiosEbIndex}, or a {@code -32601} "leios indexing disabled" error if {@code
   * --leios} is off / no index present — so the {@code queryLeios/*} methods never NPE.
   */
  private LeiosEbIndex requireLeios() {
    if (leios == null) {
      throw new JsonRpcError(-32601, "leios indexing disabled (run bean-index with --leios)");
    }
    return leios;
  }

  /**
   * The wired {@link OnChainLeiosIndex}, or a {@code -32601} error if not present. The on-chain
   * cert index is built independently of {@code --leios} (it just reads blocks bean-index ingests),
   * so in practice it is always wired in a live run; {@code null} only occurs in a query-only RPC
   * instance with no index threaded.
   */
  private OnChainLeiosIndex requireOnChainLeios() {
    if (onChainLeios == null) {
      throw new JsonRpcError(-32601, "on-chain leios cert index unavailable");
    }
    return onChainLeios;
  }

  /** Read a required slot/from/to parameter (a JSON number or numeric string). */
  private static long longParam(Map<String, Object> params, String key) {
    Object v = params.get(key);
    if (v instanceof Number n) {
      return n.longValue();
    }
    if (v instanceof String s) {
      try {
        return Long.parseLong(s.trim());
      } catch (NumberFormatException bad) {
        throw new JsonRpcError(-32602, "invalid integer params." + key + ": " + s);
      }
    }
    throw new JsonRpcError(-32602, "missing params." + key);
  }

  /** Read a required 32-byte EB-hash parameter (hex string). */
  private static byte[] hashParam(Map<String, Object> params, String key) {
    if (!(params.get(key) instanceof String hex)) {
      throw new JsonRpcError(-32602, "missing params." + key);
    }
    try {
      return HEX.parseHex(hex.trim());
    } catch (RuntimeException bad) {
      throw new JsonRpcError(-32602, "invalid hex params." + key + ": " + bad.getMessage());
    }
  }

  /**
   * Ogmios {@code submitTransaction}: proxy the serialized transaction to the wired node's
   * LocalTxSubmission. Params {@code {transaction:{cbor:"<hex>"}}}; accept → {@code
   * {transaction:{id:"<txid>"}}}, reject → a typed Ogmios {@code SubmitTransactionFailure} error
   * (see {@link #submitFailure}). Requires a {@link TxSubmitter} (else {@code -32601}): the index
   * has no mempool of its own.
   */
  private String submitTransaction(Map<String, Object> params) {
    if (submitter == null) {
      return null; // not configured → method not found
    }
    byte[] txCbor;
    try {
      txCbor = HEX.parseHex(txCborHex(params));
    } catch (RuntimeException bad) {
      throw new JsonRpcError(-32602, "invalid transaction cbor: " + bad.getMessage());
    }
    Optional<byte[]> rejection = submitter.submitTx(ConwayGenTx.wrap(txCbor));
    if (rejection.isPresent()) {
      throw submitFailure(rejection.get());
    }
    String txid = HEX.formatHex(ConwayGenTx.txId(txCbor));
    return Json.obj().raw("transaction", Json.obj().str("id", txid).build()).build();
  }

  /**
   * Map a node's raw {@code ApplyTxErr} reject reason to an Ogmios {@code SubmitTransactionFailure}
   * error (H1/H2). bean decodes the cases its codec models — currently {@code FeeTooSmall} → the
   * typed {@code 3122 TransactionFeeTooSmall} with {@code {minimumRequiredFee, providedFee}}. An
   * unclassified rejection (bean has no full ApplyTxErr decoder yet — see T1.9) carries the raw
   * reason in {@code data} under a server-error code, instead of the old practice of stamping
   * <em>every</em> rejection {@code 3122} (which falsely meant "fee too small") with a hex blob in
   * the message.
   */
  private static JsonRpcError submitFailure(byte[] reason) {
    ConwayApplyTxErr decoded = HardForkApplyTxErrCodec.decodeFirst(reason).orElse(null);
    if (decoded instanceof ConwayApplyTxErr.FeeTooSmall fee) {
      String data =
          Json.obj()
              .raw("minimumRequiredFee", ada(fee.minFee()))
              .raw("providedFee", ada(fee.suppliedFee()))
              .build();
      return new JsonRpcError(
          3122, "The transaction's fee is below the minimum required for its size.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.BadInputsUtxo bad) {
      // Ogmios 3117 UnknownOutputReferences: data.unknownOutputReferences =
      // [TransactionOutputReference].
      Json.Arr refs = Json.arr();
      for (Transaction.Input in : bad.inputs()) {
        refs.raw(
            Json.obj()
                .raw("transaction", Json.obj().str("id", HEX.formatHex(in.txId())).build())
                .num("index", in.index())
                .build());
      }
      String unknownData = Json.obj().raw("unknownOutputReferences", refs.build()).build();
      return new JsonRpcError(
          3117,
          "The transaction refers to unknown UTxO inputs (already spent or non-existent).",
          unknownData);
    }
    if (decoded instanceof ConwayApplyTxErr.InputSetEmpty) {
      return new JsonRpcError(3121, "The transaction does not spend any inputs."); // no data
    }
    if (decoded instanceof ConwayApplyTxErr.MaxTxSize mx) {
      String sizeData =
          Json.obj()
              .raw("measuredTransactionSize", numberOfBytes(mx.measured()))
              .raw("maximumTransactionSize", numberOfBytes(mx.max()))
              .build();
      return new JsonRpcError(
          3119, "The transaction exceeds the maximum permitted serialized size.", sizeData);
    }
    if (decoded instanceof ConwayApplyTxErr.InvalidMetadata) {
      return new JsonRpcError(
          3108, "The transaction's metadata is structurally invalid."); // no data
    }
    if (decoded instanceof ConwayApplyTxErr.MissingScripts f) {
      return hashListError(
          3102, "missingScripts", f.scriptHashes(), "Required script witnesses are missing.");
    }
    if (decoded instanceof ConwayApplyTxErr.FailingNativeScripts f) {
      return hashListError(
          3103, "failingNativeScripts", f.scriptHashes(), "Some native scripts do not validate.");
    }
    if (decoded instanceof ConwayApplyTxErr.ExtraneousScripts f) {
      return hashListError(
          3104,
          "extraneousScripts",
          f.scriptHashes(),
          "The transaction carries script witnesses it does not need.");
    }
    if (decoded instanceof ConwayApplyTxErr.MalformedScripts f) {
      return hashListError(
          3116, "malformedScripts", f.scriptHashes(), "Some script witnesses are malformed.");
    }
    if (decoded instanceof ConwayApplyTxErr.MissingMetadataHash f) {
      return metadataHashError(
          3105,
          f.auxDataHash(),
          "The transaction has metadata but its body lacks the metadata hash.");
    }
    if (decoded instanceof ConwayApplyTxErr.MissingMetadata f) {
      return metadataHashError(
          3106, f.auxDataHash(), "The body declares a metadata hash but the metadata is missing.");
    }
    if (decoded instanceof ConwayApplyTxErr.MissingSignatories f) {
      return hashListError(
          3101,
          "missingSignatories",
          f.keyHashes(),
          "Required key-witness signatories are missing.");
    }
    if (decoded instanceof ConwayApplyTxErr.NoCollateralInputs) {
      return new JsonRpcError(
          3132, "The script transaction provides no collateral input."); // no data
    }
    if (decoded instanceof ConwayApplyTxErr.InvalidWitnesses f) {
      return hashListError(
          3100, "invalidSignatories", f.vkeys(), "Some verification-key signatures do not verify.");
    }
    if (decoded instanceof ConwayApplyTxErr.OutsideValidityInterval f) {
      Json.Obj interval = Json.obj();
      f.invalidBefore().ifPresent(s -> interval.num("invalidBefore", s));
      f.invalidHereafter().ifPresent(s -> interval.num("invalidAfter", s));
      String data =
          Json.obj()
              .raw("validityInterval", interval.build())
              .num("currentSlot", f.currentSlot())
              .build();
      return new JsonRpcError(
          3118, "The current slot is outside the transaction's validity interval.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.ConflictingMetadataHash f) {
      String data =
          Json.obj()
              .raw("provided", Json.obj().str("hash", HEX.formatHex(f.provided())).build())
              .raw("computed", Json.obj().str("hash", HEX.formatHex(f.computed())).build())
              .build();
      return new JsonRpcError(
          3107, "The metadata hash in the body does not match the supplied metadata.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.InsufficientCollateral f) {
      String data =
          Json.obj()
              .raw("providedCollateral", ada(f.balanceComputed())) // Value<Delta> — may be negative
              .raw("minimumRequiredCollateral", ada(f.required()))
              .build();
      return new JsonRpcError(
          3128, "The transaction's collateral is insufficient for its fee.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.IncorrectTotalCollateral f) {
      String data =
          Json.obj()
              .raw("computedTotalCollateral", ada(f.collateralProvided())) // Value<Delta>
              .raw("declaredTotalCollateral", ada(f.declared()))
              .build();
      return new JsonRpcError(
          3135, "The declared total collateral does not match the computed collateral.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.OutsideForecast f) {
      String data = Json.obj().num("unforeseeableSlot", f.slot()).build();
      return new JsonRpcError(
          3130, "A slot in the validity interval is beyond the forecastable horizon.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.ValueNotConserved f) {
      String data =
          Json.obj()
              .raw("valueConsumed", value(f.consumedCoin(), f.consumed().quantities()))
              .raw("valueProduced", value(f.producedCoin(), f.produced().quantities()))
              .build();
      return new JsonRpcError(
          3123,
          "The transaction does not conserve value (consumed does not equal produced).",
          data);
    }
    if (decoded instanceof ConwayApplyTxErr.NonAdaCollateral f) {
      String data =
          Json.obj()
              .raw("unsuitableCollateralValue", value(f.coin(), f.assets().quantities()))
              .build();
      return new JsonRpcError(3133, "The collateral contains non-ada assets.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.ExecutionUnitsTooLarge f) {
      String data =
          Json.obj()
              .raw("providedExecutionUnits", exUnits(f.providedMem(), f.providedSteps()))
              .raw("maximumExecutionUnits", exUnits(f.maxMem(), f.maxSteps()))
              .build();
      return new JsonRpcError(
          3134, "The transaction's execution units exceed the maximum allowed.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.WrongNetwork f) {
      Json.Arr invalidEntities = Json.arr();
      for (byte[] a : f.addresses()) {
        invalidEntities.str(CardanoAddress.toBech32(a));
      }
      String data =
          Json.obj()
              .str("expectedNetwork", f.network() == 1 ? "mainnet" : "testnet")
              .str("discriminatedType", "address")
              .raw("invalidEntities", invalidEntities.build())
              .build();
      return new JsonRpcError(
          3124, "The transaction references addresses from a different network.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.GovernanceProposalDepositMismatch f) {
      String data =
          Json.obj()
              .raw("providedDeposit", ada(f.provided()))
              .raw("expectedDeposit", ada(f.required()))
              .build();
      return new JsonRpcError(
          3155, "The governance proposal deposit does not match the required amount.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.ScriptsNotPaidUtxo f) {
      Json.Arr refs = Json.arr();
      for (ConwayApplyTxErr.CollateralEntry e : f.entries()) {
        refs.raw(
            Json.obj()
                .raw("transaction", Json.obj().str("id", HEX.formatHex(e.input().txId())).build())
                .num("index", e.input().index())
                .build());
      }
      String data = Json.obj().raw("unsuitableCollateralInputs", refs.build()).build();
      return new JsonRpcError(3129, "Some collateral inputs are locked by a script.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.ScriptIntegrityHashMismatch f) {
      String data =
          Json.obj()
              .raw("providedScriptIntegrity", hashOrNull(f.provided()))
              .raw("computedScriptIntegrity", hashOrNull(f.computed()))
              .build();
      return new JsonRpcError(
          3113, "The script-integrity hash does not match the computed one.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.MissingCostModels f) {
      Json.Arr langs = Json.arr();
      for (int lang : f.languages()) {
        langs.str(plutusLanguage(lang));
      }
      String data = Json.obj().raw("missingCostModels", langs.build()).build();
      return new JsonRpcError(
          3115, "No cost model is available for some Plutus script languages.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.MissingRedeemers f) {
      Json.Arr purposes = Json.arr();
      for (ConwayApplyTxErr.SpendRedeemer sr : f.redeemers()) {
        purposes.raw(
            Json.obj()
                .str("purpose", "spend")
                .raw(
                    "outputReference",
                    Json.obj()
                        .raw(
                            "transaction",
                            Json.obj().str("id", HEX.formatHex(sr.input().txId())).build())
                        .num("index", sr.input().index())
                        .build())
                .build());
      }
      String data = Json.obj().raw("missingRedeemers", purposes.build()).build();
      return new JsonRpcError(3109, "Some Plutus scripts are missing their redeemers.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.ExtraneousRedeemers f) {
      Json.Arr pointers = Json.arr();
      for (ConwayApplyTxErr.RedeemerPointer p : f.pointers()) {
        pointers.raw(
            Json.obj()
                .str("purpose", redeemerPurpose(p.purpose()))
                .num("index", p.index())
                .build());
      }
      String data = Json.obj().raw("extraneousRedeemers", pointers.build()).build();
      return new JsonRpcError(3110, "The transaction supplies redeemers it does not need.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.TooManyCollateralInputs f) {
      String data =
          Json.obj()
              .num("maximumCollateralInputs", f.maximum())
              .num("countedCollateralInputs", f.counted())
              .build();
      return new JsonRpcError(
          3131, "The transaction has more collateral inputs than allowed.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.BootstrapAddrAttrsTooBig f) {
      Json.Arr outputs = Json.arr();
      for (ConwayApplyTxErr.OutputTooBig.Output o : f.outputs()) {
        outputs.raw(
            Json.obj()
                .str("address", CardanoAddress.toBech32(o.address()))
                .raw("value", value(o.coin(), o.assets().quantities()))
                .build());
      }
      String data = Json.obj().raw("bootstrapOutputs", outputs.build()).build();
      return new JsonRpcError(
          3126, "Some bootstrap-address outputs have oversized attributes.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.OutputTooBig f) {
      Json.Arr outputs = Json.arr();
      for (ConwayApplyTxErr.OutputTooBig.Output o : f.outputs()) {
        outputs.raw(
            Json.obj()
                .str("address", CardanoAddress.toBech32(o.address()))
                .raw("value", value(o.coin(), o.assets().quantities()))
                .build());
      }
      String data = Json.obj().raw("excessivelyLargeOutputs", outputs.build()).build();
      return new JsonRpcError(3120, "Some transaction outputs are excessively large.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.BabbageOutputTooSmall f) {
      Json.Arr arr = Json.arr();
      for (ConwayApplyTxErr.BabbageOutputTooSmall.Entry e : f.entries()) {
        arr.raw(
            Json.obj()
                .raw(
                    "output",
                    Json.obj()
                        .str("address", CardanoAddress.toBech32(e.output().address()))
                        .raw("value", value(e.output().coin(), e.output().assets().quantities()))
                        .build())
                .raw("minimumRequiredValue", ada(e.minimumRequired()))
                .build());
      }
      String data = Json.obj().raw("insufficientlyFundedOutputs", arr.build()).build();
      return new JsonRpcError(
          3125, "Some transaction outputs hold less than the minimum required ada.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.BabbageNonDisjointRefInputs f) {
      Json.Arr refs = Json.arr();
      for (Transaction.Input in : f.inputs()) {
        refs.raw(
            Json.obj()
                .raw("transaction", Json.obj().str("id", HEX.formatHex(in.txId())).build())
                .num("index", in.index())
                .build());
      }
      String data = Json.obj().raw("conflictingReferences", refs.build()).build();
      return new JsonRpcError(
          3164, "Some inputs are used both as spend inputs and reference inputs.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep f) {
      return hashListError(
          3150,
          "marginalizedCredentials",
          f.stakeKeyHashes(),
          "Some withdrawals are from staking credentials not delegated to a DRep.");
    }
    if (decoded instanceof ConwayApplyTxErr.ConflictingCommitteeUpdate f) {
      Json.Arr members = Json.arr();
      for (ConwayApplyTxErr.Cred c : f.members()) {
        members.raw(
            Json.obj()
                .str("id", HEX.formatHex(c.hash()))
                .str("from", c.kind() == 0 ? "verificationKey" : "script")
                .build());
      }
      String data = Json.obj().raw("conflictingMembers", members.build()).build();
      return new JsonRpcError(
          3156, "Some committee members are named both for addition and removal.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.DRepAlreadyRegistered f) {
      return new JsonRpcError(
          3152,
          "The delegate-representative credential is already registered.",
          Json.obj().raw("knownDelegateRepresentative", drepJson(f.drep())).build());
    }
    if (decoded instanceof ConwayApplyTxErr.DRepNotRegistered f) {
      return new JsonRpcError(
          3153,
          "The delegate-representative credential is not registered.",
          Json.obj().raw("unknownDelegateRepresentative", drepJson(f.drep())).build());
    }
    if (decoded instanceof ConwayApplyTxErr.UnknownCommitteeMember f) {
      return new JsonRpcError(
          3154,
          "The transaction references an unknown constitutional-committee member.",
          Json.obj().raw("unknownConstitutionalCommitteeMember", credJson(f.member())).build());
    }
    if (decoded instanceof ConwayApplyTxErr.CommitteeHasPreviouslyResigned f) {
      String data =
          Json.obj()
              .raw("alreadyRetiredMembers", Json.arr().raw(credJson(f.member())).build())
              .build();
      return new JsonRpcError(
          3157, "A committee member named in the update has already resigned.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.GovActionsDoNotExist f) {
      Json.Arr proposals = Json.arr();
      for (Transaction.Input id : f.govActions()) {
        proposals.raw(
            Json.obj()
                .raw("transaction", Json.obj().str("id", HEX.formatHex(id.txId())).build())
                .num("index", id.index())
                .build());
      }
      String data = Json.obj().raw("unknownProposals", proposals.build()).build();
      return new JsonRpcError(
          3138, "The transaction references governance proposals that do not exist.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.DRepIncorrectDeposit f) {
      String data =
          Json.obj()
              .raw("providedDeposit", ada(f.provided()))
              .raw("expectedDeposit", ada(f.expected()))
              .build();
      return new JsonRpcError(
          3151, "The DRep-registration deposit does not match the required amount.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.VotersDoNotExist f) {
      Json.Arr voters = Json.arr();
      for (ConwayApplyTxErr.Voter v : f.voters()) {
        voters.raw(voterJson(v));
      }
      String data = Json.obj().raw("unknownVoters", voters.build()).build();
      return new JsonRpcError(
          3167, "The transaction includes votes from voters that do not exist.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.DisallowedVoters f) {
      String data = Json.obj().raw("unauthorizedVotes", votesArray(f.votes())).build();
      return new JsonRpcError(
          3137, "Some voters are not authorized to vote on the given proposals.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.VotingOnExpiredActions f) {
      String data = Json.obj().raw("invalidVotes", votesArray(f.votes())).build();
      return new JsonRpcError(
          3160, "Some votes are cast on governance actions that have expired.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.StakeKeyAlreadyRegistered f) {
      String data =
          Json.obj()
              .str("knownCredential", HEX.formatHex(f.cred().hash()))
              .str("from", f.cred().kind() == 0 ? "verificationKey" : "script")
              .build();
      return new JsonRpcError(3145, "The stake credential is already registered.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.StakeKeyNotRegistered f) {
      String data =
          Json.obj()
              .str("unknownCredential", HEX.formatHex(f.cred().hash()))
              .str("from", f.cred().kind() == 0 ? "verificationKey" : "script")
              .build();
      return new JsonRpcError(3146, "The stake credential is not registered.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.StakeKeyNonZeroBalance f) {
      String data = Json.obj().raw("nonEmptyRewardAccountBalance", ada(f.balance())).build();
      return new JsonRpcError(
          3147, "The stake credential's reward account still holds a balance.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.DelegateeStakePoolNotRegistered f) {
      String data =
          Json.obj().str("unknownStakePool", Bech32.encode("pool", f.poolKeyHash())).build();
      return new JsonRpcError(
          3140, "The transaction delegates to a stake pool that is not registered.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.DelegDepositMismatch f) {
      String data =
          Json.obj()
              .raw("providedDeposit", ada(f.provided()))
              .raw("expectedDeposit", ada(f.expected()))
              .build();
      return new JsonRpcError(
          3151,
          "The stake-credential registration deposit does not match the required amount.",
          data);
    }
    if (decoded instanceof ConwayApplyTxErr.MissingRequiredDatums f) {
      return hashListError(
          3111, "missingDatums", f.missing(), "Some required Plutus datums are missing.");
    }
    if (decoded instanceof ConwayApplyTxErr.NotAllowedSupplementalDatums f) {
      return hashListError(
          3112,
          "extraneousDatums",
          f.notAllowed(),
          "The transaction supplies datums it is not allowed to.");
    }
    if (decoded instanceof ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered f) {
      String data =
          Json.obj()
              .str("poolId", Bech32.encode("pool", f.poolKeyHash()))
              .str("alreadyRegisteredVrfKey", HEX.formatHex(f.vrfKeyHash()))
              .build();
      return new JsonRpcError(
          3170, "The pool's VRF key is already registered to another pool.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.TreasuryValueMismatch f) {
      String data =
          Json.obj()
              .raw("computedWithdrawal", ada(f.computed()))
              .raw("providedWithdrawal", ada(f.provided()))
              .build();
      return new JsonRpcError(
          3158, "The declared current-treasury value does not match the ledger's.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.ProposalCantFollow f) {
      String data =
          Json.obj()
              .raw("proposedVersion", protocolVersion(f.proposedMajor(), f.proposedMinor()))
              .raw("currentVersion", protocolVersion(f.currentMajor(), f.currentMinor()))
              .build();
      return new JsonRpcError(
          3162, "The proposed protocol version does not follow the current one.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.InvalidGuardrailsScriptHash f) {
      String data =
          Json.obj()
              .raw("providedHash", hashOrNull(f.provided()))
              .raw("expectedHash", hashOrNull(f.expected()))
              .build();
      return new JsonRpcError(
          3163, "The proposal's guardrails script hash does not match the constitution's.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.InvalidPrevGovActionId f) {
      String proposal =
          Json.obj()
              .raw(
                  "metadata",
                  Json.obj()
                      .str("url", f.anchorUrl())
                      .str("hash", HEX.formatHex(f.anchorHash()))
                      .build())
              .str("type", govActionType(f.govActionType()))
              .build();
      String data =
          Json.obj()
              .raw("invalidOrMissingPreviousProposals", Json.arr().raw(proposal).build())
              .build();
      return new JsonRpcError(
          3159, "A proposal references an invalid or missing previous governance action.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.ZeroTreasuryWithdrawals) {
      return new JsonRpcError(
          3168, "Some proposals contain empty (pointless) treasury withdrawals.");
    }
    if (decoded instanceof ConwayApplyTxErr.DisallowedProposalDuringBootstrap) {
      return new JsonRpcError(
          3165,
          "The ledger is in a bootstrapping phase; only protocol-parameter changes, hard-fork"
              + " initiations and info actions are authorized.");
    }
    if (decoded instanceof ConwayApplyTxErr.ProposalNetworkMismatch f) {
      return new JsonRpcError(
          3124,
          "The proposal's return account is on a different network.",
          rewardAccountNetworkError(f.expectedNetwork(), List.of(f.rewardAccount())));
    }
    if (decoded instanceof ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch f) {
      return new JsonRpcError(
          3124,
          "Some treasury-withdrawal accounts are on a different network.",
          rewardAccountNetworkError(f.expectedNetwork(), f.rewardAccounts()));
    }
    if (decoded instanceof ConwayApplyTxErr.DelegateeDRepNotRegistered f) {
      return new JsonRpcError(
          3153,
          "The transaction delegates to a delegate-representative that is not registered.",
          Json.obj().raw("unknownDelegateRepresentative", drepJson(f.drep())).build());
    }
    if (decoded instanceof ConwayApplyTxErr.WrongNetworkPool f) {
      String data =
          Json.obj()
              .str("expectedNetwork", f.expectedNetId() == 1 ? "mainnet" : "testnet")
              .str("discriminatedType", "stakePoolCertificate")
              .raw(
                  "invalidEntities", Json.arr().str(Bech32.encode("pool", f.poolKeyHash())).build())
              .build();
      return new JsonRpcError(3124, "The pool registration declares a different network id.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.PoolNotRegistered f) {
      String data =
          Json.obj().str("unknownStakePool", Bech32.encode("pool", f.poolKeyHash())).build();
      return new JsonRpcError(
          3140, "The certificate references a stake pool that is not registered.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.StakePoolCostTooLow f) {
      String data =
          Json.obj()
              .raw("declaredStakePoolCost", ada(f.declared()))
              .raw("minimumStakePoolCost", ada(f.minimum()))
              .build();
      return new JsonRpcError(
          3143, "The stake pool's declared cost is below the protocol minimum.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.StakePoolRetirementWrongEpoch f) {
      String data =
          Json.obj()
              .num("currentEpoch", f.currentEpoch())
              .num("declaredEpoch", f.declaredEpoch())
              .num("firstInvalidEpoch", f.firstInvalidEpoch())
              .build();
      return new JsonRpcError(
          3142, "The stake pool retirement names an epoch outside the valid window.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.PoolMetadataHashTooBig f) {
      String data =
          Json.obj()
              .raw(
                  "infringingStakePool",
                  Json.obj().str("id", Bech32.encode("pool", f.poolKeyHash())).build())
              .raw("computedMetadataHashSize", numberOfBytes(f.computedSize()))
              .build();
      return new JsonRpcError(
          3144, "The stake pool's metadata hash exceeds the maximum size.", data);
    }
    if (decoded instanceof ConwayApplyTxErr.RefScriptsSizeTooBig f) {
      String data =
          Json.obj()
              .raw("maximumReferenceScriptsSize", numberOfBytes(f.max()))
              .raw("measuredReferenceScriptsSize", numberOfBytes(f.measured()))
              .build();
      return new JsonRpcError(
          3166, "The transaction's reference scripts exceed the maximum allowed size.", data);
    }
    // Unclassified: bean cannot yet decode this ApplyTxErr variant into a typed Ogmios failure
    // (T1.9 — the long tail). Report the raw reason rather than a misleading typed code.
    String data = Json.obj().str("reportedRejection", HEX.formatHex(reason)).build();
    return new JsonRpcError(
        -32000,
        "Transaction rejected; the failure reason is not yet classified by bean-index.",
        data);
  }

  /**
   * A typed failure whose {@code data} is {@code {<key>: [<hash hex>, …]}} (e.g. script hashes).
   */
  private static JsonRpcError hashListError(
      int code, String key, java.util.List<byte[]> hashes, String message) {
    Json.Arr arr = Json.arr();
    for (byte[] h : hashes) {
      arr.str(HEX.formatHex(h));
    }
    return new JsonRpcError(code, message, Json.obj().raw(key, arr.build()).build());
  }

  /** A metadata failure whose {@code data} is {@code {metadata:{hash:<hex>}}}. */
  private static JsonRpcError metadataHashError(int code, byte[] hash, String message) {
    String data =
        Json.obj().raw("metadata", Json.obj().str("hash", HEX.formatHex(hash)).build()).build();
    return new JsonRpcError(code, message, data);
  }

  /** An Ogmios {@code Value<AdaOnly>}: {@code {ada:{lovelace:<n>}}}. */
  private static String ada(long lovelace) {
    return Json.obj().raw("ada", Json.obj().num("lovelace", lovelace).build()).build();
  }

  /** An Ogmios {@code NumberOfBytes}: {@code {bytes:<n>}}. */
  private static String numberOfBytes(long n) {
    return Json.obj().num("bytes", n).build();
  }

  /** An Ogmios {@code ExecutionUnits}: {@code {memory, cpu}} (cpu = ledger ExUnits steps). */
  private static String exUnits(long memory, long steps) {
    return Json.obj().num("memory", memory).num("cpu", steps).build();
  }

  /** A 3124 network-mismatch error over reward accounts (rendered as Bech32 stake addresses). */
  private static String rewardAccountNetworkError(long expectedNetwork, List<byte[]> accounts) {
    Json.Arr entities = Json.arr();
    for (byte[] account : accounts) {
      entities.str(CardanoAddress.toBech32(account));
    }
    return Json.obj()
        .str("expectedNetwork", expectedNetwork == 1 ? "mainnet" : "testnet")
        .str("discriminatedType", "rewardAccount")
        .raw("invalidEntities", entities.build())
        .build();
  }

  /** A nullable {@code Digest<Blake2b,256>}: the hex-string JSON, or {@code null} (StrictMaybe). */
  private static String hashOrNull(byte[] hash) {
    return hash == null ? "null" : Json.string(HEX.formatHex(hash));
  }

  /** An Ogmios {@code ProtocolVersion}: {@code {major, minor}}. */
  private static String protocolVersion(long major, long minor) {
    return Json.obj().num("major", major).num("minor", minor).build();
  }

  /** The Ogmios {@code Language} enum for a Conway Plutus-language index (0=V1 … 3=V4). */
  private static String plutusLanguage(int lang) {
    return switch (lang) {
      case 1 -> "plutus:v2";
      case 2 -> "plutus:v3";
      case 3 -> "plutus:v4";
      default -> "plutus:v1"; // 0
    };
  }

  /**
   * The Ogmios governance-action {@code type} for a Conway {@code GovAction} tag (prev-action set).
   */
  private static String govActionType(int tag) {
    return switch (tag) {
      case 1 -> "hardForkInitiation";
      case 4 -> "constitutionalCommittee";
      case 5 -> "constitution";
      default -> "protocolParametersUpdate"; // 0
    };
  }

  /** The Ogmios {@code RedeemerPointer.purpose} enum for a Conway {@code PlutusPurpose} tag. */
  private static String redeemerPurpose(int tag) {
    return switch (tag) {
      case 0 -> "spend";
      case 1 -> "mint";
      case 2 -> "publish";
      case 3 -> "withdraw";
      case 4 -> "vote";
      default -> "propose"; // 5
    };
  }

  /** An Ogmios credential reference: {@code {id, from}} (from = verificationKey/script). */
  private static String credJson(ConwayApplyTxErr.Cred c) {
    return Json.obj()
        .str("id", HEX.formatHex(c.hash()))
        .str("from", c.kind() == 0 ? "verificationKey" : "script")
        .build();
  }

  /** An Ogmios registered {@code DelegateRepresentative}: {@code {type:"registered", id, from}}. */
  private static String drepJson(ConwayApplyTxErr.Cred c) {
    return Json.obj()
        .str("type", "registered")
        .str("id", HEX.formatHex(c.hash()))
        .str("from", c.kind() == 0 ? "verificationKey" : "script")
        .build();
  }

  /** An Ogmios array of {@code {proposal, voter}} votes (shared by 3137 / 3160). */
  private static String votesArray(List<ConwayApplyTxErr.VoterVote> votes) {
    Json.Arr arr = Json.arr();
    for (ConwayApplyTxErr.VoterVote vote : votes) {
      arr.raw(
          Json.obj()
              .raw(
                  "proposal",
                  Json.obj()
                      .raw(
                          "transaction",
                          Json.obj().str("id", HEX.formatHex(vote.proposal().txId())).build())
                      .num("index", vote.proposal().index())
                      .build())
              .raw("voter", voterJson(vote.voter()))
              .build());
    }
    return arr.build();
  }

  /**
   * An Ogmios {@code GovernanceVoter}: {@code {role, id[, from]}}. tag 0/1=constitutionalCommittee,
   * 2/3=delegateRepresentative, 4=stakePoolOperator (a key hash — no key/script {@code from}).
   */
  private static String voterJson(ConwayApplyTxErr.Voter v) {
    String role =
        switch (v.tag()) {
          case 0, 1 -> "constitutionalCommittee";
          case 2, 3 -> "delegateRepresentative";
          default -> "stakePoolOperator"; // 4
        };
    if (v.tag() == 4) { // StakePoolVoter — id is a Bech32 StakePoolId (pool1…), no `from`
      return Json.obj().str("role", role).str("id", Bech32.encode("pool", v.hash())).build();
    }
    return Json.obj()
        .str("role", role)
        .str("id", HEX.formatHex(v.hash()))
        .str("from", v.tag() % 2 == 0 ? "verificationKey" : "script")
        .build();
  }

  private static String txCborHex(Map<String, Object> params) {
    if (params.get("transaction") instanceof Map<?, ?> tx && tx.get("cbor") instanceof String hex) {
      return hex;
    }
    throw new JsonRpcError(-32602, "missing params.transaction.cbor");
  }

  static String error(String method, Object id, int code, String message) {
    return error(method, id, code, message, null);
  }

  static String error(String method, Object id, int code, String message, String dataJson) {
    Json.Obj o = Json.obj().str("jsonrpc", "2.0");
    if (method != null) {
      o.str("method", method);
    }
    Json.Obj err = Json.obj().num("code", code).str("message", message);
    if (dataJson != null) {
      err.raw("data", dataJson);
    }
    return o.raw("error", err.build()).raw("id", idJson(id)).build();
  }

  static String idJson(Object id) {
    if (id instanceof String s) {
      return Json.string(s);
    }
    if (id instanceof Number n) {
      return n.toString();
    }
    return "null";
  }
}
