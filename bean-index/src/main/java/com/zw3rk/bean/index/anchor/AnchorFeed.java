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
package com.zw3rk.bean.index.anchor;

import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.LedgerStateEvents;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Maps the ledger projection's on-chain anchors into {@link MetadataArchive.AnchorRecord}s for the
 * archive (Workstream E; lode/plan/bean-sentry-enrichment-design.md §E): pool, DRep, and governance
 * (proposal / constitution / vote) anchors. {@link #all} unions every kind for the archive job.
 */
public final class AnchorFeed {

  private AnchorFeed() {}

  /** Every registered pool's metadata anchor as an archive record for {@code network}. */
  public static List<MetadataArchive.AnchorRecord> poolAnchors(
      LedgerProjection projection, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    for (Map.Entry<String, Cert.PoolRegister.MetadataRef> e : projection.poolAnchors().entrySet()) {
      Cert.PoolRegister.MetadataRef ref = e.getValue();
      out.add(new MetadataArchive.AnchorRecord(network, "pool", e.getKey(), ref.url(), ref.hash()));
    }
    return out;
  }

  /** Metadata anchors introduced by the valid transactions in one block. */
  public static List<MetadataArchive.AnchorRecord> blockAnchors(IngestBlock block, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    for (int i = 0; i < block.transactions().size(); i++) {
      var btx = block.transactions().get(i);
      if (!btx.valid()) {
        continue;
      }
      LedgerStateEvents.project(block, i)
          .ifPresent(events -> collectCertificateAnchors(out, events, network));
      collectGovernanceAnchors(out, btx.tx(), network);
    }
    return out;
  }

  private static void collectCertificateAnchors(
      List<MetadataArchive.AnchorRecord> out,
      LedgerStateEventProjection.Events events,
      String network) {
    events.pool().stream()
        .filter(LedgerStateEventProjection.PoolRegistered.class::isInstance)
        .map(LedgerStateEventProjection.PoolRegistered.class::cast)
        .forEach(
            registration ->
                registration
                    .metadata()
                    .ifPresent(
                        anchor ->
                            out.add(
                                new MetadataArchive.AnchorRecord(
                                    network,
                                    "pool",
                                    HexFormat.of().formatHex(registration.pool().id()),
                                    anchor.url(),
                                    anchor.hash()))));
    events.drep().stream()
        .filter(LedgerStateEventProjection.DRepRegistered.class::isInstance)
        .map(LedgerStateEventProjection.DRepRegistered.class::cast)
        .forEach(
            registration ->
                registration
                    .anchor()
                    .ifPresent(
                        anchor ->
                            out.add(
                                new MetadataArchive.AnchorRecord(
                                    network,
                                    "drep",
                                    credentialSubject(registration.credential()),
                                    anchor.url(),
                                    anchor.hash()))));
  }

  private static void collectGovernanceAnchors(
      List<MetadataArchive.AnchorRecord> out, Transaction tx, String network) {
    String txHex = HexFormat.of().formatHex(tx.txId());
    List<Governance.ProposalProcedure> proposals = tx.governance().proposals();
    for (int i = 0; i < proposals.size(); i++) {
      Governance.ProposalProcedure proposal = proposals.get(i);
      String subjectId = txHex + "#" + i;
      proposal
          .anchor()
          .ifPresent(
              anchor ->
                  out.add(
                      new MetadataArchive.AnchorRecord(
                          network, "gov_action", subjectId, anchor.url(), anchor.hash())));
      if (proposal.action() instanceof Governance.GovAction.NewConstitution nc) {
        nc.anchor()
            .ifPresent(
                anchor ->
                    out.add(
                        new MetadataArchive.AnchorRecord(
                            network, "constitution", subjectId, anchor.url(), anchor.hash())));
      }
    }
    tx.governance()
        .voteAnchors()
        .forEach(
            (voter, byAction) -> {
              String voterHex = HexFormat.of().formatHex(voter.hash());
              byAction.forEach(
                  (gid, anchor) ->
                      out.add(
                          new MetadataArchive.AnchorRecord(
                              network,
                              "vote",
                              voterHex
                                  + "@"
                                  + HexFormat.of().formatHex(gid.txId())
                                  + "#"
                                  + gid.index(),
                              anchor.url(),
                              anchor.hash())));
            });
  }

  /** Every registered DRep's metadata anchor as an archive record for {@code network}. */
  public static List<MetadataArchive.AnchorRecord> drepAnchors(
      LedgerProjection projection, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    for (Map.Entry<Credential, Cert.Anchor> e : projection.drepAnchors().entrySet()) {
      Credential cred = e.getKey();
      Cert.Anchor anchor = e.getValue();
      out.add(
          new MetadataArchive.AnchorRecord(
              network, "drep", credentialSubject(cred), anchor.url(), anchor.hash()));
    }
    return out;
  }

  private static String credentialSubject(Credential cred) {
    return (cred.isScript() ? "script:" : "key:") + HexFormat.of().formatHex(cred.hash());
  }

  private static String credentialSubject(LedgerStateEventProjection.Credential cred) {
    return (cred.script() ? "script:" : "key:") + HexFormat.of().formatHex(cred.hash());
  }

  /**
   * Every governance anchor as an archive record: proposal rationale ({@code gov_action}), the
   * new-constitution document ({@code constitution}), and vote rationale ({@code vote}).
   */
  public static List<MetadataArchive.AnchorRecord> govAnchors(
      LedgerProjection projection, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    collect(out, network, "gov_action", projection.proposalAnchors());
    collect(out, network, "constitution", projection.constitutionAnchors());
    collect(out, network, "vote", projection.voteAnchors());
    return out;
  }

  private static void collect(
      List<MetadataArchive.AnchorRecord> out,
      String network,
      String kind,
      Map<String, Cert.Anchor> anchors) {
    anchors.forEach(
        (subject, a) ->
            out.add(new MetadataArchive.AnchorRecord(network, kind, subject, a.url(), a.hash())));
  }

  /** Union of every anchor kind (pool, DRep, governance) — the feed the archive job drains. */
  public static List<MetadataArchive.AnchorRecord> all(
      LedgerProjection projection, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    out.addAll(poolAnchors(projection, network));
    out.addAll(drepAnchors(projection, network));
    out.addAll(govAnchors(projection, network));
    return out;
  }
}
