//! In-memory token-bucket rate limiting, per client IP or per account.
//!
//! Each bucket holds up to `burst` tokens and regains one every `per`. Buckets that have refilled
//! completely carry no information, so they are swept away periodically to bound memory.

use std::collections::HashMap;
use std::hash::Hash;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use axum::extract::{ConnectInfo, FromRequestParts};
use axum::http::request::Parts;

use crate::AppState;

const SWEEP_INTERVAL: Duration = Duration::from_secs(60);

#[derive(Debug, Clone, Copy)]
pub struct Limit {
    /// Requests allowed at once after a quiet period.
    pub burst: u32,
    /// Time to regain one request.
    pub per: Duration,
}

impl Limit {
    pub const fn new(burst: u32, per: Duration) -> Self {
        Self { burst, per }
    }

    /// `n` per minute, all of which may be used at once.
    pub const fn per_minute(n: u32) -> Self {
        Self::new(n, Duration::from_millis(60_000 / n as u64))
    }

    /// `n` per hour, all of which may be used at once.
    pub const fn per_hour(n: u32) -> Self {
        Self::new(n, Duration::from_secs(3600 / n as u64))
    }

    /// `n` per second on average, with bursts of up to `burst`.
    pub const fn per_second(n: u32, burst: u32) -> Self {
        Self::new(burst, Duration::from_micros(1_000_000 / n as u64))
    }
}

/// Every limit the server enforces. The defaults suit a small deployment; tests override them.
#[derive(Debug, Clone, Copy)]
pub struct RateLimits {
    /// `POST /v1/register`, per client IP.
    pub register: Limit,
    /// `GET /v1/users/{username}/keys`, per account.
    pub bundle_fetch: Limit,
    /// `POST /v1/attachments`, per account.
    pub attachment_upload: Limit,
    /// `POST /v1/sealed/{username}`, per client IP.
    pub sealed_send: Limit,
    /// `GET /v1/presence/{username}`, per client IP.
    pub presence_lookup: Limit,
    /// WebSocket SEND frames, per account.
    pub ws_send: Limit,
}

impl Default for RateLimits {
    fn default() -> Self {
        Self {
            register: Limit::per_hour(10),
            bundle_fetch: Limit::per_minute(30),
            attachment_upload: Limit::per_minute(30),
            sealed_send: Limit::per_second(30, 120),
            presence_lookup: Limit::per_minute(120),
            ws_send: Limit::per_second(30, 120),
        }
    }
}

pub(crate) struct Limiters {
    pub register: Limiter<IpAddr>,
    pub bundle_fetch: Limiter<i64>,
    pub attachment_upload: Limiter<i64>,
    pub sealed_send: Limiter<IpAddr>,
    pub presence_lookup: Limiter<IpAddr>,
    pub ws_send: Limiter<i64>,
}

impl Limiters {
    pub fn new(limits: RateLimits) -> Self {
        Self {
            register: Limiter::new(limits.register),
            bundle_fetch: Limiter::new(limits.bundle_fetch),
            attachment_upload: Limiter::new(limits.attachment_upload),
            sealed_send: Limiter::new(limits.sealed_send),
            presence_lookup: Limiter::new(limits.presence_lookup),
            ws_send: Limiter::new(limits.ws_send),
        }
    }
}

struct Bucket {
    tokens: f64,
    updated: Instant,
}

pub(crate) struct Limiter<K> {
    limit: Limit,
    state: Mutex<(HashMap<K, Bucket>, Instant)>, // buckets, last sweep
}

impl<K: Hash + Eq + Copy> Limiter<K> {
    pub fn new(limit: Limit) -> Self {
        Self { limit, state: Mutex::new((HashMap::new(), Instant::now())) }
    }

    /// Takes one token for `key`, or returns how long until one is available.
    pub fn check(&self, key: K) -> Result<(), Duration> {
        self.check_at(key, Instant::now())
    }

    fn check_at(&self, key: K, now: Instant) -> Result<(), Duration> {
        let burst = f64::from(self.limit.burst);
        let per = self.limit.per.as_secs_f64().max(f64::MIN_POSITIVE);
        let mut state = self.state.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        let (buckets, last_sweep) = &mut *state;
        if now.saturating_duration_since(*last_sweep) >= SWEEP_INTERVAL {
            buckets.retain(|_, b| b.tokens + now.saturating_duration_since(b.updated).as_secs_f64() / per < burst);
            *last_sweep = now;
        }
        let bucket = buckets.entry(key).or_insert(Bucket { tokens: burst, updated: now });
        let refill = now.saturating_duration_since(bucket.updated).as_secs_f64() / per;
        bucket.tokens = (bucket.tokens + refill).min(burst);
        bucket.updated = now;
        if bucket.tokens >= 1.0 {
            bucket.tokens -= 1.0;
            Ok(())
        } else {
            Err(Duration::from_secs_f64((1.0 - bucket.tokens) * per))
        }
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.state.lock().unwrap().0.len()
    }
}

/// The client's IP address: the TCP peer, or with `KUANTUM_TRUST_PROXY=1` the last
/// `X-Forwarded-For` entry (the address our own reverse proxy saw; earlier entries are
/// client-controlled).
pub struct ClientIp(pub IpAddr);

impl FromRequestParts<std::sync::Arc<AppState>> for ClientIp {
    type Rejection = std::convert::Infallible;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &std::sync::Arc<AppState>,
    ) -> Result<Self, std::convert::Infallible> {
        if state.trust_proxy
            && let Some(ip) = parts
                .headers
                .get_all("x-forwarded-for")
                .iter()
                .next_back()
                .and_then(|v| v.to_str().ok())
                .and_then(|v| v.rsplit(',').next())
                .and_then(|v| v.trim().parse().ok())
        {
            return Ok(Self(ip));
        }
        let peer = parts.extensions.get::<ConnectInfo<SocketAddr>>().map(|c| c.0.ip());
        Ok(Self(peer.unwrap_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED))))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bucket_allows_burst_then_refills() {
        let limiter = Limiter::new(Limit::new(3, Duration::from_secs(10)));
        let t0 = Instant::now();
        for _ in 0..3 {
            limiter.check_at(1, t0).unwrap();
        }
        let wait = limiter.check_at(1, t0).unwrap_err();
        assert!(wait > Duration::from_secs(9) && wait <= Duration::from_secs(10));
        limiter.check_at(2, t0).unwrap(); // other keys are independent
        limiter.check_at(1, t0 + Duration::from_secs(10)).unwrap();
        assert!(limiter.check_at(1, t0 + Duration::from_secs(11)).is_err());
    }

    #[test]
    fn idle_buckets_are_swept() {
        let limiter = Limiter::new(Limit::new(2, Duration::from_secs(1)));
        let t0 = Instant::now();
        for key in 0..100 {
            limiter.check_at(key, t0).unwrap();
        }
        assert_eq!(limiter.len(), 100);
        limiter.check_at(1000, t0 + SWEEP_INTERVAL).unwrap();
        assert_eq!(limiter.len(), 1);
    }

    #[test]
    fn default_rates() {
        let limits = RateLimits::default();
        assert_eq!(limits.register.per, Duration::from_secs(360));
        assert_eq!(limits.ws_send.burst, 120);
        assert_eq!(limits.sealed_send.per, Duration::from_micros(33_333));
    }
}
