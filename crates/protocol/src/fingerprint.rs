//! Safety numbers: a 60-digit code both users compare (in person or by QR) to rule out a
//! man-in-the-middle server swapping identity keys. Modelled on Signal's NumericFingerprint.

use crate::crypto::sha512;

const ITERATIONS: usize = 5200;
const VERSION: [u8; 2] = [0, 0];

pub fn safety_number(
    local_identity: &[u8; 32],
    local_user_id: &str,
    remote_identity: &[u8; 32],
    remote_user_id: &str,
) -> String {
    let a = display_digits(local_identity, local_user_id);
    let b = display_digits(remote_identity, remote_user_id);
    let combined = if a < b { a + &b } else { b + &a };
    combined.as_bytes().chunks(5).map(|c| std::str::from_utf8(c).unwrap()).collect::<Vec<_>>().join(" ")
}

fn display_digits(identity_key: &[u8; 32], user_id: &str) -> String {
    let mut hash = sha512(&[&VERSION[..], identity_key, user_id.as_bytes()].concat());
    for _ in 0..ITERATIONS {
        hash = sha512(&[&hash[..], identity_key].concat());
    }
    // 6 chunks of 5 bytes -> each as a 40-bit integer mod 100000 -> 30 digits.
    hash[..30]
        .chunks(5)
        .map(|c| {
            let n = c.iter().fold(0u64, |acc, &b| (acc << 8) | b as u64);
            format!("{:05}", n % 100_000)
        })
        .collect()
}
