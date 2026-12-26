//! 5-stage Escalation Ladder and automatic cross-transport blocking classifier.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum BlockingClass {
    Healthy,
    DnsPoisoning,
    IpBlocking,
    SniBlocking,
    TlsReset,
    ProtocolFingerprinting,
    Throttling,
    TotalShutdown,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct FailureSignals {
    pub dns_mismatch_or_nx: u32,
    pub tcp_syn_drop: u32,
    pub tls_rst_after_client_hello: u32,
    pub udp_drop_tcp_ok: u32,
    pub throughput_cliff: bool,
    pub all_egress_dead: bool,
}

pub fn classify_blocking(sig: &FailureSignals) -> BlockingClass {
    if sig.all_egress_dead {
        BlockingClass::TotalShutdown
    } else if sig.dns_mismatch_or_nx >= 2 {
        BlockingClass::DnsPoisoning
    } else if sig.tls_rst_after_client_hello >= 2 {
        BlockingClass::SniBlocking
    } else if sig.tcp_syn_drop >= 3 {
        BlockingClass::IpBlocking
    } else if sig.udp_drop_tcp_ok >= 2 {
        BlockingClass::ProtocolFingerprinting
    } else if sig.throughput_cliff {
        BlockingClass::Throttling
    } else {
        BlockingClass::Healthy
    }
}

#[derive(Debug, Clone)]
pub struct EscalationController {
    pub current_stage: u8,
    pub max_resistance_mode: bool,
    pub last_blocking: BlockingClass,
    consecutive_healthy: u32,
}

impl Default for EscalationController {
    fn default() -> Self {
        Self {
            current_stage: 1,
            max_resistance_mode: false,
            last_blocking: BlockingClass::Healthy,
            consecutive_healthy: 0,
        }
    }
}

impl EscalationController {
    pub fn update(
        &mut self,
        sig: &FailureSignals,
        is_helper_on_mobile: bool,
        user_active_or_charging_wifi: bool,
    ) -> u8 {
        if self.max_resistance_mode {
            self.current_stage = 4;
            self.last_blocking = classify_blocking(sig);
            return self.current_stage;
        }
        let class = classify_blocking(sig);
        self.last_blocking = class;

        let target = match class {
            BlockingClass::Healthy => {
                self.consecutive_healthy = self.consecutive_healthy.saturating_add(1);
                if self.consecutive_healthy >= 3 && self.current_stage > 1 {
                    self.consecutive_healthy = 0;
                    self.current_stage - 1
                } else {
                    self.current_stage
                }
            }
            BlockingClass::Throttling | BlockingClass::ProtocolFingerprinting => {
                self.consecutive_healthy = 0;
                self.current_stage.max(2)
            }
            BlockingClass::DnsPoisoning | BlockingClass::IpBlocking | BlockingClass::SniBlocking | BlockingClass::TlsReset => {
                self.consecutive_healthy = 0;
                self.current_stage.max(3).min(4)
            }
            BlockingClass::TotalShutdown => {
                self.consecutive_healthy = 0;
                5
            }
        };

        // Helper phones avoid heavy stage-4/5 escalation on mobile data unless user is active or opted in.
        self.current_stage = if is_helper_on_mobile && !user_active_or_charging_wifi && target >= 4 {
            target.min(3)
        } else {
            target
        };
        self.current_stage
    }

    pub fn plain_status_sentence(&self) -> &'static str {
        match (self.current_stage, self.last_blocking) {
            (1, _) => "Connected directly with the lowest battery cost.",
            (2, _) => "Using public relays to reach people outside your network.",
            (3, BlockingClass::DnsPoisoning) => "Standard lookups look interfered with; using encrypted lookups on port 443.",
            (3, _) => "Direct paths are restricted here; using web-shaped carriers on port 443.",
            (4, _) => "Direct connections are blocked here; routing through safer bridge paths.",
            (5, _) => "Standard internet looks unavailable; relying on local radio and delayed carry-forward.",
            _ => "Checking the best path to reach your contacts.",
        }
    }
}
