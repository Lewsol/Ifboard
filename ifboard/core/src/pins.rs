// SPDX-License-Identifier: LGPL-2.1-or-later
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fmt::Write;

const TOMBSTONE_MS: i64 = 180 * 24 * 60 * 60 * 1000;

struct Record<'a> {
    key: &'a str,
    ts: i64,
    pinned: bool,
    deleted: bool,
}

// 只传键和状态。正文由宿主按返回的下标从原始记录取回。
fn records(mut bytes: &[u8]) -> Option<Vec<Record<'_>>> {
    let mut rows = Vec::new();
    while !bytes.is_empty() {
        let (len, rest) = bytes.split_first_chunk::<4>()?;
        let (key, rest) = rest.split_at_checked(u32::from_le_bytes(*len) as usize)?;
        let (ts, rest) = rest.split_first_chunk::<8>()?;
        let ([pinned @ 0..=1, deleted @ 0..=1], rest) = rest.split_first_chunk::<2>()? else {
            return None;
        };
        rows.push(Record {
            key: str::from_utf8(key).ok()?,
            ts: i64::from_le_bytes(*ts),
            pinned: *pinned == 1,
            deleted: *deleted == 1,
        });
        bytes = rest;
    }
    Some(rows)
}

pub fn merge(input: &[u8], now_ms: i64) -> Option<Vec<u8>> {
    let rows = records(input)?;
    let mut positions = HashMap::with_capacity(rows.len());
    let mut winners: Vec<usize> = Vec::new();
    for (i, row) in rows.iter().enumerate() {
        let slot = *positions.entry(row.key).or_insert_with(|| {
            winners.push(i);
            winners.len() - 1
        });
        let old = &rows[winners[slot]];
        if row.ts > old.ts || (row.ts == old.ts && row.pinned && !old.pinned) {
            winners[slot] = i;
        }
    }

    // 先解决冲突再清理过期标记，否则会把左侧更早的固定项带回来。
    let mut result = Vec::with_capacity(winners.len() * 4);
    for i in winners {
        let row = &rows[i];
        if row.pinned || now_ms.wrapping_sub(row.ts) < TOMBSTONE_MS {
            result.extend_from_slice(&u32::try_from(i).ok()?.to_le_bytes());
        }
    }
    Some(result)
}

pub fn digest(input: &[u8]) -> Option<Vec<u8>> {
    let mut rows = records(input)?;
    // 正常键都是小写十六进制。已有文档的其他键仍按 UTF-16 序排列。
    if rows.iter().all(|r| r.key.is_ascii()) {
        rows.sort_unstable_by_key(|r| r.key);
    } else {
        rows.sort_unstable_by(|a, b| a.key.encode_utf16().cmp(b.key.encode_utf16()));
    }
    let mut wire = String::new();
    for (i, row) in rows.iter().enumerate() {
        if i != 0 {
            wire.push('\n');
        }
        write!(
            wire,
            "{}|{}|{}|{}",
            row.key,
            u8::from(row.pinned),
            u8::from(row.deleted),
            row.ts
        )
        .unwrap();
    }

    let hash = Sha256::digest(wire.as_bytes());
    Some(format!("{:016x}", u64::from_be_bytes(hash[..8].try_into().unwrap())).into_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(key: &str, ts: i64, pinned: bool, deleted: bool) -> Vec<u8> {
        let mut bytes = (key.len() as u32).to_le_bytes().to_vec();
        bytes.extend_from_slice(key.as_bytes());
        bytes.extend_from_slice(&ts.to_le_bytes());
        bytes.extend_from_slice(&[pinned as u8, deleted as u8]);
        bytes
    }

    #[test]
    fn protocol_vectors() {
        let a = row("670d9743542cae3ea7ebe36af56bd536", 1000, true, false);
        let b = row("ba7816bf8f01cfea414140de5dae2223", 2000, false, true);
        for rows in [[&a[..], &b[..]], [&b[..], &a[..]]] {
            assert_eq!(digest(&rows.concat()).unwrap(), b"f30b90f743c7ea3b");
        }
        assert_eq!(digest(&[]).unwrap(), b"e3b0c44298fc1c14");
        assert_eq!(merge(&[], 0), Some(vec![]));
    }

    #[test]
    fn equal_timestamp_prefers_pinned_then_left() {
        for a in [false, true] {
            for b in [false, true] {
                let input = [row("x", 1, a, false), row("x", 1, b, true)].concat();
                let winner = u32::from(!a && b);
                assert_eq!(merge(&input, 2).unwrap(), winner.to_le_bytes());
            }
        }
    }

    #[test]
    fn expire_only_after_resolving_the_winner() {
        for deleted in [false, true] {
            let input = [row("x", 1, true, false), row("x", 2, false, deleted)].concat();
            assert_eq!(merge(&input, TOMBSTONE_MS + 1).unwrap(), 1u32.to_le_bytes());
            assert_eq!(merge(&input, TOMBSTONE_MS + 2), Some(vec![]));
        }
    }

    #[test]
    fn malformed_metadata_is_not_empty() {
        let good = row("a\n|\0𠀀", -7, true, false);
        for n in 1..good.len() {
            assert!(merge(&good[..n], 0).is_none());
            assert!(digest(&good[..n]).is_none());
        }
        let mut invalid = good.clone();
        invalid[4] = 0xff;
        assert!(digest(&invalid).is_none());
        let mut invalid = good;
        *invalid.last_mut().unwrap() = 2;
        assert!(merge(&invalid, 0).is_none());
    }
}
