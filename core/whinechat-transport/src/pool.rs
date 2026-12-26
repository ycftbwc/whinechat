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
