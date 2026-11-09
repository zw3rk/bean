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
package com.zw3rk.bean.testkit.ledgerrules;

import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Account;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Bound;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Committee;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.DRep;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.DRepThresholds;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.DecodingFailure;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Era;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.EraHistory;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.ExPrices;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.ExUnits;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Expected;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Fail;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.InitialState;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.MinFeeRefScripts;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Params;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Pass;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.PlutusCostModels;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Point;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.PoolThresholds;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Proposal;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.ProposalId;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.ProtocolVersion;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Ratio;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Utxo;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Loads pragma ledger-rules fixtures. The reader is strict: every key the schema requires must be
 * present with the right type and range, and a key the schema does not know is a {@link
 * FixtureFormatException}. Hex is decoded case-insensitively (some fixtures use upper case).
 */
public final class FixtureLoader {

  private static final Pattern NETWORK = Pattern.compile("mainnet|preprod|preview|testnet_[0-9]+");
  private static final Pattern PROPOSAL_KIND =
      Pattern.compile(
          "ProtocolParameters(\\(security-group\\))?|HardFork\\([0-9]+\\.[0-9]+\\)"
              + "|ConstitutionalCommittee|Constitution|Orphan|Information|TreasuryWithdrawals");
  private static final Set<String> ERA_NAMES =
      Set.of("Byron", "Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway");
  private static final Set<String> ROOT_KEYS =
      Set.of("protocol_parameters", "hard_fork", "constitutional_committee", "constitution");
  private static final int U16 = 65535;
  private static final int HASH28 = 28;
  private static final int HASH32 = 32;

  private FixtureLoader() {}

  /** Every scenario under {@code root/scenarios}, sorted by id; ids must be unique. */
  public static List<LedgerFixture> loadAll(Path root) {
    List<LedgerFixture> out = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (Path f : FixtureRoot.scenarioFiles(root)) {
      LedgerFixture fx = load(root, f);
      if (!seen.add(fx.id())) {
        throw new FixtureFormatException(fx.id(), "duplicate fixture id");
      }
      out.add(fx);
    }
    return out;
  }

  /** Load one scenario file; shared documents are resolved against {@code root}. */
  public static LedgerFixture load(Path root, Path file) {
    String id = FixtureRoot.idOf(file);
    String text;
    try {
      text = Files.readString(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new FixtureFormatException(id, "cannot read " + file, e);
    }
    return parse(id, text, root);
  }

  /**
   * Parse fixture JSON {@code text} as fixture {@code id}; {@code $ref}s resolve against {@code
   * root} and, when present, the pinned Amaru checkout beside it ({@link FixtureRoot#refRoots}).
   */
  public static LedgerFixture parse(String id, String text, Path root) {
    Object doc;
    try {
      doc = Json.parse(text);
    } catch (IllegalArgumentException e) {
      throw new FixtureFormatException(id, "invalid JSON: " + e.getMessage(), e);
    }
    Node top = Node.of(id, "$", doc);
    String title = top.optStr("title");
    String description = top.optStr("description");
    String category = top.optStr("category");
    String network = top.str("network");
    if (!NETWORK.matcher(network).matches()) {
      throw top.fail("network", "not one of mainnet|preprod|preview|testnet_<n>: " + network);
    }
    List<Path> roots = FixtureRoot.refRoots(root);
    Refs.Resolved eh = Refs.resolve(id, "era_history", top.required("era_history"), roots);
    EraHistory eraHistory = eraHistory(Node.of(id, "era_history", eh.doc()));
    Refs.Resolved pp =
        Refs.resolve(id, "protocol_parameters", top.required("protocol_parameters"), roots);
    Params params = params(Node.of(id, "protocol_parameters", pp.doc()));
    InitialState state = initialState(top.obj("initial_state"));
    Point point = point(top.obj("point"));
    byte[] tx = top.hex("transaction", -1);
    Expected expected = expected(top, id);
    top.done();
    return new LedgerFixture(
        id,
        title,
        description,
        category,
        network,
        eraHistory,
        eh.ref(),
        eh.overriddenKeys(),
        params,
        pp.ref(),
        pp.overriddenKeys(),
        state,
        point,
        tx,
        expected);
  }

  // ---- expected ----

  private static Expected expected(Node top, String id) {
    Object o = top.required("expected");
    if (o instanceof String s) {
      if (s.equals("Pass")) {
        return new Pass();
      }
      throw top.fail("expected", "unknown string '" + s + "'");
    }
    Node e = Node.of(id, "$.expected", o);
    if (e.hasKey("decoding_failure")) {
      if (!Boolean.TRUE.equals(e.raw("decoding_failure"))) {
        throw e.fail("decoding_failure", "must be true");
      }
      e.done();
      return new DecodingFailure();
    }
    String predicate = e.str("predicate");
    String description = e.optStr("description");
    if (description != null
        && !description.equals("PassedUnexpectedly")
        && !description.equals("FailedUnexpectedly")) {
      throw e.fail("description", "not PassedUnexpectedly|FailedUnexpectedly: " + description);
    }
    if (predicate.equals("ValidationTagMismatch") && description == null) {
      throw e.fail("description", "required for ValidationTagMismatch");
    }
    e.done();
    return new Fail(predicate, description);
  }

  // ---- point ----

  private static Point point(Node n) {
    Point p = new Point(n.u("slot"), n.u("transaction_index"));
    n.done();
    return p;
  }

  // ---- era history ----

  private static EraHistory eraHistory(Node n) {
    long window = n.u("stability_window");
    List<Object> raw = n.arr("eras");
    if (raw.isEmpty()) {
      throw n.fail("eras", "must name at least one era");
    }
    List<Era> eras = new ArrayList<>();
    for (int i = 0; i < raw.size(); i++) {
      Node e = n.element("eras", i, raw.get(i));
      Bound start = bound(e.obj("start"));
      Node endNode = e.optObj("end");
      Bound end = endNode == null ? null : bound(endNode);
      Node p = e.obj("params");
      long size = p.u("epoch_size_slots");
      long slotLen = p.u("slot_length");
      String name = p.str("era_name");
      if (size < 1 || slotLen < 1) {
        throw p.fail(null, "epoch_size_slots and slot_length must be at least 1");
      }
      if (!ERA_NAMES.contains(name)) {
        throw p.fail("era_name", "unknown era " + name);
      }
      p.done();
      e.done();
      eras.add(new Era(start, end, size, slotLen, name));
    }
    for (int i = 0; i + 1 < eras.size(); i++) {
      Bound end = eras.get(i).end();
      Bound next = eras.get(i + 1).start();
      if (end == null || end.slot() != next.slot() || end.epoch() != next.epoch()) {
        throw n.fail("eras", "era " + i + " does not end where era " + (i + 1) + " starts");
      }
    }
    n.done();
    return new EraHistory(window, List.copyOf(eras));
  }

  private static Bound bound(Node n) {
    Bound b = new Bound(n.u("time"), n.u("slot"), n.u("epoch"));
    n.done();
    return b;
  }

  // ---- protocol parameters ----

  private static Ratio ratio(Node parent, String key) {
    Node n = parent.obj(key);
    long num = n.u("numerator");
    long den = n.u("denominator");
    if (den < 1) {
      throw n.fail("denominator", "must be at least 1");
    }
    n.done();
    return new Ratio(num, den);
  }

  private static ExUnits exUnits(Node parent, String key) {
    Node n = parent.obj(key);
    ExUnits u = new ExUnits(n.u("mem"), n.u("steps"));
    n.done();
    return u;
  }

  private static long[] costVector(Node parent, String key) {
    Object o = parent.raw(key);
    if (o == null) {
      return null;
    }
    if (!(o instanceof List<?> l)) {
      throw parent.fail(key, "expected an array of integers");
    }
    long[] v = new long[l.size()];
    for (int i = 0; i < v.length; i++) {
      Object x = l.get(i);
      if (x instanceof Long n) {
        v[i] = n;
      } else if (x instanceof BigInteger) {
        throw parent.fail(key + "[" + i + "]", "integer does not fit in 64 bits");
      } else {
        throw parent.fail(key + "[" + i + "]", "expected an integer");
      }
    }
    return v;
  }

  private static Params params(Node n) {
    Node mf = n.obj("min_fee_reference_scripts");
    MinFeeRefScripts refScripts =
        new MinFeeRefScripts(mf.u("range"), ratio(mf, "base"), ratio(mf, "multiplier"));
    mf.done();
    Node cm = n.obj("plutus_cost_models");
    PlutusCostModels models =
        new PlutusCostModels(
            costVector(cm, "plutus_v1"), costVector(cm, "plutus_v2"), costVector(cm, "plutus_v3"));
    cm.done();
    Node pr = n.obj("script_execution_prices");
    ExPrices prices = new ExPrices(ratio(pr, "mem_price"), ratio(pr, "step_price"));
    pr.done();
    Node pt = n.obj("stake_pool_voting_thresholds");
    PoolThresholds poolT =
        new PoolThresholds(
            ratio(pt, "motion_no_confidence"),
            ratio(pt, "committee_normal"),
            ratio(pt, "committee_no_confidence"),
            ratio(pt, "hard_fork_initiation"),
            ratio(pt, "security_voting_threshold"));
    pt.done();
    Node dt = n.obj("delegate_representative_voting_thresholds");
    DRepThresholds drepT =
        new DRepThresholds(
            ratio(dt, "motion_no_confidence"),
            ratio(dt, "committee_normal"),
            ratio(dt, "committee_no_confidence"),
            ratio(dt, "update_constitution"),
            ratio(dt, "hard_fork_initiation"),
            ratio(dt, "pp_network_group"),
            ratio(dt, "pp_economic_group"),
            ratio(dt, "pp_technical_group"),
            ratio(dt, "pp_governance_group"),
            ratio(dt, "treasury_withdrawal"));
    dt.done();
    Node ver = n.obj("version");
    ProtocolVersion version = new ProtocolVersion(ver.u("major"), ver.u("minor"));
    ver.done();
    Params p =
        new Params(
            n.u("min_fee_coefficient"),
            n.u("min_fee_constant"),
            refScripts,
            n.u("min_utxo_deposit_coefficient"),
            n.optU("min_utxo_deposit_constant"),
            n.u("max_block_body_size"),
            n.u("max_block_header_size", U16),
            n.u("max_transaction_size"),
            n.u("max_value_size"),
            n.u("max_reference_scripts_size"),
            n.u("stake_credential_deposit"),
            n.u("stake_pool_deposit"),
            n.u("stake_pool_retirement_epoch_bound"),
            ratio(n, "stake_pool_pledge_influence"),
            n.u("min_stake_pool_cost"),
            n.u("desired_number_of_stake_pools", U16),
            ratio(n, "monetary_expansion"),
            ratio(n, "treasury_expansion"),
            n.u("collateral_percentage", U16),
            n.u("max_collateral_inputs", U16),
            models,
            prices,
            exUnits(n, "max_execution_units_per_transaction"),
            exUnits(n, "max_execution_units_per_block"),
            poolT,
            n.u("constitutional_committee_min_size", U16),
            n.u("constitutional_committee_max_term_length"),
            n.u("governance_action_lifetime"),
            n.u("governance_action_deposit"),
            drepT,
            n.u("delegate_representative_deposit"),
            n.u("delegate_representative_max_idle_time"),
            version);
    n.done();
    return p;
  }

  // ---- initial state ----

  private static InitialState initialState(Node n) {
    List<Utxo> utxo = new ArrayList<>();
    List<Object> raw = n.arr("utxo");
    for (int i = 0; i < raw.size(); i++) {
      Node u = n.element("utxo", i, raw.get(i));
      utxo.add(new Utxo(u.hex("input", -1), u.hex("output", -1)));
      u.done();
    }
    List<byte[]> pools = new ArrayList<>();
    raw = n.arr("pools");
    for (int i = 0; i < raw.size(); i++) {
      pools.add(n.hexOf("pools[" + i + "]", raw.get(i), HASH28));
    }
    List<Account> accounts = new ArrayList<>();
    raw = n.arr("accounts");
    for (int i = 0; i < raw.size(); i++) {
      accounts.add(account(n.element("accounts", i, raw.get(i))));
    }
    List<DRep> dreps = new ArrayList<>();
    raw = n.arr("dreps");
    for (int i = 0; i < raw.size(); i++) {
      Node d = n.element("dreps", i, raw.get(i));
      byte[] cred = d.hex("credential", -1);
      long deposit = d.u("deposit");
      certPointer(d.obj("registered_at"));
      dreps.add(new DRep(cred, deposit, d.u("valid_until")));
      d.done();
    }
    List<Committee> committee = new ArrayList<>();
    raw = n.arr("committee");
    for (int i = 0; i < raw.size(); i++) {
      committee.add(member(n.element("committee", i, raw.get(i))));
    }
    List<Proposal> proposals = new ArrayList<>();
    raw = n.arr("proposals");
    for (int i = 0; i < raw.size(); i++) {
      proposals.add(proposal(n, i, raw.get(i)));
    }
    Map<String, ProposalId> roots = new LinkedHashMap<>();
    Node rn = n.optObj("proposals_roots");
    if (rn != null) {
      for (String k : ROOT_KEYS) {
        Node r = rn.optObj(k);
        if (r != null) {
          roots.put(k, proposalId(r));
        }
      }
      rn.done();
    }
    OptionalLong dormant = OptionalLong.empty();
    Node ga = n.optObj("governance_activity");
    if (ga != null) {
      dormant = OptionalLong.of(ga.u("consecutive_dormant_epochs"));
      ga.done();
    }
    long treasury = 0;
    long reserves = 0;
    Node pots = n.optObj("pots");
    if (pots != null) {
      treasury = pots.uOr("treasury", 0);
      reserves = pots.uOr("reserves", 0);
      pots.done();
    }
    byte[] guardrail = n.optHex("guardrail_script", HASH28);
    n.done();
    return new InitialState(
        List.copyOf(utxo),
        List.copyOf(pools),
        List.copyOf(accounts),
        List.copyOf(dreps),
        List.copyOf(committee),
        List.copyOf(proposals),
        Map.copyOf(roots),
        dormant,
        treasury,
        reserves,
        guardrail);
  }

  private static void certPointer(Node n) {
    Node t = n.obj("transaction");
    t.u("slot");
    t.u("transaction_index");
    t.done();
    n.u("certificate_index");
    n.done();
  }

  private static Account account(Node a) {
    byte[] cred = a.hex("credential", -1);
    long deposit = a.u("deposit");
    long rewards = a.uOr("rewards", 0);
    byte[] pool = null;
    Node p = a.optObj("pool");
    if (p != null) {
      pool = p.hex("id", HASH28);
      certPointer(p.obj("delegated_at"));
      p.done();
    }
    byte[] drep = null;
    Node d = a.optObj("drep");
    if (d != null) {
      drep = d.hex("id", -1);
      certPointer(d.obj("delegated_at"));
      d.done();
    }
    a.done();
    return new Account(cred, deposit, rewards, pool, drep);
  }

  private static Committee member(Node m) {
    byte[] cold = m.hex("cold_credential", -1);
    byte[] hot = null;
    boolean resigned = false;
    Object status = m.raw("status");
    if (status instanceof String s) {
      if (s.equals("resigned")) {
        resigned = true;
      } else {
        hot = m.hexOf("status", s, -1);
      }
    } else if (status != null) {
      throw m.fail("status", "expected a hex string or \"resigned\"");
    }
    OptionalLong validUntil = m.optU("valid_until");
    m.done();
    return new Committee(cold, hot, resigned, validUntil);
  }

  private static ProposalId proposalId(Node n) {
    byte[] tx = n.hex("transaction_id", HASH32);
    long ix = n.u("proposal_index", Integer.MAX_VALUE);
    n.done();
    return new ProposalId(tx, (int) ix);
  }

  private static Proposal proposal(Node parent, int i, Object o) {
    if (!(o instanceof List<?> l) || l.size() != 3) {
      throw parent.fail("proposals[" + i + "]", "expected a [id, kind, expiresAfter] triple");
    }
    ProposalId id = proposalId(parent.element("proposals", i, l.get(0)));
    if (!(l.get(1) instanceof String kind) || !PROPOSAL_KIND.matcher(kind).matches()) {
      throw parent.fail("proposals[" + i + "][1]", "not a proposal kind: " + l.get(1));
    }
    long expires = parent.toU("proposals[" + i + "][2]", l.get(2), Long.MAX_VALUE);
    return new Proposal(id, kind, expires);
  }
}
