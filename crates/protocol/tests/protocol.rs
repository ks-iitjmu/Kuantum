use kuantum_protocol::{Account, Envelope, Error, PreKeyBundle, PreKeyUpload, Session, safety_number};

/// Minimal stand-in for the real server: hands out each one-time key at most once.
struct FakeServer {
    upload: PreKeyUpload,
}

impl FakeServer {
    fn register(account: &Account) -> Self {
        // Round-trip through the upload wire format (the server verifies every signature).
        Self { upload: PreKeyUpload::decode(&account.pre_key_upload().encode()).unwrap() }
    }

    fn fetch_bundle(&mut self) -> PreKeyBundle {
        let u = &mut self.upload;
        let bundle = PreKeyBundle {
            identity_key: u.identity_key,
            signed_pre_key: u.signed_pre_key.clone(),
            kem_pre_key: u.one_time_kem_pre_keys.pop().unwrap_or_else(|| u.last_resort_kem_pre_key.clone()),
            one_time_pre_key: u.one_time_pre_keys.pop(),
        };
        PreKeyBundle::decode(&bundle.encode()).unwrap()
    }
}

/// Encrypt, push through the binary wire format, decrypt.
fn send(from: &mut Session, text: &str) -> Envelope {
    Envelope::decode(&from.encrypt(text.as_bytes()).unwrap().encode()).unwrap()
}

fn recv(to: &mut Session, envelope: &Envelope) -> String {
    String::from_utf8(to.decrypt(envelope).unwrap()).unwrap()
}

fn handshake() -> (Session, Session) {
    let alice = Account::create(5);
    let mut bob = Account::create(5);
    let mut server = FakeServer::register(&bob);
    let mut alice_session = Session::initiate(&alice, &server.fetch_bundle()).unwrap();
    let first = send(&mut alice_session, "hello bob");
    assert!(first.is_prekey());
    let (bob_session, plaintext) = Session::respond(&mut bob, &first).unwrap();
    assert_eq!(plaintext, b"hello bob");
    (alice_session, bob_session)
}

#[test]
fn handshake_and_conversation() {
    let (mut a, mut b) = handshake();
    assert_eq!(recv(&mut a, &send(&mut b, "hi alice")), "hi alice");
    for i in 0..50 {
        assert_eq!(recv(&mut b, &send(&mut a, &format!("a{i}"))), format!("a{i}"));
        assert_eq!(recv(&mut a, &send(&mut b, &format!("b{i}"))), format!("b{i}"));
    }
}

#[test]
fn prekey_messages_until_first_reply() {
    let (mut a, mut b) = handshake();
    let second = send(&mut a, "still waiting");
    assert!(second.is_prekey());
    assert_eq!(recv(&mut b, &second), "still waiting");
    recv(&mut a, &send(&mut b, "reply"));
    assert!(!send(&mut a, "now normal").is_prekey());
}

#[test]
fn out_of_order_and_lost_messages_across_ratchet_steps() {
    let (mut a, mut b) = handshake();
    recv(&mut a, &send(&mut b, "sync"));

    let msgs: Vec<_> = (0..4).map(|i| send(&mut a, &format!("a{i}"))).collect();
    assert_eq!(recv(&mut b, &msgs[3]), "a3");
    assert_eq!(recv(&mut a, &send(&mut b, "new chain")), "new chain");
    assert_eq!(recv(&mut b, &send(&mut a, "after ratchet")), "after ratchet");
    assert_eq!(recv(&mut b, &msgs[1]), "a1"); // from the previous chain
    assert_eq!(recv(&mut b, &msgs[0]), "a0");
    // msgs[2] is never delivered, which is fine.
}

#[test]
fn replay_is_rejected() {
    let (mut a, mut b) = handshake();
    recv(&mut a, &send(&mut b, "sync"));
    let m = send(&mut a, "once");
    recv(&mut b, &m);
    assert_eq!(b.decrypt(&m), Err(Error::DecryptionFailed));
}

#[test]
fn tampering_is_rejected_and_state_survives() {
    let (mut a, mut b) = handshake();
    recv(&mut a, &send(&mut b, "sync"));
    let m = send(&mut a, "secret");

    let mut bad = m.clone();
    bad.ciphertext[0] ^= 1;
    assert_eq!(b.decrypt(&bad), Err(Error::DecryptionFailed));

    let mut bad = m.clone();
    bad.header.n = 1;
    assert_eq!(b.decrypt(&bad), Err(Error::DecryptionFailed));

    let mut bad = m.clone();
    bad.header.dh[0] ^= 1; // forged ratchet key would trigger a DH step
    assert!(b.decrypt(&bad).is_err());

    assert_eq!(recv(&mut b, &m), "secret");
}

#[test]
fn too_many_skipped_messages_is_rejected() {
    let (mut a, mut b) = handshake();
    recv(&mut a, &send(&mut b, "sync"));
    let mut m = send(&mut a, "x");
    m.header.n = 5000;
    assert_eq!(b.decrypt(&m), Err(Error::TooManySkipped));
}

#[test]
fn forged_bundle_is_rejected() {
    let alice = Account::create(1);
    let mut server = FakeServer::register(&Account::create(1));

    let mut bundle = server.fetch_bundle();
    bundle.kem_pre_key.public_key[0] ^= 1; // a malicious server swaps in its own KEM key
    assert_eq!(Session::initiate(&alice, &bundle).err(), Some(Error::InvalidSignature("KEM prekey")));

    let mut bundle = server.fetch_bundle();
    bundle.signed_pre_key.public_key[0] ^= 1;
    assert_eq!(Session::initiate(&alice, &bundle).err(), Some(Error::InvalidSignature("signed prekey")));
}

#[test]
fn forged_upload_is_rejected_by_server() {
    let mut upload = Account::create(2).pre_key_upload();
    upload.one_time_kem_pre_keys[1].public_key[7] ^= 1;
    assert_eq!(PreKeyUpload::decode(&upload.encode()), Err(Error::InvalidSignature("KEM prekey")));
}

#[test]
fn one_time_prekeys_cannot_be_reused() {
    let alice = Account::create(1);
    let mut bob = Account::create(1);
    let mut server = FakeServer::register(&bob);
    let mut s = Session::initiate(&alice, &server.fetch_bundle()).unwrap();
    let first = send(&mut s, "hi");
    Session::respond(&mut bob, &first).unwrap();
    assert_eq!(Session::respond(&mut bob, &first).err(), Some(Error::UnknownPreKey));
}

#[test]
fn forged_first_message_does_not_consume_prekeys() {
    let alice = Account::create(1);
    let mut bob = Account::create(1);
    let mut server = FakeServer::register(&bob);
    let mut s = Session::initiate(&alice, &server.fetch_bundle()).unwrap();
    let first = send(&mut s, "hi");
    let mut forged = first.clone();
    forged.ciphertext[0] ^= 1;
    assert!(Session::respond(&mut bob, &forged).is_err());
    assert!(Session::respond(&mut bob, &first).is_ok());
}

#[test]
fn falls_back_to_last_resort_kem_key() {
    let alice = Account::create(1);
    let mut bob = Account::create(1);
    let mut server = FakeServer::register(&bob);
    server.fetch_bundle(); // someone else drains the one-time keys
    let bundle = server.fetch_bundle();
    assert!(bundle.one_time_pre_key.is_none());

    for _ in 0..2 {
        let mut s = Session::initiate(&alice, &bundle).unwrap();
        let (mut b, plaintext) = Session::respond(&mut bob, &send(&mut s, "last resort")).unwrap();
        assert_eq!(plaintext, b"last resort");
        assert_eq!(recv(&mut s, &send(&mut b, "ok")), "ok");
    }
}

#[test]
fn persistence_mid_conversation() {
    let alice = Account::create(3);
    let mut bob = Account::create(3);
    let mut server = FakeServer::register(&bob);
    let mut a = Session::initiate(&alice, &server.fetch_bundle()).unwrap();
    let (mut b, _) = Session::respond(&mut bob, &send(&mut a, "hello")).unwrap();
    recv(&mut a, &send(&mut b, "sync"));
    let skipped = send(&mut a, "skipped");
    let in_flight = send(&mut a, "in flight");
    recv(&mut b, &in_flight);

    let mut b = Session::from_bytes(&b.to_bytes()).unwrap();
    let mut a = Session::from_bytes(&a.to_bytes()).unwrap();
    assert_eq!(recv(&mut b, &skipped), "skipped"); // skipped keys survive too
    assert_eq!(recv(&mut a, &send(&mut b, "back")), "back");

    let restored = Account::from_bytes(&bob.to_bytes()).unwrap();
    assert_eq!(restored.pre_key_upload(), bob.pre_key_upload());
}

#[test]
fn garbage_input_is_rejected_without_panicking() {
    let (_, b) = handshake();
    let real = Envelope::decode(&send(&mut handshake().0, "x").encode()).unwrap().encode();
    for len in 0..real.len() {
        let _ = Envelope::decode(&real[..len]);
    }
    let state = b.to_bytes();
    for len in 0..state.len() {
        assert!(Session::from_bytes(&state[..len]).is_err());
    }
    assert!(Account::from_bytes(&[1, 2, 3]).is_err());
    assert!(PreKeyBundle::decode(&[1; 40]).is_err());
}

#[test]
fn safety_numbers() {
    let alice = Account::create(0);
    let bob = Account::create(0);
    let from_alice = safety_number(&alice.identity_key(), "alice", &bob.identity_key(), "bob");
    let from_bob = safety_number(&bob.identity_key(), "bob", &alice.identity_key(), "alice");
    assert_eq!(from_alice, from_bob);
    assert_eq!(from_alice.len(), 60 + 11);
    let mallory = Account::create(0);
    assert_ne!(safety_number(&mallory.identity_key(), "alice", &bob.identity_key(), "bob"), from_alice);
}
