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
import com.zw3rk.bean.index.LedgerGovernanceEvents;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.LedgerStateEvents;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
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
    for (Map.Entry<String, Anchor> e : projection.poolAnchors().entrySet()) {
      Anchor ref = e.getValue();
      out.add(new MetadataArchive.AnchorRecord(network, "pool", e.getKey(), ref.url(), ref.hash()));
    }
    return out;
  }

  /** Metadata anchors introduced by the valid transactions in one block. */
  public static List<MetadataArchive.AnchorRecord> blockAnchors(IngestBlock block, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    for (int i = 0; i < block.transactions().size(); i++) {
      var btx = block.transactions().get(i);
      if (!btx.transaction().phase2Valid()) {
        continue;
      }
      LedgerStateEvents.project(block, i)
          .ifPresent(events -> collectCertificateAnchors(out, events, network));
      LedgerGovernanceEvents.project(block, i)
          .ifPresent(governance -> collectGovernanceAnchors(out, governance, network));
    }
    return out;
  }

  private static void collectCertificateAnchors(
      List<MetadataArchive.AnchorRecord> out,
      LedgerStateEventProjection.Events events,
      String network) {
    for (var event : events.registrationAnchors()) {
      switch (event) {
        case LedgerStateEventProjection.PoolRegistered registration ->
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
                                anchor.hash())));
        case LedgerStateEventProjection.DRepRegistered registration ->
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
                                anchor.hash())));
      }
    }
  }

  private static void collectGovernanceAnchors(
      List<MetadataArchive.AnchorRecord> out,
      LedgerGovernanceProjection.TransactionGovernance governance,
      String network) {
    governance
        .anchorEvents()
        .forEach(
            event -> {
              String kind;
              String subject;
              Anchor anchor;
              switch (event) {
                case LedgerGovernanceProjection.ProposalAnchor proposal -> {
                  kind = "gov_action";
                  subject = actionSubject(proposal.actionId());
                  anchor = proposal.anchor();
                }
                case LedgerGovernanceProjection.ConstitutionAnchor constitution -> {
                  kind = "constitution";
                  subject = actionSubject(constitution.actionId());
                  anchor = constitution.anchor();
                }
                case LedgerGovernanceProjection.VoteAnchor vote -> {
                  kind = "vote";
                  subject =
                      HexFormat.of().formatHex(vote.voter().hash())
                          + "@"
                          + actionSubject(vote.actionId());
                  anchor = vote.anchor();
                }
              }
              out.add(
                  new MetadataArchive.AnchorRecord(
                      network, kind, subject, anchor.url(), anchor.hash()));
            });
  }

  private static String actionSubject(LedgerGovernanceProjection.ActionId id) {
    return HexFormat.of().formatHex(id.txId()) + "#" + id.index();
  }

  /** Every registered DRep's metadata anchor as an archive record for {@code network}. */
  public static List<MetadataArchive.AnchorRecord> drepAnchors(
      LedgerProjection projection, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    for (Map.Entry<Credential, Anchor> e : projection.drepAnchors().entrySet()) {
      Credential cred = e.getKey();
      Anchor anchor = e.getValue();
      out.add(
          new MetadataArchive.AnchorRecord(
              network, "drep", credentialSubject(cred), anchor.url(), anchor.hash()));
    }
    return out;
  }

  private static String credentialSubject(Credential cred) {
    return (cred.script() ? "script:" : "key:") + HexFormat.of().formatHex(cred.hash());
  }

  /**
   * Every governance anchor as an archive record: proposal rationale ({@code gov_action}), the
   * new-constitution document ({@code constitution}), and vote rationale ({@code vote}).
   */
  public static List<MetadataArchive.AnchorRecord> govAnchors(
      LedgerProjection projection, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    projection
        .governanceAnchors()
        .forEach(
            event ->
                out.add(
                    new MetadataArchive.AnchorRecord(
                        network,
                        switch (event.kind()) {
                          case PROPOSAL -> "gov_action";
                          case CONSTITUTION -> "constitution";
                          case VOTE -> "vote";
                        },
                        event.subjectId(),
                        event.anchor().url(),
                        event.anchor().hash())));
    return out;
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
