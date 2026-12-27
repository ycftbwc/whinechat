//! Mesh Presence (rotating anonymous beacons, hardware filter patterns,
//! adaptive duty cycling), bounded Helper caps, probabilistic multi-hop
//! forwarding with broadcast-storm suppression, and PRoPHET-style
//! store-carry-forward bundle pooling.

use rand::Rng;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};
use whinechat_crypto::blake3_keyed;

/// 16-byte service data beacon prefix matching hardware BLE ScanFilter.
pub const BEACON_MAGIC: [u8; 2] = [0x57, 0x43]; // "WC"
pub const BEACON_VERSION: u8 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum MeshMode {
    Off,
    Minimal,
    Default,
    MeshPlus,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DevicePowerState {
    pub screen_on: bool,
    pub charging: bool,
    pub on_unmetered_wifi: bool,
    pub battery_pct: u8,
    pub battery_saver: bool,
    pub low_battery_off_threshold: u8,
    pub moving_recently: bool,
    pub neighbor_count: u16,
    pub device_class_throttled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DutyCyclePlan {
    pub scan_interval_sec: u32,
    pub scan_window_ms: u32,
    pub advertise_interval_ms: u32,
    pub use_hardware_pending_intent: bool,
    pub allow_wifi_upgrade: bool,
    pub est_wakeups_per_hour: u32,
    pub est_battery_pct_per_day: f32,
}

/// Computes the adaptive radio schedule honoring battery, charging, screen,
/// motion, neighbor density, and device-class thermal/OEM throttling.
pub fn compute_duty_cycle(mode: MeshMode, state: &DevicePowerState) -> DutyCyclePlan {
    if mode == MeshMode::Off || state.battery_pct <= state.low_battery_off_threshold {
        return DutyCyclePlan {
            scan_interval_sec: 0,
            scan_window_ms: 0,
            advertise_interval_ms: 0,
            use_hardware_pending_intent: false,
            allow_wifi_upgrade: false,
            est_wakeups_per_hour: 0,
            est_battery_pct_per_day: 0.0,
        };
    }

    let density_mult: f32 = if state.neighbor_count >= 12 {
        2.0
    } else if state.neighbor_count >= 6 {
        1.4
    } else {
        1.0
    };
    let motion_mult: f32 = if state.moving_recently { 0.7 } else { 1.0 };
    let throttle_mult: f32 = if state.device_class_throttled { 1.6 } else { 1.0 };

    let (base_interval, base_window, base_adv, base_wakeups, base_batt) = match mode {
        MeshMode::Off => unreachable!(),
        MeshMode::Minimal => (600, 1500, 2000, 2, 0.3),
        MeshMode::Default => {
            if state.battery_saver || state.battery_pct <= 20 {
                (600, 1500, 2000, 2, 0.3)
            } else if state.charging && state.on_unmetered_wifi {
                (30, 6000, 500, 6, 1.4)
            } else if state.screen_on {
                (60, 4000, 800, 5, 1.2)
            } else {
                (300, 2000, 1500, 4, 0.9)
            }
        }
        MeshMode::MeshPlus => (15, 8000, 250, 12, 4.2),
    };

    let interval = ((base_interval as f32) * density_mult * motion_mult * throttle_mult)
        .round()
        .clamp(10.0, 1800.0) as u32;
    let est_wakeups = if mode == MeshMode::Default {
        base_wakeups.min(6)
    } else {
        base_wakeups
    };

    DutyCyclePlan {
        scan_interval_sec: interval,
        scan_window_ms: base_window,
        advertise_interval_ms: base_adv,
        use_hardware_pending_intent: mode != MeshMode::MeshPlus,
        allow_wifi_upgrade: state.charging && state.on_unmetered_wifi,
        est_wakeups_per_hour: est_wakeups,
        est_battery_pct_per_day: (base_batt / density_mult).max(0.1),
    }
}

/// Generates a 16-byte anonymous rotating beacon containing no persistent IDs.
pub fn build_rotating_beacon(epoch_key: &[u8; 32], epoch_slot: u64, caps_flags: u8, hop_hint: u8) -> [u8; 16] {
    let tag = blake3_keyed(epoch_key, &epoch_slot.to_le_bytes());
    let mut out = [0u8; 16];
    out[0] = BEACON_MAGIC[0];
    out[1] = BEACON_MAGIC[1];
    out[2] = BEACON_VERSION;
    out[3] = caps_flags;
    out[4] = hop_hint;
    out[5..16].copy_from_slice(&tag[..11]);
    out
}

pub fn matches_beacon_filter(bytes: &[u8]) -> bool {
    bytes.len() >= 16 && bytes[0] == BEACON_MAGIC[0] && bytes[1] == BEACON_MAGIC[1] && bytes[2] == BEACON_VERSION
}

/// Strict default Helper caps so phones never drain battery or mobile data.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HelperCaps {
    pub max_pool_bytes: usize,
    pub max_bundle_count: usize,
    pub max_single_bundle_bytes: usize,
    pub max_daily_bg_bytes: u64,
    pub default_ttl_sec: u64,
}

impl Default for HelperCaps {
    fn default() -> Self {
        Self {
            max_pool_bytes: 8 * 1024 * 1024,
            max_bundle_count: 256,
            max_single_bundle_bytes: 16 * 1024,
            max_daily_bg_bytes: 1024 * 1024 * 1024,
            default_ttl_sec: 72 * 3600,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CarriedBundle {
    pub message_id: [u8; 32],
    pub mailbox_topic: [u8; 32],
    pub payload: Vec<u8>,
    pub hops_remaining: u8,
    pub created_epoch_sec: u64,
    pub expires_epoch_sec: u64,
    pub sender_bucket: u64,
    pub origin_radio: String,
}

/// Bounded TTL-limited Store-Carry-Forward pool with PRoPHET-like encounter
/// predictability scoring, dedup cache, and fair per-sender eviction.
pub struct MeshRouter {
    pub caps: HelperCaps,
    bundles: HashMap<[u8; 32], CarriedBundle>,
    seen_ids: HashSet<[u8; 32]>,
    seen_order: VecDeque<[u8; 32]>,
    max_seen: usize,
    total_bytes: usize,
    pub bg_bytes_today: u64,
    pub forwarded_count: u64,
    pub suppressed_duplicates: u64,
    encounter_prob: HashMap<[u8; 32], f32>,
}

impl MeshRouter {
    pub fn new(caps: HelperCaps) -> Self {
        Self {
            caps,
            bundles: HashMap::new(),
            seen_ids: HashSet::new(),
            seen_order: VecDeque::new(),
            max_seen: 4096,
            total_bytes: 0,
            bg_bytes_today: 0,
            forwarded_count: 0,
            suppressed_duplicates: 0,
            encounter_prob: HashMap::new(),
        }
    }

    pub fn record_encounter(&mut self, topic: [u8; 32]) {
        let p = self.encounter_prob.entry(topic).or_insert(0.0);
        *p += (1.0 - *p) * 0.65;
    }

    pub fn decay_encounters(&mut self) {
        self.encounter_prob.retain(|_, p| {
            *p *= 0.96;
            *p > 0.02
        });
    }

    /// Evaluates whether this peer should forward a small envelope under
    /// duplicate suppression and density-aware probabilistic storm backoff.
    pub fn should_forward(&mut self, msg_id: [u8; 32], hops_remaining: u8, neighbor_count: usize) -> bool {
        if hops_remaining == 0 {
            return false;
        }
        if self.seen_ids.contains(&msg_id) {
            self.suppressed_duplicates += 1;
            return false;
        }
        self.mark_seen(msg_id);
        let prob = if neighbor_count <= 3 {
            1.0_f64
        } else {
            (3.0 / (neighbor_count as f64)).clamp(0.18, 0.9)
        };
        let pass = rand::thread_rng().gen::<f64>() <= prob;
        if pass {
            self.forwarded_count += 1;
        } else {
            self.suppressed_duplicates += 1;
        }
        pass
    }

    pub fn store_bundle(&mut self, bundle: CarriedBundle, now_sec: u64) -> bool {
        self.purge_expired(now_sec);
        if bundle.payload.len() > self.caps.max_single_bundle_bytes
            || bundle.expires_epoch_sec <= now_sec
            || self.bundles.contains_key(&bundle.message_id)
        {
            return false;
        }
        while self.bundles.len() >= self.caps.max_bundle_count
            || self.total_bytes + bundle.payload.len() > self.caps.max_pool_bytes
        {
            if !self.evict_one_fairly() {
                return false;
            }
        }
        self.total_bytes += bundle.payload.len();
        self.bundles.insert(bundle.message_id, bundle);
        true
    }

    pub fn bundle_count(&self) -> usize {
        self.bundles.len()
    }

    pub fn pool_bytes(&self) -> usize {
        self.total_bytes
    }

    pub fn bundles_for_handoff(&self, max_items: usize) -> Vec<CarriedBundle> {
        let mut items: Vec<&CarriedBundle> = self.bundles.values().collect();
        items.sort_by(|a, b| {
            let pa = self.encounter_prob.get(&a.mailbox_topic).copied().unwrap_or(0.0);
            let pb = self.encounter_prob.get(&b.mailbox_topic).copied().unwrap_or(0.0);
            pb.partial_cmp(&pa).unwrap_or(std::cmp::Ordering::Equal)
        });
        items.into_iter().take(max_items).cloned().collect()
    }

    pub fn purge_expired(&mut self, now_sec: u64) {
        let expired: Vec<[u8; 32]> = self
            .bundles
            .iter()
            .filter(|(_, b)| b.expires_epoch_sec <= now_sec)
            .map(|(k, _)| *k)
            .collect();
        for k in expired {
            if let Some(removed) = self.bundles.remove(&k) {
                self.total_bytes = self.total_bytes.saturating_sub(removed.payload.len());
            }
        }
    }

    pub fn spend_bg_bytes(&mut self, bytes: u64) -> bool {
        if self.bg_bytes_today.saturating_add(bytes) > self.caps.max_daily_bg_bytes {
            return false;
        }
        self.bg_bytes_today += bytes;
        true
    }

    fn mark_seen(&mut self, id: [u8; 32]) {
        if self.seen_ids.insert(id) {
            self.seen_order.push_back(id);
            while self.seen_order.len() > self.max_seen {
                if let Some(old) = self.seen_order.pop_front() {
                    self.seen_ids.remove(&old);
                }
            }
        }
    }

    /// Evicts from the heaviest sender bucket first (fairness), preferring
    /// lower encounter probability and oldest bundles.
    fn evict_one_fairly(&mut self) -> bool {
        let mut bucket_counts: HashMap<u64, usize> = HashMap::new();
        for b in self.bundles.values() {
            *bucket_counts.entry(b.sender_bucket).or_insert(0) += 1;
        }
        let Some((heaviest, _)) = bucket_counts.into_iter().max_by_key(|(_, c)| *c) else {
            return false;
        };
        let victim = self
            .bundles
            .values()
            .filter(|b| b.sender_bucket == heaviest)
            .min_by_key(|b| {
                let p = (self.encounter_prob.get(&b.mailbox_topic).copied().unwrap_or(0.0) * 100.0) as u32;
                (p, b.created_epoch_sec)
            })
            .map(|b| b.message_id);
        if let Some(id) = victim {
            if let Some(removed) = self.bundles.remove(&id) {
                self.total_bytes = self.total_bytes.saturating_sub(removed.payload.len());
                return true;
            }
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_duty_cycle_respects_wakeup_and_battery_budget() {
        let idle = DevicePowerState {
            screen_on: false,
            charging: false,
            on_unmetered_wifi: false,
            battery_pct: 70,
            battery_saver: false,
            low_battery_off_threshold: 10,
            moving_recently: false,
            neighbor_count: 1,
            device_class_throttled: false,
        };
        let plan = compute_duty_cycle(MeshMode::Default, &idle);
        assert!(plan.use_hardware_pending_intent);
        assert!(plan.est_wakeups_per_hour <= 6);
        assert!(plan.est_battery_pct_per_day <= 1.5);
    }

    #[test]
    fn rotating_beacon_changes_each_epoch_and_matches_filter() {
        let key = [7u8; 32];
        let b1 = build_rotating_beacon(&key, 10, 0x03, 4);
        let b2 = build_rotating_beacon(&key, 11, 0x03, 4);
        assert_ne!(b1, b2);
        assert!(matches_beacon_filter(&b1));
        assert!(!matches_beacon_filter(&[0u8; 4]));
    }

    #[test]
    fn scf_enforces_caps_and_evicts_heaviest_sender() {
        let mut router = MeshRouter::new(HelperCaps {
            max_bundle_count: 3,
            max_pool_bytes: 1024,
            max_single_bundle_bytes: 512,
            ..HelperCaps::default()
        });
        for i in 0..4u8 {
            let b = CarriedBundle {
                message_id: [i; 32],
                mailbox_topic: [9u8; 32],
                payload: vec![1u8; 100],
                hops_remaining: 4,
                created_epoch_sec: 100 + i as u64,
                expires_epoch_sec: 9000,
                sender_bucket: if i < 3 { 1 } else { 2 },
                origin_radio: "ble".into(),
            };
            assert!(router.store_bundle(b, 200));
        }
        assert_eq!(router.bundle_count(), 3);
        assert!(router.bundles.values().any(|b| b.sender_bucket == 2));
    }

    #[test]
    fn dense_mesh_suppresses_duplicates_and_storms() {
        let mut router = MeshRouter::new(HelperCaps::default());
        for i in 0..200u8 {
            router.should_forward([i; 32], 3, 25);
        }
        assert!(router.suppressed_duplicates > router.forwarded_count);
    }

    #[test]
    fn default_helper_caps_is_1gb_and_mesh_plus_duty_cycle_is_responsive() {
        assert_eq!(HelperCaps::default().max_daily_bg_bytes, 1024 * 1024 * 1024);
        let idle = DevicePowerState {
            screen_on: false,
            charging: false,
            on_unmetered_wifi: false,
            battery_pct: 80,
            battery_saver: false,
            low_battery_off_threshold: 10,
            moving_recently: false,
            neighbor_count: 1,
            device_class_throttled: false,
        };
        let plan = compute_duty_cycle(MeshMode::MeshPlus, &idle);
        assert!(plan.scan_interval_sec <= 30);
    }
}
