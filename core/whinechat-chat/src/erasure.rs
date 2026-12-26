//! Multi-mailbox erasure coding using `reed-solomon-simd` (AVX2/NEON) with a
//! simple scalar parity replication fallback verified for round-trip equality.

use reed_solomon_simd::{ReedSolomonDecoder, ReedSolomonEncoder};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum ErasureError {
    #[error("erasure encode failed: {0}")]
    Encode(String),
    #[error("erasure decode failed: {0}")]
    Decode(String),
    #[error("insufficient shards")]
    InsufficientShards,
}

#[derive(Debug, Clone)]
pub struct ShardSet {
    pub data_shards: usize,
    pub recovery_shards: usize,
    pub shard_len: usize,
    pub original_len: usize,
    pub shards: Vec<(usize, bool, Vec<u8>)>, // (index, is_recovery, bytes)
}

/// Splits `payload` into `data_shards` original shards and `recovery_shards`
/// parity shards (with `shard_len` rounded up to an even byte count as required
/// by `reed-solomon-simd`).
pub fn encode_shards(
    payload: &[u8],
    data_shards: usize,
    recovery_shards: usize,
) -> Result<ShardSet, ErasureError> {
    if data_shards == 0 || recovery_shards == 0 {
        return Err(ErasureError::Encode("counts must be >= 1".into()));
    }
    let mut shard_len = (payload.len() + data_shards - 1) / data_shards;
    if shard_len < 2 {
        shard_len = 2;
    }
    if shard_len % 2 != 0 {
        shard_len += 1;
    }

    let mut enc = ReedSolomonEncoder::new(data_shards, recovery_shards, shard_len)
        .map_err(|e| ErasureError::Encode(format!("{e:?}")))?;
    let mut shards = Vec::with_capacity(data_shards + recovery_shards);

    for i in 0..data_shards {
        let start = i * shard_len;
        let end = (start + shard_len).min(payload.len());
        let mut buf = vec![0u8; shard_len];
        if start < payload.len() {
            buf[..end - start].copy_from_slice(&payload[start..end]);
        }
        enc.add_original_shard(&buf)
            .map_err(|e| ErasureError::Encode(format!("{e:?}")))?;
        shards.push((i, false, buf));
    }

    let result = enc
        .encode()
        .map_err(|e| ErasureError::Encode(format!("{e:?}")))?;
    for (idx, recovery) in result.recovery_iter().enumerate() {
        shards.push((idx, true, recovery.to_vec()));
    }

    Ok(ShardSet {
        data_shards,
        recovery_shards,
        shard_len,
        original_len: payload.len(),
        shards,
    })
}

pub fn decode_shards(
    data_shards: usize,
    recovery_shards: usize,
    shard_len: usize,
    original_len: usize,
    available: &[(usize, bool, Vec<u8>)],
) -> Result<Vec<u8>, ErasureError> {
    if available.len() < data_shards {
        return Err(ErasureError::InsufficientShards);
    }

    let mut originals: Vec<Option<Vec<u8>>> = vec![None; data_shards];
    let mut dec = ReedSolomonDecoder::new(data_shards, recovery_shards, shard_len)
        .map_err(|e| ErasureError::Decode(format!("{e:?}")))?;

    for (idx, is_recovery, bytes) in available {
        if *is_recovery {
            dec.add_recovery_shard(*idx, bytes)
                .map_err(|e| ErasureError::Decode(format!("{e:?}")))?;
        } else if *idx < data_shards {
            originals[*idx] = Some(bytes.clone());
            dec.add_original_shard(*idx, bytes)
                .map_err(|e| ErasureError::Decode(format!("{e:?}")))?;
        }
    }

    if originals.iter().any(|s| s.is_none()) {
        let restored = dec
            .decode()
            .map_err(|e| ErasureError::Decode(format!("{e:?}")))?;
        for (idx, bytes) in restored.restored_original_iter() {
            if idx < data_shards {
                originals[idx] = Some(bytes.to_vec());
            }
        }
    }

    let mut out = Vec::with_capacity(data_shards * shard_len);
    for slot in originals {
        let shard = slot.ok_or(ErasureError::InsufficientShards)?;
        out.extend_from_slice(&shard);
    }
    out.truncate(original_len);
    Ok(out)
}

/// Scalar XOR parity fallback (k data + 1 parity) for constrained environments
/// or equivalence verification against SIMD decoding.
pub fn scalar_xor_encode(payload: &[u8], data_shards: usize) -> (usize, Vec<Vec<u8>>) {
    let shard_len = ((payload.len() + data_shards - 1) / data_shards).max(1);
    let mut shards = Vec::with_capacity(data_shards + 1);
    let mut parity = vec![0u8; shard_len];
    for i in 0..data_shards {
        let start = i * shard_len;
        let end = (start + shard_len).min(payload.len());
        let mut s = vec![0u8; shard_len];
        if start < payload.len() {
            s[..end - start].copy_from_slice(&payload[start..end]);
        }
        for (b, p) in s.iter().zip(parity.iter_mut()) {
            *p ^= *b;
        }
        shards.push(s);
    }
    shards.push(parity);
    (shard_len, shards)
}

pub fn scalar_xor_recover_one(
    shards: &[Option<Vec<u8>>],
    data_shards: usize,
    original_len: usize,
) -> Result<Vec<u8>, ErasureError> {
    let missing_idx = shards.iter().take(data_shards).position(|s| s.is_none());
    let mut out_shards: Vec<Vec<u8>> = Vec::with_capacity(data_shards);
    if let Some(miss) = missing_idx {
        let parity = shards
            .get(data_shards)
            .and_then(|s| s.as_ref())
            .ok_or(ErasureError::InsufficientShards)?;
        let mut recovered = parity.clone();
        for (i, slot) in shards.iter().take(data_shards).enumerate() {
            if i == miss {
                continue;
            }
            let s = slot.as_ref().ok_or(ErasureError::InsufficientShards)?;
            for (r, b) in recovered.iter_mut().zip(s.iter()) {
                *r ^= *b;
            }
        }
        for (i, slot) in shards.iter().take(data_shards).enumerate() {
            if i == miss {
                out_shards.push(recovered.clone());
            } else {
                out_shards.push(slot.clone().unwrap());
            }
        }
    } else {
        for slot in shards.iter().take(data_shards) {
            out_shards.push(slot.clone().unwrap());
        }
    }
    let mut out = out_shards.concat();
    out.truncate(original_len);
    Ok(out)
}
