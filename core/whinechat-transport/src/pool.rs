use rand::seq::SliceRandom;
use rand::Rng;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PublicInstance {
    pub id: String,
    pub kind: String,
    pub address: String,
    pub operator: String,
    pub country: String,
    pub enabled: bool,
    pub user_added: bool,
    pub success_ema: f32,
    pub avg_latency_ms: f32,
    pub last_seen_epoch_sec: u64,
    pub bytes_sent_today: u64,
    pub daily_byte_cap: u64,
    pub consecutive_failures: u32,
}

impl PublicInstance {
    pub fn new(id: &str, kind: &str, address: &str, operator: &str, country: &str) -> Self {
        Self {
            id: id.to_string(),
            kind: kind.to_string(),
            address: address.to_string(),
            operator: operator.to_string(),
            country: country.to_string(),
            enabled: true,
            user_added: false,
            success_ema: 0.7,
            avg_latency_ms: 250.0,
            last_seen_epoch_sec: 0,
            bytes_sent_today: 0,
            daily_byte_cap: 2 * 1024 * 1024, // 2 MiB/day good-citizen cap per volunteer instance
            consecutive_failures: 0,
        }
    }

    pub fn health_weight(&self) -> f32 {
        if !self.enabled || self.bytes_sent_today >= self.daily_byte_cap {
            return 0.0;
        }
        let latency_factor = (1000.0 / (self.avg_latency_ms + 150.0)).clamp(0.2, 2.0);
        let penalty = 0.7_f32.powi(self.consecutive_failures.min(6) as i32);
        (self.success_ema * latency_factor * penalty).max(0.01)
    }
}

/// Manages local health-scored, diverse, rate-capped public carrier pools.
#[derive(Debug, Default)]
pub struct InstancePool {
    items: HashMap<String, PublicInstance>,
}

impl InstancePool {
    pub fn new(entries: Vec<PublicInstance>) -> Self {
        let mut items = HashMap::new();
        for e in entries {
            items.insert(e.id.clone(), e);
        }
        Self { items }
    }

    pub fn add_or_learn(&mut self, entry: PublicInstance) {
        self.items.entry(entry.id.clone()).or_insert(entry);
    }

    pub fn remove(&mut self, id: &str) {
        self.items.remove(id);
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn record_outcome(&mut self, id: &str, ok: bool, rtt_ms: u32, bytes: u64, now_sec: u64) {
        if let Some(inst) = self.items.get_mut(id) {
            let alpha = 0.25_f32;
            let sample = if ok { 1.0 } else { 0.0 };
            inst.success_ema = inst.success_ema * (1.0 - alpha) + sample * alpha;
            if ok {
                inst.avg_latency_ms = inst.avg_latency_ms * (1.0 - alpha) + (rtt_ms as f32) * alpha;
                inst.last_seen_epoch_sec = now_sec;
                inst.consecutive_failures = 0;
            } else {
                inst.consecutive_failures = inst.consecutive_failures.saturating_add(1);
            }
            inst.bytes_sent_today = inst.bytes_sent_today.saturating_add(bytes);
        }
    }

    pub fn prune_dead(&mut self, max_failures: u32) -> usize {
        let before = self.items.len();
        self.items
            .retain(|_, v| v.user_added || v.consecutive_failures < max_failures);
        before - self.items.len()
    }

    /// Exports up to `max_per_kind` top-scoring enabled instances across ALL
    /// carrier kinds for signed peer-to-peer instance gossip.
    pub fn export_gossip_entries(&self, max_per_kind: usize) -> Vec<PublicInstance> {
        let mut by_kind: HashMap<&str, Vec<&PublicInstance>> = HashMap::new();
        for inst in self.items.values() {
            if inst.enabled && inst.consecutive_failures < 5 && is_valid_instance_address(&inst.kind, &inst.address) {
                by_kind.entry(inst.kind.as_str()).or_default().push(inst);
            }
        }
        let mut out = Vec::new();
        for list in by_kind.values_mut() {
            list.sort_by(|a, b| b.health_weight().total_cmp(&a.health_weight()));
            for inst in list.iter().take(max_per_kind) {
                out.push((*inst).clone());
            }
        }
        out
    }

    /// Validates, deduplicates by `(kind, address)`, and ingests gossiped
    /// instances with a neutral starting health score so local probes must
    /// confirm reachability before promotion.
    pub fn ingest_gossip_entries(&mut self, incoming: Vec<PublicInstance>, max_total: usize) -> usize {
        let mut added = 0usize;
        for mut inst in incoming {
            if self.items.len() >= max_total {
                break;
            }
            let kind = inst.kind.trim().to_ascii_lowercase();
            let addr = inst.address.trim().to_string();
            if !is_valid_instance_address(&kind, &addr) {
                continue;
            }
            let already_known = self
                .items
                .values()
                .any(|e| e.kind.eq_ignore_ascii_case(&kind) && e.address.eq_ignore_ascii_case(&addr));
            if already_known {
                continue;
            }
            let id = format!("{kind}:{}", addr.chars().take(48).collect::<String>());
            inst.id = id.clone();
            inst.kind = kind;
            inst.address = addr;
            inst.enabled = true;
            inst.user_added = false;
            inst.success_ema = 0.5;
            inst.consecutive_failures = 0;
            inst.bytes_sent_today = 0;
            self.items.insert(id, inst);
            added += 1;
        }
        added
    }

    /// Selects a small health-weighted random subset preferring distinct operators
    /// so we never hammer one host or create a fixed fingerprintable pattern.
    pub fn pick_subset(&self, kind: &str, max_count: usize) -> Vec<PublicInstance> {
        let mut candidates: Vec<&PublicInstance> = self
            .items
            .values()
            .filter(|i| i.kind == kind && i.enabled && i.bytes_sent_today < i.daily_byte_cap)
            .collect();
        if candidates.is_empty() || max_count == 0 {
            return Vec::new();
        }
        let mut rng = rand::thread_rng();
        candidates.shuffle(&mut rng);
        let mut chosen = Vec::new();
        let mut used_operators = Vec::new();

        while chosen.len() < max_count && !candidates.is_empty() {
            let total_w: f32 = candidates.iter().map(|c| c.health_weight()).sum();
            if total_w <= 0.0 {
                break;
            }
            let mut target = rng.gen::<f32>() * total_w;
            let mut pick_idx = 0;
            for (idx, c) in candidates.iter().enumerate() {
                target -= c.health_weight();
                if target <= 0.0 {
                    pick_idx = idx;
                    break;
                }
            }
            let picked = candidates.remove(pick_idx);
            if !used_operators.contains(&picked.operator) || candidates.len() < max_count {
                used_operators.push(picked.operator.clone());
                chosen.push(picked.clone());
            }
        }
        chosen
    }
}

fn is_valid_instance_address(kind: &str, address: &str) -> bool {
    let a = address.trim();
    if a.len() < 4 || a.len() > 256 || (kind != "tor_bridges" && a.chars().any(|c| c.is_whitespace())) {
        return false;
    }
    match kind {
        "nostr" => a.starts_with("wss://"),
        "ntfy" | "webtransport" => a.starts_with("https://"),
        "mqtt" => a.starts_with("tls://") || a.starts_with("mqtts://") || a.starts_with("mqtt://") || a.starts_with("tcp://"),
        "bt_tracker" => a.starts_with("udp://") || a.starts_with("http://") || a.starts_with("https://"),
        "libp2p" => a.starts_with("/dns") || a.starts_with("/ip4/") || a.starts_with("/ip6/"),
        "yggdrasil" => a.starts_with("tls://") || a.starts_with("tcp://") || a.starts_with("quic://"),
        "stun" | "mainline_dht" => a.contains(':') && !a.contains("://"),
        "tor_bridges" => a.starts_with("obfs4 ") || a.starts_with("snowflake ") || a.contains(':'),
        "i2p_reseed" => a.starts_with("https://"),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gossip_export_validate_dedupe_and_ingest_all_kinds() {
        let mut a = InstancePool::new(vec![
            PublicInstance::new("n1", "nostr", "wss://relay1.example", "op1", "DE"),
            PublicInstance::new("s1", "stun", "stun.example.org:3478", "op2", "US"),
            PublicInstance::new("d1", "mainline_dht", "router.example.org:6881", "op3", "NL"),
            PublicInstance::new("wt1", "webtransport", "https://wt.example.org:4003", "op4", "CH"),
            PublicInstance::new("bad", "nostr", "http://insecure.bad", "op5", "XX"),
        ]);
        let exported = a.export_gossip_entries(2);
        assert_eq!(exported.len(), 4);

        let mut b = InstancePool::default();
        assert_eq!(b.ingest_gossip_entries(exported.clone(), 400), 4);
        // Re-ingesting the same entries deduplicates cleanly to 0.
        assert_eq!(b.ingest_gossip_entries(exported, 400), 0);
        // Malformed address rejected.
        assert_eq!(
            b.ingest_gossip_entries(
                vec![PublicInstance::new("bad2", "nostr", "javascript:alert(1)", "op", "XX")],
                400,
            ),
            0
        );
    }
}
