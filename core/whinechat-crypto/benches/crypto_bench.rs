use criterion::{criterion_group, criterion_main, Criterion};
use sha2::{Digest, Sha256};
use std::hint::black_box;
use whinechat_crypto::{aead_encrypt, blake3_hash, AeadChoice};

fn bench_crypto(c: &mut Criterion) {
    let key = [0x42u8; 32];
    let nonce = [0x11u8; 12];
    let payload = vec![0x55u8; 4096];

    c.bench_function("aead_aes256gcm_4k", |b| {
        b.iter(|| {
            aead_encrypt(
                black_box(&key),
                black_box(&nonce),
                b"aad",
                black_box(&payload),
                Some(AeadChoice::Aes256Gcm),
            )
            .unwrap()
        })
    });

    c.bench_function("aead_chacha20poly1305_4k", |b| {
        b.iter(|| {
            aead_encrypt(
                black_box(&key),
                black_box(&nonce),
                b"aad",
                black_box(&payload),
                Some(AeadChoice::ChaCha20Poly1305),
            )
            .unwrap()
        })
    });

    c.bench_function("blake3_16k", |b| {
        let big = vec![0x7au8; 16384];
        b.iter(|| blake3_hash(black_box(&big)))
    });

    c.bench_function("sha256_16k", |b| {
        let big = vec![0x7au8; 16384];
        b.iter(|| Sha256::digest(black_box(&big)))
    });
}

criterion_group!(benches, bench_crypto);
criterion_main!(benches);
