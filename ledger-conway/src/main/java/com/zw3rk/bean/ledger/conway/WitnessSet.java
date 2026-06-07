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

import java.util.List;

/**
 * A Conway transaction witness set, restricted (for M2 phase-1) to vkey
 * witnesses. Script/bootstrap/Plutus witnesses are not yet modelled.
 */
public record WitnessSet(List<VkeyWitness> vkeyWitnesses) {

  /** A vkey witness: an Ed25519 public key (32B) and signature (64B). */
  public record VkeyWitness(byte[] vkey, byte[] signature) {}
}
