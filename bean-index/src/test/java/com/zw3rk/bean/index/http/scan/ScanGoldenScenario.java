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

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ProtocolIdentity;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ProtocolView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Turns a golden fixture's declarative {@code input} into the <b>actual</b> cardanoscan JSON that
 * the corresponding reshaper produces — the "run bean's reshaper over the SAME synthetic input"
 * half of {@link ScanGoldenVectorsTest}. Each entity kind constructs the exact synthetic records /
 * index projections the production reshapers consume (mirroring the hand-built fixtures in the
 * existing {@code Scan*Test}s), so the golden's {@code expected} block can be hand-computed from
 * the same {@code input} with no oracle (the CLAUDE.md synthetic-ground-truth pattern).
 *
 * <p>Hashes/credentials in the {@code input} use the {@code <name>Fill} byte-fill convention
 * ({@code Fixtures.hash28(0x0b)} ⇒ the 28-byte {@code 0b0b…0b}) so every expected hex is derivable
 * by inspection; a raw {@code <name>Hex} is also accepted. The builder deliberately supports only
 * the fields the corpus exercises and throws on anything unrecognised, so a fixture can never
 * silently exercise nothing.
 */
final class ScanGoldenScenario {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long SLOTS_PER_EPOCH = 86_400L;
  private static final String BYRON_GENESIS_TX_ID =
      "4843cf2e582b2f9ce37600e5ab4cc678991f988f8780fed05407f9537f7712bd";
  private static final String BYRON_GENESIS =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {
          "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth":
            "30000000000000000"
        },
        "avvmDistr": {}
      }
      """;

  private ScanGoldenScenario() {}

  /** The stub-registry prefix ({@code "<resource>"}) a given entity kind's fields live under. */
  static String stubPrefix(String entity) {
    return switch (entity) {
      case "block" -> "block";
      case "transaction" -> "transaction";
      case "pool" -> "pool";
      case "asset" -> "asset";
      case "account" -> "rewardAccount";
      case "govAction", "drep" -> "governance";
      case "networkParams" -> "network.protocolParams";
      case "networkState" -> "network";
      case "epoch" -> "epoch";
      default -> throw new IllegalArgumentException("unknown entity kind: " + entity);
    };
  }

  /**
   * Render the reshaper output for {@code entity} over the fixture's parsed {@code input} object.
   */
  static String render(String entity, Map<String, Object> in) {
    return switch (entity) {
      case "block" -> block(in);
      case "transaction" -> transaction(in);
      case "pool" -> pool(in);
      case "asset" -> asset(in);
      case "account" -> account(in);
      case "govAction" -> govAction(in);
      case "drep" -> drep(in);
      case "networkParams" -> networkParams(in);
      case "networkState" -> networkState(in);
      case "epoch" -> epoch(in);
      default -> throw new IllegalArgumentException("unknown entity kind: " + entity);
    };
  }

  // ---- block -----------------------------------------------------------------------------------

  private static String block(Map<String, Object> in) {
    byte[] blockHash = bytesReq(in, "blockHash", 32);
    Map<String, Object> h = obj(in, "header");
    BlockHeader header =
        new BlockHeader(
            (int) longVal(h, "eraIndex", 7),
            longVal(h, "blockNo", 0),
            longVal(h, "slot", 0),
            bytesOr(h, "prevHash", 32, new byte[0]),
            bytesReq(h, "issuer", 28),
            bytesOr(h, "vrfOutput", 32, new byte[0]),
            longVal(h, "bodySize", 0),
            bytesOr(h, "bodyHash", 32, new byte[32]),
            longVal(h, "opcertCounter", 0),
            longVal(h, "protocolMajor", 0),
            longVal(h, "protocolMinor", 0),
            new byte[0]); // synthetic header ⇒ deep Praos crypto falls back to null
    List<Transaction> txs = new ArrayList<>();
    for (Object o : list(in, "txs")) {
      txs.add(blockTx(asObj(o)));
    }
    return ScanBlockApi.block(blockHash, header, ScanTestProjection.all(txs), optLong(in, "epoch"));
  }

  /** A transaction carrying only the fields the block reshaper folds: fee, output values, mint. */
  private static Transaction blockTx(Map<String, Object> t) {
    List<Transaction.Output> outs = new ArrayList<>();
    for (Object o : list(t, "outputs")) {
      Map<String, Object> out = asObj(o);
      outs.add(new Transaction.Output(Fixtures.bytes(29, 0x01), value(out)));
    }
    return new Transaction(
        bytesReq(t, "txId", 32),
        List.of(),
        outs,
        longVal(t, "fee", 0),
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        multiAsset(list(t, "mint")));
  }

  // ---- transaction -----------------------------------------------------------------------------

  private static String transaction(Map<String, Object> in) {
    Map<String, Object> t = obj(in, "tx");
    List<Transaction.Input> inputs = inputs(list(t, "inputs"));
    List<Transaction.Output> outputs = new ArrayList<>();
    for (Object o : list(t, "outputs")) {
      Map<String, Object> out = asObj(o);
      byte[] addr = Fixtures.baseAddress((int) longVal(out, "addrPayment", 1), 2);
      outputs.add(new Transaction.Output(addr, value(out)));
    }
    List<Transaction.Withdrawal> withdrawals = new ArrayList<>();
    long withdrawalSum = 0;
    for (Object o : list(t, "withdrawals")) {
      Map<String, Object> w = asObj(o);
      long amt = longVal(w, "amount", 0);
      withdrawalSum += amt;
      withdrawals.add(
          new Transaction.Withdrawal(Fixtures.rewardAccount((int) longVal(w, "stake", 0)), amt));
    }
    List<Cert> certs = new ArrayList<>();
    for (Object o : list(t, "certificates")) {
      certs.add(cert((String) o));
    }
    List<byte[]> requiredSigners = new ArrayList<>();
    for (Object o : list(t, "requiredSigners")) {
      requiredSigners.add(Fixtures.hash28(((BigDecimal) o).intValueExact()));
    }
    TxGovernance gov = governance(t.get("governance"));
    Transaction tx =
        new Transaction(
            bytesReq(t, "txId", 32),
            inputs,
            outputs,
            longVal(t, "fee", 0),
            withdrawalSum,
            longVal(t, "donation", 0),
            certs.isEmpty() ? Certificates.NONE : new Certificates(0, 0, false, 0, 0, certs),
            Transaction.Collateral.NONE,
            requiredSigners,
            validity(t),
            multiAsset(list(t, "mint")),
            List.of(),
            (int) longVal(t, "networkId", -1),
            longVal(t, "currentTreasuryValue", -1),
            List.of(),
            withdrawals,
            List.of(),
            !gov.proposals().isEmpty() || !gov.votes().isEmpty(),
            gov);
    WitnessSet wits = witnesses(t.get("redeemers"));
    Map<String, Object> b = obj(in, "block");
    return ScanTxApi.transaction(
        tx,
        ScanTestProjection.of(tx, bool(in, "valid", true)),
        wits,
        HEX.formatHex(bytesReq(b, "hash", 32)),
        longVal(b, "height", 0),
        longVal(b, "slot", 0),
        (int) longVal(b, "index", 0),
        optLong(b, "epoch"),
        null, // scriptDataHash — not modelled in the synthetic golden input (task #65)
        null, // per-tx metadata — not modelled in the synthetic golden input (task #65)
        input -> Optional.empty()); // unresolved inputs ⇒ address/value render as null
  }

  private static Cert cert(String kind) {
    return switch (kind) {
      case "RegStaking" ->
          new Cert.RegStaking(Credential.keyHash(Fixtures.hash28(0x01)), OptionalLong.empty());
      case "UnRegStaking" ->
          new Cert.UnRegStaking(Credential.keyHash(Fixtures.hash28(0x01)), OptionalLong.empty());
      case "DelegStaking" ->
          new Cert.DelegStaking(
              Credential.keyHash(Fixtures.hash28(0x01)),
              new Cert.Delegatee.Stake(Fixtures.hash28(0x0b)));
      case "PoolRetire" -> new Cert.PoolRetire(Fixtures.hash28(0x0b), 500L);
      case "RegDRep" ->
          new Cert.RegDRep(Credential.keyHash(Fixtures.hash28(0x44)), 0L, Optional.empty());
      default -> throw new IllegalArgumentException("unsupported certificate kind: " + kind);
    };
  }

  private static TxGovernance governance(Object spec) {
    if (spec == null || spec == MiniJson.NULL) {
      return TxGovernance.EMPTY;
    }
    Map<String, Object> g = asObj(spec);
    int nProposals = (int) longVal(g, "proposals", 0);
    int nVoters = (int) longVal(g, "voters", 0);
    List<ProposalProcedure> proposals = new ArrayList<>();
    for (int k = 0; k < nProposals; k++) {
      proposals.add(
          new ProposalProcedure(
              1_000_000L, Fixtures.bytes(29, 0xE0), new GovAction.InfoAction(), Optional.empty()));
    }
    Map<Voter, Map<GovActionId, Vote>> votes = new LinkedHashMap<>();
    GovActionId action = new GovActionId(Fixtures.txId(0x30), 0);
    for (int k = 0; k < nVoters; k++) {
      votes.put(new Voter(Role.DREP_KEY, Fixtures.hash28(0x40 + k)), Map.of(action, Vote.YES));
    }
    return new TxGovernance(proposals, votes);
  }

  private static WitnessSet witnesses(Object spec) {
    if (spec == null || spec == MiniJson.NULL) {
      return new WitnessSet(List.of());
    }
    List<WitnessSet.Redeemer> redeemers = new ArrayList<>();
    for (Object o : (List<?>) spec) {
      Map<String, Object> r = asObj(o);
      redeemers.add(
          new WitnessSet.Redeemer(
              WitnessSet.Redeemer.Tag.valueOf(((String) r.get("tag")).toUpperCase()),
              (int) longVal(r, "index", 0),
              new byte[0],
              new byte[0],
              longVal(r, "mem", 0),
              longVal(r, "cpu", 0)));
    }
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), redeemers);
  }

  private static List<Transaction.Input> inputs(List<Object> list) {
    List<Transaction.Input> in = new ArrayList<>();
    for (Object o : list) {
      Map<String, Object> m = asObj(o);
      in.add(new Transaction.Input(bytesReq(m, "txId", 32), longVal(m, "index", 0)));
    }
    return in;
  }

  private static Transaction.ValidityInterval validity(Map<String, Object> t) {
    OptionalLong start = optLong(t, "validityStart");
    OptionalLong end = optLong(t, "validityEnd");
    if (start.isEmpty() && end.isEmpty()) {
      return Transaction.ValidityInterval.ALWAYS;
    }
    return new Transaction.ValidityInterval(start, end);
  }

  // ---- pool ------------------------------------------------------------------------------------

  private static String pool(Map<String, Object> in) {
    byte[] poolId = Fixtures.hash28((int) longVal(in, "poolFill", 0x0b));
    byte[] vrf = Fixtures.hash32((int) longVal(in, "vrfFill", 0x0c));
    String metadataUrl = str(in, "metadataUrl");
    Cert.PoolRegister reg =
        new Cert.PoolRegister(
            poolId,
            vrf,
            metadataUrl == null
                ? null
                : new Cert.PoolRegister.MetadataRef(
                    metadataUrl, Fixtures.hash32((int) longVal(in, "metadataHashFill", 0x0f))),
            longVal(in, "pledge", 0),
            longVal(in, "cost", 0),
            ((BigDecimal) in.get("margin")).doubleValue(),
            Fixtures.rewardAccount((int) longVal(in, "rewardAccountFill", 0x77)),
            List.of(Fixtures.hash28((int) longVal(in, "ownerFill", 0x77))),
            strings(list(in, "relays")));
    LedgerProjection ledger = new LedgerProjection();
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0x10, List.of(reg))))));
    OptionalLong retire = optLong(in, "retireEpoch");
    if (retire.isPresent()) {
      ledger.apply(
          new IngestBlock(
              Fixtures.point(200, 0xB2),
              2,
              List.of(
                  Fixtures.btxStateEvents(
                      Fixtures.txCerts(
                          0x20, List.of(new Cert.PoolRetire(poolId, retire.getAsLong())))))));
    }
    List<Object> delegators = list(in, "delegatorFills");
    if (!delegators.isEmpty()) {
      List<Cert> delegs = new ArrayList<>();
      for (Object o : delegators) {
        delegs.add(
            new Cert.DelegStaking(
                Credential.keyHash(Fixtures.hash28(((BigDecimal) o).intValueExact())),
                new Cert.Delegatee.Stake(poolId)));
      }
      ledger.apply(
          new IngestBlock(
              Fixtures.point(300, 0xC3),
              3,
              List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0x30, delegs)))));
    }
    return new ScanPoolApi(ledger, null).pool(poolId).orElseThrow();
  }

  // ---- asset -----------------------------------------------------------------------------------

  private static String asset(Map<String, Object> in) {
    AssetId id = Fixtures.asset((int) longVal(in, "policyFill", 0x0a), str(in, "assetName"));
    long qty = longVal(in, "mintQuantity", 0);
    byte[] addr =
        Fixtures.baseAddress(
            (int) longVal(in, "addrPaymentFill", 0x03), (int) longVal(in, "addrStakeFill", 0x04));
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(longVal(in, "slot", 100), 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(Fixtures.assetOut(addr, 2_000_000L, Fixtures.oneAsset(id, qty))),
                        Fixtures.oneAsset(id, qty))))));
    return new ScanAssetApi(index).asset(KalxasFixtures.asset(id));
  }

  // ---- reward account --------------------------------------------------------------------------

  private static String account(Map<String, Object> in) {
    int stakeFill = (int) longVal(in, "stakeFill", 0x99);
    boolean isScript = bool(in, "isScript", false);
    byte[] hash = Fixtures.hash28(stakeFill);
    Credential cred = isScript ? Credential.scriptHash(hash) : Credential.keyHash(hash);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) (isScript ? 0xF0 : 0xE0);
    System.arraycopy(hash, 0, rewardAccount, 1, 28);
    LedgerProjection ledger = new LedgerProjection();
    OptionalLong pool = optLong(in, "delegatedToPoolFill");
    if (pool.isPresent()) {
      byte[] poolId = Fixtures.hash28((int) pool.getAsLong());
      ledger.apply(
          new IngestBlock(
              Fixtures.point(100, 0xA1),
              1,
              List.of(
                  Fixtures.btxStateEvents(
                      Fixtures.txCerts(
                          0x10,
                          List.of(
                              new Cert.DelegStaking(cred, new Cert.Delegatee.Stake(poolId))))))));
    }
    return new ScanAccountApi(ledger, null).account(rewardAccount);
  }

  // ---- governance ------------------------------------------------------------------------------

  private static String govAction(Map<String, Object> in) {
    LedgerProjection ledger = new LedgerProjection();
    String anchorUrl = str(in, "anchorUrl");
    Optional<Cert.Anchor> anchor =
        anchorUrl == null
            ? Optional.empty()
            : Optional.of(
                new Cert.Anchor(
                    anchorUrl, Fixtures.hash32((int) longVal(in, "anchorHashFill", 0x77))));
    ProposalProcedure prop =
        new ProposalProcedure(
            longVal(in, "deposit", 0),
            Fixtures.bytes(29, (int) longVal(in, "rewardAccountFill", 0xE0)),
            new GovAction.InfoAction(),
            anchor);
    Transaction propTx = Fixtures.txGov(0x30, new TxGovernance(List.of(prop), Map.of()));
    ledger.apply(
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btxStateEvents(propTx))));
    var projectedAction = ledger.governance().tabledProposals().keySet().iterator().next();
    GovActionId action = new GovActionId(projectedAction.txId(), projectedAction.index());
    Map<Voter, Map<GovActionId, Vote>> votes = new LinkedHashMap<>();
    votes.put(
        new Voter(Role.DREP_KEY, Fixtures.hash28((int) longVal(in, "drepFill", 0x44))),
        Map.of(action, Vote.valueOf(str(in, "drepVote"))));
    votes.put(
        new Voter(Role.POOL_KEY, Fixtures.hash28((int) longVal(in, "poolFill", 0x0b))),
        Map.of(action, Vote.valueOf(str(in, "poolVote"))));
    ledger.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txGov(0x31, new TxGovernance(List.of(), votes))))));
    return new ScanGovApi(ledger)
        .action(
            new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId(
                action.txId(), action.index()))
        .orElseThrow();
  }

  private static String drep(Map<String, Object> in) {
    boolean isScript = bool(in, "isScript", false);
    byte[] hash = Fixtures.hash28((int) longVal(in, "drepFill", 0x44));
    Credential cred = isScript ? Credential.scriptHash(hash) : Credential.keyHash(hash);
    String anchorUrl = str(in, "anchorUrl");
    Optional<Cert.Anchor> anchor =
        anchorUrl == null
            ? Optional.empty()
            : Optional.of(
                new Cert.Anchor(
                    anchorUrl, Fixtures.hash32((int) longVal(in, "anchorHashFill", 0x66))));
    LedgerProjection ledger = new LedgerProjection();
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10,
                        List.of(new Cert.RegDRep(cred, longVal(in, "deposit", 0), anchor)))))));
    // A tabled action + this DRep's YES vote, so the drep page's votes[] is non-empty.
    Transaction propTx =
        Fixtures.txGov(
            0x30,
            new TxGovernance(
                List.of(
                    new ProposalProcedure(
                        0L,
                        Fixtures.bytes(29, 0xE0),
                        new GovAction.InfoAction(),
                        Optional.empty())),
                Map.of()));
    ledger.apply(
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btxStateEvents(propTx))));
    var projectedAction = ledger.governance().tabledProposals().keySet().iterator().next();
    GovActionId action = new GovActionId(projectedAction.txId(), projectedAction.index());
    Role role = isScript ? Role.DREP_SCRIPT : Role.DREP_KEY;
    Map<Voter, Map<GovActionId, Vote>> votes =
        Map.of(new Voter(role, hash), Map.of(action, Vote.YES));
    ledger.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txGov(0x31, new TxGovernance(List.of(), votes))))));
    return new ScanGovApi(ledger).drep(Fixtures.registryCredential(cred)).orElseThrow();
  }

  // ---- network ---------------------------------------------------------------------------------

  private static String networkParams(Map<String, Object> in) {
    boolean complete = bool(in, "complete", true);
    Map<String, Object> p = obj(in, "params");
    ProtocolView view =
        new ProtocolView(
            new ProtocolIdentity("CONWAY", new byte[32], complete),
            longVal(p, "minFeeA", 0),
            longVal(p, "minFeeB", 0),
            longVal(p, "keyDeposit", 0),
            longVal(p, "poolDeposit", 0),
            longVal(p, "maxTxSize", 0),
            complete ? longVal(p, "coinsPerUtxoByte", 0) : null,
            complete ? longVal(p, "collateralPercentage", 0) : null,
            complete ? longVal(p, "maxValSize", 0) : null,
            complete ? longVal(p, "maxCollateralInputs", 0) : null,
            complete ? rational(longVal(p, "priceMemNum", 0), longVal(p, "priceMemDen", 1)) : null,
            complete
                ? rational(longVal(p, "priceStepsNum", 0), longVal(p, "priceStepsDen", 1))
                : null,
            complete ? longVal(p, "govActionDeposit", 0) : null,
            OptionalLong.empty());
    return ScanNetworkApi.protocolOnly(view).protocolParameters();
  }

  private static RationalView rational(long numerator, long denominator) {
    return new RationalView(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }

  private static String networkState(Map<String, Object> in) {
    return new ScanNetworkApi(null).state(); // no accounting ⇒ pots stubbed, stale:false
  }

  // ---- epoch -----------------------------------------------------------------------------------

  private static String epoch(Map<String, Object> in) {
    long query = longVal(in, "query", 0);
    if (!"markStake".equals(str(in, "scenario"))) {
      return new ScanEpochApi(null).epoch(query); // no accounting ⇒ live stake stubbed
    }
    // A minimal public accounting provider: fund, register and delegate, then freeze σ into the
    // mark by crossing an epoch boundary.
    byte[] poolId = Fixtures.hash28((int) longVal(in, "poolFill", 0x0b));
    byte[] delegator = Fixtures.hash28((int) longVal(in, "delegatorFill", 0x99));
    long coin = longVal(in, "coin", 0);
    long seedEpoch = longVal(in, "seedEpoch", 300);
    LedgerAccountingProjection proj = freshAccounting();
    long seedSlot = seedEpoch * SLOTS_PER_EPOCH;
    proj.apply(produceBlock(0L, 0xA1, 0, delegator, coin, 0));
    int[] preConwayMajors = {2, 3, 4, 5, 7, 9};
    for (int i = 0; i < preConwayMajors.length; i++) {
      proj.apply(
          new IngestBlock(
              new IndexPoint((i + 1L) * SLOTS_PER_EPOCH, Fixtures.hash32(0xA2 + i)),
              i + 1L,
              List.of(),
              preConwayMajors[i],
              0));
    }
    Credential credential = Credential.keyHash(delegator);
    Cert.PoolRegister registration =
        new Cert.PoolRegister(
            poolId,
            Fixtures.hash32(0x0c),
            null,
            1_000L,
            340L,
            0.03,
            Fixtures.rewardAccount((int) longVal(in, "delegatorFill", 0x99)),
            List.of(),
            List.of());
    List<Cert> certificates =
        List.of(
            new Cert.RegStaking(credential, OptionalLong.empty()),
            registration,
            new Cert.DelegStaking(credential, new Cert.Delegatee.Stake(poolId)));
    proj.apply(
        new IngestBlock(
            new IndexPoint(seedSlot + 1L, Fixtures.hash32(0xA8)),
            7L,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0xD2, certificates))),
            9,
            0));
    proj.apply(
        produceBlock(
            (seedEpoch + 1) * SLOTS_PER_EPOCH, 0xB1, 8, null, 0, 9)); // boundary tick freezes σ
    return new ScanEpochApi(proj).epoch(query);
  }

  private static LedgerAccountingProjection freshAccounting() {
    var schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, SLOTS_PER_EPOCH, SLOTS_PER_EPOCH);
    var inputs =
        new LedgerAccountingProvider.GenesisInputs(
            BYRON_GENESIS,
            resource("/genesis/preview-shelley-genesis.json"),
            resource("/genesis/preview-alonzo-genesis.json"),
            resource("/genesis/preview-conway-genesis.json"),
            schedule);
    var configuration =
        new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, SLOTS_PER_EPOCH, 8);
    var identity = LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    return new LedgerAccountingProjection(
        LedgerAccountingProvider.fromGenesis(identity, configuration, inputs),
        slot -> slot / SLOTS_PER_EPOCH,
        8);
  }

  private static String resource(String name) {
    try (var in = ScanGoldenScenario.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalStateException("cannot read test resource " + name, failure);
    }
  }

  private static IngestBlock produceBlock(
      long slot, int hashByte, long blockNo, byte[] stakeHash28, long coin, int protocolMajor) {
    List<ConwayBlockBody.BlockTransaction> txs = new ArrayList<>();
    if (stakeHash28 != null) {
      Transaction tx =
          new Transaction(
              Fixtures.hash32(0xD1),
              List.of(new Transaction.Input(HEX.parseHex(BYRON_GENESIS_TX_ID), 0L)),
              List.of(
                  new Transaction.Output(baseWithStake(stakeHash28), Transaction.Value.ada(coin))),
              0L);
      txs.add(
          new ConwayBlockBody.BlockTransaction(
              tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true));
    }
    return new IngestBlock(
        new IndexPoint(slot, Fixtures.hash32(hashByte)), blockNo, txs, protocolMajor, 0);
  }

  /** A 57-byte base address whose stake half is {@code stakeHash28} (payment half fixed). */
  private static byte[] baseWithStake(byte[] stakeHash28) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    java.util.Arrays.fill(a, 1, 29, (byte) 0x11);
    System.arraycopy(stakeHash28, 0, a, 29, 28);
    return a;
  }

  // ---- shared value builders -------------------------------------------------------------------

  private static Transaction.Value value(Map<String, Object> out) {
    long coin = longVal(out, "coin", 0);
    List<Object> assets = list(out, "assets");
    return assets.isEmpty()
        ? Transaction.Value.ada(coin)
        : new Transaction.Value(coin, multiAsset(assets));
  }

  private static MultiAsset multiAsset(List<Object> tokens) {
    if (tokens.isEmpty()) {
      return MultiAsset.EMPTY;
    }
    Map<AssetId, java.math.BigInteger> m = new LinkedHashMap<>();
    for (Object o : tokens) {
      Map<String, Object> tk = asObj(o);
      byte[] policy = Fixtures.hash28((int) longVal(tk, "policyFill", 0x0a));
      byte[] name = HEX.parseHex(str(tk, "assetName"));
      m.put(new AssetId(policy, name), java.math.BigInteger.valueOf(longVal(tk, "quantity", 0)));
    }
    return new MultiAsset(m);
  }

  // ---- typed accessors over the parsed input map -----------------------------------------------

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asObj(Object o) {
    return (Map<String, Object>) o;
  }

  private static Map<String, Object> obj(Map<String, Object> in, String key) {
    Object o = in.get(key);
    return o == null || o == MiniJson.NULL ? Map.of() : asObj(o);
  }

  @SuppressWarnings("unchecked")
  private static List<Object> list(Map<String, Object> in, String key) {
    Object o = in.get(key);
    return o == null || o == MiniJson.NULL ? List.of() : (List<Object>) o;
  }

  private static List<String> strings(List<Object> list) {
    List<String> s = new ArrayList<>();
    for (Object o : list) {
      s.add((String) o);
    }
    return s;
  }

  private static String str(Map<String, Object> in, String key) {
    Object o = in.get(key);
    return o == null || o == MiniJson.NULL ? null : (String) o;
  }

  private static long longVal(Map<String, Object> in, String key, long def) {
    Object o = in.get(key);
    return o == null || o == MiniJson.NULL ? def : ((BigDecimal) o).longValueExact();
  }

  private static boolean bool(Map<String, Object> in, String key, boolean def) {
    Object o = in.get(key);
    return o == null || o == MiniJson.NULL ? def : (Boolean) o;
  }

  private static OptionalLong optLong(Map<String, Object> in, String key) {
    Object o = in.get(key);
    return o == null || o == MiniJson.NULL
        ? OptionalLong.empty()
        : OptionalLong.of(((BigDecimal) o).longValueExact());
  }

  // (byte-fill accessors below)

  /** {@code <base>Fill} (byte-fill) or {@code <base>Hex} (raw hex) → bytes, or {@code def}. */
  private static byte[] bytesOr(Map<String, Object> in, String base, int len, byte[] def) {
    Object fill = in.get(base + "Fill");
    if (fill != null && fill != MiniJson.NULL) {
      return Fixtures.bytes(len, ((BigDecimal) fill).intValueExact());
    }
    Object hex = in.get(base + "Hex");
    if (hex != null && hex != MiniJson.NULL) {
      return HEX.parseHex((String) hex);
    }
    // A bare `<base>` numeric fill is also accepted (the common form in the corpus).
    Object bare = in.get(base);
    if (bare instanceof BigDecimal b) {
      return Fixtures.bytes(len, b.intValueExact());
    }
    return def;
  }

  private static byte[] bytesReq(Map<String, Object> in, String base, int len) {
    byte[] b = bytesOr(in, base, len, null);
    if (b == null) {
      throw new IllegalArgumentException("missing required bytes field: " + base + "(Fill|Hex)");
    }
    return b;
  }
}
