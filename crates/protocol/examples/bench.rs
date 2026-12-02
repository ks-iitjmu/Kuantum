//! Rough timings: `cargo run --release --example bench`
use std::time::Instant;

use kuantum_protocol::{Account, AttachmentDecryptor, AttachmentEncryptor, PreKeyBundle, Session, seal, unseal};

fn time(label: &str, iterations: u32, mut f: impl FnMut()) {
    let start = Instant::now();
    for _ in 0..iterations {
        f();
    }
    println!("{label:<40} {:>9.1} µs", start.elapsed().as_secs_f64() * 1e6 / iterations as f64);
}

fn main() {
    let alice = Account::create(0);
    let mut bob = Account::create(1000);
    let upload = bob.pre_key_upload();
    let mut bundles = (0..1000).map(|i| PreKeyBundle {
        identity_key: upload.identity_key,
        signed_pre_key: upload.signed_pre_key.clone(),
        kem_pre_key: upload.one_time_kem_pre_keys[i].clone(),
        one_time_pre_key: Some(upload.one_time_pre_keys[i].clone()),
    });

    time("Account::create (100+100 one-time keys)", 5, || drop(Account::create(100)));
    let (mut a, mut b, mut prekey_len) = (None, None, 0);
    time("full PQXDH handshake (both sides)", 1000, || {
        let mut s = Session::initiate(&alice, &bundles.next().unwrap()).unwrap();
        let first = s.encrypt(b"hi").unwrap();
        prekey_len = first.encode().len() - 2;
        let (r, _) = Session::respond(&mut bob, &first).unwrap();
        (a, b) = (Some(s), Some(r));
    });
    let (mut a, mut b) = (a.unwrap(), b.unwrap());
    a.decrypt(&b.encrypt(b"sync").unwrap()).unwrap();

    let msg = b"hey, are we still meeting at 6?";
    time("message encrypt + decrypt (same chain)", 100_000, || {
        b.decrypt(&a.encrypt(msg).unwrap()).unwrap();
    });
    time("ping-pong (DH + KEM ratchet step each way)", 10_000, || {
        b.decrypt(&a.encrypt(msg).unwrap()).unwrap();
        a.decrypt(&b.encrypt(msg).unwrap()).unwrap();
    });
    let envelope = a.encrypt(msg).unwrap().encode();
    time("sealed sender seal + unseal", 10_000, || {
        unseal(&bob, &seal("alice", &bob.identity_key(), &envelope).unwrap()).unwrap();
    });
    let file = vec![7u8; 16 * 1024 * 1024];
    let start = Instant::now();
    let mut enc = AttachmentEncryptor::new();
    let mut blob = enc.update(&file);
    let done = enc.finish();
    blob.extend_from_slice(&done.tail);
    let mut dec = AttachmentDecryptor::new(&done.key, &done.digest, done.size).unwrap();
    dec.update(&blob).unwrap();
    dec.finish().unwrap();
    let mib_per_s = 2.0 * 16.0 / start.elapsed().as_secs_f64();
    println!("{:<40} {mib_per_s:>9.1} MiB/s", "streaming attachment encrypt + decrypt");

    println!("session state size: {} bytes", a.to_bytes().len());
    println!("normal message overhead: {} bytes", envelope.len() - msg.len());
    println!("first (prekey) message overhead: {prekey_len} bytes");
    println!("sealed sender overhead: {} bytes", seal("alice", &bob.identity_key(), &[]).unwrap().len());
}
