use criterion::{criterion_group, criterion_main, Criterion};
use std::hint::black_box;
use whinechat_chat::{decode_shards, encode_shards, scalar_xor_encode, scalar_xor_recover_one};

fn bench_erasure(c: &mut Criterion) {
    let payload = vec![0xA5u8; 16 * 1024];

    c.bench_function("rs_simd_encode_3_2_16k", |b| {
        b.iter(|| encode_shards(black_box(&payload), 3, 2).unwrap())
    });

    let shard_set = encode_shards(&payload, 3, 2).unwrap();
    let damaged: Vec<(usize, bool, Vec<u8>)> = shard_set
        .shards
        .iter()
        .filter(|(idx, is_rec, _)| !(!*is_rec && (*idx == 0 || *idx == 2)))
        .cloned()
        .collect();

    c.bench_function("rs_simd_decode_2lost_16k", |b| {
        b.iter(|| {
            decode_shards(
                3,
                2,
                shard_set.shard_len,
                shard_set.original_len,
                black_box(&damaged),
            )
            .unwrap()
        })
    });

    c.bench_function("scalar_xor_encode_3_1_16k", |b| {
        b.iter(|| scalar_xor_encode(black_box(&payload), 3))
    });

    let (_, xor_shards) = scalar_xor_encode(&payload, 3);
    let mut xor_damaged: Vec<Option<Vec<u8>>> = xor_shards.into_iter().map(Some).collect();
    xor_damaged[1] = None;

    c.bench_function("scalar_xor_recover_1lost_16k", |b| {
        b.iter(|| scalar_xor_recover_one(black_box(&xor_damaged), 3, payload.len()).unwrap())
    });
}

criterion_group!(benches, bench_erasure);
criterion_main!(benches);
