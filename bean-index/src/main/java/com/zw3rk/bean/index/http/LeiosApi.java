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

import com.zw3rk.bean.index.leios.LeiosDecodeRate;
import com.zw3rk.bean.index.leios.LeiosEb;
import com.zw3rk.bean.index.leios.LeiosEbTxRefs;
import com.zw3rk.bean.index.leios.LeiosFollowerStatus;
import com.zw3rk.bean.index.leios.LeiosIndex;
import com.zw3rk.bean.index.leios.LeiosRbCert;
import com.zw3rk.bean.index.leios.LeiosStats;
import com.zw3rk.bean.index.leios.LeiosVote;
import com.zw3rk.bean.index.leios.VoterParticipation;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Shared JSON rendering for the Leios-specific Ogmios and rich REST surfaces. */
final class LeiosApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LeiosIndex index;

  LeiosApi(LeiosIndex index) {
    this.index = Objects.requireNonNull(index, "index");
  }

  long highWaterSlot() {
    return index.stats().highWaterSlot();
  }

  String endorserBlocksAtSlot(long slot) {
    return ebs(index.ebsAtSlot(slot));
  }

  String endorserBlocksInRange(long fromSlot, long toSlot) {
    return ebs(index.ebsInRange(fromSlot, toSlot));
  }

  Optional<String> endorserBlock(byte[] ebHash) {
    return index.ebByHash(ebHash).map(this::eb);
  }

  String votes(byte[] ebHash) {
    Json.Arr arr = Json.arr();
    for (LeiosVote vote : index.votesByEb(ebHash)) {
      arr.raw(vote(vote));
    }
    return arr.build();
  }

  String voterParticipation(long fromSlot, long toSlot) {
    Json.Arr arr = Json.arr();
    for (VoterParticipation voter : index.voterParticipation(fromSlot, toSlot)) {
      arr.raw(
          Json.obj()
              .str("voter", HEX.formatHex(voter.voter()))
              .num("votes", voter.votes())
              .build());
    }
    return arr.build();
  }

  Optional<String> ebTxRefs(byte[] ebHash) {
    return index.ebTxRefs(ebHash).map(this::txRefs);
  }

  String onchainCerts(long fromSlot, long toSlot) {
    Json.Arr arr = Json.arr();
    for (LeiosRbCert cert : index.rbCertsInRange(fromSlot, toSlot)) {
      arr.raw(rbCert(cert));
    }
    return arr.build();
  }

  Optional<String> onchainCert(byte[] blockHash) {
    return index.rbCertByBlockHash(blockHash).map(this::rbCert);
  }

  String status() {
    LeiosFollowerStatus status = index.followerStatus();
    return Json.obj()
        .bool("enabled", status.enabled())
        .str("state", status.state())
        .num("highWaterSlot", status.highWaterSlot())
        .num("lastReconnectMillis", status.lastReconnectMillis())
        .raw("lastError", status.lastError().map(Json::string).orElse("null"))
        .raw("stats", stats(index.stats()))
        .build();
  }

  private String ebs(List<LeiosEb> ebs) {
    Json.Arr arr = Json.arr();
    for (LeiosEb eb : ebs) {
      arr.raw(eb(eb));
    }
    return arr.build();
  }

  private String eb(LeiosEb eb) {
    Json.Obj out =
        Json.obj()
            .str("hash", HEX.formatHex(eb.ebHash()))
            .num("slot", eb.slot())
            .num("firstSeenSlot", eb.firstSeenSlot())
            .num("txRefCount", eb.txRefCount())
            .num("totalTxBytes", eb.totalTxBytes())
            .str("rawBytes", HEX.formatHex(eb.rawBytes()));
    Optional<LeiosDecodeRate> decodeRate = index.decodeRate(eb.ebHash());
    out.raw("decodeRate", decodeRate.map(this::decodeRate).orElse("null"));
    return out.build();
  }

  private String vote(LeiosVote vote) {
    return Json.obj()
        .str("ebHash", HEX.formatHex(vote.ebHash()))
        .str("voter", HEX.formatHex(vote.voter()))
        .num("slot", vote.slot())
        .str("signature", HEX.formatHex(vote.signature()))
        .str("rawBytes", HEX.formatHex(vote.rawBytes()))
        .build();
  }

  private String txRefs(LeiosEbTxRefs refs) {
    Json.Arr hashes = Json.arr();
    for (byte[] txHash : refs.txHashes()) {
      hashes.str(HEX.formatHex(txHash));
    }
    return Json.obj()
        .str("ebHash", HEX.formatHex(refs.ebHash()))
        .raw("txHashes", hashes.build())
        .build();
  }

  private String decodeRate(LeiosDecodeRate rate) {
    return Json.obj().num("decodedTxs", rate.decodedTxs()).num("totalTxs", rate.totalTxs()).build();
  }

  private String rbCert(LeiosRbCert cert) {
    return Json.obj()
        .num("slot", cert.point().slot())
        .str("blockHash", HEX.formatHex(cert.point().hash()))
        .num("blockNo", cert.blockNo())
        .bool("hasLeiosCert", cert.hasLeiosCert())
        .bool("hasPerasCert", cert.hasPerasCert())
        .raw("leiosCertRaw", bytesOrNull(cert.leiosCertRaw()))
        .raw("perasCertRaw", bytesOrNull(cert.perasCertRaw()))
        .build();
  }

  private static String stats(LeiosStats stats) {
    return Json.obj()
        .num("ebCount", stats.ebCount())
        .num("voteCount", stats.voteCount())
        .num("ebTxRefCount", stats.ebTxRefCount())
        .num("decodeRateCount", stats.decodeRateCount())
        .num("rbCertCount", stats.rbCertCount())
        .num("highWaterSlot", stats.highWaterSlot())
        .build();
  }

  private static String bytesOrNull(Optional<byte[]> bytes) {
    return bytes.map(value -> Json.string(HEX.formatHex(value))).orElse("null");
  }
}
