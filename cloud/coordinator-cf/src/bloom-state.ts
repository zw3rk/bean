// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// The pure accumulation core of the incremental bloom (BloomDO). It wraps the byte-identical
// BloomFilter with dirty-tracking and a generation-stamping snapshot, so the Durable Object stays a
// thin shell of CF glue (storage / alarm / KV) — and this logic is testable in plain node.

import { BloomFilter } from "./bloom.ts";

export class BloomState {
  /** The id is added on every body PUT; the bloom is a pre-filter, so duplicates are harmless. */
  private bloom: BloomFilter;
  /** True once an id has been added since the last `markFlushed()` — gates the debounced flush. */
  dirty = false;

  private constructor(
    /** The network whose bodies this state tracks — the KV key is `bloom:<network>`. */
    public network: string,
    bloom: BloomFilter,
  ) {
    this.bloom = bloom;
  }

  static empty(network: string, m: number, k: number): BloomState {
    return new BloomState(network, BloomFilter.empty(m, k, 0n));
  }

  /** Reload from a persisted snapshot (cold start after eviction). */
  static fromBytes(network: string, wire: Uint8Array): BloomState {
    return new BloomState(network, BloomFilter.fromBytes(wire));
  }

  add(id: Uint8Array): void {
    this.bloom.add(id);
    this.dirty = true;
  }

  mightContain(id: Uint8Array): boolean {
    return this.bloom.mightContain(id);
  }

  /**
   * Serialize with a fresh `generation` (monotonic, the caller passes `Date.now()`), so a sentry's
   * `have=` check sees a newer bloom and refetches. Reuses the bit array (a serialization snapshot).
   */
  snapshot(generation: bigint): Uint8Array {
    return new BloomFilter(this.bloom.m, this.bloom.k, generation, this.bloom.bits).toBytes();
  }

  markFlushed(): void {
    this.dirty = false;
  }
}
