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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Real-data verification of the snapshot gov-state decoder (increment 6 step 4): decode the actual
 * PreProd e293 snapshot's {@code ConwayGovState} and cross-check against the stock {@code
 * cardano-cli query gov-state} ground truth (14 committee members, threshold 2/3, the van Rossem
 * HardForkInitiation to PV11 among the tabled proposals). Skips unless {@code /tmp/e293-state} (the
 * snapshot's {@code state} file, copied from the soak host) is present — this is a data-gated
 * verification, not a hermetic unit test.
 */
final class GovStateProbeTest {

  private static final Path STATE = Path.of("/tmp/e293-state");

  @Test
  void decodesRealSnapshotGovStateMatchingOracle() throws Exception {
    Assumptions.assumeTrue(
        Files.isRegularFile(STATE), "no /tmp/e293-state — skipping real-data probe");
    byte[] state = Files.readAllBytes(STATE);

    SnapshotGovState gov = SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state));

    // Committee: 14 members, threshold 2/3 (matches `cardano-cli query gov-state`).
    assertEquals(14, gov.committeeMembers().size(), "committee member count");
    assertEquals(0, gov.committeeThreshold().compareTo(Ratio.of(2, 3)), "committee threshold");
    // Members are script credentials (the oracle shows scriptHash-… cold creds).
    assertTrue(
        gov.committeeMembers().keySet().stream().allMatch(Credential::isScript),
        "committee members are script credentials");

    // Proposals: the e293 snapshot tables exactly the two pre-fork proposals, and one is the van
    // Rossem HardForkInitiation to protocol version 11 (the action that enacted at 293→294).
    assertEquals(2, gov.govState().tabledCount(), "tabled proposal count");
    boolean hasVanRossemHardFork =
        gov.govState().tabledProposals().values().stream()
            .map(p -> p.action())
            .anyMatch(
                a ->
                    a instanceof GovAction.HardForkInitiation hf
                        && hf.protocolVersion().major() == 11);
    assertTrue(hasVanRossemHardFork, "the e293 snapshot tables the van Rossem HardForkInitiation");

    // Every tabled proposal carries its expiry epoch + accumulated votes, decoded without error.
    gov.govState()
        .tabledProposals()
        .keySet()
        .forEach(id -> assertTrue(gov.expiresAfter().containsKey(id), "expiry for every proposal"));
    assertEquals(4, gov.roots().size(), "GovRelation has 4 per-purpose roots");
  }

  /**
   * The pre-computed ratification distributions decoded from the real snapshot's pulser ({@code
   * dRepPulsingState}): the DRep stake distribution (with the always-abstain / always-no-confidence
   * pseudo-DReps the oracle's {@code query drep-stake-distribution} shows), the per-DRep expiry,
   * and the per-pool active stake — all internally consistent.
   */
  @Test
  void decodesRealPulserDistributions() throws Exception {
    Assumptions.assumeTrue(
        Files.isRegularFile(STATE), "no /tmp/e293-state — skipping real-data probe");
    SnapshotGovState gov =
        SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(Files.readAllBytes(STATE)));

    // DRep stake distribution: non-empty, positive total, and includes at least one pseudo-DRep
    // (the oracle shows drep-alwaysAbstain + drep-alwaysNoConfidence on PreProd).
    Map<DRep, Long> dRepDistr = gov.dRepDistribution().perDRep();
    assertTrue(!dRepDistr.isEmpty(), "DRep distribution non-empty");
    assertTrue(dRepDistr.values().stream().mapToLong(Long::longValue).sum() > 0, "DRep stake > 0");
    boolean hasPseudo =
        dRepDistr.keySet().stream()
            .anyMatch(d -> d instanceof DRep.Abstain || d instanceof DRep.NoConfidence);
    assertTrue(hasPseudo, "distribution carries an always-abstain/no-confidence pseudo-DRep");

    // Every *credentialed* DRep with stake has an expiry entry (psDRepDistr keys ⊆ psDRepState
    // keys).
    dRepDistr.keySet().stream()
        .filter(d -> d instanceof DRep.Credentialed)
        .map(d -> ((DRep.Credentialed) d).credential())
        .forEach(c -> assertTrue(gov.dRepExpiry().containsKey(c), "expiry for credentialed DRep"));

    // Per-pool active stake: non-empty, positive total.
    assertTrue(!gov.poolStakes().isEmpty(), "pool stake distribution non-empty");
    assertTrue(
        gov.poolStakes().values().stream().mapToLong(Long::longValue).sum() > 0, "pool stake > 0");
  }

  /**
   * The committee hot-credential authorisations decoded from the real snapshot's {@code CertState}
   * {@code VState}, cross-checked for self-consistency with the on-chain fork. The decode is sound
   * — <em>every</em> decoded cold credential is a genuine committee member (a CBOR desync would not
   * yield 11 valid members). The real-data finding: of the 14 elected members only 11 have
   * authorised a hot credential, and their terms are staggered ({@code [229×7, 242×4, 372×3]}), so
   * at epoch 294 only the <b>3</b> members with term 372 are <em>active</em> (term not expired ∧
   * hot credential ∧ not resigned — upstream {@code votingCommitteeThresholdInternal}). With {@code
   * committee_min_size = 3} the committee is therefore exactly healthy — which is precisely why the
   * van Rossem fork could ratify on-chain, and the consistency that validates the decode.
   */
  @Test
  void decodesRealCommitteeAuthorizationsAndBuildsHealthyCommittee() throws Exception {
    Assumptions.assumeTrue(
        Files.isRegularFile(STATE), "no /tmp/e293-state — skipping real-data probe");
    byte[] state = Files.readAllBytes(STATE);
    SnapshotGovState gov = SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state));

    Map<Credential, Optional<Credential>> auths =
        SnapshotGovStateLoader.decodeCommitteeAuthorizations(SnapshotLoader.rawVState(state));
    // Decode soundness: every decoded cold credential is a real committee member (subset).
    assertTrue(
        gov.committeeMembers().keySet().containsAll(auths.keySet()),
        "every authorised cold credential is a committee member");
    long authorised = auths.values().stream().filter(Optional::isPresent).count();
    assertEquals(11, authorised, "11 of 14 committee members are hot-authorised at e293");

    // buildInputs at the boundary epoch (294): a present, healthy committee with 3 active members
    // (the term-372 members), exactly meeting committee_min_size = 3.
    long minSize = SnapshotLoader.loadCommitteeMinSize(SnapshotLoader.rawProtocolParams(state));
    assertEquals(3, minSize, "PreProd committee_min_size");
    Inputs inputs = SnapshotGovStateLoader.buildInputs(
            gov, auths, 294, minSize, GovernanceEnactment.UNBOUNDED_TREASURY);
    assertEquals(14, inputs.committee().members().size(), "14 committee members");
    assertTrue(inputs.committee().elected(), "committee is elected");
    assertTrue(inputs.committee().healthy(), "committee is healthy (active >= committee_min_size)");
    assertEquals(
        3,
        inputs.committee().members().stream().filter(m -> m.active()).count(),
        "3 members (term 372) are active at epoch 294");
  }

  /**
   * End-to-end with real distributions: drive the real e293 DRep/SPO/committee distributions
   * through the enactment engine for the 293→294 boundary and confirm the van Rossem {@code
   * HardForkInitiation} ratifies and enacts protocol version 11. The proposal (with its real {@code
   * prevGovActionId}) and the {@code GovRelation} prev-action chain are real; the votes are
   * synthesised as unanimous Yes from every real voter, so this exercises the threshold/accept path
   * against the genuine stake weights and committee membership (the actual on-chain partial votes
   * are folded in live by the follower, not present in the mid-epoch snapshot).
   */
  @Test
  void enactsVanRossemHardForkWithRealDistributions() throws Exception {
    Assumptions.assumeTrue(
        Files.isRegularFile(STATE), "no /tmp/e293-state — skipping real-data probe");
    byte[] state = Files.readAllBytes(STATE);
    SnapshotGovState gov = SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state));
    Map<Credential, Optional<Credential>> auths =
        SnapshotGovStateLoader.decodeCommitteeAuthorizations(SnapshotLoader.rawVState(state));
    byte[] pparams = SnapshotLoader.rawProtocolParams(state);
    long minSize = SnapshotLoader.loadCommitteeMinSize(pparams);
    long epoch = 294;
    Inputs inputs = SnapshotGovStateLoader.buildInputs(
            gov, auths, epoch, minSize, GovernanceEnactment.UNBOUNDED_TREASURY);

    // Find the van Rossem HardForkInitiation (to PV11) among the tabled proposals.
    GovActionId hfId = null;
    ProposalProcedure hfProc = null;
    for (Map.Entry<GovActionId, ProposalProcedure> e :
        gov.govState().tabledProposals().entrySet()) {
      if (e.getValue().action() instanceof GovAction.HardForkInitiation hf
          && hf.protocolVersion().major() == 11) {
        hfId = e.getKey();
        hfProc = e.getValue();
      }
    }
    assertTrue(hfId != null, "the snapshot tables the van Rossem HardForkInitiation");

    // Synthesise unanimous Yes votes from every real voter, keyed exactly as the tally expects:
    // committee by hot credential, DReps by credential, pools by key-hash.
    Map<Voter, Vote> perVoter = new LinkedHashMap<>();
    for (Optional<Credential> hot : auths.values()) {
      hot.ifPresent(
          c ->
              perVoter.put(
                  new Voter(c.isScript() ? Role.CC_HOT_SCRIPT : Role.CC_HOT_KEY, c.hash()),
                  Vote.YES));
    }
    for (DRep d : gov.dRepDistribution().perDRep().keySet()) {
      if (d instanceof DRep.Credentialed c) {
        Credential cred = c.credential();
        perVoter.put(
            new Voter(cred.isScript() ? Role.DREP_SCRIPT : Role.DREP_KEY, cred.hash()), Vote.YES);
      }
    }
    for (Credential pool : gov.poolStakes().keySet()) {
      perVoter.put(new Voter(Role.POOL_KEY, pool.hash()), Vote.YES);
    }
    Map<GovActionId, Map<Voter, Vote>> votes = new LinkedHashMap<>();
    votes.put(hfId, perVoter);
    GovState forced = GovState.seeded(Map.of(hfId, hfProc), votes);

    RatifyLoop.Outcome outcome =
        GovernanceEnactment.enactForEpoch(forced, pparams, gov.govRelation(), epoch, inputs);

    assertTrue(outcome.enactedIds().contains(hfId), "the hard fork ratifies");
    assertEquals(
        11, Enact.protocolVersionOf(outcome.pparams()).major(), "served PV enacts to major 11");
  }

  /**
   * Hermetic: {@code loadProposalGovActionStatesRaw} captures each {@code GovActionState} from the
   * proposals omap <b>verbatim</b> and in proposal order, keyed by its {@code gasId} — the byte-exact
   * source for the N2C {@code GetProposals} reply (including the {@code gasProposedIn}/{@code
   * gasExpiresAfter} fields the live fold drops). Builds a minimal {@code ConwayGovState} whose
   * proposals = {@code [roots, omap]}.
   */
  @Test
  void loadProposalGovActionStatesRawCapturesVerbatimInOrder() {
    byte[] txA = new byte[28];
    java.util.Arrays.fill(txA, (byte) 0xAA);
    byte[] txB = new byte[28];
    java.util.Arrays.fill(txB, (byte) 0xBB);

    // Two GovActionStates: [gasId, ccVotes{}, drepVotes{}, poolVotes{}, procedure, proposedIn,
    // expiresAfter]. The procedure is a minimal InfoAction proposal_procedure.
    com.zw3rk.bean.cbor.CborWriter govState =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(7); // ConwayGovState
    govState.writeArrayHeader(2); // proposals = [roots, omap]
    govState.writeArrayHeader(4); // roots = 4× StrictMaybe GovActionId
    for (int i = 0; i < 4; i++) {
      govState.writeArrayHeader(0); // SNothing
    }
    govState.writeArrayHeader(2); // omap = [gasA, gasB]
    byte[] gasA = govActionStateBytes(txA, 0, 300, 330);
    byte[] gasB = govActionStateBytes(txB, 1, 301, 331);
    govState.writeEncoded(gasA);
    govState.writeEncoded(gasB);
    // idx 1..6 of ConwayGovState — never reached by the proposals loader, but present for shape.
    for (int i = 1; i < 7; i++) {
      govState.writeArrayHeader(0);
    }

    Map<GovActionId, byte[]> raw =
        SnapshotGovStateLoader.loadProposalGovActionStatesRaw(govState.toByteArray());
    assertEquals(2, raw.size());
    java.util.Iterator<Map.Entry<GovActionId, byte[]>> it = raw.entrySet().iterator();
    Map.Entry<GovActionId, byte[]> first = it.next();
    assertEquals(new GovActionId(txA, 0), first.getKey(), "first key is gasA's gasId, in order");
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        gasA, first.getValue(), "gasA captured verbatim");
    Map.Entry<GovActionId, byte[]> second = it.next();
    assertEquals(new GovActionId(txB, 1), second.getKey());
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        gasB, second.getValue(), "gasB captured verbatim");
  }

  /** A 7-field GovActionState: id, empty cc/drep/pool vote maps, an InfoAction procedure, epochs. */
  private static byte[] govActionStateBytes(byte[] txId, int idx, long proposedIn, long expires) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(7)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(idx) // gasId = [txId, index]
        .writeMapHeader(0) // gasCommitteeVotes {}
        .writeMapHeader(0) // gasDRepVotes {}
        .writeMapHeader(0) // gasStakePoolVotes {}
        .writeArrayHeader(4) // proposal_procedure = [deposit, reward_account, gov_action, anchor]
        .writeUInt(1_000_000)
        .writeBytes(new byte[29]) // reward_account stub
        .writeArrayHeader(1)
        .writeUInt(6) // gov_action = [6] (InfoAction)
        .writeNull() // anchor
        .writeUInt(proposedIn) // gasProposedIn
        .writeUInt(expires) // gasExpiresAfter
        .toByteArray();
  }
}
