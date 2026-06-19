// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

//! C-ABI shim over `ed25519_dalek::verify_batch` for the cardano-bean from-genesis
//! replay (settled-history only — see Cargo.toml / lode/research/performance/ed25519-batch.md).
//!
//! Rule 10: we do not implement a primitive — `verify_batch` is ed25519-dalek's,
//! the same RustCrypto curve25519 used widely and audited. This file only marshals
//! the contiguous byte buffers the JVM (FFM) passes across the boundary.

use ed25519_dalek::{verify_batch, Signature, VerifyingKey};
use std::slice;

/// Batch-verify `n` Ed25519 signatures. The buffers are contiguous and equal-stride:
/// `pks` = `n*32`, `msgs` = `n*msg_len`, `sigs` = `n*64`. For cardano UTXOW the message
/// is always the 32-byte transaction id, so callers pass `msg_len = 32`.
///
/// Returns `1` iff every signature verifies under its key over its message, else `0`
/// (also `0` if any key fails to decode). An empty batch (`n == 0`) is vacuously `1`.
///
/// `verify_batch` uses random scalars, so the result is overwhelmingly — not
/// adversarially — reliable on a mixed batch: an all-valid batch always returns `1`;
/// a batch containing an invalid signature returns `0` except with negligible
/// probability. The replay only ever batches already-settled (valid) history, so the
/// outcome is deterministic `1` there; a `0` (corruption/bug) is re-checked per
/// signature on the safe path.
///
/// # Safety
/// `pks`, `msgs`, `sigs` must each point to at least the stated number of readable
/// bytes for the duration of the call. The JVM side (FFM) guarantees this with a
/// confined arena that outlives the downcall.
#[no_mangle]
pub extern "C" fn ed25519_batch_verify(
    n: usize,
    pks: *const u8,
    msgs: *const u8,
    sigs: *const u8,
    msg_len: usize,
) -> i32 {
    if n == 0 {
        return 1;
    }
    if pks.is_null() || msgs.is_null() || sigs.is_null() {
        return 0;
    }
    let pks = unsafe { slice::from_raw_parts(pks, n * 32) };
    let msgs = unsafe { slice::from_raw_parts(msgs, n * msg_len) };
    let sigs = unsafe { slice::from_raw_parts(sigs, n * 64) };
    let mut keys = Vec::with_capacity(n);
    let mut signatures = Vec::with_capacity(n);
    let mut messages: Vec<&[u8]> = Vec::with_capacity(n);
    for i in 0..n {
        let mut pk = [0u8; 32];
        pk.copy_from_slice(&pks[i * 32..i * 32 + 32]);
        match VerifyingKey::from_bytes(&pk) {
            Ok(k) => keys.push(k),
            Err(_) => return 0,
        }
        let mut s = [0u8; 64];
        s.copy_from_slice(&sigs[i * 64..i * 64 + 64]);
        signatures.push(Signature::from_bytes(&s));
        messages.push(&msgs[i * msg_len..i * msg_len + msg_len]);
    }
    match verify_batch(&messages, &signatures, &keys) {
        Ok(()) => 1,
        Err(_) => 0,
    }
}
