//! In-memory rate limits (`docs/api.md#rate-limits`) and the client IP behind trusted proxies.

use std::{
    collections::HashMap,
    net::{IpAddr, Ipv4Addr},
    sync::{Mutex, PoisonError},
    time::{Duration, Instant},
};

use axum::http::HeaderMap;

use crate::{
    config::Cidr,
    error::{ApiError, ApiResult},
};

pub const MINUTE: Duration = Duration::from_secs(60);
pub const HOUR: Duration = Duration::from_secs(3600);
const FREE_LOGIN_FAILURES: u32 = 5;
const MAX_LOGIN_DELAY: u64 = 15 * 60;
const MAX_ENTRIES: usize = 100_000;

#[derive(Default)]
pub struct RateLimiter {
    windows: Mutex<HashMap<(&'static str, String), Window>>,
    login_failures: Mutex<HashMap<String, Failures>>,
}

/// Normalizes client IPs (IPv6 addresses map to their `/64` prefix).
pub fn address_key(ip: IpAddr) -> String {
    match ip {
        IpAddr::V4(v4) => v4.to_string(),
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => v4.to_string(),
            None => {
                let [a, b, c, d, ..] = v6.segments();
                format!("{a:x}:{b:x}:{c:x}:{d:x}::/64")
            }
        },
    }
}

struct Window {
    start: Instant,
    period: Duration,
    count: u32,
}

struct Failures {
    count: u32,
    last: Instant,
}

impl RateLimiter {
    pub fn check(&self, scope: &'static str, key: impl Into<String>, limit: u32, period: Duration) -> ApiResult<()> {
        let now = Instant::now();
        let mut windows = self.windows.lock().unwrap_or_else(PoisonError::into_inner);
        if windows.len() >= MAX_ENTRIES {
            windows.retain(|_, w| now.duration_since(w.start) < w.period);
            if windows.len() >= MAX_ENTRIES {
                windows.clear();
            }
        }
        let window = windows.entry((scope, key.into())).or_insert(Window { start: now, period, count: 0 });
        if now.duration_since(window.start) >= period {
            *window = Window { start: now, period, count: 0 };
        }
        window.count += 1;
        if window.count > limit {
            let wait = period.saturating_sub(now.duration_since(window.start));
            return Err(ApiError::rate_limited(wait.as_secs()));
        }
        Ok(())
    }

    /// Exponential backoff on login failures (keyed by username + client address to avoid cross-IP lockouts).
    pub fn check_login(&self, key: &str) -> ApiResult<()> {
        let failures = self.login_failures.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(f) = failures.get(key).filter(|f| f.count >= FREE_LOGIN_FAILURES) {
            let delay = Duration::from_secs((1u64 << (f.count - FREE_LOGIN_FAILURES).min(10)).min(MAX_LOGIN_DELAY));
            let elapsed = f.last.elapsed();
            if elapsed < delay {
                return Err(ApiError::rate_limited((delay - elapsed).as_secs()));
            }
        }
        Ok(())
    }

    pub fn login_failed(&self, key: &str) {
        let mut failures = self.login_failures.lock().unwrap_or_else(PoisonError::into_inner);
        if failures.len() >= MAX_ENTRIES {
            failures.clear();
        }
        let entry = failures.entry(key.to_owned()).or_insert(Failures { count: 0, last: Instant::now() });
        entry.count += 1;
        entry.last = Instant::now();
    }

    pub fn login_succeeded(&self, key: &str) {
        self.login_failures.lock().unwrap_or_else(PoisonError::into_inner).remove(key);
    }

    pub fn prune(&self) {
        let now = Instant::now();
        self.windows
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .retain(|_, w| now.duration_since(w.start) < w.period);
        self.login_failures
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .retain(|_, f| now.duration_since(f.last) < Duration::from_secs(MAX_LOGIN_DELAY * 2));
    }
}

/// Peer IP, or nearest untrusted `X-Forwarded-For` entry when behind a trusted proxy.
pub fn client_ip(headers: &HeaderMap, peer: Option<IpAddr>, trusted: &[Cidr]) -> IpAddr {
    let mut client = peer.unwrap_or(IpAddr::V4(Ipv4Addr::LOCALHOST));
    let entries = headers.get_all("x-forwarded-for").iter().rev();
    for entry in entries.flat_map(|v| v.to_str().unwrap_or_default().rsplit(',')) {
        if !trusted.iter().any(|net| net.contains(client)) {
            break;
        }
        // Whatever is left of an entry that is no address may be the client's own invention.
        let Ok(ip) = entry.trim().parse() else { break };
        client = ip;
    }
    client
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_limit_and_reset() {
        let limiter = RateLimiter::default();
        for _ in 0..3 {
            limiter.check("t", "k", 3, MINUTE).unwrap();
        }
        assert!(limiter.check("t", "k", 3, MINUTE).unwrap_err().retry_after.unwrap() >= 1);
        limiter.check("t", "other", 3, MINUTE).unwrap();
        limiter.check("z", "k", 1, Duration::ZERO).unwrap();
        limiter.check("z", "k", 1, Duration::ZERO).unwrap();
    }

    #[test]
    fn login_backoff_starts_after_five_failures() {
        let limiter = RateLimiter::default();
        let user = "alice 203.0.113.9";
        for _ in 0..5 {
            limiter.check_login(user).unwrap();
            limiter.login_failed(user);
        }
        assert!(limiter.check_login(user).is_err());
        limiter.check_login("alice 198.51.100.7").unwrap();
        limiter.login_succeeded(user);
        limiter.check_login(user).unwrap();
    }

    #[test]
    fn addresses_count_as_their_network() {
        let key = |ip: &str| address_key(ip.parse().unwrap());
        assert_eq!(key("203.0.113.9"), "203.0.113.9");
        assert_eq!(key("::ffff:203.0.113.9"), "203.0.113.9");
        assert_eq!(key("2001:db8:1:2:aaaa:bbbb:cccc:dddd"), "2001:db8:1:2::/64");
        assert_eq!(key("2001:db8:1:2::1"), key("2001:db8:1:2:ffff::9"));
        assert_ne!(key("2001:db8:1:2::1"), key("2001:db8:1:3::1"));
    }

    #[test]
    fn tables_stay_bounded() {
        let limiter = RateLimiter::default();
        for i in 0..MAX_ENTRIES + 10 {
            limiter.check("t", i.to_string(), 1, HOUR).unwrap();
            limiter.login_failed(&i.to_string());
        }
        assert!(limiter.windows.lock().unwrap().len() <= MAX_ENTRIES);
        assert!(limiter.login_failures.lock().unwrap().len() <= MAX_ENTRIES);
    }

    #[test]
    fn forwarded_for_only_from_trusted_proxies() {
        let trusted = [Cidr::parse("127.0.0.1/32").unwrap(), Cidr::parse("10.0.0.0/8").unwrap()];
        let mut headers = HeaderMap::new();
        headers.insert("x-forwarded-for", "203.0.113.9, 198.51.100.7, 10.0.0.2".parse().unwrap());
        let (local, outside): (IpAddr, IpAddr) = ("127.0.0.1".parse().unwrap(), "192.0.2.1".parse().unwrap());
        assert_eq!(client_ip(&headers, Some(local), &trusted), "198.51.100.7".parse::<IpAddr>().unwrap());
        assert_eq!(client_ip(&headers, Some(outside), &trusted), outside);
        assert_eq!(client_ip(&HeaderMap::new(), Some(local), &trusted), local);
        // Proxies append what they saw. If that is no address, what the client sent before it is not used.
        headers.insert("x-forwarded-for", "203.0.113.9, 198.51.100.7:4711, 10.0.0.2".parse().unwrap());
        assert_eq!(client_ip(&headers, Some(local), &trusted), "10.0.0.2".parse::<IpAddr>().unwrap());
        headers.append("x-forwarded-for", "192.0.2.1".parse().unwrap());
        assert_eq!(client_ip(&headers, Some(local), &trusted), outside);
    }
}
