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
package com.zw3rk.bean.fuzzer;

import static com.zw3rk.bean.fuzzer.AdversarialTx.Expect.ACCEPT;
import static com.zw3rk.bean.fuzzer.AdversarialTx.Expect.REJECT_ANY;
import static com.zw3rk.bean.fuzzer.AdversarialTx.Expect.REJECT_FULL_ONLY;
import static com.zw3rk.bean.fuzzer.AdversarialTx.ValidityLayer.CRYPTO;
import static com.zw3rk.bean.fuzzer.AdversarialTx.ValidityLayer.L0_CBOR;
import static com.zw3rk.bean.fuzzer.AdversarialTx.ValidityLayer.L1_CDDL;
import static com.zw3rk.bean.fuzzer.AdversarialTx.ValidityLayer.L2_STATELESS;
import static com.zw3rk.bean.fuzzer.TxTemplates.GOOD_FEE;
import static com.zw3rk.bean.fuzzer.TxTemplates.INPUT_COIN;
import static com.zw3rk.bean.fuzzer.TxTemplates.INPUT_ID;
import static com.zw3rk.bean.fuzzer.TxTemplates.INPUT_INDEX;
import static com.zw3rk.bean.fuzzer.TxTemplates.concat;
import static com.zw3rk.bean.fuzzer.TxTemplates.emptyWits;
import static com.zw3rk.bean.fuzzer.TxTemplates.filled;
import static com.zw3rk.bean.fuzzer.TxTemplates.standalone;
import static com.zw3rk.bean.fuzzer.TxTemplates.truncate;
import static com.zw3rk.bean.fuzzer.TxTemplates.validBaseline;
import static com.zw3rk.bean.fuzzer.TxTemplates.validBody;
import static com.zw3rk.bean.fuzzer.TxTemplates.vkeyWits;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Generates adversarial Conway transactions exercising as much of the construction surface as
 * practical (lode/research/fuzzing/conway-tx-surface.md). Two faces:
 *
 * <ul>
 *   <li>{@link #corpus()} — a deterministic, layer-tagged catalog whose every entry carries the
 *       verdict a strict mempool MUST reach (the by-construction oracle). Used by the property
 *       tests to assert the hardening invariant without a reference node.
 *   <li>{@link #nextRandom(Random)} — high-volume random mutations (byte flips, truncation,
 *       garbage, wrong-length witnesses) for the runnable blaster + no-crash fuzzing, where the
 *       only invariant is "the node never misbehaves" (no crash / hang / OOM), not a specific
 *       verdict.
 * </ul>
 */
public final class ConwayTxFuzzer {
  private ConwayTxFuzzer() {}

  /**
   * The deterministic by-construction corpus: each entry's {@link AdversarialTx#expect()} is law.
   */
  public static List<AdversarialTx> corpus() {
    List<AdversarialTx> c = new ArrayList<>();

    // ---- L0: not well-formed / off-structure CBOR — a strict mempool rejects in ANY mode. ----
    c.add(new AdversarialTx("l0-empty", new byte[0], L0_CBOR, REJECT_ANY, "empty input"));
    c.add(
        new AdversarialTx(
            "l0-single-uint", b(0x00), L0_CBOR, REJECT_ANY, "a bare uint, not a tx array"));
    c.add(
        new AdversarialTx(
            "l0-array-2",
            new CborWriter().writeArrayHeader(2).writeNull().writeNull().toByteArray(),
            L0_CBOR,
            REJECT_ANY,
            "top-level array arity 2 (a tx is 4 elements)"));
    c.add(
        new AdversarialTx(
            "l0-array-3-no-aux",
            new CborWriter()
                .writeArrayHeader(3)
                .writeEncoded(validBody(GOOD_FEE))
                .writeEncoded(emptyWits())
                .writeBool(true)
                .toByteArray(),
            L0_CBOR,
            REJECT_ANY,
            "missing the auxiliary_data slot (arity 3)"));
    c.add(
        new AdversarialTx(
            "l0-body-not-map",
            standalone(new CborWriter().writeUInt(5).toByteArray(), emptyWits(), true, null),
            L0_CBOR,
            REJECT_ANY,
            "transaction_body is a uint, not a map"));
    c.add(
        new AdversarialTx(
            "l0-truncated",
            truncate(validBaseline(GOOD_FEE), 3),
            L0_CBOR,
            REJECT_ANY,
            "frame truncated by 3 bytes"));
    c.add(
        new AdversarialTx(
            "l0-reserved-additional-info",
            b(0x1c),
            L0_CBOR,
            REJECT_ANY,
            "reserved additional-info 28 (RFC 8949 ill-formed)"));
    c.add(
        new AdversarialTx(
            "l0-array-length-bomb",
            new CborWriter().writeArrayHeader(Long.MAX_VALUE).toByteArray(),
            L0_CBOR,
            REJECT_ANY,
            "array header declares 2^63-1 elements, no data — must reject cleanly, not"
                + " pre-allocate"));
    c.add(
        new AdversarialTx(
            "l0-deep-nesting-bomb",
            standalone(bodyWithValueAtKey11(deepNestedArray(70_000)), emptyWits(), true, null),
            L0_CBOR,
            REJECT_ANY,
            "70 000-deep nested array in a skipped body field — must trip the iterative skip's"
                + " depth backstop with a clean error, never StackOverflow"));
    c.add(
        new AdversarialTx(
            "l0-bytestring-length-bomb",
            standalone(bodyWithValueAtKey11(hugeByteStringHeader()), emptyWits(), true, null),
            L0_CBOR,
            REJECT_ANY,
            "a byte string declaring 2^63-1 bytes with no data — must reject on underflow, not"
                + " allocate"));

    // ---- CRYPTO: malformed/forged witnesses — reject in ANY mode (the Dugite class, C1/C3). ----
    byte[] tail64 = filled(64, 0x11);
    c.add(
        new AdversarialTx(
            "crypto-vkey-31",
            standalone(validBody(GOOD_FEE), vkeyWits(filled(31, 0x22), tail64), true, null),
            CRYPTO,
            REJECT_ANY,
            "vkey 31 bytes (must be 32)"));
    c.add(
        new AdversarialTx(
            "crypto-sig-63",
            standalone(
                validBody(GOOD_FEE), vkeyWits(filled(32, 0x22), filled(63, 0x11)), true, null),
            CRYPTO,
            REJECT_ANY,
            "signature 63 bytes (must be 64) — the exact Dugite truncation"));
    c.add(
        new AdversarialTx(
            "crypto-sig-65",
            standalone(
                validBody(GOOD_FEE), vkeyWits(filled(32, 0x22), filled(65, 0x11)), true, null),
            CRYPTO,
            REJECT_ANY,
            "signature 65 bytes (must be 64)"));
    // A correctly-sized witness whose signature is over the wrong message (C3): verification fails.
    byte[] secret = filled(32, 0x42);
    byte[] vkey = Ed25519.derivePublicKey(secret);
    byte[] wrongSig = Ed25519.sign(secret, Blake2b.hash256(b(9)));
    c.add(
        new AdversarialTx(
            "crypto-wrong-message",
            standalone(validBody(GOOD_FEE), vkeyWits(vkey, wrongSig), true, null),
            CRYPTO,
            REJECT_ANY,
            "well-formed Ed25519 witness signed over the wrong message"));

    // ---- L1: documented decoder leniencies — bean ACCEPTS these (rejecting would wedge the
    // follower, C7). The property test pins the current behaviour so an over-strict regression is
    // caught against the real chain. ----
    c.add(
        new AdversarialTx(
            "l1-reward-account-28",
            standalone(bodyWithWithdrawal(28), emptyWits(), true, null),
            L1_CDDL,
            REJECT_ANY,
            "a withdrawal reward_account of 28 bytes (a stake address is 29: header + hash28) —"
                + " off-grammar, a strict node rejects it"));
    c.add(
        new AdversarialTx(
            "l1-datum-hash-33",
            standalone(bodyWithDatumHash(33), emptyWits(), true, null),
            L1_CDDL,
            REJECT_ANY,
            "an output datum hash of 33 bytes (datum_option [0, hash32]) — off-grammar, a strict"
                + " node rejects the wrong-length hash"));
    c.add(
        new AdversarialTx(
            "l1-asset-name-33",
            standalone(bodyWithAssetName(33), emptyWits(), true, null),
            L1_CDDL,
            REJECT_ANY,
            "an output multiasset whose asset_name is 33 bytes (asset_name is bytes .size 0..32) —"
                + " off-grammar, a strict node rejects it at decode"));
    c.add(
        new AdversarialTx(
            "l1-pool-keyhash-27",
            standalone(bodyWithStakeDelegCert(27), emptyWits(), true, null),
            L1_CDDL,
            REJECT_ANY,
            "a stake-delegation cert whose pool key-hash is 27 bytes (pool_keyhash is hash28) — the"
                + " exact Poison-Piggy field: a strict node rejects the wrong-length hash"));
    c.add(
        new AdversarialTx(
            "l1-input-txid-33",
            standalone(bodyWithInputTxId(filled(33, 0x0A), GOOD_FEE), emptyWits(), true, null),
            L1_CDDL,
            REJECT_ANY,
            "a transaction input id of 33 bytes (transaction_id is hash32 = exactly 32 bytes) — the"
                + " Poison-Piggy class: a strict node rejects a wrong-length hash, never"
                + " truncates"));
    c.add(
        new AdversarialTx(
            "l1-trailing-bytes",
            concat(validBaseline(GOOD_FEE), b(0xFF, 0xFF)),
            L1_CDDL,
            REJECT_ANY,
            "trailing bytes after the 4-tuple — a strict node REJECTS leftover at decode."
                + " cardano-node decodes a whole tx with decodeFull/decodeFullAnnotator"
                + " (cardano-ledger-binary Decoding.hs: non-empty leftover =>"
                + " DecoderErrorLeftover), and the CBOR-in-CBOR wire form's decodeNestedCbor"
                + " 'consumes its input in full'. bean rejecting it matches the ledger; only the"
                + " whole 4-tuple is a valid tx"));
    c.add(
        new AdversarialTx(
            "l1-unknown-body-key",
            standalone(bodyWithUnknownKey(GOOD_FEE), emptyWits(), true, null),
            L1_CDDL,
            REJECT_ANY,
            "an unknown transaction_body key (99) — the Conway body is a closed-schema map (no"
                + " wildcard), so bean rejects it at decode, matching the ledger"));
    c.add(
        new AdversarialTx(
            "l1-duplicate-fee-key",
            standalone(bodyWithDuplicateFee(GOOD_FEE), emptyWits(), true, null),
            L1_CDDL,
            REJECT_ANY,
            "transaction_body key 2 (fee) appears twice — NOT last-wins. The Conway body decoder is"
                + " SparseKeyed (cardano-ledger Conway/TxBody.hs), whose applyField tracks seen"
                + " keys and errors on a repeat (Coders.hs: duplicateKey => DecoderErrorCustom"
                + " \"Duplicate key:\"). A strict node rejects it at decode; bean matches the"
                + " ledger"));
    c.add(
        new AdversarialTx(
            "l1-noncanonical-fee",
            standalone(bodyWithNonCanonicalFee(GOOD_FEE), emptyWits(), true, null),
            L1_CDDL,
            ACCEPT,
            "fee encoded in a wider-than-minimal uint — the ledger accepts non-canonical ints"));

    // ---- L2: state-dependent phase-1 — only the FULL mempool (tip + pparams) can reject. ----
    c.add(
        new AdversarialTx(
            "l2-fee-zero",
            validBaseline(0),
            L2_STATELESS,
            REJECT_FULL_ONLY,
            "fee 0 — below the min-fee"));
    c.add(
        new AdversarialTx(
            "l2-value-not-conserved",
            standalone(bodyOverspending(), emptyWits(), true, null),
            L2_STATELESS,
            REJECT_FULL_ONLY,
            "outputs + fee exceed the consumed input value"));
    c.add(
        new AdversarialTx(
            "l2-wrong-network-id",
            standalone(bodyWithNetworkId(2), emptyWits(), true, null),
            L2_STATELESS,
            REJECT_FULL_ONLY,
            "body network_id = 2 (valid are 0/1)"));
    c.add(
        new AdversarialTx(
            "l2-empty-inputs",
            standalone(bodyEmptyInputs(), emptyWits(), true, null),
            L2_STATELESS,
            REJECT_FULL_ONLY,
            "empty input set (TxInsEmpty)"));

    // ---- The valid baseline — both modes must ACCEPT. ----
    c.add(
        new AdversarialTx(
            "valid-baseline",
            validBaseline(GOOD_FEE),
            L2_STATELESS,
            ACCEPT,
            "a well-formed, fee-paying, value-conserving tx"));

    return c;
  }

  // ---------- random mutators (volume / no-crash fuzzing; verdict is not asserted) ----------

  /** A random adversarial transaction for high-volume no-crash fuzzing. */
  public static byte[] nextRandom(Random rng) {
    return switch (rng.nextInt(6)) {
      case 0 -> randomFlips(rng);
      case 1 -> randomTruncation(rng);
      case 2 -> randomWrongLengthWitness(rng);
      case 3 -> randomGarbage(rng);
      case 4 -> randomNestingBomb(rng);
      default -> randomSeedMutation(rng);
    };
  }

  /**
   * Real on-chain Conway transactions extracted from a captured Preview block, to mutate from — far
   * richer than the synthetic baseline (real certs, governance, multiasset, datums, witnesses). The
   * seed file is a copy of {@code node-app/.../block/preview-conway-block-txs.cbor}. Loaded and
   * cached once; empty if the resource is absent (the synthetic mutators then cover the gap).
   */
  public static List<byte[]> realSeeds() {
    List<byte[]> seeds = realSeeds;
    if (seeds == null) {
      seeds = loadRealSeeds();
      realSeeds = seeds;
    }
    return seeds;
  }

  private static volatile List<byte[]> realSeeds; // lazily loaded + cached

  private static List<byte[]> loadRealSeeds() {
    try (InputStream in =
        ConwayTxFuzzer.class.getResourceAsStream("/seeds/preview-conway-block.cbor")) {
      if (in == null) {
        return List.of();
      }
      ConwayBlockBody body =
          ConwayBlockBody.decode(BlockView.decode(in.readAllBytes()).bodySegments());
      List<byte[]> seeds = new ArrayList<>();
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        seeds.add(standaloneFromBlockTx(bt));
      }
      return List.copyOf(seeds);
    } catch (Exception e) {
      return List.of(); // a missing/garbled seed file must never break the fuzzer
    }
  }

  /**
   * Reassemble a block transaction into standalone {@code [body, wits, is_valid, aux/null]} CBOR.
   */
  private static byte[] standaloneFromBlockTx(ConwayBlockBody.BlockTransaction bt) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bt.bodyBytes())
            .writeEncoded(bt.witnessBytes())
            .writeBool(bt.valid());
    if (bt.auxBytes() != null) {
      w.writeEncoded(bt.auxBytes());
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  /** A real on-chain tx with random byte flips or a truncation — realistic structure, mutated. */
  static byte[] randomSeedMutation(Random rng) {
    List<byte[]> seeds = realSeeds();
    if (seeds.isEmpty()) {
      return randomFlips(rng); // no seeds available — fall back to the synthetic baseline
    }
    byte[] tx = seeds.get(rng.nextInt(seeds.size())).clone();
    if (tx.length == 0) {
      return tx;
    }
    if (rng.nextBoolean()) {
      int flips = 1 + rng.nextInt(8);
      for (int i = 0; i < flips; i++) {
        tx[rng.nextInt(tx.length)] ^= (byte) (1 << rng.nextInt(8));
      }
      return tx;
    }
    return truncate(tx, rng.nextInt(tx.length + 1));
  }

  /**
   * By-construction REJECT vectors mutated from REAL on-chain transactions (HE-D5): each real seed
   * truncated mid-frame, which is no-longer-well-formed CBOR a strict decoder must reject.
   * Realistic structure (genuine certs / witnesses / multiasset / datums) with a <em>known</em>
   * verdict — feeds the reject-corpus discipline (HE-D, {@code lode/plan/honest-enforcing-node.md})
   * from real chain data rather than synthetic templates. Empty when no seed block is bundled.
   */
  public static List<AdversarialTx> realSeedRejectVectors() {
    List<AdversarialTx> vectors = new ArrayList<>();
    List<byte[]> seeds = realSeeds();
    for (int i = 0; i < seeds.size(); i++) {
      byte[] seed = seeds.get(i);
      if (seed.length < 2) {
        continue;
      }
      vectors.add(
          new AdversarialTx(
              "real-seed-truncated-" + i,
              truncate(seed, seed.length / 2),
              L0_CBOR,
              REJECT_ANY,
              "a real on-chain tx truncated to half length — not well-formed CBOR"));
    }
    return List.copyOf(vectors);
  }

  /** The valid baseline with a handful of random single-byte flips. */
  static byte[] randomFlips(Random rng) {
    byte[] tx = validBaseline(GOOD_FEE);
    int flips = 1 + rng.nextInt(8);
    for (int i = 0; i < flips && tx.length > 0; i++) {
      tx[rng.nextInt(tx.length)] ^= (byte) (1 << rng.nextInt(8));
    }
    return tx;
  }

  /** The valid baseline truncated at a random offset (lying-length / short-frame). */
  static byte[] randomTruncation(Random rng) {
    byte[] tx = validBaseline(GOOD_FEE);
    return truncate(tx, rng.nextInt(tx.length + 1));
  }

  /** The baseline with a single vkey witness whose key/sig lengths are random (rarely 32/64). */
  static byte[] randomWrongLengthWitness(Random rng) {
    byte[] k = filled(rng.nextInt(40), 0x22);
    byte[] s = filled(rng.nextInt(80), 0x11);
    return standalone(validBody(GOOD_FEE), vkeyWits(k, s), true, null);
  }

  /** Pure random bytes of random length (0..256). */
  static byte[] randomGarbage(Random rng) {
    byte[] g = new byte[rng.nextInt(257)];
    rng.nextBytes(g);
    return g;
  }

  /**
   * A standalone tx whose body carries a deeply nested array (depth 1..200000) in a skipped field —
   * exercises the iterative skip's depth backstop (C8). Depths past 65536 must reject cleanly; none
   * may StackOverflow.
   */
  static byte[] randomNestingBomb(Random rng) {
    int depth = 1 + rng.nextInt(200_000);
    return standalone(bodyWithValueAtKey11(deepNestedArray(depth)), emptyWits(), true, null);
  }

  // ---------- body builders for the deterministic corpus ----------

  private static byte[] bodyWithUnknownKey(long fee) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - fee)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(99) // an unknown body key
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] bodyWithDuplicateFee(long fee) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - fee)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(2) // fee key again — duplicate
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] bodyWithNonCanonicalFee(long fee) {
    // fee value `fee` encoded as a wider-than-minimal 8-byte uint (major 0, additional-info 27).
    byte[] wide = new byte[9];
    wide[0] = (byte) 0x1b;
    for (int i = 0; i < 8; i++) {
      wide[8 - i] = (byte) (fee >>> (8 * i));
    }
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - fee)
        .writeUInt(2)
        .writeEncoded(wide)
        .toByteArray();
  }

  private static byte[] bodyOverspending() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN + 1_000) // more out than in, with fee 0 below
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] bodyWithNetworkId(long networkId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - GOOD_FEE)
        .writeUInt(2)
        .writeUInt(GOOD_FEE)
        .writeUInt(15) // network_id
        .writeUInt(networkId)
        .toByteArray();
  }

  /** A {@code depth}-deep nested CBOR array ({@code [[[…null…]]]}). */
  private static byte[] deepNestedArray(int depth) {
    CborWriter w = new CborWriter();
    for (int i = 0; i < depth; i++) {
      w.writeArrayHeader(1);
    }
    return w.writeNull().toByteArray();
  }

  /** A byte-string header declaring 2^63-1 bytes (additional-info 27) with no payload. */
  private static byte[] hugeByteStringHeader() {
    return new byte[] {
      (byte) 0x5b,
      0x7f,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff
    };
  }

  /**
   * A valid body whose script_data_hash slot (key 11, which the decoder {@code skipValue}s) carries
   * {@code rawValue} instead of a hash — a precise way to drive a pathological value through the
   * skip path.
   */
  private static byte[] bodyWithValueAtKey11(byte[] rawValue) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - GOOD_FEE)
        .writeUInt(2)
        .writeUInt(GOOD_FEE)
        .writeUInt(11)
        .writeEncoded(rawValue)
        .toByteArray();
  }

  /**
   * A valid body but spending an input whose transaction_id is {@code txId} (length under test).
   */
  /**
   * A valid body whose single output carries a multiasset value with one asset whose name is {@code
   * assetNameLen} bytes (policy id stays a valid 28-byte hash). Output is the babbage map form.
   */
  private static byte[] bodyWithAssetName(int assetNameLen) {
    byte[] value =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(INPUT_COIN - GOOD_FEE)
            .writeMapHeader(1)
            .writeBytes(filled(28, 0x55)) // policy_id (hash28)
            .writeMapHeader(1)
            .writeBytes(filled(assetNameLen, 0x66)) // asset_name (length under test)
            .writeUInt(1)
            .toByteArray();
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(filled(29, 0x10))
            .writeUInt(1)
            .writeEncoded(value)
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(GOOD_FEE)
        .toByteArray();
  }

  /**
   * A valid body whose single (babbage-map) output carries a datum hash of {@code hashLen} bytes.
   */
  /**
   * A valid body with one withdrawal whose reward_account is {@code accountLen} bytes (body key 5).
   */
  private static byte[] bodyWithWithdrawal(int accountLen) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - GOOD_FEE)
        .writeUInt(2)
        .writeUInt(GOOD_FEE)
        .writeUInt(5) // withdrawals { reward_account => coin }
        .writeMapHeader(1)
        .writeBytes(
            filled(accountLen, 0xe1)) // reward_account (length under test; 0xe1 = stake hdr)
        .writeUInt(1_000)
        .toByteArray();
  }

  private static byte[] bodyWithDatumHash(int hashLen) {
    byte[] output =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(filled(29, 0x10))
            .writeUInt(1)
            .writeUInt(INPUT_COIN - GOOD_FEE)
            .writeUInt(2) // datum_option
            .writeArrayHeader(2)
            .writeUInt(0) // [0, hash32] = a datum hash
            .writeBytes(filled(hashLen, 0x77))
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(GOOD_FEE)
        .toByteArray();
  }

  private static byte[] bodyWithStakeDelegCert(int poolKeyhashLen) {
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(2) // stake_delegation
            .writeArrayHeader(2)
            .writeUInt(0) // key credential
            .writeBytes(filled(28, 0x33))
            .writeBytes(filled(poolKeyhashLen, 0x44)) // pool_keyhash (length under test)
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - GOOD_FEE)
        .writeUInt(2)
        .writeUInt(GOOD_FEE)
        .writeUInt(4) // certs
        .writeArrayHeader(1)
        .writeEncoded(cert)
        .toByteArray();
  }

  private static byte[] bodyWithInputTxId(byte[] txId, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - fee)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] bodyEmptyInputs() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0) // no inputs
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(INPUT_COIN - GOOD_FEE)
        .writeUInt(2)
        .writeUInt(GOOD_FEE)
        .toByteArray();
  }

  private static byte[] b(int... bytes) {
    byte[] a = new byte[bytes.length];
    for (int i = 0; i < bytes.length; i++) {
      a[i] = (byte) bytes[i];
    }
    return a;
  }
}
