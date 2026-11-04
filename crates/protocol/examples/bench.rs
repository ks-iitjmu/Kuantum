//! Rough timings: `cargo run --release --example bench`
use std::time::Instant;

use kuantum_protocol::{Account, PreKeyBundle, Session};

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
    let (mut a, mut b) = (None, None);
    time("full PQXDH handshake (both sides)", 1000, || {
        let mut s = Session::initiate(&alice, &bundles.next().unwrap()).unwrap();
        let (r, _) = Session::respond(&mut bob, &s.encrypt(b"hi").unwrap()).unwrap();
        (a, b) = (Some(s), Some(r));
    });
    let (mut a, mut b) = (a.unwrap(), b.unwrap());
    a.decrypt(&b.encrypt(b"sync").unwrap()).unwrap();

    let msg = b"hey, are we still meeting at 6?";
    time("message encrypt + decrypt (same chain)", 100_000, || {
        b.decrypt(&a.encrypt(msg).unwrap()).unwrap();
    });
    time("ping-pong (DH ratchet step each way)", 10_000, || {
        b.decrypt(&a.encrypt(msg).unwrap()).unwrap();
        a.decrypt(&b.encrypt(msg).unwrap()).unwrap();
    });
    println!("session state size: {} bytes", a.to_bytes().len());
    println!("normal message overhead: {} bytes", a.encrypt(msg).unwrap().encode().len() - msg.len());
}
