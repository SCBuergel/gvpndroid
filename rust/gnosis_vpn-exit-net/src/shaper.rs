//! Token bucket: one client's rate in one direction, as the exit OS's GVPN_PEER_RATE_KBIT.

use std::time::Duration;
use tokio::time::Instant;

pub struct Shaper {
    bytes_per_s: f64,
    burst: f64,
    tokens: f64,
    last: Instant,
}

impl Shaper {
    pub fn new(kbit: u32) -> Self {
        let bytes_per_s = f64::from(kbit) * 1000.0 / 8.0;
        // 20 ms worth, at least a few packets
        let burst = (bytes_per_s * 0.02).max(6000.0);
        Self { bytes_per_s, burst, tokens: burst, last: Instant::now() }
    }

    fn refill(&mut self) {
        let now = Instant::now();
        self.tokens = (self.tokens + (now - self.last).as_secs_f64() * self.bytes_per_s).min(self.burst);
        self.last = now;
    }

    /// Takes `bytes`; the bucket may go into debt by one packet.
    pub fn take(&mut self, bytes: usize) {
        self.refill();
        self.tokens -= bytes as f64;
    }

    /// Waits until the next packet may go. Returns at once while there are tokens: tokio's timer is never shorter than
    /// 1 ms, which alone would hold a client to one packet per millisecond.
    pub async fn ready(&self) {
        if self.tokens < 0.0 {
            tokio::time::sleep_until(self.last + Duration::from_secs_f64(-self.tokens / self.bytes_per_s)).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn holds_the_rate() {
        let mut s = Shaper::new(10_000);
        let t0 = Instant::now();
        let mut sent = 0;
        while t0.elapsed() < Duration::from_secs(10) {
            s.take(1400);
            s.ready().await;
            sent += 1400;
        }
        let mbit = sent as f64 * 8.0 / 10.0 / 1e6;
        assert!((9.8..10.3).contains(&mbit), "{mbit}");
    }
}
