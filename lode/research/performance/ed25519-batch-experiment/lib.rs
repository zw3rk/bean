use ed25519_dalek::{verify_batch, Signature, VerifyingKey};
use std::slice;

/// Batch-verify n Ed25519 signatures. Layout: pks = n*32, msgs = n*msg_len, sigs = n*64
/// (all contiguous). Returns 1 iff every signature verifies, else 0.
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
