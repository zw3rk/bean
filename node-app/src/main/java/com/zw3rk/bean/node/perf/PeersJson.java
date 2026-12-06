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
package com.zw3rk.bean.node.perf;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.network.protocols.keepalive.RttTracker;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.CandidateRegistry;
import com.zw3rk.bean.node.ConsumerRegistry;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * {@code /peers} JSON — per-connection detail that Prometheus labels must not carry
 * (BEAN-ADR-20260817-22).
 */
public final class PeersJson {

  public static final String EMPTY = "{\"peers\":[],\"candidates\":[]}";

  private PeersJson() {}

  public static String render(
      ConsumerRegistry consumers,
      RttTracker rtt,
      TxIngestActivity ingest,
      CandidateRegistry candidates) {
    StringBuilder b = new StringBuilder(256);
    b.append("{\"peers\":[");
    Map<String, RttTracker.Sample> rtts =
        rtt == null ? Map.of() : rtt.smoothedAll();
    Map<String, TxIngestActivity.Sample> ingestByPeer = ingestByPeer(ingest);
    boolean first = true;
    if (consumers != null) {
      for (ConsumerRegistry.ConsumerSnapshot s : consumers.snapshot()) {
        if (!first) {
          b.append(',');
        }
        first = false;
        appendPeer(b, s, rtts, ingestByPeer);
      }
    }
    b.append("],\"candidates\":[");
    first = true;
    if (candidates != null) {
      for (Map.Entry<String, SelectView> e : candidates.candidateTips().entrySet()) {
        if (!first) {
          b.append(',');
        }
        first = false;
        appendCandidate(b, e.getKey(), e.getValue(), candidates.fragment(e.getKey()));
      }
    }
    b.append("]}");
    return b.toString();
  }

  private static Map<String, TxIngestActivity.Sample> ingestByPeer(TxIngestActivity ingest) {
    if (ingest == null) {
      return Map.of();
    }
    Map<String, TxIngestActivity.Sample> out = new java.util.LinkedHashMap<>();
    for (TxIngestActivity.Sample s : ingest.samples()) {
      out.putIfAbsent(s.peer(), s);
    }
    return out;
  }

  private static void appendPeer(
      StringBuilder b,
      ConsumerRegistry.ConsumerSnapshot s,
      Map<String, RttTracker.Sample> rtts,
      Map<String, TxIngestActivity.Sample> ingestByPeer) {
    String id = s.id();
    RttTracker.Sample rtt = rtts.get(stripPeerScheme(id));
    // AD68: an accepted connection's ingest sample is keyed by the full consumer id, but a dialled
    // one by its mux label "out host:port" (TxIngestActivity.DIALLED_PREFIXES), not "outbound:...".
    TxIngestActivity.Sample ingest = ingestByPeer.get(id);
    if (ingest == null && id.startsWith("outbound:")) {
      ingest = ingestByPeer.get("out " + stripPeerScheme(id));
    }
    b.append('{');
    field(b, "id", id, true);
    field(b, "dir", direction(id), false);
    b.append(",\"connectedAtMillis\":").append(s.connectedAt().toEpochMilli());
    b.append(",\"requestNextCount\":").append(s.requestNextCount());
    b.append(",\"parked\":").append(s.parked());
    b.append(",\"blocksServed\":").append(s.blocksServed());
    optLong(b, "lastServedSlot", s.lastServedSlot());
    optLong(b, "announceToPullMillis", s.lastAnnounceToPullMillis());
    if (rtt != null) {
      b.append(",\"rttMillis\":").append(rtt.last().toNanos() / 1_000_000.0);
      b.append(",\"rttEwmaMillis\":").append(rtt.smoothed().toNanos() / 1_000_000.0);
    } else {
      b.append(",\"rttMillis\":null,\"rttEwmaMillis\":null");
    }
    if (ingest != null) {
      b.append(",\"ingestIdleSeconds\":").append(ingest.idleMillis() / 1000L);
    } else {
      b.append(",\"ingestIdleSeconds\":null");
    }
    b.append('}');
  }

  private static void appendCandidate(
      StringBuilder b, String peer, SelectView tip, Optional<CandidateFragment> fragment) {
    CandidateFragment.Snapshot snap = fragment.map(CandidateFragment::snapshot).orElse(null);
    b.append('{');
    field(b, "peer", peer, true);
    b.append(",\"tipSlot\":").append(tip.slot());
    b.append(",\"tipBlockNo\":").append(tip.blockNo());
    field(
        b,
        "anchorHash",
        snap == null ? "" : HexFormat.of().formatHex(snap.anchorHash()),
        false);
    b.append(",\"headerCount\":").append(snap == null ? 0 : snap.headers().size());
    b.append('}');
  }

  private static String direction(String id) {
    if (id.startsWith("inbound:")) {
      return "in";
    }
    if (id.startsWith("outbound:") || id.startsWith("relay-egress:")) {
      return "out";
    }
    return "?";
  }

  private static void field(StringBuilder b, String k, String v, boolean first) {
    if (!first) {
      b.append(',');
    }
    b.append('"').append(k).append("\":\"").append(escape(v)).append('"');
  }

  private static void optLong(StringBuilder b, String k, Optional<Long> v) {
    b.append(",\"").append(k).append("\":");
    if (v.isPresent()) {
      b.append(v.get());
    } else {
      b.append("null");
    }
  }

  static String escape(String v) {
    return v.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  /** Same rule as {@code DiffusionWiring.stripPeerScheme}: drop the {@code inbound:}/{@code outbound:} prefix. */
  static String stripPeerScheme(String label) {
    if (label == null) {
      return "";
    }
    int colon = label.indexOf(':');
    return colon < 0 ? label : label.substring(colon + 1);
  }
}
