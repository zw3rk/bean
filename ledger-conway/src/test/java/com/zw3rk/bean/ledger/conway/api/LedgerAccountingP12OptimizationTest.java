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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.lang.reflect.Field;
import java.util.OptionalLong;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * P1-2 optimization equivalence, parity and timing coverage: the settled backfill fast path
 * ({@link LedgerAccountingProvider#applySettled}) against {@link LedgerAccountingProvider#apply},
 * the cached protocol SHA-256, and the single-pass transaction-body decode against the legacy
 * six-decoder bundle.
 */
final class LedgerAccountingP12OptimizationTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  // ---- applySettled vs apply exact equivalence ----------------------------------------------

  @Test
  void settledMatchesLiveAcrossEpochsWithRewardsAndCerts() {
    LedgerAccountingProvider live = rewardProvider();
    LedgerAccountingProvider settled = rewardProvider();
    LedgerAccountingProvider.Point p0 = point(10_000L, 0x35);
    LedgerAccountingProvider.Point p1 = point(10_001L, 0x36);
    LedgerAccountingProvider.Point p2 = point(10_002L, 0x37);
    LedgerAccountingProvider.Point p3 = point(10_003L, 0x38);
    LedgerAccountingProvider.Point p4 = point(10_004L, 0x39);
    List<LedgerAccountingProvider.Block> chain =
        List.of(
            block(0L, null, p0, 42L, 0x7A, List.of(regTx(0x71, 0x7A, 9_000_000L, 170_000L))),
            block(1L, p0, p1, 42L, 0x7A, List.of()),
            block(2L, p1, p2, 43L, 0x7A, List.of()),
            block(3L, p2, p3, 43L, 0x7B, List.of(regTx(0x73, 0x7A, 5_000_000L, 170_000L))),
            block(4L, p3, p4, 44L, 0x7A, List.of()));
    boolean sawBoundary = false;
    boolean sawRewards = false;
    for (LedgerAccountingProvider.Block block : chain) {
      LedgerAccountingProvider.ApplyResult expected = live.apply(block);
      LedgerAccountingProvider.SettledApplyResult actual =
          settled.applySettled(block, List.of(), null);
      assertEquals(
          expected.boundaries(), actual.boundaries(), "boundaries of block " + block.blockNo());
      assertEquals(
          expected.withdrawals(), actual.withdrawals(), "withdrawals of block " + block.blockNo());
      // TransactionView carries exact CBOR bytes (identity-compared by Record.equals), so
      // compare by content: every byte array must match exactly.
      assertDeepEquals(
          expected.transactions(),
          actual.transactions(),
          "transaction views of block " + block.blockNo());
      assertEquals(expected.state(), settled.state(), "state after block " + block.blockNo());
      assertEquals(expected.state().frontier(), settled.frontier());
      assertEquals(expected.state().currentEpoch(), settled.currentEpoch());
      assertEquals(expected.state().era(), settled.era());
      sawBoundary = sawBoundary || !expected.boundaries().isEmpty();
      sawRewards =
          sawRewards
              || expected.boundaries().stream()
                  .anyMatch(boundary -> boundary.completedEpoch().rewardsPaid() > 0);
    }
    assertTrue(sawBoundary, "the chain must cross at least one epoch boundary");
    assertTrue(sawRewards, "the chain must pay at least one reward update");

    // A settled redelivery of the tip is tolerated by (blockNo, point) and refolds nothing.
    LedgerAccountingProvider.SettledApplyResult redelivery =
        settled.applySettled(chain.getLast(), List.of(), null);
    assertTrue(redelivery.boundaries().isEmpty());
    assertTrue(redelivery.withdrawals().isEmpty());
    assertTrue(redelivery.transactions().isEmpty());
    assertEquals(settled.state().frontier(), redelivery.frontier());

    // The floor is the tip: rolling back below it refuses fail-closed, the tip itself is a no-op.
    assertThrows(
        IllegalStateException.class,
        () -> settled.rollbackTo(LedgerAccountingProvider.Frontier.at(p3, 3L)));
    settled.rollbackTo(LedgerAccountingProvider.Frontier.at(p4, 4L));

    // A live redelivery of a settled tip cannot prove byte-exactness: refused fail-closed.
    assertThrows(IllegalArgumentException.class, () -> settled.apply(chain.getLast()));

    // Transitioning to live apply after backfill is seamless, and once both folds share one live
    // tip (hence one stored fingerprint) their checkpoints are byte-identical.
    LedgerAccountingProvider.Point p5 = point(10_005L, 0x3A);
    LedgerAccountingProvider.Block next = block(5L, p4, p5, 44L, 0x7A, List.of());
    LedgerAccountingProvider.ApplyResult liveNext = live.apply(next);
    LedgerAccountingProvider.ApplyResult settledNext = settled.apply(next);
    assertEquals(liveNext.state(), settledNext.state());
    assertArrayEquals(live.checkpoint(), settled.checkpoint());
  }

  @Test
  void settledStreamsRewardsToConsumerWithEmptyOutcomeLists() {
    LedgerAccountingProvider.Point p0 = point(10_000L, 0x35);
    LedgerAccountingProvider.Point p1 = point(10_001L, 0x36);
    LedgerAccountingProvider.Block boundary =
        block(0L, null, p0, 43L, 0x7A, List.of(regTx(0x71, 0x7A, 9_000_000L, 170_000L)));
    LedgerAccountingProvider.Block following = block(1L, p0, p1, 43L, 0x7A, List.of());

    Map<LedgerStateEventProjection.Credential, Long> liveStreamed = new HashMap<>();
    LedgerAccountingProvider live = rewardProvider();
    LedgerAccountingProvider.ApplyResult liveResult =
        live.apply(
            boundary,
            List.of(),
            null,
            (credential, amount) -> liveStreamed.merge(credential, amount, Long::sum));
    live.apply(following);

    Map<LedgerStateEventProjection.Credential, Long> settledStreamed = new HashMap<>();
    LedgerAccountingProvider settled = rewardProvider();
    LedgerAccountingProvider.SettledApplyResult settledResult =
        settled.applySettled(
            boundary,
            List.of(),
            null,
            (credential, amount) -> settledStreamed.merge(credential, amount, Long::sum));
    settled.applySettled(following, List.of(), null);

    assertEquals(liveStreamed, settledStreamed, "both postures stream the same multiset");
    boolean liveEmpty =
        liveResult.boundaries().stream()
            .allMatch(boundaryResult -> boundaryResult.rewardDeltas().isEmpty());
    boolean settledEmpty =
        settledResult.boundaries().stream()
            .allMatch(boundaryResult -> boundaryResult.rewardDeltas().isEmpty());
    assertTrue(
        liveEmpty && settledEmpty,
        "zero-list streaming: streamed outcomes carry no delta lists");
    assertEquals(
        liveResult.boundaries().stream()
            .map(boundaryResult -> boundaryResult.completedEpoch().rewardsPaid())
            .toList(),
        settledResult.boundaries().stream()
            .map(boundaryResult -> boundaryResult.completedEpoch().rewardsPaid())
            .toList(),
        "the paid totals agree even though the streamed lists are empty");
    assertTrue(
        settledResult.boundaries().stream()
                .mapToLong(boundaryResult -> boundaryResult.completedEpoch().rewardsPaid())
                .sum()
            > 0,
        "the crossed boundary pays rewards");
    assertEquals(live.state(), settled.state());
  }

  @Test
  void settledFailureHaltsTheProviderFailClosed() {
    LedgerAccountingProvider settled = rewardProvider();
    LedgerAccountingProvider.Point p0 = point(10_000L, 0x35);
    settled.applySettled(block(0L, null, p0, 42L, 0x7A, List.of()), List.of(), null);

    // Transactions that decode but overflow the treasury-donation accumulator fail mid-fold,
    // past the point a settled fold could rewind to.
    LedgerAccountingProvider.Block bad =
        block(
            1L,
            p0,
            point(10_001L, 0x36),
            42L,
            0x7A,
            List.of(donationTx(Long.MAX_VALUE), donationTx(1L)));
    assertThrows(RuntimeException.class, () -> settled.applySettled(bad, List.of(), null));

    // The same block fails on a live fold too, but the live provider rewinds and carries on.
    LedgerAccountingProvider live = rewardProvider();
    live.apply(block(0L, null, p0, 42L, 0x7A, List.of()));
    assertThrows(RuntimeException.class, () -> live.apply(bad));
    live.apply(block(1L, p0, point(10_001L, 0x36), 42L, 0x7A, List.of()));

    // The settled provider is halted: every later read or advance refuses. The tip's
    // identity stays open (a failure never assigns it), everything else fails closed.
    LedgerAccountingProvider.Block good =
        block(1L, p0, point(10_001L, 0x36), 42L, 0x7A, List.of());
    assertThrows(IllegalStateException.class, () -> settled.applySettled(good, List.of(), null));
    assertThrows(IllegalStateException.class, () -> settled.apply(good));
    assertThrows(IllegalStateException.class, settled::state);
    assertThrows(IllegalStateException.class, settled::checkpoint);
    assertThrows(
        IllegalStateException.class,
        () -> settled.rollbackTo(LedgerAccountingProvider.Frontier.at(p0, 0L)));
    assertThrows(IllegalStateException.class, settled::protocol);
    assertThrows(IllegalStateException.class, settled::committee);
    assertThrows(IllegalStateException.class, settled::committeeResignationAnchors);
    assertThrows(IllegalStateException.class, settled::drepExpiries);
    assertThrows(IllegalStateException.class, settled::nonMyopicSeeded);
    assertThrows(IllegalStateException.class, settled::nonMyopicRewardPot);
    assertThrows(IllegalStateException.class, settled::nonMyopicHistories);
    assertThrows(
        IllegalStateException.class,
        () -> settled.actionTally(new LedgerGovernanceProjection.ActionId(bytes(32, 0xCD), 0)));
    LedgerStateEventProjection.Credential credential =
        new LedgerStateEventProjection.Credential(false, bytes(28, 0x71));
    assertThrows(IllegalStateException.class, () -> settled.drepVotingPower(credential));
    assertThrows(IllegalStateException.class, settled::lastBoundaryState);
    assertThrows(IllegalStateException.class, settled::diagnostics);
    assertThrows(IllegalStateException.class, settled::rewardBalances);
    assertThrows(IllegalStateException.class, settled::dump);
    assertThrows(IllegalStateException.class, () -> settled.account(credential));
    assertThrows(IllegalStateException.class, () -> settled.poolDistribution(42L));
    assertThrows(IllegalStateException.class, () -> settled.currentPool(bytes(28, 0x7A)));
    assertThrows(IllegalStateException.class, () -> settled.setBoundaryReadout(false));
    assertThrows(
        IllegalStateException.class, () -> settled.checkpointTo(java.nio.file.Path.of("x")));
    assertThrows(
        IllegalStateException.class,
        () -> settled.viewAt(LedgerAccountingProvider.Frontier.at(p0, 0L)));
    // The halted tip's identity stays readable.
    assertEquals(LedgerAccountingProvider.Frontier.at(p0, 0L), settled.frontier());
    assertEquals("CONWAY", settled.era());
  }

  // ---- cached protocol SHA-256 --------------------------------------------------------------

  @Test
  void protocolSha256IsCachedAndInvalidated() throws Exception {
    LedgerAccountingProvider provider = rewardProvider();
    LedgerAccountingProvider.Point p0 = point(10_000L, 0x35);
    provider.apply(block(0L, null, p0, 42L, 0x7A, List.of()));
    byte[] first = cachedDigest(provider);
    assertArrayEquals(sha256(rawProtocol(provider)), first);

    // More blocks in the same epoch reuse the cached digest instance: no recompute.
    LedgerAccountingProvider.Point p1 = point(10_001L, 0x36);
    provider.apply(block(1L, p0, p1, 42L, 0x7A, List.of()));
    assertSame(first, cachedDigest(provider), "unchanged parameters must reuse the digest");
    assertArrayEquals(
        first,
        provider.state().protocol().orElseThrow().sha256(),
        "the served identity carries the cached digest");

    // Crossing the boundary reassigns the parameters (candidateProtocol): the digest is
    // recomputed once and is the hash of the new parameters.
    LedgerAccountingProvider.Point p2 = point(10_002L, 0x37);
    LedgerAccountingProvider.ApplyResult crossed =
        provider.apply(block(2L, p1, p2, 43L, 0x7A, List.of()));
    assertEquals(1, crossed.boundaries().size());
    byte[] afterBoundary = cachedDigest(provider);
    assertArrayEquals(sha256(rawProtocol(provider)), afterBoundary);
    assertArrayEquals(
        afterBoundary, crossed.boundaries().getFirst().candidateProtocol().sha256());

    // Rolling back restores the earlier parameters: the digest follows them exactly (recomputed
    // lazily on the next read that serves it).
    provider.rollbackTo(LedgerAccountingProvider.Frontier.at(p1, 1L));
    provider.state();
    assertArrayEquals(sha256(rawProtocol(provider)), cachedDigest(provider));
    assertEquals(
        provider.state().protocol().orElseThrow(),
        provider.state().protocol().orElseThrow(),
        "the protocol identity is stable across reads");
  }

  // ---- single-pass decode parity ------------------------------------------------------------

  @Test
  void singlePassDecodeMatchesLegacyBundle() {
    List<Case> corpus = corpus();
    assertTrue(corpus.size() >= 15, "the corpus must cover every key and edge, " + corpus.size());
    int[] majors = {2, 5, 8};
    boolean[] preConwayFlags = {false, true};
    for (boolean preConway : preConwayFlags) {
      for (int major : majors) {
        for (Case body : corpus) {
          if (!preConway && body.preConwayOnly()) {
            continue;
          }
          byte[] normalized =
              TxPartGrammar.normalize(body.bytes(), TxPartGrammar.Part.BODY);
          Outcome legacy = runLegacy(normalized, major, preConway);
          Outcome single = runSinglePass(normalized, major, preConway);
          // Decoded structures carry byte arrays (pool ids, hashes: identity-compared by
          // Record.equals), so compare by content: every byte must match exactly.
          assertDeepEquals(
              legacy,
              single,
              "single-pass must match the legacy bundle for "
                  + body.name()
                  + " (preConway="
                  + preConway
                  + ", major="
                  + major
                  + ")");
        }
      }
    }
  }

  @Test
  void settledMatchesLiveAcrossManyEmptyBlocks() {
    // A longer fold of empty blocks: both postures must agree exactly at the tip. Timing
    // belongs in the benchmark module, not in a unit gate that runs on loaded CI runners.
    int blocks = 300;
    LedgerAccountingProvider live = rewardProvider();
    LedgerAccountingProvider.Point parent = null;
    for (int i = 0; i < blocks; i++) {
      LedgerAccountingProvider.Point tip = point(10_000L + i, 0x40 + (i & 0x3F));
      live.apply(block(i, parent, tip, 42L, 0x7A, List.of()));
      parent = tip;
    }
    LedgerAccountingProvider settled = rewardProvider();
    parent = null;
    for (int i = 0; i < blocks; i++) {
      LedgerAccountingProvider.Point tip = point(10_000L + i, 0x40 + (i & 0x3F));
      settled.applySettled(block(i, parent, tip, 42L, 0x7A, List.of()), List.of(), null);
      parent = tip;
    }
    assertEquals(live.state(), settled.state(), "long folds must agree exactly");
    assertEquals(live.frontier(), settled.frontier());
  }

  // ---- parity plumbing ----------------------------------------------------------------------

  private record Case(String name, byte[] bytes, boolean preConwayOnly) {}

  private sealed interface Outcome permits Outcome.Values, Outcome.Thrown {
    record Values(LedgerAccountingProvider.AuxiliaryEffects effects) implements Outcome {}

    record Thrown(Class<?> type) implements Outcome {}
  }

  private static Outcome runLegacy(byte[] normalizedBody, int major, boolean preConway) {
    try {
      return new Outcome.Values(
          LedgerAccountingProvider.decodeAuxiliaryLegacy(normalizedBody, major, preConway));
    } catch (RuntimeException failure) {
      return new Outcome.Thrown(failure.getClass());
    }
  }

  private static Outcome runSinglePass(byte[] normalizedBody, int major, boolean preConway) {
    try {
      return new Outcome.Values(
          LedgerAccountingProvider.decodeAuxiliarySinglePass(normalizedBody, major, preConway));
    } catch (RuntimeException failure) {
      return new Outcome.Thrown(failure.getClass());
    }
  }

  private static List<Case> corpus() {
    List<Case> cases = new ArrayList<>();
    cases.add(new Case("minimal", minimalBody(), false));
    cases.add(new Case("empty-map", new CborWriter().writeMapHeader(0).toByteArray(), false));
    cases.add(
        new Case(
            "registration-delegation",
            bodyOf(regTx(0x71, 0x7A, 9_000_000L, 170_000L)),
            false));
    cases.add(new Case("collateral", bodyOf(collateralTx()), false));
    cases.add(new Case("donation", bodyOf(donationTx(1_000L)), false));
    cases.add(new Case("votes-and-proposals", govBody(false), false));
    cases.add(new Case("proposals-only", govBody(true), false));
    cases.add(new Case("votes-then-proposals", govBodyBoth(false), false));
    cases.add(new Case("proposals-then-votes", govBodyBoth(true), false));
    cases.add(new Case("stake-certs", certsBody(), false));
    cases.add(new Case("genesis-delegation", genesisDelegBody(), true));
    cases.add(new Case("update", updateBody(), true));
    cases.add(new Case("update-unknown-param", updateBodyUnknownParam(), true));
    cases.add(new Case("duplicate-certs-key", duplicateKeyBody(4), false));
    cases.add(new Case("duplicate-update-key", duplicateKeyBody(6), true));
    cases.add(new Case("duplicate-collateral-key", duplicateKeyBody(17), false));
    cases.add(new Case("trailing-bytes", trailingBody(), false));
    cases.add(new Case("non-map", new byte[] {(byte) 0x84, (byte) 0xA0}, false));
    cases.add(new Case("indefinite-minimal", indefiniteMinimalBody(), false));
    cases.add(new Case("set-tagged-certs", setTaggedCertsBody(), false));
    cases.add(new Case("malformed-certs-value", malformedCertsValueBody(), false));
    cases.add(new Case("malformed-collateral-value", malformedCollateralValueBody(), false));
    cases.add(new Case("malformed-votes-value", malformedVotesValueBody(), false));
    cases.add(new Case("huge-key-u63", hugeKeyBody63(), false));
    cases.add(new Case("huge-key-u32", hugeKeyBodyU32(), false));
    cases.add(new Case("non-uint-key", nonUintKeyBody(), false));
    return List.copyOf(cases);
  }

  @Test
  void doublyMalformedBodyIsRefusedByBothPostures() {
    // Key 17 carries text and key 4 carries a uint: refused either way, but the reported error
    // may differ — the single pass reads key 17 during its scan while the legacy bundle runs
    // its collateral decoder last, so each fails in a different decoder.
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeUInt(0)
            .writeUInt(17)
            .writeText("nope")
            .toByteArray();
    for (int major : new int[] {2, 5, 8}) {
      byte[] normalized = TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY);
      assertThrows(
          RuntimeException.class,
          () -> LedgerAccountingProvider.decodeAuxiliaryLegacy(normalized, major, false));
      assertThrows(
          RuntimeException.class,
          () -> LedgerAccountingProvider.decodeAuxiliarySinglePass(normalized, major, false));
    }
  }

  private static byte[] minimalBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] bodyOf(byte[] standalone) {
    return ConwayTx.decodeTransaction(standalone).rawBody();
  }

  private static void writeCredential(CborWriter writer, byte[] hash) {
    writer.writeArrayHeader(2).writeUInt(0).writeBytes(hash);
  }

  private static byte[] certsBody() {
    CborWriter certs = new CborWriter().writeArrayHeader(6);
    certs.writeArrayHeader(2).writeUInt(0);
    writeCredential(certs, bytes(28, 0x71)); // stake registration
    certs.writeArrayHeader(3).writeUInt(2);
    writeCredential(certs, bytes(28, 0x72));
    certs.writeBytes(bytes(28, 0x7A)); // delegation
    certs.writeArrayHeader(3).writeUInt(7);
    writeCredential(certs, bytes(28, 0x73));
    certs.writeUInt(2_000_000L); // registration with deposit
    certs.writeArrayHeader(2).writeUInt(1);
    writeCredential(certs, bytes(28, 0x74)); // deregistration
    certs.writeArrayHeader(3).writeUInt(9);
    writeCredential(certs, bytes(28, 0x75));
    certs
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(bytes(28, 0x76)); // vote delegation to a key DRep
    certs.writeArrayHeader(3).writeUInt(8);
    writeCredential(certs, bytes(28, 0x77));
    certs.writeUInt(2_000_000L); // deregistration with refund
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeEncoded(certs.toByteArray())
        .toByteArray();
  }

  private static byte[] genesisDelegBody() {
    CborWriter certs = new CborWriter().writeArrayHeader(2);
    certs
        .writeArrayHeader(4)
        .writeUInt(5)
        .writeBytes(bytes(28, 0x61))
        .writeBytes(bytes(28, 0x62))
        .writeBytes(bytes(32, 0x63));
    certs.writeArrayHeader(2).writeUInt(0);
    writeCredential(certs, bytes(28, 0x71));
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeEncoded(certs.toByteArray())
        .toByteArray();
  }

  private static byte[] updateBody() {
    // transaction_body {6: [[{genesisKey: {0: 44}}], 5]}, as Regression_t6 (key 0 = minFeeA).
    CborWriter proposals = new CborWriter().writeMapHeader(1);
    proposals.writeBytes(bytes(28, 0xAA));
    proposals.writeMapHeader(1).writeUInt(0).writeUInt(44);
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeEncoded(proposals.toByteArray())
        .writeUInt(5)
        .toByteArray();
  }

  private static byte[] updateBodyUnknownParam() {
    CborWriter proposals = new CborWriter().writeMapHeader(1);
    proposals.writeBytes(bytes(28, 0xAA));
    proposals.writeMapHeader(1).writeUInt(99).writeUInt(44);
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeEncoded(proposals.toByteArray())
        .writeUInt(5)
        .toByteArray();
  }

  private static byte[] duplicateKeyBody(int key) {
    CborWriter body = new CborWriter().writeMapHeader(5);
    body.writeUInt(0).writeArrayHeader(0);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(0);
    body.writeUInt(key).writeArrayHeader(0);
    body.writeUInt(key).writeArrayHeader(0);
    return body.toByteArray();
  }

  private static byte[] trailingBody() {
    byte[] minimal = minimalBody();
    byte[] trailing = Arrays.copyOf(minimal, minimal.length + 1);
    trailing[minimal.length] = 0x00;
    return trailing;
  }

  private static byte[] indefiniteMinimalBody() {
    // {* 0: [], 1: [], 2: 0 *}
    return new byte[] {
      (byte) 0xBF, 0x00, (byte) 0x80, 0x01, (byte) 0x80, 0x02, 0x00, (byte) 0xFF
    };
  }

  private static byte[] malformedCertsValueBody() {
    // Key 4 carries a uint, not the certificate array both postures decode.
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] malformedCollateralValueBody() {
    // Key 17 carries text, not the uint both postures read.
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(17)
        .writeText("nope")
        .toByteArray();
  }

  private static byte[] malformedVotesValueBody() {
    // Key 19 carries a uint, not the voting-procedures map both postures decode.
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(19)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] hugeKeyBody63() {
    // Key 0x8000000000000004: readUInt returns a negative long, so the single pass falls back
    // to the legacy bundle (m2); both postures then refuse it in the same legacy decoder.
    return prefixedBody(
        new byte[] {(byte) 0x1B, (byte) 0x80, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x04},
        new byte[] {(byte) 0x80});
  }

  private static byte[] hugeKeyBodyU32() {
    // Key 2^32 + 19: a positive long above the int range, so the same fallback applies; it must
    // not alias key 19.
    return prefixedBody(
        new byte[] {(byte) 0x1B, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x13},
        new byte[] {(byte) 0xA0});
  }

  private static byte[] nonUintKeyBody() {
    // A text key where every decoder reads a uint: both postures fail the same readUInt.
    return prefixedBody(new byte[] {(byte) 0x61, (byte) 0x78}, new byte[] {0x00});
  }

  private static byte[] prefixedBody(byte[] keyItem, byte[] valueItem) {
    byte[] prefix =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] body = Arrays.copyOf(prefix, prefix.length + keyItem.length + valueItem.length);
    System.arraycopy(keyItem, 0, body, prefix.length, keyItem.length);
    System.arraycopy(valueItem, 0, body, prefix.length + keyItem.length, valueItem.length);
    return body;
  }

  private static byte[] setTaggedCertsBody() {
    CborWriter certs = new CborWriter().writeArrayHeader(1);
    certs.writeArrayHeader(2).writeUInt(0);
    writeCredential(certs, bytes(28, 0x71));
    CborWriter tagged = new CborWriter().writeTag(258).writeEncoded(certs.toByteArray());
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeEncoded(tagged.toByteArray())
        .toByteArray();
  }

  private static byte[] govBody(boolean proposalsOnly) {
    CborWriter body =
        new CborWriter().writeMapHeader(proposalsOnly ? 3 : 4).writeUInt(0).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(170_000L);
    if (!proposalsOnly) {
      writeVotes(body);
    }
    writeProposals(body);
    return body.toByteArray();
  }

  private static byte[] govBodyBoth(boolean proposalsFirst) {
    // {0: [], 2: fee, 19: votes, 20: proposals} in the requested encounter order.
    CborWriter body = new CborWriter().writeMapHeader(4).writeUInt(0).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(170_000L);
    if (proposalsFirst) {
      writeProposals(body);
      writeVotes(body);
    } else {
      writeVotes(body);
      writeProposals(body);
    }
    return body.toByteArray();
  }

  private static void writeVotes(CborWriter body) {
    body.writeUInt(19)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeBytes(bytes(28, 0xAB))
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(bytes(32, 0xCD))
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeNull();
  }

  private static void writeProposals(CborWriter body) {
    body.writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(1_000_000L)
        .writeBytes(rewardAddress(0xE0))
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeBytes(bytes(8, 1))
        .writeBytes(bytes(32, 2));
  }

  // ---- provider helpers ---------------------------------------------------------------------

  private static LedgerAccountingProvider rewardProvider() {
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(),
        "CONWAY",
        new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, 432_000L, 8),
        LedgerAccountingProviderTest.rewardLedgerCheckpoint(),
        LedgerAccountingProviderTest.bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(),
        0L);
  }

  private static LedgerAccountingProvider.Block block(
      long blockNo,
      LedgerAccountingProvider.Point parent,
      LedgerAccountingProvider.Point point,
      long epoch,
      int issuerByte,
      List<byte[]> standaloneTransactions) {
    return new LedgerAccountingProvider.Block(
        identity(),
        blockNo,
        parent == null ? Optional.empty() : Optional.of(parent),
        point,
        epoch,
        9,
        0,
        bytes(28, issuerByte),
        standaloneTransactions.stream().map(LedgerAccountingP12OptimizationTest::toBody).toList());
  }

  private static LedgerAccountingProvider.BlockTransaction toBody(byte[] standalone) {
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(standalone);
    return new LedgerAccountingProvider.BodyTransaction(
        decoded.rawBody(), decoded.valid(), LedgerStateEventProjection.BodyFormat.CONWAY);
  }

  private static byte[] regTx(int credentialByte, int poolByte, long coin, long fee) {
    return LedgerAccountingProviderTest.stakeRegistrationDelegationTx(
        credentialByte, poolByte, coin, fee);
  }

  /**
   * Content equality for decoded structures: {@link Record#equals} compares {@code byte[]} fields
   * by identity, but these folds must agree byte-for-byte, so arrays (and every record, list,
   * map and optional holding one) compare by content.
   */
  private static void assertDeepEquals(Object expected, Object actual, String message) {
    assertTrue(deepEquals(expected, actual), () -> message);
  }

  private static boolean deepEquals(Object expected, Object actual) {
    if (expected == actual) {
      return true;
    }
    if (expected == null || actual == null) {
      return false;
    }
    if (expected instanceof byte[] x && actual instanceof byte[] y) {
      return Arrays.equals(x, y);
    }
    if (expected instanceof List<?> left && actual instanceof List<?> right) {
      if (left.size() != right.size()) {
        return false;
      }
      for (int i = 0; i < left.size(); i++) {
        if (!deepEquals(left.get(i), right.get(i))) {
          return false;
        }
      }
      return true;
    }
    if (expected instanceof Map<?, ?> left && actual instanceof Map<?, ?> right) {
      if (left.size() != right.size()) {
        return false;
      }
      for (Map.Entry<?, ?> entry : left.entrySet()) {
        if (!right.containsKey(entry.getKey())
            || !deepEquals(entry.getValue(), right.get(entry.getKey()))) {
          return false;
        }
      }
      return true;
    }
    if (expected instanceof Optional<?> left && actual instanceof Optional<?> right) {
      if (left.isEmpty() || right.isEmpty()) {
        return left.isEmpty() && right.isEmpty();
      }
      return deepEquals(left.get(), right.get());
    }
    if (expected instanceof OptionalLong left && actual instanceof OptionalLong right) {
      return left.equals(right);
    }
    if (!expected.getClass().equals(actual.getClass())) {
      return false;
    }
    if (expected.getClass().isRecord()) {
      for (var component : expected.getClass().getRecordComponents()) {
        component.getAccessor().setAccessible(true);
        Object left;
        Object right;
        try {
          left = component.getAccessor().invoke(expected);
          right = component.getAccessor().invoke(actual);
        } catch (ReflectiveOperationException impossible) {
          throw new AssertionError(impossible);
        }
        if (!deepEquals(left, right)) {
          return false;
        }
      }
      return true;
    }
    return expected.equals(actual);
  }

  private static byte[] collateralTx() {
    CborWriter body = new CborWriter().writeMapHeader(5);
    body.writeUInt(0).writeArrayHeader(0);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(0);
    body.writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(bytes(32, 0x91))
        .writeUInt(0);
    body.writeUInt(17).writeUInt(5_000_000L);
    return standalone(body.toByteArray(), false);
  }

  private static byte[] donationTx(long donation) {
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeArrayHeader(0);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(0);
    body.writeUInt(22).writeUInt(donation);
    return standalone(body.toByteArray(), true);
  }

  private static byte[] standalone(byte[] body, boolean valid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(valid)
        .writeNull()
        .toByteArray();
  }

  private static byte[] rewardAddress(int stakingCredential) {
    byte[] address = new byte[29];
    address[0] = (byte) 0xE0;
    Arrays.fill(address, 1, address.length, (byte) stakingCredential);
    return address;
  }

  private static LedgerAccountingProvider.Point point(long slot, int hashByte) {
    return new LedgerAccountingProvider.Point(slot, bytes(32, hashByte));
  }

  private static LedgerAccountingProvider.ChainIdentity identity() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static byte[] rawProtocol(LedgerAccountingProvider provider) throws Exception {
    Field field = LedgerAccountingProvider.class.getDeclaredField("rawProtocol");
    field.setAccessible(true);
    return (byte[]) field.get(provider);
  }

  private static byte[] cachedDigest(LedgerAccountingProvider provider) throws Exception {
    Field field = LedgerAccountingProvider.class.getDeclaredField("cachedProtocolSha256");
    field.setAccessible(true);
    return (byte[]) field.get(provider);
  }

}
