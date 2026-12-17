//! The operator's books: what the exit earned, what its relays were paid, and what moved between the Safe and the channels,
//! each with its time. Only for the exit's own screen (`status.json`); nothing of it goes into a log.
//!
//! Two sources. Revenue comes from two log events of the payment pool and the session manager, which nothing else tells
//! ([`Revenue`]; `scripts/do-build/exit.sh test` checks that this hoprd still has them). Everything else is the difference
//! between two readings of the node's balances and channels ([`Ledger::reading`]).

use std::collections::{BTreeMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tracing::field::{Field, Visit};
use tracing_subscriber::layer::{Context, Layer};

const FILE: &str = "ledger.json";
const KEEP: usize = 500;
const SHOWN: usize = 100;
const DAY: u64 = 86_400;
/// A client's deposit whose chunk was never used up cannot be collected; hoprd gives up after this (max_recovery_time).
const COLLECTABLE: u64 = 2 * 3600;
/// Smaller differences are rounding and fees.
const NOISE: f64 = 0.01;
/// The Safe and the channels are read one after the other, and the chain takes its time: only a difference that stays this
/// many readings is somebody's transfer.
const SETTLED: u32 = 8;

// Sums here fold from 0.0: the sum of no f64 is -0.0, and the screen showed it.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    /// A client's payment arrived in the Safe, out of the Curvy pool: revenue.
    Earned,
    /// A client has paid for its next chunk; the exit collects it when the chunk is used up.
    Deposit,
    /// A relay redeemed tickets: its channel went down.
    RelayPaid,
    Opened,
    Funded,
    Closing,
    /// The channel is gone and its rest is back in the Safe.
    Closed,
    /// wxHOPR from outside, or to it.
    Received,
    Sent,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Entry {
    pub t: u64,
    pub kind: Kind,
    pub amount: f64,
    /// The relay of a channel. Never a client: the exit does not know more of one than a pseudonym, and that is not kept.
    #[serde(skip_serializing_if = "Option::is_none", default)]
    pub peer: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Channel {
    pub balance: f64,
    pub closing: bool,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Reading {
    pub safe: f64,
    pub channels: BTreeMap<String, Channel>,
}

#[derive(Default, Serialize, Deserialize)]
struct Book {
    since: u64,
    earned: f64,
    relay_paid: f64,
    entries: VecDeque<Entry>,
    channels: Option<BTreeMap<String, Channel>>,
    /// Safe and channels together, as explained by the entries so far.
    expected: Option<f64>,
}

pub struct Ledger {
    path: PathBuf,
    book: Book,
    /// The Safe's wxHOPR; None until the node has told it, so that the screen does not show a balance nobody read.
    safe: Option<f64>,
    off: (f64, u32),
}

pub fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or(Duration::ZERO).as_secs()
}

impl Ledger {
    pub fn open(data: &Path) -> Self {
        let path = data.join(FILE);
        let book = std::fs::read(&path).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_else(|| Book { since: now(), ..Book::default() });
        Self { path, book, safe: None, off: (0.0, 0) }
    }

    fn add(&mut self, t: u64, kind: Kind, amount: f64, peer: Option<&str>) {
        match kind {
            Kind::Earned => self.book.earned += amount,
            Kind::RelayPaid => self.book.relay_paid += amount,
            _ => {}
        }
        // what changes the wealth; the rest only moves it between Safe and channels
        let change = match kind {
            Kind::Earned | Kind::Received => amount,
            Kind::RelayPaid | Kind::Sent => -amount,
            _ => 0.0,
        };
        if let Some(expected) = &mut self.book.expected {
            *expected += change;
        }
        self.book.entries.push_front(Entry { t, kind, amount, peer: peer.map(str::to_owned) });
        self.book.entries.truncate(KEEP);
    }

    pub fn revenue(&mut self, t: u64, money: Money) {
        // hoprnet also confirms deposits of nothing
        if matches!(money, Money::Deposit(a) | Money::Collected(a) if a <= 0.0) {
            return;
        }
        match money {
            Money::Deposit(amount) => self.add(t, Kind::Deposit, amount, None),
            Money::Collected(amount) => self.add(t, Kind::Earned, amount, None),
        }
        self.save();
    }

    pub fn reading(&mut self, t: u64, r: Reading) {
        if self.safe.is_none() {
            // The first reading of this start is the baseline. Until now the phone may have been a VPN client on the same node:
            // what its relays were paid then is no cost of the exit.
            self.book.channels = None;
            self.book.expected = None;
        }
        if let Some(before) = self.book.channels.take() {
            for (peer, old) in &before {
                match r.channels.get(peer) {
                    None => self.add(t, Kind::Closed, old.balance, Some(peer)),
                    Some(new) => {
                        let diff = new.balance - old.balance;
                        if diff > NOISE {
                            self.add(t, Kind::Funded, diff, Some(peer));
                        } else if diff < -1e-9 {
                            self.add(t, Kind::RelayPaid, -diff, Some(peer));
                        }
                        if new.closing && !old.closing {
                            self.add(t, Kind::Closing, new.balance, Some(peer));
                        }
                    }
                }
            }
            for (peer, new) in r.channels.iter().filter(|(p, _)| !before.contains_key(*p)) {
                self.add(t, Kind::Opened, new.balance, Some(peer));
            }
        }
        let wealth = r.safe + r.channels.values().map(|c| c.balance).fold(0.0, |a, b| a + b);
        let expected = *self.book.expected.get_or_insert(wealth);
        let off = wealth - expected;
        if off.abs() < 0.5 {
            // fees of the pool and rounding are absorbed while nothing is open
            self.off = (0.0, 0);
        } else if (off - self.off.0).abs() < NOISE {
            self.off.1 += 1;
            if self.off.1 >= SETTLED {
                self.add(t, if off > 0.0 { Kind::Received } else { Kind::Sent }, off.abs(), None);
                self.book.expected = Some(wealth);
                self.off = (0.0, 0);
            }
        } else {
            self.off = (off, 1);
        }
        self.safe = Some(r.safe);
        self.book.channels = Some(r.channels);
        self.save();
    }

    /// Deposits not collected yet, as long as they can be: each collection stands for the oldest deposit.
    fn waiting(&self, t: u64) -> f64 {
        let of = |kind: Kind| self.book.entries.iter().filter(move |e| e.kind == kind);
        let open = of(Kind::Deposit).count().saturating_sub(of(Kind::Earned).count());
        // the newest come first
        of(Kind::Deposit).take(open).filter(|e| t.saturating_sub(e.t) < COLLECTABLE).map(|e| e.amount).fold(0.0, |a, b| a + b)
    }

    pub fn json(&self, t: u64) -> Value {
        let day = |kind: Kind| self.book.entries.iter().filter(|e| e.kind == kind && t.saturating_sub(e.t) < DAY).map(|e| e.amount).fold(0.0, |a, b| a + b);
        let channels = self.book.channels.clone().unwrap_or_default();
        let sum = |closing: bool| channels.values().filter(|c| c.closing == closing).map(|c| c.balance).fold(0.0, |a, b| a + b);
        json!({
            "read": self.safe.is_some(),
            "safe": self.safe,
            "in_channels": sum(false),
            "closing": sum(true),
            "waiting": self.waiting(t),
            "since": self.book.since,
            "earned": self.book.earned,
            "relay_paid": self.book.relay_paid,
            "earned_24h": day(Kind::Earned),
            "relay_paid_24h": day(Kind::RelayPaid),
            "channels": channels.iter().map(|(peer, c)| json!({ "peer": peer, "balance": c.balance, "closing": c.closing })).collect::<Vec<_>>(),
            "entries": self.book.entries.iter().take(SHOWN).collect::<Vec<_>>(),
        })
    }

    fn save(&self) {
        let part = self.path.with_extension("part");
        let done = serde_json::to_vec(&self.book).map_err(std::io::Error::other).and_then(|b| std::fs::write(&part, b)).and_then(|()| std::fs::rename(&part, &self.path));
        if let Err(error) = done {
            tracing::warn!(%error, "ledger");
        }
    }
}

/// "5.88 wxHOPR" as 5.88.
pub fn amount(text: &str) -> Option<f64> {
    text.trim_matches('"').split(' ').next()?.parse().ok()
}

/// What [`Revenue`] hears.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Money {
    Deposit(f64),
    Collected(f64),
}

static HEARD: OnceLock<UnboundedSender<Money>> = OnceLock::new();

/// The revenue from now on; once per process.
pub fn listen() -> UnboundedReceiver<Money> {
    let (tx, rx) = unbounded_channel();
    let _ = HEARD.set(tx);
    rx
}

/// A subscriber layer that takes the amounts, and nothing else, out of two events. It logs nothing.
pub struct Revenue;

#[derive(Default)]
struct Fields {
    message: String,
    amount: Option<f64>,
}

impl Visit for Fields {
    fn record_debug(&mut self, field: &Field, value: &dyn std::fmt::Debug) {
        match field.name() {
            "message" => self.message = format!("{value:?}"),
            "withdrawn" | "amount" => self.amount = amount(&format!("{value:?}")),
            _ => {}
        }
    }
}

fn money(target: &str, fields: &Fields) -> Option<Money> {
    let amount = fields.amount?;
    match (target, fields.message.as_str()) {
        ("hopr_strategy::pix::pools::curvy", "swept a Curvy PIX allocation") => Some(Money::Collected(amount)),
        ("hopr_transport_session::manager", "ssa deposit confirmed") => Some(Money::Deposit(amount)),
        _ => None,
    }
}

impl<S: tracing::Subscriber> Layer<S> for Revenue {
    fn on_event(&self, event: &tracing::Event<'_>, _: Context<'_, S>) {
        let target = event.metadata().target();
        if target != "hopr_strategy::pix::pools::curvy" && target != "hopr_transport_session::manager" {
            return;
        }
        let mut fields = Fields::default();
        event.record(&mut fields);
        if let (Some(money), Some(heard)) = (money(target, &fields), HEARD.get()) {
            let _ = heard.send(money);
        }
    }
}

/// The levels [`Revenue`] needs, next to whatever the log shows.
pub fn revenue_filter() -> tracing_subscriber::EnvFilter {
    tracing_subscriber::EnvFilter::new("off,hopr_strategy::pix::pools::curvy=info,hopr_transport_session::manager=info")
}

#[cfg(test)]
mod tests {
    use super::*;
    use tracing_subscriber::prelude::*;

    fn ledger() -> (tempfile::TempDir, Ledger) {
        let d = tempfile::tempdir().unwrap();
        let l = Ledger::open(d.path());
        (d, l)
    }

    fn reading(safe: f64, channels: &[(&str, f64, bool)]) -> Reading {
        Reading { safe, channels: channels.iter().map(|(p, b, c)| (p.to_string(), Channel { balance: *b, closing: *c })).collect() }
    }

    fn kinds(l: &Ledger) -> Vec<(Kind, f64)> {
        l.book.entries.iter().rev().map(|e| (e.kind, (e.amount * 1000.0).round() / 1000.0)).collect()
    }

    /// The owner's exit, 2026-12-16: 142.19 to 163.12 wxHOPR, a closed channel of 15 and a client's payment of 5.88 (plus noise).
    #[test]
    fn a_closed_channel_is_no_income_and_a_clients_payment_is() {
        let (_d, mut l) = ledger();
        l.reading(0, reading(142.19, &[("0xa", 15.0, false), ("0xb", 15.0, false)]));
        l.reading(15, reading(142.19, &[("0xa", 15.0, true), ("0xb", 14.9, false)]));
        for t in 2..30 {
            if t == 5 {
                l.revenue(70, Money::Collected(5.882));
            }
            // the Safe shows the closed channel first, and the payment two readings after it was sent
            let safe = 142.19 + if t >= 4 { 15.0 } else { 0.0 } + if t >= 7 { 5.882 } else { 0.0 };
            let channels: &[_] = if t >= 6 { &[("0xb", 14.9, false)] } else { &[("0xa", 15.0, true), ("0xb", 14.9, false)] };
            l.reading(t * 15, reading(safe, channels));
        }
        assert_eq!(kinds(&l), [(Kind::Closing, 15.0), (Kind::RelayPaid, 0.1), (Kind::Earned, 5.882), (Kind::Closed, 15.0)]);
        let j = l.json(1000);
        assert_eq!((j["earned"].as_f64(), j["in_channels"].as_f64(), j["closing"].as_f64()), (Some(5.882), Some(14.9), Some(0.0)));
    }

    #[test]
    fn nothing_is_zero_and_not_minus_zero() {
        let (_d, l) = ledger();
        assert!(!l.json(0).to_string().contains("-0.0"), "{}", l.json(0));
    }

    #[test]
    fn a_top_up_from_outside_is_one() {
        let (_d, mut l) = ledger();
        for t in 0..20 {
            l.reading(t * 15, reading(if t >= 3 { 80.0 } else { 50.0 }, &[("0xa", 7.5, false)]));
        }
        assert_eq!(kinds(&l), [(Kind::Received, 30.0)]);
    }

    #[test]
    fn opening_and_funding_only_move_money() {
        let (_d, mut l) = ledger();
        l.reading(0, reading(50.0, &[]));
        l.reading(15, reading(42.5, &[("0xa", 7.5, false)]));
        for t in 2..20 {
            l.reading(t * 15, reading(35.0, &[("0xa", 15.0, false)]));
        }
        assert_eq!(kinds(&l), [(Kind::Opened, 7.5), (Kind::Funded, 7.5)]);
    }

    #[test]
    fn it_survives_a_restart_but_books_nothing_of_the_time_between() {
        let (d, mut l) = ledger();
        l.reading(0, reading(50.0, &[("0xa", 7.5, false)]));
        l.revenue(1, Money::Collected(5.0));
        l.reading(30, reading(55.0, &[("0xa", 7.5, false)]));
        let mut l = Ledger::open(d.path());
        assert_eq!((&l.json(0)["read"], &l.json(0)["safe"]), (&json!(false), &Value::Null), "no balance before one was read");
        // a day as a VPN client on the same node: its relays were paid, a channel closed, the owner sent money
        for t in 0..20 {
            l.reading(90_000 + t * 15, reading(80.0, &[("0xb", 3.0, false)]));
        }
        assert_eq!(kinds(&l), [(Kind::Earned, 5.0)]);
        l.reading(91_000, reading(80.0, &[("0xb", 2.5, false)]));
        assert_eq!(kinds(&l), [(Kind::Earned, 5.0), (Kind::RelayPaid, 0.5)]);
        let j = l.json(91_000);
        assert_eq!((j["earned"].as_f64(), j["safe"].as_f64(), j["read"].as_bool()), (Some(5.0), Some(80.0), Some(true)));
    }

    #[test]
    fn deposits_wait_until_they_are_collected_or_lost() {
        let (_d, mut l) = ledger();
        l.revenue(0, Money::Deposit(5.94));
        l.revenue(1, Money::Deposit(0.0));
        l.revenue(600, Money::Deposit(5.94));
        assert_eq!(l.json(700)["waiting"], 11.88);
        l.revenue(800, Money::Collected(5.88));
        assert_eq!(l.json(900)["waiting"], 5.94);
        assert_eq!(l.json(600 + COLLECTABLE)["waiting"], 0.0, "a client that left before using it up");
    }

    /// The two events as hopr-strategy 13.0.0 and hoprnet e884807 write them, with the fields that must not be taken.
    #[test]
    fn hears_the_amounts_and_only_those() {
        let mut heard = listen();
        let withdrawn_text = "5.882868727472727258 wxHOPR";
        let subscriber = tracing_subscriber::registry().with(Revenue.with_filter(revenue_filter()));
        tracing::subscriber::with_default(subscriber, || {
            let (withdrawn, dst) = (withdrawn_text, "0x1");
            tracing::info!(target: "hopr_strategy::pix::pools::curvy", allocation = ?1, %withdrawn, %dst, "swept a Curvy PIX allocation");
            let (session_id, amount) = ("abc", "5.941444608 wxHOPR");
            tracing::info!(target: "hopr_transport_session::manager", %session_id, %amount, "ssa deposit confirmed");
            tracing::info!(target: "hopr_transport_session::manager", %session_id, %amount, "something else");
        });
        assert_eq!(heard.try_recv(), Ok(Money::Collected(amount(withdrawn_text).unwrap())));
        assert_eq!(heard.try_recv(), Ok(Money::Deposit(5.941444608)));
        assert!(heard.try_recv().is_err());
    }
}
