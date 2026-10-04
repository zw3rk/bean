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
package com.zw3rk.bean.node.mithril;

/**
 * The per-beacon attempt ledger every entity's signing attempts are recorded against (interface
 * freeze S0, {@code lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I1; REVIEW §3:
 * "per-beacon ledger keyed on the full beacon ... one open message at a time in enum order").
 * Mirrors upstream's {@code SignedBeaconStore} (draft §7.5, {@code
 * mithril-signer/.../certifier.rs:41-53}): its purpose is to make "have I already dealt with this
 * exact beacon" and "how many attempts has it had" durable across restarts, persisted under {@code
 * <db>/mithril/ledger} (plan §4 I1) — <b>not</b> implemented here. S0 freezes only the contract;
 * MW1 (plan §5 S1) implements and persists it.
 *
 * <p>Keyed on {@link SignedEntityKind} + a beacon key (see {@link #beaconKey}), never on epoch
 * alone: H2/REVIEW §3 note that {@code CardanoDatabase} re-signs the <em>same</em> epoch at
 * successive immutable-file numbers — {@code (658,9224)} then {@code (659,9224)} are two distinct
 * beacons of the same kind that must not collide in the ledger.
 *
 * <p>{@link #handled} answers the loop's per-tick "is there anything left to do for this beacon"
 * question (H2: upstream marks a beacon handled even on {@code LOTTERY_LOST} or a terminal
 * aggregator response, specifically so a from-genesis {@code CardanoDatabase} attempt — whose
 * digest recompute can cost the whole open-message window, H2 — is never repeated every tick for
 * the ~6 h the beacon stays open). {@link #record} is how a tick reports what happened, carrying
 * the {@link MithrilSignerLoop.TickOutcome} and the 1-based attempt number within this beacon (for
 * the ≤3-attempt backoff policy, REVIEW M8).
 */
public interface BeaconLedger {

  /**
   * True once {@link #record} has been called for this exact {@code (kind, beaconKey)} with an
   * outcome the policy treats as terminal for the beacon (signed, lottery-lost, or exhausted
   * retries — the policy, not this interface, decides which outcomes are terminal; S0 defines no
   * policy). False for a beacon never recorded, or recorded only with a non-terminal outcome (e.g.
   * a retryable network {@code ERROR}).
   */
  boolean handled(SignedEntityKind kind, String beaconKey);

  /**
   * Record the outcome of one attempt at {@code (kind, beaconKey)}. {@code attempt} is the 1-based
   * count of attempts at this exact beacon so far, including this one — callers compute it (e.g.
   * from a prior {@link #attempts} read), this interface does not increment anything implicitly.
   * Idempotent in the sense that calling it again for an already-terminal beacon must not
   * "un-handle" it (an implementation may choose to ignore, overwrite, or append; S0 leaves that to
   * MW1, but {@link #handled} must stay true once any terminal outcome has been recorded for the
   * beacon).
   */
  void record(
      SignedEntityKind kind, String beaconKey, MithrilSignerLoop.TickOutcome outcome, int attempt);

  /**
   * How many attempts have been recorded for {@code (kind, beaconKey)} so far (0 if never
   * recorded). Lets a caller compute the next {@code attempt} number for {@link #record} and
   * enforce the ≤3-attempt backoff (REVIEW M8) without keeping its own counter.
   */
  int attempts(SignedEntityKind kind, String beaconKey);

  /**
   * The stable, human-readable ledger key for {@code beacon} — its {@link Beacon#entityTypeJson()}
   * verbatim. This is already unique per {@code (kind, beacon coordinates)} (the kind is embedded
   * in the JSON's outer tag) and doubles as a debugging-friendly log correlation id, so {@link
   * BeaconLedger} implementations and callers use this rather than inventing a second encoding.
   */
  static String beaconKey(Beacon beacon) {
    return beacon.entityTypeJson();
  }
}
