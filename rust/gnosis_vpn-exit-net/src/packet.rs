//! The few IPv4 packets this crate reads and writes itself; TCP is smoltcp's.

use std::net::{Ipv4Addr, SocketAddrV4};

pub const ICMP: u8 = 1;
pub const TCP: u8 = 6;
pub const UDP: u8 = 17;

const IP_HEADER: usize = 20;

pub fn checksum(parts: &[&[u8]]) -> u16 {
    // every part but the last has an even length
    let mut sum = 0u32;
    for part in parts {
        for pair in part.chunks(2) {
            sum += u32::from(u16::from_be_bytes([pair[0], *pair.get(1).unwrap_or(&0)]));
        }
    }
    while sum > 0xffff {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

pub struct Ipv4<'a> {
    pub src: Ipv4Addr,
    pub dst: Ipv4Addr,
    pub protocol: u8,
    pub payload: &'a [u8],
}

impl<'a> Ipv4<'a> {
    /// None for anything but a whole, well-formed IPv4 packet (fragments too: no client sends them at this MTU).
    pub fn parse(p: &'a [u8]) -> Option<Self> {
        let header = usize::from(p.first()? & 0x0f) * 4;
        let total = usize::from(u16::from_be_bytes([*p.get(2)?, *p.get(3)?]));
        if p[0] >> 4 != 4 || header < IP_HEADER || total < header || total > p.len() || p.len() < IP_HEADER {
            return None;
        }
        let fragment = u16::from_be_bytes([p[6], p[7]]) & 0x3fff;
        if fragment != 0 {
            return None;
        }
        Some(Self {
            src: Ipv4Addr::new(p[12], p[13], p[14], p[15]),
            dst: Ipv4Addr::new(p[16], p[17], p[18], p[19]),
            protocol: p[9],
            payload: &p[header..total],
        })
    }

    pub fn tcp_checksum_ok(&self) -> bool {
        checksum(&[&pseudo_header(self.src, self.dst, TCP, self.payload.len()), self.payload]) == 0
    }

    /// Source and destination port, for TCP and UDP.
    pub fn ports(&self) -> Option<(u16, u16)> {
        let p = self.payload.get(..4)?;
        Some((u16::from_be_bytes([p[0], p[1]]), u16::from_be_bytes([p[2], p[3]])))
    }
}

/// `payload` as one IPv4 packet, or as fragments where it does not fit `mtu` (a large DNS answer).
pub fn ipv4(src: Ipv4Addr, dst: Ipv4Addr, protocol: u8, payload: &[u8], mtu: usize) -> Vec<Vec<u8>> {
    let room = mtu - IP_HEADER;
    let step = if payload.len() <= room { payload.len().max(1) } else { room / 8 * 8 };
    let id: u16 = rand::random();
    let count = payload.len().div_ceil(step).max(1);
    (0..count)
        .map(|i| {
            let part = &payload[i * step..payload.len().min((i + 1) * step)];
            let more = if i + 1 < count { 0x2000u16 } else { 0 };
            let mut p = vec![0u8; IP_HEADER + part.len()];
            p[0] = 0x45;
            p[2..4].copy_from_slice(&((IP_HEADER + part.len()) as u16).to_be_bytes());
            p[4..6].copy_from_slice(&id.to_be_bytes());
            p[6..8].copy_from_slice(&(more | (i * step / 8) as u16).to_be_bytes());
            p[8] = 64;
            p[9] = protocol;
            p[12..16].copy_from_slice(&src.octets());
            p[16..20].copy_from_slice(&dst.octets());
            let sum = checksum(&[&p[..IP_HEADER]]);
            p[10..12].copy_from_slice(&sum.to_be_bytes());
            p[IP_HEADER..].copy_from_slice(part);
            p
        })
        .collect()
}

fn pseudo_header(src: Ipv4Addr, dst: Ipv4Addr, protocol: u8, len: usize) -> [u8; 12] {
    let mut h = [0u8; 12];
    h[..4].copy_from_slice(&src.octets());
    h[4..8].copy_from_slice(&dst.octets());
    h[9] = protocol;
    h[10..].copy_from_slice(&(len as u16).to_be_bytes());
    h
}

pub fn udp(src: SocketAddrV4, dst: SocketAddrV4, data: &[u8], mtu: usize) -> Vec<Vec<u8>> {
    let len = 8 + data.len();
    let mut p = Vec::with_capacity(len);
    p.extend(src.port().to_be_bytes());
    p.extend(dst.port().to_be_bytes());
    p.extend((len as u16).to_be_bytes());
    p.extend([0, 0]);
    p.extend(data);
    let sum = match checksum(&[&pseudo_header(*src.ip(), *dst.ip(), UDP, len), &p]) {
        0 => 0xffff,
        sum => sum,
    };
    p[6..8].copy_from_slice(&sum.to_be_bytes());
    ipv4(*src.ip(), *dst.ip(), UDP, &p, mtu)
}

#[cfg(test)]
pub fn tcp_checksum(src: Ipv4Addr, dst: Ipv4Addr, segment: &[u8]) -> u16 {
    checksum(&[&pseudo_header(src, dst, TCP, segment.len()), segment])
}

/// The refusal of a connection, or the end of one nobody knows: RST for the segment in `syn` (RFC 9293, 3.10.7.1).
pub fn refuse(syn: &Ipv4) -> Option<Vec<u8>> {
    let t = syn.payload;
    if t.len() < 20 {
        return None;
    }
    let mut p = [0u8; 20];
    p[..2].copy_from_slice(&t[2..4]);
    p[2..4].copy_from_slice(&t[..2]);
    p[12] = 5 << 4;
    if t[13] & 0x10 != 0 {
        // it acknowledged something: the RST continues there
        p[4..8].copy_from_slice(&t[8..12]);
        p[13] = 0x04; // RST
    } else {
        let seq = u32::from_be_bytes(t[4..8].try_into().ok()?).wrapping_add(1);
        p[8..12].copy_from_slice(&seq.to_be_bytes());
        p[13] = 0x14; // RST, ACK
    }
    let sum = checksum(&[&pseudo_header(syn.dst, syn.src, TCP, 20), &p]);
    p[16..18].copy_from_slice(&sum.to_be_bytes());
    ipv4(syn.dst, syn.src, TCP, &p, 1500).pop()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_large_answer_is_fragmented_and_whole() {
        let (src, dst) = ("9.9.9.9:53".parse().unwrap(), "10.128.0.2:4000".parse().unwrap());
        let data: Vec<u8> = (0..3000u32).map(|i| i as u8).collect();
        let parts = udp(src, dst, &data, 1420);
        assert_eq!(parts.len(), 3);
        let mut whole = Vec::new();
        for p in &parts {
            assert!(p.len() <= 1420);
            assert_eq!(checksum(&[&p[..20]]), 0);
            assert_eq!(usize::from(u16::from_be_bytes([p[6], p[7]]) & 0x1fff) * 8, whole.len());
            whole.extend(&p[20..]);
        }
        assert_eq!(&whole[8..], &data[..]);
        assert_eq!(checksum(&[&pseudo_header(*src.ip(), *dst.ip(), UDP, whole.len()), &whole]), 0);
        assert!(Ipv4::parse(&parts[0]).is_none(), "fragments are not taken as packets");
    }

    #[test]
    fn malformed_packets_are_refused() {
        let good = &udp("1.1.1.1:1".parse().unwrap(), "2.2.2.2:2".parse().unwrap(), b"x", 1420)[0];
        assert_eq!(Ipv4::parse(good).unwrap().ports(), Some((1, 2)));
        for n in 0..good.len() {
            assert!(Ipv4::parse(&good[..n]).is_none(), "{n}");
        }
        let mut short_header = good.clone();
        short_header[0] = 0x44;
        assert!(Ipv4::parse(&short_header).is_none());
        assert!(Ipv4::parse(&[0x60; 40]).is_none());
    }
}
