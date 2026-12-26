//! Minimal RFC 6886 NAT-PMP / port-mapping packet codec complementing UPnP IGD.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NatPmpProtocol {
    Udp = 1,
    Tcp = 2,
}

/// Encodes a 12-byte RFC 6886 NAT-PMP mapping request (set lifetime=0 to unmap).
pub fn encode_natpmp_map_request(
    proto: NatPmpProtocol,
    internal_port: u16,
    external_port: u16,
    lifetime_sec: u32,
) -> [u8; 12] {
    let mut pkt = [0u8; 12];
    pkt[0] = 0; // version 0
    pkt[1] = proto as u8;
    pkt[4..6].copy_from_slice(&internal_port.to_be_bytes());
    pkt[6..8].copy_from_slice(&external_port.to_be_bytes());
    pkt[8..12].copy_from_slice(&lifetime_sec.to_be_bytes());
    pkt
}

/// Parses a 16-byte NAT-PMP mapping response into `(external_port, lifetime_sec)`.
pub fn parse_natpmp_map_response(resp: &[u8]) -> Option<(u16, u32)> {
    if resp.len() < 16 || resp[0] != 0 {
        return None;
    }
    let result_code = u16::from_be_bytes([resp[2], resp[3]]);
    if result_code != 0 {
        return None;
    }
    let ext_port = u16::from_be_bytes([resp[10], resp[11]]);
    let lifetime = u32::from_be_bytes([resp[12], resp[13], resp[14], resp[15]]);
    Some((ext_port, lifetime))
}
