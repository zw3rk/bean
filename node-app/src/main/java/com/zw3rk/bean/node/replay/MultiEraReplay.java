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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.network.protocols.leios.LeiosSpecPin;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.byron.ByronTxRules;
import com.zw3rk.bean.ledger.byron.ByronUpdates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.sync.ValidationTimers;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.stream.IntStream;

/**
 * A unified multi-era <b>validating</b> UTxO replay (genesis-sync goal #5) — the segwit-era
 * orchestration that ties together the individually-verified validation components into a single
 * value-carrying pass, era-aware:
 *
 * <ul>
 *   <li><b>decode</b> — {@link ConwayTx#decodeBodies} with the era's value domain ({@code
 *       preConway} for arm &lt; 7: pruned zero assets, deduped set inputs, the {@code update}
 *       field);
 *   <li><b>witnesses (UTXOW)</b> — every vkey witness is a valid Ed25519 signature over the tx id
 *       ({@link Witnessing#vkeyWitnessesValid}; the tx id is {@code Blake2b256} of the body, so one
 *       decode feeds both this and the value check);
 *   <li><b>value conservation</b> — {@code consumed == produced} ({@link FoldValueRule}) for every
 *       transaction whose inputs resolve in the carried UTxO;
 *   <li><b>UTxO transition</b> — a valid tx consumes its inputs and produces its outputs; a phase-2
 *       failure (in {@code invalid_transactions}) consumes collateral and produces the collateral
 *       return instead (the Babbage rule), mirroring {@link UtxoProjection}.
 * </ul>
 *
 * <p>The carried UTxO maps {@code (txId, index) -> coin}. Seeded from the (Byron/Shelley) genesis
 * or a snapshot, this is the engine of a from-genesis validated replay; it is the segwit complement
 * to the Byron-era {@code ByronUtxoReplay}. Native-script and phase-2 validation are layered
 * separately (verified by {@code MultiEraNativeScriptIT} and the phase-2 differential).
 *
 * <p><b>Mutable accumulator.</b> A replay is an inherently sequential fold; the mutable UTxO is
 * confined here and is not thread-safe (drive from one replay thread). The value check is {@link
 * FoldValueRule}, which says what a fold that carries only the UTxO can judge exactly and what it
 * takes as the transaction states it (withdrawals, whether a pool is new, DRep and proposal
 * deposits).
 *
 * <p><b>ON THE PRODUCTION PATH — unlike the rest of this package (Bean Hardening Plan T11, finding
 * F3).</b> Every other ledger-semantics class under {@code .replay} is quarantined as harness-only;
 * this one is not. {@code ChainStore.applyAndStore} drives it as the <b>fail-closed gate</b> on
 * what enters the permanent {@code ImmutableDb} during a from-genesis sync, and {@code
 * ResidueLedgerStore.batchVerifier} drives it for the settled-residue witness pass that {@code
 * TurboResidueBoot} runs from {@code FullNodeMain} (opt-in, {@code BEAN_TURBO_RESIDUE=1}). A wrong
 * verdict here therefore refuses good history or admits bad history.
 *
 * <p>Its UTxO transition is the same hand-maintained rule {@link UtxoProjection} embodies, and it
 * carries that rule's <b>known gap</b>: it reads only the top-level body's inputs (key 0) and
 * outputs (key 1), so a Dijkstra transaction's {@code sub_transactions} (body key 23) levels are
 * folded by <em>no</em> UTxO transition in the tree — see {@code
 * UtxoProjectionLedgerDifferentialTest}, which pins both the agreement with {@code LedgerValidator}
 * on Conway/Alonzo/Babbage blocks and that Dijkstra divergence. Reconcile this fold with {@code
 * ledger-conway} rather than extending it by hand.
 */
public final class MultiEraReplay {

  // Primitive open-addressing (txId,index)->coin map — no ByteBuffer keys / boxed Long / per-entry
  // objects (those were ~20% of CPU + the GC driver at ~11M entries; see CoinUtxoMap).
  private static final System.Logger LOG = System.getLogger(MultiEraReplay.class.getName());

  private final ShardedCoinUtxoMap utxo;
  private final long keyDeposit;
  private final long poolDeposit; // negative: not known, a pool registration is not judged
  private final boolean requireWitnesses; // C7: the required-witness rule (FoldWitnessRule)

  // Test-only: force the serial UTxO fold even for an all-segwit batch, to assert the
  // shard-parallel
  // fold is bit-equivalent (ShardedParallelFoldEquivalenceTest). Production always leaves this
  // false.
  private boolean forceSerialFold;

  // Optional observer of pool-registration relays (host:port strings) seen during the fold — the
  // from-genesis ledger-peer source: it feeds the fetch pool from the chain's OWN registered pool
  // relays. Default no-op so validation-only replay pays nothing; the sink does the dialable
  // parsing
  // (LedgerPeerHarvest), so this stays agnostic of peer/network types.
  private static final java.util.function.Consumer<List<String>> NO_RELAY_SINK = relays -> {};
  private java.util.function.Consumer<List<String>> relaySink = NO_RELAY_SINK;

  // Per-phase wall time of a batch (decode, signatures, UTxO transition, value check), summed
  // over the batches of this fold. Default off: no clock is read unless a caller arms it with
  // timePhases(true). For measuring what a rule costs on the fold's phase, not on the whole run.
  private boolean timePhases;
  private final long[] phaseNanos = new long[PHASES.length];
  private static final String[] PHASES = {"decode", "signatures", "utxo", "value"};

  // The from-genesis validation-cost split (ValidationTimers): null unless a driver arms it with
  // setValidationTimers. While null, call sites pay one reference test each
  // and no clock is read. The fold attributes its own spans (decode, witness, UTxO, rules) and
  // counts each applied batch's blocks and transactions toward the timers' window.
  private ValidationTimers validationTimers;

  private long txApplied;
  private long conservationChecked;
  private long witnessViolations;
  private long conservationViolations;
  private long byronTxApplied;
  private long danglingInputs;
  // The first input the fold could not resolve, for the refusal a caller prints. Written on the
  // failure path only (also from the shard threads, hence the atomic reference).
  private final java.util.concurrent.atomic.AtomicReference<String> firstDanglingInput =
      new java.util.concurrent.atomic.AtomicReference<>();
  // The first transaction id whose vkey signature failed to verify (HC70), for a refusal message.
  private final java.util.concurrent.atomic.AtomicReference<String> firstWitnessViolation =
      new java.util.concurrent.atomic.AtomicReference<>();
  private long missingWitnesses; // transactions that lack a signature the rule requires
  private final java.util.concurrent.atomic.AtomicReference<String> firstMissingWitness =
      new java.util.concurrent.atomic.AtomicReference<>();
  // The first transaction that did not conserve value, likewise for a refusal message.
  private final java.util.concurrent.atomic.AtomicReference<String> firstValueViolation =
      new java.util.concurrent.atomic.AtomicReference<>();

  // HC12 (c): the Byron size, minimum-fee, attribute and network-magic rules (ByronTxRules). The
  // parameters are installed from the Byron genesis (installByronTxRules) and follow the update
  // system's adoptions block by block (ByronUpdates); without them the checks that need them
  // abstain. The redeem outpoints are the outputs to a redeem (AVVM) address the
  // fold holds, for the redeem exemption from the minimum fee; byronAddressesKnown turns false when
  // an output enters the fold without its address (a checkpoint, a coin-only seed), and an input
  // outside the set is then not known to be a non-redeem one.
  private ByronTxRules.Context byronRules;
  private final java.util.HashSet<java.nio.ByteBuffer> redeemOutpoints = new java.util.HashSet<>();
  // L2: outputs whose Byron address the fold could not decode. Spending one leaves the redeem
  // exemption undecided (the node cannot decode such a block at all, so it is never known
  // non-redeem here).
  private final java.util.HashSet<java.nio.ByteBuffer> unknownAddressOutpoints =
      new java.util.HashSet<>();
  private boolean byronAddressesKnown = true;
  // The Shelley-to-Allegra translation (returnRedeemAddrsToReserves): before the first Allegra
  // block the outputs at redeem (AVVM) addresses leave the UTxO for the reserves. allegraPassed:
  // the fold has applied a block of Allegra or later; lastArm: the arm of the last block applied
  // (-1 before the first). redeemReturned*: what the translation took out.
  private boolean allegraPassed;
  private int lastArm = -1;
  private long redeemReturnedOutputs;
  private long redeemReturnedLovelace;
  private boolean redeemReturnIncomplete;
  private long byronRuleJudged;
  private long byronRuleAbstained;
  private long byronRuleViolations;
  private String firstByronRuleViolation;

  /**
   * @param keyDeposit the protocol stake-key deposit (mainnet 2_000_000) for the conservation rule
   */
  public MultiEraReplay(long keyDeposit) {
    this(keyDeposit, 1 << 20);
  }

  /**
   * @param keyDeposit the protocol stake-key deposit for the conservation rule
   * @param expectedUtxo a sizing hint for the UTxO map (mainnet tip ≈ 12M) to avoid resizes
   */
  public MultiEraReplay(long keyDeposit, int expectedUtxo) {
    this(keyDeposit, -1, expectedUtxo);
  }

  /**
   * @param keyDeposit the stake-key deposit of the network's Shelley genesis
   * @param poolDeposit the pool deposit of the network's Shelley genesis; with it a transaction
   *     that registers a pool is judged by the value rule too ({@link FoldValueRule}), and a
   *     negative number leaves such a transaction unjudged, as the two shorter constructors do
   * @param expectedUtxo a sizing hint for the UTxO map (mainnet tip ≈ 12M) to avoid resizes
   */
  public MultiEraReplay(long keyDeposit, long poolDeposit, int expectedUtxo) {
    this(keyDeposit, poolDeposit, expectedUtxo, false);
  }

  /**
   * @param requireWitnesses whether the fold also applies the required-witness rule ({@link
   *     FoldWitnessRule}, C7): every key that the outputs a transaction consumes and its body name
   *     has signed. The fold then keeps each output's payment credential, which widens a slot of
   *     its UTxO table from 48 to 80 bytes; the three shorter constructors leave both off.
   */
  public MultiEraReplay(
      long keyDeposit, long poolDeposit, int expectedUtxo, boolean requireWitnesses) {
    this.keyDeposit = keyDeposit;
    this.poolDeposit = poolDeposit;
    this.requireWitnesses = requireWitnesses;
    this.utxo = new ShardedCoinUtxoMap(expectedUtxo, requireWitnesses);
  }

  /** Whether this fold applies the required-witness rule (and keeps output credentials). */
  public boolean requiresWitnesses() {
    return requireWitnesses;
  }

  /**
   * Observe the pool-registration relays (as {@code host:port} strings) seen as the fold validates
   * blocks — the from-genesis ledger-peer source. The sink turns them into dialable peers (see
   * {@link com.zw3rk.bean.node.sync.LedgerPeerHarvest}) and seeds the fetch pool. Unset ⇒
   * validation-only replay does no extra work.
   */
  public void onPoolRelays(java.util.function.Consumer<List<String>> sink) {
    this.relaySink = sink == null ? NO_RELAY_SINK : sink;
  }

  /**
   * Arm or disarm the per-phase timers (default off). Armed, each batch reads the clock five times;
   * disarmed, none.
   */
  public void timePhases(boolean on) {
    this.timePhases = on;
  }

  /**
   * Arm the from-genesis validation-cost split ({@code null} disarms). The timers accumulate this
   * fold's spans into their window and count each applied batch. Changes no verdict: every hook is
   * a clock read around work the fold does anyway.
   */
  public void setValidationTimers(ValidationTimers timers) {
    this.validationTimers = timers;
  }

  /** Start a validation-timers span, or {@code null} when they are disarmed. */
  private ValidationTimers.Span validationSpan() {
    ValidationTimers timers = this.validationTimers;
    return timers != null ? timers.start() : null;
  }

  /** Stop a validation-timers span; a {@code null} timers or span is ignored. */
  private void stopValidationSpan(
      ValidationTimers.Phase phase, ValidationTimers.Span span) {
    ValidationTimers timers = this.validationTimers;
    if (timers != null) {
      timers.stop(phase, span);
    }
  }

  /**
   * The wall time this fold spent per phase since it was built, as {@code decode=… signatures=…
   * utxo=… value=…} in milliseconds: the parallel block decode, the signature pass, the UTxO
   * transition, and the value check. All zero unless {@link #timePhases} armed the timers.
   */
  public String phaseMillis() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < PHASES.length; i++) {
      sb.append(i == 0 ? "" : " ").append(PHASES[i]).append('=').append(phaseNanos[i] / 1_000_000);
    }
    return sb.toString();
  }

  private long phaseStart() {
    return timePhases ? System.nanoTime() : 0;
  }

  private void phaseEnd(int phase, long start) {
    if (timePhases) {
      phaseNanos[phase] += System.nanoTime() - start;
    }
  }

  /**
   * The live UTxO's entry count and lovelace sum, {@code {count, lovelace}}: one pass over every
   * shard. For measurement (the epoch probe of the import tools), not for the fold's rules.
   */
  public long[] utxoCountAndLovelace() {
    long[] acc = new long[2];
    for (int s = 0; s < ShardedCoinUtxoMap.SHARDS; s++) {
      utxo.shard(s)
          .forEach(
              (txId, index, coin) -> {
                acc[0]++;
                acc[1] = Math.addExact(acc[1], coin);
              });
    }
    return acc;
  }

  /** The off-heap bytes of the fold's UTxO table (all shards). */
  public long utxoOffHeapBytes() {
    long bytes = 0;
    for (int s = 0; s < ShardedCoinUtxoMap.SHARDS; s++) {
      bytes += utxo.shard(s).offHeapBytes();
    }
    return bytes;
  }

  /** Test-only: force the serial UTxO fold (see {@link #forceSerialFold}). */
  void forceSerialFold(boolean serial) {
    this.forceSerialFold = serial;
  }

  /**
   * Verify a whole batch's vkey witnesses, one signature at a time with the installed {@link
   * com.zw3rk.bean.crypto.Ed25519} backend (libsodium in production — cardano-node's exact
   * accept set), in parallel ({@link Witnessing#allVkeyWitnessesValid}). There is no batch path:
   * C-BATCHACC removed the ed25519-dalek batch verifier, which accepted signatures libsodium
   * rejects.
   */
  static boolean verifyWitnessBatch(List<Witnessing.TxWitnesses> batch) {
    return Witnessing.allVkeyWitnessesValid(batch);
  }

  /**
   * After a batch failed {@link #verifyWitnessBatch}: count each block holding an invalid vkey
   * witness and record the first offending transaction id. The batch check stays the fast path;
   * this runs only on failure.
   */
  private void attributeWitnessViolations(List<Object> decoded) {
    for (Object block : decoded) {
      if (!(block instanceof Segwit s)) {
        continue;
      }
      for (int i = 0; i < s.txs().size(); i++) {
        Witnessing.TxWitnesses tw =
            new Witnessing.TxWitnesses(s.txs().get(i), s.witnessSets().get(i));
        if (!verifyWitnessBatch(List.of(tw))) {
          witnessViolations++;
          if (firstWitnessViolation.get() == null) {
            firstWitnessViolation.compareAndSet(
                null, java.util.HexFormat.of().formatHex(tw.tx().txId()));
          }
          break; // one count per offending block
        }
      }
    }
  }

  /**
   * Seed one genesis/snapshot output: its {@code (txId, index)} and coin. Without its address the
   * fold no longer knows whether every input is a non-redeem one (HC12, {@link ByronTxRules}).
   */
  public void seedOutput(byte[] txId, long index, long coin) {
    byronAddressesKnown = false;
    utxo.put(txId, index, coin);
  }

  /**
   * Seed one output with its address (the raw Shelley address, or the CBOR of a Byron address), so
   * that a fold with the required-witness rule knows whose signature spends it.
   */
  public void seedOutput(byte[] txId, long index, long coin, byte[] address) {
    // A Byron address in CBOR starts with 0x82 (a 2-element array); a Shelley address whose header
    // byte is 0x82 is the Byron one (header type 8).
    if (address.length > 0 && address[0] == (byte) 0x82) {
      ByronTxRules.AddressFacts facts = ByronTxRules.addressFacts(address);
      if (facts == null) {
        unknownAddressOutpoints.add(outpoint(txId, index));
      } else if (facts.redeem()) {
        redeemOutpoints.add(outpoint(txId, index));
      }
    }
    utxo.put(txId, index, coin, requireWitnesses ? OutputCredential.ofAddress(address) : null);
  }

  /**
   * Seed one output with its credential as a checkpoint holds it ({@link FoldCheckpoint}). A
   * checkpoint carries neither the addresses nor the Byron update proposals before it, so the Byron
   * size and fee checks abstain from then on (HC12).
   */
  void seedOutputWithCredential(byte[] txId, long index, long coin, byte[] credential) {
    byronAddressesKnown = false;
    if (byronRules != null) {
      byronRules.forget("the fold started from a checkpoint");
    }
    byronCheckpointed = true;
    utxo.put(txId, index, coin, credential);
  }

  // Set once the fold took a checkpoint's outputs: parameters installed afterwards are not known to
  // be the ones in force at the checkpoint's block.
  private boolean byronCheckpointed;

  /**
   * HC12 (c): judge Byron transactions by their size, minimum fee, attributes and network magic
   * ({@link ByronTxRules}), with the network's Byron genesis parameters and the node
   * configuration's {@code RequiresNetworkMagic}. Called once, when the fold starts at the chain's
   * first block; a second call keeps the parameters the fold has followed since.
   *
   * @param networkMagic the setting, or {@code null} when it is not known (the network-magic check
   *     then refuses only what both settings refuse)
   */
  public void installByronTxRules(
      ByronTxRules.Genesis genesis, ByronTxRules.NetworkMagicSetting networkMagic) {
    if (byronRules != null || genesis == null) {
      return;
    }
    byronRules = new ByronTxRules.Context(genesis, networkMagic);
    if (byronCheckpointed) {
      byronRules.forget("the fold started from a checkpoint");
    }
  }

  private static java.nio.ByteBuffer outpoint(byte[] txId, long index) {
    java.nio.ByteBuffer key = java.nio.ByteBuffer.allocate(txId.length + Long.BYTES);
    key.put(txId).putLong(index).flip();
    return key;
  }

  /** Visit every live entry with its payment credential (all shards), for a checkpoint. */
  void forEachUtxoWithCredential(CoinUtxoMap.CredentialEntryConsumer consumer) {
    for (int s = 0; s < ShardedCoinUtxoMap.SHARDS; s++) {
      utxo.shard(s).forEachWithCredential(consumer);
    }
  }

  /**
   * Seed an AVVM (Byron) genesis balance: the redeem key's genesis output {@code (redeemTxId, 0)}.
   */
  public void seedByronAvvm(byte[] redeemPubKey, long coin) {
    seedByronAvvm(redeemPubKey, coin, java.util.OptionalLong.empty());
  }

  /**
   * Seed an AVVM balance of a genesis whose redeem addresses carry {@code testnetMagic} (CN130;
   * empty for mainnet, the one-argument overload).
   */
  public void seedByronAvvm(byte[] redeemPubKey, long coin, java.util.OptionalLong testnetMagic) {
    ByronGenesisUtxo.GenesisEntry e = ByronGenesisUtxo.avvmEntry(redeemPubKey, coin, testnetMagic);
    redeemOutpoints.add(outpoint(e.input().txId(), e.input().index()));
    utxo.put(e.input().txId(), e.input().index(), e.output().coin());
  }

  /** A decoded segwit block: its transactions, witness sets, and phase-2-invalid indices. */
  private record Segwit(
      List<Transaction> txs, List<WitnessSet> witnessSets, Set<Integer> invalid) {}

  /**
   * Decode one era-tagged block off the chain bytes — pure and stateless, so it is safe to run on
   * the parallel decode pass. Returns the raw bytes for a Byron block (arm &lt; 2; UTxO carry only,
   * applied later in order) or a decoded {@link Segwit} otherwise.
   */
  static Object decodeOne(byte[] raw) {
    return decodeOne(MemorySegment.ofArray(raw), raw);
  }

  /**
   * Zero-copy decode off a chunk slice (the throughput path; see {@link
   * ImmutableChunk#blockSlices}). Identical result to {@link #decodeOne(byte[])} but reads straight
   * from the chunk segment — no per-block {@code byte[]} materialisation, and only the items the
   * fold actually consumes (bodies, witness sets, invalid set) are copied out for the shared {@link
   * ConwayTx} decoders. For Alonzo transaction checks, reads the header to obtain the slot.
   */
  static Object decodeOneSlice(MemorySegment raw) {
    return decodeOne(raw, null);
  }

  /** The {@link Segwit} view of a CIP-176 non-segregated Dijkstra {@code block_body} (ZD22). */
  static Object segwitOfNonSegregated(byte[] blockBody) {
    ConwayBlockBody body =
        ConwayBlockBody.decodeNonSegregated(blockBody, LeiosSpecPin.ERA_PROTOCOL_MAJOR);
    List<Transaction> txs = new ArrayList<>();
    List<WitnessSet> sets = new ArrayList<>();
    Set<Integer> invalid = new java.util.HashSet<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.decoded()) {
        throw new CborException("non-segregated Dijkstra block carries an undecodable transaction");
      }
      if (!bt.valid()) {
        invalid.add(txs.size());
      }
      txs.add(bt.tx());
      sets.add(bt.witnessSet());
    }
    return new Segwit(txs, sets, invalid);
  }

  /** The pool deposit this fold judges with; negative when unknown (pool registrations unjudged). */
  long poolDeposit() {
    return poolDeposit;
  }

  /**
   * Decode one era-tagged block ({@code [arm, block]}) to its flat UTXOW witness batch (valid,
   * non-phase-2-invalid txs only) — the same batch {@link #applyDecoded} verifies. Package-private
   * for the witness regression test.
   */
  static List<Witnessing.TxWitnesses> witnessBatchOfBlock(byte[] rawBlock) {
    List<Witnessing.TxWitnesses> batch = new ArrayList<>();
    if (decodeOne(rawBlock) instanceof Segwit s) {
      for (int i = 0; i < s.txs().size(); i++) {
        batch.add(new Witnessing.TxWitnesses(s.txs().get(i), s.witnessSets().get(i)));
      }
    }
    return batch;
  }

  /**
   * The shared decode body. {@code seg} is the block's CBOR (a chunk slice or a wrapped {@code
   * byte[]}); {@code byronRaw}, when non-null, is the already-materialised {@code byte[]} to carry
   * for a Byron block (the {@code byte[]} path can reuse its input; the slice path materialises one
   * only when the block turns out to be Byron, which {@code ByronTx} needs as a {@code byte[]}).
   */
  private static Object decodeOne(MemorySegment seg, byte[] byronRaw) {
    CborReader r = new CborReader(seg);
    r.readArrayHeader(); // [arm, block]
    long rawArm = r.readUInt();
    if (rawArm < 0 || rawArm > 8) {
      throw new CborException("Unsupported HFC era arm: " + Long.toUnsignedString(rawArm));
    }
    int arm = (int) rawArm;
    if (arm < 2) {
      return byronRaw != null
          ? byronRaw
          : CborSegments.bytes(seg); // Byron — carried as-is (ByronTx needs byte[])
    }
    boolean preConway = arm < 7;
    // The node decodes the block at its era's decoder version (Conway 9, Dijkstra 12), and every
    // part of it — split and read — frames the RecD records that way (WS75, WS77).
    int decoderVersion = TxPartGrammar.decoderVersionOfBlockArm(arm);
    long n = r.readArrayHeader(); // [header, bodies, witnessSets, aux, invalid?]
    if (arm == 8 && n == 2) {
      // CIP-176 non-segregated Dijkstra block: [header, block_body] (ZD22). The one body element is
      // the whole block_body array, not a list of transaction bodies; read it with the reader the
      // live follow path uses (MultiEraStakingReplay does the same).
      r.skipValue(); // header
      long bodyStart = r.position();
      r.skipValue();
      byte[] blockBody = seg.asSlice(bodyStart, r.position() - bodyStart).toArray(
          java.lang.foreign.ValueLayout.JAVA_BYTE);
      return segwitOfNonSegregated(blockBody);
    }
    long headerStart = r.position();
    long headerLength = 0;
    MemorySegment bodies = null;
    MemorySegment witnessSets = null;
    MemorySegment invalid = null;
    for (long i = 0; i < n; i++) {
      // zero-copy slice, ending where the node's decoder ends the segment (WS75, TxPartGrammar)
      long start = r.position();
      if (i == 0) {
        r.skipValue();
        headerLength = r.position() - start;
      } else {
        TxPartGrammar.skipBodySegment(r, (int) Math.min(i - 1, 3), decoderVersion);
      }
      // Slice only the body segments the fold keeps.
      if (i == 1) {
        bodies = seg.asSlice(start, r.position() - start);
      } else if (i == 2) {
        witnessSets = seg.asSlice(start, r.position() - start);
      } else if (i == 4) {
        invalid = seg.asSlice(start, r.position() - start);
      }
    }
    if (n < 4 || bodies == null || witnessSets == null) {
      throw new CborException("Truncated Shelley+ block: expected at least 4 elements, got " + n);
    }
    // Pass the chunk slices straight to the zero-copy ConwayTx overloads (#22 L1) — no top-level
    // byte[] copy of the bodies/witness-sets/invalid segments. (Each body is still materialised
    // once
    // inside decodeBodies for its txid hash; that per-body copy is the remaining floor — #22 L3.)
    List<Transaction> txs = ConwayTx.decodeBodies(bodies, preConway, decoderVersion);
    // The witness-set rules follow the block's decoder version: below PV 9 an empty redeemer list
    // is legal; Conway (9) requires a present container to be non-empty; from 12 (a Dijkstra
    // block) the redeemers must be the map form and plutus_data must not repeat a datum
    // (noDuplicatesDatsDecoder, eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:337-356 at
    // a8202cd7f3, the same at d93c6546). HC25: pinning 9 here skipped the 12 rules for every
    // Dijkstra block on this gate.
    List<WitnessSet> sets =
        ConwayTx.decodeWitnessSets(witnessSets, preConway ? 8 : decoderVersion, decoderVersion);
    Set<Integer> inv = invalid != null ? ConwayTx.decodeInvalidTransactions(invalid) : Set.of();
    if (arm == Era.ALONZO.blockArm() && !txs.isEmpty()) {
      long slot =
          TPraosHeader.decode(CborSegments.bytes(seg.asSlice(headerStart, headerLength))).slot();
      for (Transaction tx : txs) {
        // Alonzo UTXO checks both predicates before UTXOS branches on the validity flag.
        Transaction.ValidityInterval interval = tx.validityInterval();
        if (!interval.hasStartedAt(slot) || interval.hasExpiredAt(slot)) {
          throw new CborException(
              "Alonzo OutsideValidityIntervalUTxO: slot "
                  + Long.toUnsignedString(slot)
                  + " for transaction "
                  + java.util.HexFormat.of().formatHex(tx.txId()));
        }
        if (tx.inputs().isEmpty()) {
          throw new CborException(
              "Alonzo InputSetEmptyUTxO: transaction "
                  + java.util.HexFormat.of().formatHex(tx.txId()));
        }
      }
    }
    return new Segwit(txs, sets, inv);
  }

  /**
   * Validate and apply one era-tagged block. For throughput, prefer {@link #applyBlocks} — a single
   * block's ~100 witnesses do not saturate the cores; a whole chunk's do.
   */
  /** The {@code cardanoBlock} arm of the Allegra era (Byron EBB 0, Byron 1, Shelley 2). */
  static final int ALLEGRA_ARM = 3;

  /** The arm of an era-tagged block, {@code [arm, block]}. */
  static int armOf(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    return (int) r.readUInt();
  }

  /**
   * The index of the first block of a batch before which the Shelley-to-Allegra translation runs,
   * or -1. It runs once, before the fold's first block of Allegra or later: on a chain that starts
   * there, or after a restart from a checkpoint written after it, it finds no redeem outputs and
   * takes nothing.
   */
  private int allegraSplit(int[] arms) {
    if (allegraPassed) {
      return -1;
    }
    for (int i = 0; i < arms.length; i++) {
      if (arms[i] >= ALLEGRA_ARM) {
        return i;
      }
    }
    return -1;
  }

  /**
   * Run the era translations due before a block of {@code arm}, now rather than at that block: for
   * a caller that reads the UTxO at an epoch boundary (the import tools' epoch probe), so that what
   * it reads is the state the next epoch starts from. Applying that block later does not run them
   * again.
   */
  public void enterArm(int arm) {
    if (!allegraPassed && arm >= ALLEGRA_ARM) {
      returnRedeemAddrsToReserves();
    }
  }

  private void noteLastArm(int arm) {
    if (arm >= 0) {
      lastArm = arm;
    }
    if (arm >= ALLEGRA_ARM) {
      allegraPassed = true;
    }
  }

  /**
   * The UTxO half of cardano-ledger's Shelley-to-Allegra translation (a8202cd7f3 {@code
   * eras/allegra/impl/src/Cardano/Ledger/Allegra/Translation.hs:59-72}, {@code
   * returnRedeemAddrsToReserves} in {@code Shelley/LedgerState/NewEpochState.hs:126-145}): the
   * outputs at redeem (AVVM) addresses the Byron-to-Shelley translation stashed ({@code
   * stashedAVVMAddresses}, the Byron UTxO's redeem outputs) leave the UTxO, and their coin goes to
   * the reserves, which this fold does not keep. The stash is this fold's redeem outpoints: Shelley
   * has no redeem witness, so none of them can be spent in between.
   *
   * <p>A fold restored from a checkpoint before Allegra does not know its redeem outputs (a
   * checkpoint holds no addresses): the translation then takes only those it knows. {@link
   * #redeemReturnIncomplete()} is set whenever the fold took an output without its address, which
   * also covers a restore after Allegra (where nothing is missing).
   */
  private void returnRedeemAddrsToReserves() {
    allegraPassed = true;
    // A fold that took an output without its address (a checkpoint, a coin-only seed) may not
    // know every redeem output: say so. A fold restored after Allegra also lands here, harmlessly.
    redeemReturnIncomplete = !byronAddressesKnown;
    for (java.nio.ByteBuffer op : redeemOutpoints) {
      byte[] txId = new byte[op.remaining() - Long.BYTES];
      op.duplicate().get(txId);
      long index = op.getLong(txId.length);
      long coin = utxo.remove(txId, index);
      if (coin != ShardedCoinUtxoMap.NOT_FOUND) {
        redeemReturnedOutputs++;
        redeemReturnedLovelace = Math.addExact(redeemReturnedLovelace, coin);
      }
    }
    redeemOutpoints.clear();
    LOG.log(
        redeemReturnIncomplete ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
        "[allegra] returnRedeemAddrsToReserves: "
            + redeemReturnedOutputs
            + " redeem output(s), "
            + redeemReturnedLovelace
            + " lovelace leave the UTxO for the reserves"
            + (redeemReturnIncomplete
                ? " (MAY BE INCOMPLETE: the fold took outputs without their addresses, e.g. from a"
                    + " checkpoint; one written before Allegra holds redeem outputs it cannot name)"
                : ""));
  }

  /** Redeem outputs the Shelley-to-Allegra translation took out of the UTxO (0 before it ran). */
  public long redeemReturnedOutputs() {
    return redeemReturnedOutputs;
  }

  /** Their lovelace. */
  public long redeemReturnedLovelace() {
    return redeemReturnedLovelace;
  }

  /** Whether the translation ran without knowing every redeem output (a restored fold). */
  public boolean redeemReturnIncomplete() {
    return redeemReturnIncomplete;
  }

  public void applyBlock(byte[] rawBlock) {
    applyBlocks(List.of(rawBlock));
  }

  /**
   * Validate and apply a batch of blocks (e.g. a whole ImmutableDB chunk) in chain order. The key
   * throughput move: decode every block, then verify <b>all</b> their vkey witnesses in ONE
   * parallel pass before the sequential UTxO fold. Witness verification is the replay's hot path
   * (~76% of time), and the Ed25519 verifications are independent + CPU-bound — so a big batch
   * saturates the cores (measured ~31k verifies/s on 8 cores with the libsodium backend, vs ~18k
   * for per-block batches of ~100). The UTxO transition then runs sequentially, in order, so the
   * result is identical to applying the blocks one at a time.
   */
  public void applyBlocks(List<byte[]> rawBlocks) {
    int split =
        allegraPassed
            ? -1
            : allegraSplit(rawBlocks.stream().mapToInt(MultiEraReplay::armOf).toArray());
    if (split >= 0) {
      if (split > 0) {
        applyBlocks(rawBlocks.subList(0, split));
      }
      returnRedeemAddrsToReserves();
      applyBlocks(rawBlocks.subList(split, rawBlocks.size()));
      return;
    }
    noteLastArm(rawBlocks.isEmpty() ? -1 : armOf(rawBlocks.get(rawBlocks.size() - 1)));
    // Phase 1 — decode every block in parallel. Decoding (CBOR parse of bodies + witness sets) is
    // pure and independent per block and was the 2nd-largest cost (~20%); the stream preserves
    // encounter order, so the sequential UTxO fold below is unchanged. Each element is a byte[]
    // (Byron raw, carried as-is) or a decoded Segwit.
    long t = phaseStart();
    ValidationTimers.Span decodeSpan = validationSpan();
    List<Object> decoded = rawBlocks.parallelStream().map(MultiEraReplay::decodeOne).toList();
    phaseEnd(0, t);
    stopValidationSpan(ValidationTimers.Phase.BODY_DECODE, decodeSpan);
    applyDecoded(decoded);
  }

  /**
   * Apply a batch of blocks that this fold's rules have already accepted, in chain order: the UTxO
   * transition and the value check of {@link #applyBlocks}, without the signature pass. For
   * rebuilding the fold of a store from its stored blocks after a restart (C7): every one of them
   * passed {@link #applyBlocks} before it was stored, and re-verifying their signatures is the
   * dominant cost of the fold. A caller must not use it for a block of any other origin.
   */
  public void refoldBlocks(List<byte[]> rawBlocks) {
    int split =
        allegraPassed
            ? -1
            : allegraSplit(rawBlocks.stream().mapToInt(MultiEraReplay::armOf).toArray());
    if (split >= 0) {
      if (split > 0) {
        refoldBlocks(rawBlocks.subList(0, split));
      }
      returnRedeemAddrsToReserves();
      refoldBlocks(rawBlocks.subList(split, rawBlocks.size()));
      return;
    }
    noteLastArm(rawBlocks.isEmpty() ? -1 : armOf(rawBlocks.get(rawBlocks.size() - 1)));
    fold(rawBlocks.parallelStream().map(MultiEraReplay::decodeOne).toList(), false);
  }

  /**
   * Validate and apply a whole ImmutableDB chunk in chain order — the <b>zero-copy throughput
   * path</b>. Identical semantics to {@link #applyBlocks}, but it slices the chunk into per-block
   * {@link MemorySegment} views ({@link ImmutableChunk#blockSlices}) instead of copying each block
   * into a {@code byte[]} three times, removing the dominant decode-time allocation. The slices
   * alias {@code chunk}, which is held alive for the whole call, so the parallel decode is safe
   * (heap-segment reads are thread-safe). Use {@code MemorySegment.ofArray(chunkBytes)} (zero-copy)
   * to wrap the bytes read off disk.
   */
  public void applyChunk(MemorySegment chunk) {
    applyChunkSlices(ImmutableChunk.blockSlices(chunk));
  }

  /**
   * Apply pre-sliced chunk blocks (see {@link ImmutableChunk#blockSlices}). Lets a caller that
   * already iterated the slices once — e.g. to print era transitions — hand them straight here
   * without re-slicing the chunk.
   */
  public void applyChunkSlices(List<ImmutableChunk.BlockSlice> slices) {
    int split =
        allegraPassed
            ? -1
            : allegraSplit(slices.stream().mapToInt(ImmutableChunk.BlockSlice::eraTag).toArray());
    if (split >= 0) {
      if (split > 0) {
        applyChunkSlices(slices.subList(0, split));
      }
      returnRedeemAddrsToReserves();
      applyChunkSlices(slices.subList(split, slices.size()));
      return;
    }
    noteLastArm(slices.isEmpty() ? -1 : slices.get(slices.size() - 1).eraTag());
    ValidationTimers.Span decodeSpan = validationSpan();
    List<Object> decoded =
        slices.parallelStream().map(s -> decodeOneSlice(s.raw())).toList();
    stopValidationSpan(ValidationTimers.Phase.BODY_DECODE, decodeSpan);
    applyDecoded(decoded);
  }

  /**
   * Phases 2–3 shared by {@link #applyBlocks} and {@link #applyChunk}: witness batch, then fold.
   */
  private void applyDecoded(List<Object> decoded) {
    // Phase 0 (optional) — harvest pool-registration relays for the ledger-peer source, before the
    // fold so we collect them even from a batch a later block makes fail. Gated: validation-only
    // replay (no sink) pays nothing. Only Segwit (Shelley-onward) blocks carry certificates.
    if (relaySink != NO_RELAY_SINK) {
      for (Object block : decoded) {
        if (block instanceof Segwit s) {
          List<String> relays = com.zw3rk.bean.node.sync.LedgerPeerHarvest.poolRelays(s.txs());
          if (!relays.isEmpty()) {
            relaySink.accept(relays);
          }
        }
      }
    }
    // Phase 2 — one big parallel UTXOW witness verification across the whole batch (a vkey witness
    // signs the tx id = Blake2b256 of the body). A failed batch is re-judged block by block
    // (attributeWitnessViolations): witnessViolations counts offending blocks.
    // A phase-2-invalid transaction is witness-checked too: its UTXOW runs before UTXOS decides the
    // script outcome (cardano-ledger Alonzo Rules/Utxow.hs `alonzoStyleWitness`: signatures are
    // verified for every transaction, `IsValid` only steers the UTXOS rule), so its vkey signatures
    // must be verified like any other (ZD23).
    int totalTxs = 0;
    for (Object block : decoded) {
      if (block instanceof Segwit s) {
        totalTxs += s.txs().size();
      }
    }
    List<Witnessing.TxWitnesses> batch = new ArrayList<>(totalTxs);
    for (Object block : decoded) {
      if (block instanceof Segwit s) {
        for (int i = 0; i < s.txs().size(); i++) {
          batch.add(new Witnessing.TxWitnesses(s.txs().get(i), s.witnessSets().get(i)));
        }
      }
    }
    long t = phaseStart();
    ValidationTimers.Span witnessSpan = validationSpan();
    if (!batch.isEmpty() && !verifyWitnessBatch(batch)) {
      // Rare failure path: re-judge block by block so the counter is per offending block and the
      // first offending transaction is recorded for the refusal message (HC70).
      attributeWitnessViolations(decoded);
    }
    phaseEnd(1, t);
    stopValidationSpan(ValidationTimers.Phase.BODY_WITNESS_VKEY, witnessSpan);
    fold(decoded, requireWitnesses);
    if (validationTimers != null) {
      validationTimers.applied(decoded.size(), totalTxs);
    }
  }

  /**
   * Phases 3–4 of {@link #applyDecoded}: the UTxO transition, then the value check and, with {@code
   * judgeWitnesses}, the required-witness check.
   */
  private void fold(List<Object> decoded, boolean judgeWitnesses) {
    // Phase 3 — UTxO mutation (consume inputs, produce outputs), collecting each valid tx's
    // deferred
    // conservation check. SHARD-PARALLEL when the whole batch is segwit (the deep-chain hot path
    // where the serial fold was the last single-core bottleneck); SERIAL otherwise (a mixed batch
    // with Byron blocks — early chain, header-bound anyway). Both yield identical UTxO state +
    // checks.
    boolean allSegwit = true;
    for (Object block : decoded) {
      if (!(block instanceof Segwit)) {
        allSegwit = false;
        break;
      }
    }
    long t = phaseStart();
    int totalTxs = 0;
    for (Object block : decoded) {
      if (block instanceof Segwit s) {
        totalTxs += s.txs().size();
      }
    }
    List<SpentBy> consumers = judgeWitnesses ? new ArrayList<>(totalTxs) : null;
    ValidationTimers.Span utxoSpan = validationSpan();
    List<ConsCheck> checks =
        (allSegwit && !forceSerialFold)
            ? shardParallelFold(decoded, consumers)
            : serialFold(decoded, consumers);
    phaseEnd(2, t);
    stopValidationSpan(ValidationTimers.Phase.BODY_UTXO, utxoSpan);
    t = phaseStart();
    ValidationTimers.Span ruleSpan = validationSpan();
    if (consumers != null) {
      // C7: every key the consumed outputs and the body name has signed (FoldWitnessRule). A pure
      // function of the transaction, its witness set and the credentials the fold just removed.
      missingWitnesses +=
          consumers.parallelStream()
              .filter(
                  c -> {
                    String missing =
                        FoldWitnessRule.firstMissing(
                            c.tx(), c.witnessSet(), c.credentials(), c.failed());
                    if (missing != null) {
                      noteSmallest(
                          firstMissingWitness,
                          missing
                              + " (transaction "
                              + java.util.HexFormat.of().formatHex(c.tx().txId())
                              + ")");
                    }
                    return missing != null;
                  })
              .count();
    }

    // Phase 4 — PARALLEL value conservation. isConserved is a pure function of the resolved input
    // coin + the tx body (no UTxO access), so the checks are independent across cores — lifting the
    // conservation arithmetic off the single serial-fold thread (M8-net #29).
    stopValidationSpan(ValidationTimers.Phase.BODY_WITNESS_RULE, ruleSpan);
    ValidationTimers.Span rulesSpan = validationSpan();
    conservationChecked += checks.size();
    conservationViolations +=
        checks.parallelStream()
            .filter(
                c -> {
                  boolean conserved =
                      FoldValueRule.conserved(
                          c.resolvedInputCoin(), c.tx(), keyDeposit, poolDeposit);
                  if (!conserved) {
                    noteValueViolation(c.tx().txId(), "consumed and produced differ");
                  }
                  return !conserved;
                })
            .count();
    phaseEnd(3, t);
    stopValidationSpan(ValidationTimers.Phase.BODY_RULES, rulesSpan);
  }

  /** Remember the first transaction that did not conserve value (failure path only). */
  private void noteValueViolation(byte[] txId, String what) {
    noteSmallest(
        firstValueViolation, java.util.HexFormat.of().formatHex(txId) + " (" + what + ")");
  }

  /**
   * AD72: keep the lexicographically smallest candidate, not the first to arrive. Shard threads and
   * parallel streams race, so first-wins named a different transaction run to run for the same
   * batch; the minimum of a fixed candidate set does not depend on arrival order.
   */
  static void noteSmallest(
      java.util.concurrent.atomic.AtomicReference<String> ref, String candidate) {
    ref.accumulateAndGet(candidate, (cur, next) -> cur == null || next.compareTo(cur) < 0 ? next : cur);
  }

  /** The serial UTxO fold (mixed Byron+segwit batches): in chain order, collecting conservation. */
  private List<ConsCheck> serialFold(List<Object> decoded, List<SpentBy> consumers) {
    List<ConsCheck> checks = new ArrayList<>();
    for (Object block : decoded) {
      if (block instanceof byte[] raw) {
        applyByronBlock(raw);
      } else {
        Segwit s = (Segwit) block;
        Set<Integer> invalidSet = s.invalid();
        boolean hasInvalid = !invalidSet.isEmpty();
        for (int i = 0; i < s.txs().size(); i++) {
          Transaction tx = s.txs().get(i);
          boolean invalid = hasInvalid && invalidSet.contains(i);
          byte[] credentials = null;
          if (consumers != null) {
            credentials =
                new byte[consumedInputs(tx, invalid).size() * CoinUtxoMap.CREDENTIAL_BYTES];
            consumers.add(new SpentBy(tx, s.witnessSets().get(i), credentials, invalid));
          }
          if (invalid) {
            applyInvalid(tx, credentials);
          } else {
            ConsCheck c = applyValidMutate(tx, credentials);
            if (c != null) {
              checks.add(c);
            }
          }
        }
      }
    }
    return checks;
  }

  /**
   * The SHARD-PARALLEL UTxO fold (M8-net #29, all-segwit batch): {@value ShardedCoinUtxoMap#SHARDS}
   * threads, one per shard, each doing a full in-order pass over the batch but applying only the
   * operations on <em>its</em> keys (an output and every input spending it share a shard — see
   * {@link ShardedCoinUtxoMap}), so the result is bit-identical to the serial fold while the
   * cache-miss-bound map probes run across cores. Each valid tx's resolved input-coin sum is
   * gathered across shards ({@link AtomicLongArray}; a tx's inputs may span shards), and an
   * unresolved input flags the tx out of the conservation check. The {@code vi} valid-tx index
   * advances identically on every thread, so the gather arrays line up.
   */
  /**
   * One shard's UTxO operation in chain order: an input (or collateral) removal when {@code in !=
   * null}, an output production otherwise. {@code vi} is the valid-tx index ({@code -1} for a
   * phase-2 failure's collateral); {@code txId} is the removed input's id (extracted once) or the
   * produced outputs' tx id; {@code spent}/{@code credOffset} is the credential slot the removal
   * reports into ({@code null} when the witness rule is off).
   */
  private record ShardOp(
      Transaction tx,
      int vi,
      Transaction.Input in,
      byte[] txId,
      byte[] spent,
      int credOffset,
      boolean probe) {
    ShardOp(
        Transaction tx, int vi, Transaction.Input in, byte[] txId, byte[] spent, int credOffset) {
      this(tx, vi, in, txId, spent, credOffset, false);
    }

    /** CN17: a presence check of the input the ledger does not consume; it changes nothing. */
    static ShardOp probe(Transaction tx, Transaction.Input in, byte[] txId) {
      return new ShardOp(tx, -1, in, txId, null, 0, true);
    }
  }

  private List<ConsCheck> shardParallelFold(List<Object> decoded, List<SpentBy> consumers) {
    int total = 0;
    for (Object block : decoded) {
      total += ((Segwit) block).txs().size();
    }
    List<Transaction> validTxs = new ArrayList<>(total);
    // C7: where each shard thread leaves the credential of an input it removed, per transaction in
    // batch order (valid or not). One array per transaction, one fixed position per input, so two
    // threads never write the same bytes. Null when the witness rule is off.
    List<byte[]> spentCredentials = consumers == null ? null : new ArrayList<>(total);
    // One chain-ordered op list per shard: each input is extracted (and hashed for its shard)
    // once here instead of once per shard thread, and each thread then walks only its own ops.
    @SuppressWarnings("unchecked")
    List<ShardOp>[] shardOps = new List[ShardedCoinUtxoMap.SHARDS];
    for (int s = 0; s < shardOps.length; s++) {
      shardOps[s] = new ArrayList<>();
    }
    for (Object block : decoded) {
      Segwit s = (Segwit) block;
      // PERF-BOX-R3-12: most blocks carry no invalid txs — skip the set probe per tx.
      Set<Integer> invalid = s.invalid();
      boolean hasInvalid = !invalid.isEmpty();
      for (int i = 0; i < s.txs().size(); i++) {
        Transaction tx = s.txs().get(i);
        boolean invalidTx = hasInvalid && invalid.contains(i);
        byte[] spent = null;
        if (consumers != null) {
          spent = new byte[consumedInputs(tx, invalidTx).size() * CoinUtxoMap.CREDENTIAL_BYTES];
          spentCredentials.add(spent);
          consumers.add(new SpentBy(tx, s.witnessSets().get(i), spent, invalidTx));
        }
        if (invalidTx) {
          // CN17: validateBadInputsUTxO runs over inputs ∪ collateral, so a failed transaction's
          // regular inputs must be present although they are not consumed.
          for (Transaction.Input in : tx.inputs()) {
            byte[] inId = in.txIdReadOnly();
            shardOps[ShardedCoinUtxoMap.shardOf(inId)].add(ShardOp.probe(tx, in, inId));
          }
          List<Transaction.Input> collateral = tx.collateral().inputs();
          for (int k = 0; k < collateral.size(); k++) {
            Transaction.Input in = collateral.get(k);
            byte[] inId = in.txIdReadOnly();
            shardOps[ShardedCoinUtxoMap.shardOf(inId)].add(
                new ShardOp(tx, -1, in, inId, spent, k * CoinUtxoMap.CREDENTIAL_BYTES));
          }
          if (tx.collateral().returnOutput() != null) {
            byte[] txId = tx.txId();
            shardOps[ShardedCoinUtxoMap.shardOf(txId)].add(
                new ShardOp(tx, -1, null, txId, null, 0));
          }
        } else {
          int vi = validTxs.size();
          validTxs.add(tx);
          // CN17: and a valid one's collateral inputs, which are not consumed either.
          for (Transaction.Input in : tx.collateral().inputs()) {
            byte[] inId = in.txIdReadOnly();
            shardOps[ShardedCoinUtxoMap.shardOf(inId)].add(ShardOp.probe(tx, in, inId));
          }
          List<Transaction.Input> inputs = tx.inputs();
          for (int k = 0; k < inputs.size(); k++) {
            Transaction.Input in = inputs.get(k);
            byte[] inId = in.txIdReadOnly();
            shardOps[ShardedCoinUtxoMap.shardOf(inId)].add(
                new ShardOp(tx, vi, in, inId, spent, k * CoinUtxoMap.CREDENTIAL_BYTES));
          }
          if (!tx.outputs().isEmpty()) {
            byte[] txId = tx.txId();
            shardOps[ShardedCoinUtxoMap.shardOf(txId)].add(
                new ShardOp(tx, vi, null, txId, null, 0));
          }
        }
      }
    }
    txApplied += validTxs.size();
    int n = validTxs.size();
    AtomicLongArray resolved = new AtomicLongArray(n);
    boolean[] unresolved = new boolean[n]; // write-true idempotent; visible after the parallel join
    // C7: the collateral a failed transaction gave up, summed across the shard threads, to hold
    // against its collateral return. Failed transactions are rare, so a map costs nothing.
    java.util.concurrent.ConcurrentHashMap<Transaction, java.util.concurrent.atomic.LongAdder>
        collateralTaken = new java.util.concurrent.ConcurrentHashMap<>();
    // A-MED-16: unresolved INPUTS (not txs) seen across the shard threads — the same divergence
    // counter the serial fold keeps, so the two paths report identically. Contention-free in
    // practice:
    // a sound fold never increments it.
    java.util.concurrent.atomic.AtomicLong dangling = new java.util.concurrent.atomic.AtomicLong();

    boolean keep = utxo.keepsCredentials();
    IntStream.range(0, ShardedCoinUtxoMap.SHARDS)
        .parallel()
        .forEach(
            shardIdx -> {
              CoinUtxoMap shard = utxo.shard(shardIdx);
              byte[] produced = keep ? new byte[CoinUtxoMap.CREDENTIAL_BYTES] : null;
              // Only this shard's ops, still in exact chain order: the same removes, puts,
              // resolved/unresolved marks, dangling counts and collateral sums as the full
              // in-order pass, without re-testing every input's shard.
              for (ShardOp op : shardOps[shardIdx]) {
                if (op.probe()) {
                  if (!shard.contains(op.txId(), op.in().index())) {
                    dangling.incrementAndGet(); // CN17: the non-consumed side is not in the UTxO
                    noteDangling(op.tx(), op.in());
                  }
                } else if (op.vi() < 0) {
                  // Phase-2 failure: collateral consumed, collateral return produced at TxIx =
                  // number of outputs.
                  if (op.in() != null) {
                    long c = shard.remove(op.txId(), op.in().index(), op.spent(), op.credOffset());
                    if (c == CoinUtxoMap.NOT_FOUND) {
                      dangling.incrementAndGet(); // C7: collateral that is not in the UTxO
                      noteDangling(op.tx(), op.in());
                    } else {
                      collateralTaken
                          .computeIfAbsent(
                              op.tx(), unused -> new java.util.concurrent.atomic.LongAdder())
                          .add(c);
                    }
                  } else {
                    Transaction.Output back = op.tx().collateral().returnOutput();
                    if (back != null) {
                      shard.put(
                          op.txId(),
                          op.tx().outputs().size(),
                          back.value().coin(),
                          credentialOf(back, produced));
                    }
                  }
                } else if (op.in() != null) {
                  long c = shard.remove(op.txId(), op.in().index(), op.spent(), op.credOffset());
                  if (c == CoinUtxoMap.NOT_FOUND) {
                    unresolved[op.vi()] = true;
                    dangling.incrementAndGet(); // A-MED-16 (mirrors the serial fold)
                    noteDangling(op.tx(), op.in());
                  } else {
                    resolved.addAndGet(op.vi(), c);
                  }
                } else {
                  Transaction tx = op.tx();
                  for (int j = 0; j < tx.outputs().size(); j++) {
                    Transaction.Output out = tx.outputs().get(j);
                    shard.put(op.txId(), j, out.value().coin(), credentialOf(out, produced));
                  }
                }
              }
            });

    danglingInputs += dangling.get(); // A-MED-16: surface what the shard threads could not resolve
    for (Object block : decoded) {
      Segwit s = (Segwit) block;
      for (int i : s.invalid()) {
        if (i >= 0 && i < s.txs().size()) {
          Transaction tx = s.txs().get(i);
          java.util.concurrent.atomic.LongAdder taken = collateralTaken.get(tx);
          requireCollateralCoversItsReturn(tx, taken == null ? 0 : taken.sum());
        }
      }
    }
    List<ConsCheck> checks = new ArrayList<>(total);
    for (int vi = 0; vi < n; vi++) {
      Transaction tx = validTxs.get(vi);
      if (!unresolved[vi]) {
        checks.add(new ConsCheck(tx, resolved.get(vi)));
      }
    }
    return checks;
  }

  /** A conservation check deferred to the parallel pass: the tx + its resolved input-coin sum. */
  private record ConsCheck(Transaction tx, long resolvedInputCoin) {}

  /**
   * A required-witness check deferred to the parallel pass: a transaction, its witness set, and the
   * payment credentials of the outputs it consumed ({@value CoinUtxoMap#CREDENTIAL_BYTES} bytes
   * each, in the order of the inputs; an input that did not resolve leaves zeros, which ask for no
   * signature — the inputs rule refuses that batch already).
   */
  private record SpentBy(
      Transaction tx, WitnessSet witnessSet, byte[] credentials, boolean failed) {}

  /** The inputs the ledger takes from a transaction: its collateral when its scripts failed. */
  private static List<Transaction.Input> consumedInputs(Transaction tx, boolean invalid) {
    return invalid ? tx.collateral().inputs() : tx.inputs();
  }

  /**
   * Apply a valid transaction's UTxO mutation (consume inputs, produce outputs) in chain order, and
   * return the {@link ConsCheck} for the parallel value-conservation pass — or {@code null} when no
   * check applies (an unresolved input, or a pool-registration deposit that needs pool state). The
   * mutation MUST stay serial (an input must see prior txs' outputs); the conservation check is a
   * pure function of the resolved coin sum + the tx body, so it is split out and parallelized
   * (M8-net #29). Behaviour is identical to checking inline.
   */
  private ConsCheck applyValidMutate(Transaction tx, byte[] spentCredentials) {
    txApplied++;
    long resolvedInputCoin = 0;
    boolean allResolved = true;
    // CN17: collateral inputs are not consumed by a valid transaction but must be present
    // (validateBadInputsUTxO over inputs ∪ collateral). Probed before any removal.
    for (Transaction.Input in : tx.collateral().inputs()) {
      if (!utxo.contains(in.txIdReadOnly(), in.index())) {
        danglingInputs++;
        noteDangling(tx, in);
      }
    }
    List<Transaction.Input> inputs = tx.inputs();
    for (int k = 0; k < inputs.size(); k++) {
      Transaction.Input in = inputs.get(k);
      long coin =
          utxo.remove(
              in.txIdReadOnly(), in.index(), spentCredentials, k * CoinUtxoMap.CREDENTIAL_BYTES);
      if (coin == ShardedCoinUtxoMap.NOT_FOUND) {
        allResolved = false;
        // A-MED-16: COUNT it. An input the carried UTxO cannot resolve means this fold's UTxO has
        // diverged from the chain's (the σ-7 duplicate-outRef class is detected exactly here), yet
        // only the Byron path counted — so the diagnostic reported danglingInputs=0 while the
        // segwit
        // eras silently absorbed every miss and the conservation check was merely skipped for the
        // tx.
        danglingInputs++;
        noteDangling(tx, in);
      } else {
        resolvedInputCoin += coin;
      }
    }
    for (int j = 0; j < tx.outputs().size(); j++) {
      Transaction.Output out = tx.outputs().get(j);
      utxo.put(tx.txId(), j, out.value().coin(), credentialOf(out, serialScratch()));
    }
    return allResolved ? new ConsCheck(tx, resolvedInputCoin) : null;
  }

  // One reusable credential buffer for the serial paths (the map copies it on put).
  private byte[] serialCredential;

  private byte[] serialScratch() {
    if (!utxo.keepsCredentials()) {
      return null;
    }
    if (serialCredential == null) {
      serialCredential = new byte[CoinUtxoMap.CREDENTIAL_BYTES];
    }
    return serialCredential;
  }

  /**
   * The payment credential of {@code out} written into {@code scratch} and returned, or {@code
   * null} when the fold keeps no credentials ({@code scratch} is null then).
   */
  private static byte[] credentialOf(Transaction.Output out, byte[] scratch) {
    if (scratch != null) {
      OutputCredential.ofAddress(out.addressReadOnly(), scratch, 0);
    }
    return scratch;
  }

  /**
   * Apply a Byron block's transactions to the carried UTxO: consume each input, produce each output
   * (Byron {@code TxOut = (address, coin)}). Byron's fee is implicit (input − output), so there is
   * no stated value to check; the structural invariant is no-dangling, carried forward so a later
   * Shelley transaction can spend a Byron-era output. Byron witness verification is a separate
   * scheme (see {@code ByronWitness}/{@code MainnetByronWitnessIT}); this engine handles the UTxO
   * carry.
   */
  private void applyByronBlock(byte[] rawBlock) {
    final ByronTx.Body body;
    try {
      body = ByronTx.decodeBlock(rawBlock);
    } catch (CborException e) {
      if (e.getMessage() != null && e.getMessage().startsWith("Byron TxOut coin out of ")) {
        throw new IllegalArgumentException(e.getMessage(), e);
      }
      throw e;
    }
    // HC12 (c): the chain tick at the block's slot (the epoch transition adopts a stable candidate)
    // comes before the block's transactions, which are judged under the parameters it leaves.
    ByronUpdates.Place place = byronRules == null ? null : byronRules.enterBlock(rawBlock);
    for (ByronTx tx : body.txs()) {
      byronTxApplied++;
      java.math.BigInteger in = java.math.BigInteger.ZERO;
      boolean allResolved = true;
      boolean allRedeem = true;
      boolean aKnownNonRedeem = false;
      for (ByronTx.Input input : tx.inputs()) {
        // isRedeemUTxO (UTxO/UTxO.hs:190-194) reads the address of each spent output: a redeem
        // one, one whose address the fold could not read (L2), or one it knows is neither.
        java.nio.ByteBuffer spent = outpoint(input.txId(), input.index());
        boolean redeem = redeemOutpoints.remove(spent);
        boolean unknownAddress = !redeem && unknownAddressOutpoints.remove(spent);
        if (!redeem) {
          allRedeem = false;
          aKnownNonRedeem |= !unknownAddress && byronAddressesKnown;
        }
        long coin = utxo.remove(input.txId(), input.index());
        if (coin == ShardedCoinUtxoMap.NOT_FOUND) {
          danglingInputs++;
          allResolved = false;
          noteDangling(tx.txId(), input.txId(), input.index());
        } else {
          in = in.add(java.math.BigInteger.valueOf(coin));
        }
      }
      List<ByronTx.Output> outs = tx.outputs();
      java.math.BigInteger out = java.math.BigInteger.ZERO;
      List<ByronTxRules.AddressFacts> outFacts = new ArrayList<>(outs.size());
      for (int j = 0; j < outs.size(); j++) {
        ByronTxRules.AddressFacts facts = ByronTxRules.addressFacts(outs.get(j).address());
        outFacts.add(facts);
        if (facts == null) {
          unknownAddressOutpoints.add(outpoint(tx.txId(), j));
        } else if (facts.redeem()) {
          redeemOutpoints.add(outpoint(tx.txId(), j));
        }
        long outCoin = outs.get(j).coin();
        if (outCoin < 0 || outCoin > ByronTx.MAX_LOVELACE) {
          throw new IllegalArgumentException(
              "Byron TxOut coin out of [0, "
                  + ByronTx.MAX_LOVELACE
                  + "] range: "
                  + Long.toUnsignedString(outCoin));
        }
        byte[] credential = serialScratch();
        if (credential != null) {
          OutputCredential.ofAddress(outs.get(j).address(), credential, 0);
        }
        utxo.put(tx.txId(), j, outCoin, credential);
        out = out.add(java.math.BigInteger.valueOf(outCoin));
      }
      // C7: a Byron transaction's fee is its inputs less its outputs and is never negative
      // (FoldValueRule). Judged only when every input resolved, like the value rule.
      if (allResolved) {
        conservationChecked++;
        if (out.compareTo(in) > 0) {
          conservationViolations++;
          noteValueViolation(tx.txId(), "a Byron transaction's outputs exceed its inputs");
        }
      }
      // HC12 (c): validateTxAux's size and minimum fee, validateTx's attributes and network magic
      // (ByronTxRules), under the parameters adopted at this block (ByronUpdates).
      ByronTxRules.Judgement verdict =
          ByronTxRules.judge(
              byronRules,
              tx,
              outFacts,
              allResolved ? in.subtract(out) : null,
              allRedeem ? Boolean.TRUE : aKnownNonRedeem ? Boolean.FALSE : null);
      switch (verdict.verdict()) {
        case PASS -> byronRuleJudged++;
        case ABSTAIN -> byronRuleAbstained++;
        case FAIL -> {
          byronRuleViolations++;
          if (firstByronRuleViolation == null) {
            firstByronRuleViolation =
                java.util.HexFormat.of().formatHex(tx.txId()) + " (" + verdict.failure() + ")";
          }
        }
      }
    }
    if (byronRules != null) {
      byronRules.leaveBlock(place, rawBlock, body.updatePayload());
    }
  }

  private void applyInvalid(Transaction tx, byte[] spentCredentials) {
    // Phase-2 failure: collateral consumed, collateral return produced at TxIx = number of outputs.
    long taken = 0;
    // CN17: a failed transaction's regular inputs are not consumed but must be present too.
    for (Transaction.Input in : tx.inputs()) {
      if (!utxo.contains(in.txIdReadOnly(), in.index())) {
        danglingInputs++;
        noteDangling(tx, in);
      }
    }
    List<Transaction.Input> collateral = tx.collateral().inputs();
    for (int k = 0; k < collateral.size(); k++) {
      Transaction.Input in = collateral.get(k);
      long coin =
          utxo.remove(
              in.txIdReadOnly(), in.index(), spentCredentials, k * CoinUtxoMap.CREDENTIAL_BYTES);
      if (coin == ShardedCoinUtxoMap.NOT_FOUND) {
        danglingInputs++; // C7: collateral that is not in the UTxO
        noteDangling(tx, in);
      } else {
        taken += coin;
      }
    }
    if (tx.collateral().returnOutput() != null) {
      utxo.put(
          tx.txId(),
          tx.outputs().size(),
          tx.collateral().returnOutput().value().coin(),
          credentialOf(tx.collateral().returnOutput(), serialScratch()));
    }
    requireCollateralCoversItsReturn(tx, taken);
  }

  /**
   * C7: a transaction whose scripts failed gets back at most the collateral it gave up ({@link
   * FoldValueRule}). {@code taken} is the summed coin of its collateral inputs that resolved; a
   * collateral input that did not resolve is the inputs rule's refusal already.
   */
  private void requireCollateralCoversItsReturn(Transaction tx, long taken) {
    Transaction.Output back = tx.collateral().returnOutput();
    if (back != null && Long.compareUnsigned(back.value().coin(), taken) > 0) {
      conservationViolations++;
      noteValueViolation(tx.txId(), "the collateral return exceeds the collateral");
    }
  }

  private void noteDangling(Transaction tx, Transaction.Input in) {
    noteDangling(tx.txId(), in.txId(), in.index());
  }

  /** Remember the first unresolved input (failure path only; see {@link #firstDanglingInput}). */
  private void noteDangling(byte[] spendingTxId, byte[] txId, long index) {
    java.util.HexFormat hex = java.util.HexFormat.of();
    noteSmallest(
        firstDanglingInput,
        hex.formatHex(txId)
            + "#"
            + Long.toUnsignedString(index)
            + " (spent by transaction "
            + hex.formatHex(spendingTxId)
            + ")");
  }

  public int utxoSize() {
    return utxo.size();
  }

  /**
   * Visit every live {@code (txId, index) -> coin} UTxO entry (all shards) — for dumps /
   * cross-checks.
   */
  public void forEachUtxo(CoinUtxoMap.EntryConsumer consumer) {
    for (int s = 0; s < ShardedCoinUtxoMap.SHARDS; s++) {
      utxo.shard(s).forEach(consumer);
    }
  }

  public long txApplied() {
    return txApplied;
  }

  public long conservationChecked() {
    return conservationChecked;
  }

  /** Blocks containing at least one invalid vkey witness (0 for a valid chain). */
  public long witnessViolations() {
    return witnessViolations;
  }

  /**
   * The first transaction id with an invalid vkey signature, or {@code null} while {@link
   * #witnessViolations()} is 0. For a refusal message.
   */
  public String firstWitnessViolation() {
    return firstWitnessViolation.get();
  }

  /**
   * Transactions that broke the value rule ({@link FoldValueRule}): a valid transaction whose
   * consumed and produced value differ, a failed one whose collateral return exceeds its
   * collateral, a Byron one whose outputs exceed its inputs. 0 for a valid chain.
   */
  public long conservationViolations() {
    return conservationViolations;
  }

  /**
   * The first transaction that broke the value rule, as {@code txid (what)}, or {@code null} while
   * {@link #conservationViolations()} is 0. For a refusal message.
   */
  public String firstValueViolation() {
    return firstValueViolation.get();
  }

  /**
   * Transactions that lack a signature the required-witness rule asks for ({@link
   * FoldWitnessRule}). 0 for a valid chain, and always 0 for a fold built without the rule.
   */
  public long missingWitnesses() {
    return missingWitnesses;
  }

  /**
   * The first missing signature, as {@code keyhash (transaction …)}, or {@code null} while {@link
   * #missingWitnesses()} is 0. For a refusal message.
   */
  public String firstMissingWitness() {
    return firstMissingWitness.get();
  }

  /** The stake-key deposit and the pool deposit the value rule judges with (pool: -1 unknown). */
  public String deposits() {
    return "keyDeposit="
        + keyDeposit
        + " poolDeposit="
        + (poolDeposit < 0 ? "unknown" : poolDeposit);
  }

  /** Byron transactions applied (UTxO carry only). */
  public long byronTxApplied() {
    return byronTxApplied;
  }

  /**
   * Byron transactions every check of {@link ByronTxRules} judged and accepted (HC12 (c)): size,
   * minimum fee, attributes and network magic.
   */
  public long byronRuleJudged() {
    return byronRuleJudged;
  }

  /**
   * Byron transactions accepted because at least one check of {@link ByronTxRules} abstained: it
   * lacked a fact (the genesis parameters, the update state after a checkpoint start or an
   * unreadable block, an input's address, the network-magic setting; {@link ByronTxRules} lists
   * them). Counted, never refused.
   */
  public long byronRuleAbstained() {
    return byronRuleAbstained;
  }

  /**
   * Byron transactions that fail a check of {@link ByronTxRules} under the parameters adopted at
   * their block: too large, below the minimum fee, too many unknown attributes, or an output of the
   * wrong network. 0 for a valid chain.
   */
  public long byronRuleViolations() {
    return byronRuleViolations;
  }

  /**
   * The first Byron transaction that failed {@link ByronTxRules}, as {@code txid (check)}, or
   * {@code null} while {@link #byronRuleViolations()} is 0. For a refusal message.
   */
  public String firstByronRuleViolation() {
    return firstByronRuleViolation;
  }

  /** The Byron update system's events, for a report ({@link ByronTxRules.Context#events}). */
  public List<String> byronUpdateEvents() {
    return byronRules == null ? List.of() : byronRules.events();
  }

  /** What the Byron rules judge with, for a report line ({@code none} when not installed). */
  public String byronRuleParameters() {
    return byronRules == null ? "none" : byronRules.describe();
  }

  /**
   * Inputs that did not resolve to a carried UTxO entry (0 for a well-formed from-genesis replay).
   *
   * <p>C7: what is counted is every input the fold <em>consumes</em>: the inputs of a valid
   * transaction, the collateral inputs of a transaction whose scripts failed, and the inputs of a
   * Byron transaction. That is the part of {@code validateBadInputsUTxO} (cardano-ledger a8202cd7f3
   * {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:468-476}) that moves value.
   * From Alonzo on the node applies the same test to inputs a transaction names and does not
   * consume ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:549}, inputs and
   * collateral; {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:390}, with the
   * reference inputs): the collateral and reference inputs of a valid transaction, and the inputs
   * and reference inputs of one whose scripts failed. This fold does not look those up, so it does
   * not count them: no value moves through them.
   *
   * <p>A-MED-16: counted across <b>all</b> eras — Byron and segwit (Shelley→Conway), serial and
   * shard-parallel fold alike. The segwit paths used to absorb an unresolved input silently (they
   * only dropped the transaction's value-conservation check), so this — the detection channel for
   * the σ-7 duplicate-outRef class — read 0 while the folded UTxO diverged from the chain's.
   */
  public long danglingInputs() {
    return danglingInputs;
  }

  /**
   * The first input this fold could not resolve, as {@code txid#index (spent by transaction …)}, or
   * {@code null} while {@link #danglingInputs()} is 0. For a refusal message.
   */
  public String firstDanglingInput() {
    return firstDanglingInput.get();
  }
}
