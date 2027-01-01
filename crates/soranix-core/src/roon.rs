//! Roon: what plays in the zones of the user's own Roon Core. Roon makes the sound and keeps the
//! queue; this follows both, passes on what the user asks for and looks into the library. The Core
//! is looked for in every network the computer is in, and the user allows Soranix once, in Roon's
//! settings.
use std::{
    collections::{BTreeMap, HashMap},
    net::{IpAddr, Ipv4Addr},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use futures_util::{stream::FuturesUnordered, StreamExt};
use roon_moo::connection::{MooConnection, ServiceHandler};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::{
    net::UdpSocket,
    sync::{mpsc, oneshot, watch},
    time::timeout,
};

use crate::error::{CoreError, CoreResult};

/// Roon remembers the user's consent under this name: it has to stay.
const EXTENSION: &str = "com.soranix.player";
const CORE_SERVICE: &str = "00720724-5143-4a9b-abac-0e50cba674bb";
const SEARCH_PORT: u16 = 9003;
const SEARCH_GROUP: Ipv4Addr = Ipv4Addr::new(239, 255, 90, 90);
/// Where a Core listens when it doesn't say.
const USUAL_PORT: u16 = 9330;
/// How many songs of a queue are shown.
const QUEUE: usize = 500;

/// What is remembered between starts.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Kept {
    /// What each Core gave when the user allowed Soranix there.
    tokens: BTreeMap<String, String>,
    /// The Core that was used last, and where it was.
    core: String,
    last: String,
    /// The address the user typed; empty: look for it.
    pub address: String,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Link {
    #[default]
    Off,
    Searching,
    /// No Core answered. The search goes on.
    NotFound,
    /// The user has to allow Soranix in Roon.
    Waiting,
    On,
    /// It was there, and is looked for again.
    Lost,
}
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Play {
    Playing,
    Paused,
    Loading,
    #[default]
    Stopped,
}
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Repeat {
    #[default]
    Off,
    All,
    One,
}
/// Which buttons do something in a zone now.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Can {
    pub play: bool,
    pub pause: bool,
    pub next: bool,
    pub previous: bool,
    pub seek: bool,
}
/// How loud one device of a zone is. Each has numbers of its own: 0 to 100, decibels, or none
/// at all, when it only knows louder and quieter.
#[derive(Clone, Debug, PartialEq)]
struct Volume {
    output: String,
    /// The lowest and the highest that Soranix sets, and the smallest step.
    range: Option<(f64, f64, f64)>,
    value: f64,
    muted: bool,
}
impl Volume {
    /// None: the device's volume is fixed.
    fn read(output: &Value) -> Option<Self> {
        let v = output.get("volume").filter(|v| v.is_object())?;
        let n = |k: &str| v[k].as_f64().filter(|n| n.is_finite());
        // (the limits that the user has set in Roon)
        let low = n("min").map(|m| n("hard_limit_min").map_or(m, |l| m.max(l)));
        let limits = ["hard_limit_max", "soft_limit"].into_iter().filter_map(n);
        let high = n("max").map(|m| limits.fold(m, f64::min));
        let range = match (low, high) {
            (Some(low), Some(high)) if high > low && v["type"] != "incremental" => {
                Some((low, high, n("step").filter(|s| *s > 0.).unwrap_or(1.)))
            }
            _ => None,
        };
        Some(Self {
            output: output["output_id"].as_str()?.into(),
            range,
            value: n("value").unwrap_or(0.),
            muted: v["is_muted"].as_bool().unwrap_or(false),
        })
    }
    /// From 0 to 1.
    fn level(&self) -> Option<f64> {
        let (low, high, _) = self.range?;
        Some(((self.value - low) / (high - low)).clamp(0., 1.))
    }
    fn value_at(&self, level: f64) -> Option<f64> {
        let (low, high, step) = self.range?;
        let v = low + ((high - low) * level.clamp(0., 1.) / step).round() * step;
        Some(v.clamp(low, high))
    }
}
#[derive(Clone, Debug, PartialEq)]
pub struct Zone {
    pub id: String,
    pub name: String,
    pub play: Play,
    pub can: Can,
    pub shuffle: bool,
    pub repeat: Repeat,
    volumes: Vec<Volume>,
    /// All empty: nothing is there to play.
    pub title: String,
    pub artist: String,
    pub album: String,
    /// The key of its picture (see `State::cover`).
    pub image: String,
    /// The length in seconds; 0 for radio.
    pub len: f64,
    pos: f64,
    /// When `pos` was right.
    at: Instant,
}
impl Zone {
    fn read(v: &Value, at: Instant) -> Option<Self> {
        let song = &v["now_playing"];
        let can = |k: &str| v[format!("is_{k}_allowed")].as_bool().unwrap_or(false);
        let (title, artist, album) = lines(song);
        Some(Self {
            can: Can {
                play: can("play"),
                pause: can("pause"),
                next: can("next"),
                previous: can("previous"),
                seek: can("seek"),
            },
            shuffle: v["settings"]["shuffle"].as_bool().unwrap_or(false),
            repeat: match v["settings"]["loop"].as_str() {
                Some("loop") => Repeat::All,
                Some("loop_one") => Repeat::One,
                _ => Repeat::Off,
            },
            volumes: v["outputs"].as_array().into_iter().flatten().filter_map(Volume::read).collect(),
            id: v["zone_id"].as_str()?.into(),
            name: v["display_name"].as_str().unwrap_or_default().into(),
            play: match v["state"].as_str() {
                Some("playing") => Play::Playing,
                Some("paused") => Play::Paused,
                Some("loading") => Play::Loading,
                _ => Play::Stopped,
            },
            title,
            artist,
            album,
            image: song["image_key"].as_str().unwrap_or_default().into(),
            len: song["length"].as_f64().unwrap_or(0.),
            pos: song["seek_position"].as_f64().unwrap_or(0.),
            at,
        })
    }
    /// How far the song is, in seconds. Roon says it once a second.
    pub fn place(&self, now: Instant) -> f64 {
        let on = match self.play {
            Play::Playing => now.saturating_duration_since(self.at).as_secs_f64(),
            _ => 0.,
        };
        let pos = self.pos + on;
        if self.len > 0. {
            pos.min(self.len)
        } else {
            pos
        }
    }
    /// How loud it is, from 0 to 1: of a group its loudest device. None: only Roon's devices
    /// know, or their volume is fixed.
    pub fn volume(&self) -> Option<f64> {
        self.volumes.iter().filter_map(Volume::level).reduce(f64::max)
    }
    pub fn fixed_volume(&self) -> bool {
        self.volumes.is_empty()
    }
    pub fn muted(&self) -> bool {
        !self.volumes.is_empty() && self.volumes.iter().all(|v| v.muted)
    }
    /// What each device is to be set to. The devices of a group keep their proportions, and
    /// none gets louder than `level`.
    fn volumes_at(&self, level: f64) -> Vec<(String, f64)> {
        let now = self.volume().unwrap_or(0.);
        let of = |v: &Volume| {
            let share = if now > 0. { v.level()? / now } else { 1. };
            Some((v.output.clone(), v.value_at(level * share)?))
        };
        self.volumes.iter().filter_map(of).collect()
    }
}
/// The title, the artists and the album.
fn lines(song: &Value) -> (String, String, String) {
    let line = |n: &str| song["three_line"][n].as_str().unwrap_or_default().to_owned();
    (line("line1"), line("line2").replace(" / ", ", "), line("line3"))
}
/// A song in a zone's queue.
#[derive(Clone, Debug, PartialEq)]
pub struct Item {
    pub id: u64,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub image: String,
    pub len: f64,
}
impl Item {
    fn read(v: &Value) -> Option<Self> {
        let (title, artist, album) = lines(v);
        Some(Self {
            id: v["queue_item_id"].as_u64()?,
            title,
            artist,
            album,
            image: v["image_key"].as_str().unwrap_or_default().into(),
            len: v["length"].as_f64().unwrap_or(0.),
        })
    }
}
/// What Roon says about a queue. False: it doesn't fit what was known, so it has to be asked for
/// anew.
fn hear_queue(items: &mut Vec<Item>, name: &str, news: &Value) -> bool {
    let read = |v: &Value| -> Option<Vec<Item>> { v["items"].as_array()?.iter().map(Item::read).collect() };
    if name == "Subscribed" {
        let all = read(news);
        let fine = all.is_some();
        *items = all.unwrap_or_default();
        return fine;
    }
    for c in news["changes"].as_array().into_iter().flatten() {
        let at = c["index"].as_u64().map_or(usize::MAX, |i| i as usize);
        if at > items.len() {
            return false;
        }
        match c["operation"].as_str() {
            Some("remove") => {
                let n = c["count"].as_u64().unwrap_or(0) as usize;
                let end = at.saturating_add(n).min(items.len());
                items.drain(at..end);
            }
            Some("insert") => {
                let Some(new) = read(c) else { return false };
                items.splice(at..at, new);
            }
            _ => return false,
        }
    }
    items.truncate(QUEUE);
    true
}
/// What the user can ask of a zone.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Order {
    Play,
    Pause,
    Stop,
    Next,
    Previous,
    /// To this second of the song.
    Seek(f64),
    /// From 0 to 1.
    Volume(f64),
    /// One step, for devices that don't say how loud they are.
    Louder,
    Quieter,
    Mute(bool),
    Shuffle(bool),
    Repeat(Repeat),
    /// This song of the queue, and then the ones after it.
    From(u64),
}
impl Order {
    /// The requests for it. Empty: the zone can't do that now.
    fn requests(self, z: &Zone) -> Vec<(&'static str, Value)> {
        let control = |on: bool, what: &str| match on {
            true => vec![("control", json!({"zone_or_output_id": z.id, "control": what}))],
            false => vec![],
        };
        let outputs = |name: &'static str, body: &dyn Fn(&Volume) -> Value| {
            let all = z.volumes.iter().map(|v| (name, body(v)));
            all.collect::<Vec<_>>()
        };
        let step = |by: i32| {
            outputs("change_volume", &|v| json!({"output_id": v.output, "how": "relative_step", "value": by}))
        };
        let settings = |key: &str, to: Value| vec![("change_settings", json!({"zone_or_output_id": z.id, key: to}))];
        match self {
            Order::Play => control(z.can.play, "play"),
            // (radio can't wait: it can only be turned off)
            Order::Pause if z.can.pause => control(true, "pause"),
            Order::Pause | Order::Stop => control(z.play != Play::Stopped, "stop"),
            Order::Next => control(z.can.next, "next"),
            Order::Previous => control(z.can.previous, "previous"),
            Order::Seek(to) if z.can.seek && to.is_finite() => {
                let end = if z.len > 0. { z.len } else { f64::MAX };
                let to = to.clamp(0., end) as i64;
                vec![("seek", json!({"zone_or_output_id": z.id, "how": "absolute", "seconds": to}))]
            }
            Order::Seek(_) => vec![],
            Order::Volume(to) if to.is_finite() => {
                let set = |(output, value)| ("change_volume", json!({"output_id": output, "how": "absolute", "value": value}));
                let mut all: Vec<_> = z.volumes_at(to).into_iter().map(set).collect();
                if to > 0. && z.muted() && !all.is_empty() {
                    all.extend(Order::Mute(false).requests(z))
                }
                all
            }
            Order::Volume(_) => vec![],
            Order::Louder => step(1),
            Order::Quieter => step(-1),
            Order::Mute(on) => {
                let how = if on { "mute" } else { "unmute" };
                outputs("mute", &|v| json!({"output_id": v.output, "how": how}))
            }
            Order::Shuffle(on) => settings("shuffle", json!(on)),
            Order::Repeat(how) => settings("loop", json!(match how {
                Repeat::Off => "disabled",
                Repeat::All => "loop",
                Repeat::One => "loop_one",
            })),
            Order::From(id) => vec![("play_from_here", json!({"zone_or_output_id": z.id, "queue_item_id": id}))],
        }
    }
}
/// Requests on their way, and who waits for the answer.
enum Job {
    /// For a zone: one after the other.
    Order(Vec<(&'static str, Value)>, oneshot::Sender<CoreResult<()>>),
    /// For the library: a search can take a while, and the buttons don't wait for it.
    Library(&'static str, Value, oneshot::Sender<CoreResult<Value>>),
}

/// One step into Roon's library: the row that was opened.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Step {
    pub at: usize,
    pub title: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub sub: String,
}
/// A place in Roon's library. Roon names the rows of its menus only for as long as they are open,
/// so a place is the way that leads there, and it is walked again every time.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Place {
    /// Where it starts: "albums", "artists", "search"...
    pub list: String,
    /// What was searched for.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub words: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub way: Vec<Step>,
}
impl Place {
    pub fn new(list: &str) -> Self {
        Self { list: list.into(), ..Self::default() }
    }
    pub fn search(words: &str) -> Self {
        Self { list: "search".into(), words: words.into(), ..Self::default() }
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum What {
    /// Has rows of its own.
    List,
    /// Is played: a song, or "Play Album" at the top of an album.
    Music,
    /// A radio station: it plays as soon as it is opened.
    Radio,
}
/// A row of the library.
#[derive(Clone, Debug, PartialEq)]
pub struct Entry {
    pub place: Place,
    pub what: What,
    pub title: String,
    pub sub: String,
    pub image: String,
}
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Page {
    pub title: String,
    pub sub: String,
    pub image: String,
    pub rows: Vec<Entry>,
    /// How many there are in all.
    pub count: usize,
    /// Where the next rows start, when there are more.
    pub next: Option<usize>,
}
/// What to do with music from the library.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Put {
    Now,
    Next,
    Last,
    Shuffled,
    Radio,
}
impl Put {
    /// What Roon calls it.
    fn names(self) -> &'static [&'static str] {
        match self {
            // (an artist or a genre can only be shuffled)
            Self::Now => &["Play Now", "Shuffle"],
            Self::Next => &["Add Next"],
            Self::Last => &["Queue"],
            Self::Shuffled => &["Shuffle"],
            Self::Radio => &["Start Radio"],
        }
    }
}
/// How many rows are read at once.
const PAGE: usize = 100;

/// Names from a streaming service come as `[[number|name]]`.
fn plain(v: &Value) -> String {
    let mut rest = v.as_str().unwrap_or_default();
    let mut out = String::new();
    while let Some((before, link)) = rest.split_once("[[") {
        let Some((inside, after)) = link.split_once("]]") else { break };
        out += before;
        out += inside.split_once('|').map_or(inside, |(_, name)| name);
        rest = after
    }
    out + rest
}
/// "Play Album" at the top of an album: it has nothing but a title, and a song has more.
fn whole(item: &Value) -> bool {
    item["hint"] == "action_list" && item["subtitle"].is_null() && item["image_key"].is_null()
}
/// The rows of one answer. `from`: where it starts in the list.
fn entries(place: &Place, items: &[Value], from: usize) -> Vec<Entry> {
    let row = |(i, v): (usize, &Value)| {
        let what = match v["hint"].as_str()? {
            // (it asks for words: that is what the search is for)
            _ if !v["input_prompt"].is_null() => return None,
            "list" => What::List,
            "action_list" => What::Music,
            "action" if place.list == "internet_radio" => What::Radio,
            // (anything else would change something in Roon with one click)
            _ => return None,
        };
        let (title, sub) = (plain(&v["title"]), plain(&v["subtitle"]));
        // (Roon's own settings are not for here, and the stations have a list of their own)
        let not_here = matches!(&*title, "Settings" | "My Live Radio");
        if place.list == "browse" && place.way.is_empty() && not_here {
            return None;
        }
        let mut to = place.clone();
        to.way.push(Step { at: from + i, title: title.clone(), sub: sub.clone() });
        let image = v["image_key"].as_str().unwrap_or_default().to_owned();
        Some(Entry { place: to, what, title, sub, image })
    };
    items.iter().enumerate().filter_map(row).collect()
}

#[derive(Clone, Debug, Default)]
pub struct State {
    pub link: Link,
    /// The Core's name.
    pub core: String,
    /// `host:port`.
    at: String,
    pub zones: Vec<Zone>,
    /// The queue of the zone that was asked for with `RoonClient::queue_of`.
    pub queue: Arc<Vec<Item>>,
    queue_of: String,
}
impl State {
    /// A small one, for a list.
    pub fn thumb(&self, image: &str) -> String {
        self.cover(image).replace("width=1000&height=1000", "width=300&height=300")
    }
    /// The songs of this zone: the one that plays and those after it. None: not known yet.
    pub fn queue(&self, zone: &str) -> Option<&Arc<Vec<Item>>> {
        (self.queue_of == zone && !zone.is_empty()).then_some(&self.queue)
    }
    pub fn zone(&self, id: &str) -> Option<&Zone> {
        self.zones.iter().find(|z| z.id == id)
    }
    /// The address of a picture.
    pub fn cover(&self, image: &str) -> String {
        if image.is_empty() || self.at.is_empty() {
            return String::new();
        }
        let key = urlencoding::encode(image);
        format!(
            "http://{}/api/image/{key}?scale=fit&width=1000&height=1000&format=image/jpeg",
            self.at
        )
    }
    /// Whether the connected Core has this picture. The Core is in the user's own network, where
    /// no other address is asked for pictures.
    pub fn has_picture(&self, address: &url::Url) -> bool {
        let core = url::Url::parse(&format!("http://{}/", self.at));
        core.is_ok_and(|c| c.has_host() && c.origin() == address.origin())
            && address.path().starts_with("/api/image/")
    }
}
/// What Roon says about its zones. One message can hold several kinds of news.
fn hear(zones: &mut Vec<Zone>, name: &str, news: &Value, at: Instant) {
    let list = |key: &str| news[key].as_array().cloned().unwrap_or_default();
    if name == "Subscribed" {
        *zones = list("zones").iter().filter_map(|v| Zone::read(v, at)).collect();
        return;
    }
    for gone in list("zones_removed") {
        zones.retain(|z| Some(z.id.as_str()) != gone.as_str())
    }
    for new in ["zones_added", "zones_changed"].into_iter().flat_map(list) {
        let Some(new) = Zone::read(&new, at) else {
            continue;
        };
        match zones.iter_mut().find(|z| z.id == new.id) {
            Some(old) => *old = new,
            None => zones.push(new),
        }
    }
    for v in list("zones_seek_changed") {
        let zone = zones.iter_mut().find(|z| v["zone_id"] == z.id.as_str());
        if let (Some(z), Some(pos)) = (zone, v["seek_position"].as_f64()) {
            (z.pos, z.at) = (pos, at)
        }
    }
}

/// A Core that answered.
#[derive(Clone, Debug, PartialEq)]
struct Found {
    id: String,
    host: String,
    port: u16,
}
fn question() -> Vec<u8> {
    let mut out = b"SOOD\x02Q".to_vec();
    let tid = uuid::Uuid::new_v4().to_string();
    for (name, value) in [("query_service_id", CORE_SERVICE), ("_tid", &tid)] {
        out.push(name.len() as u8);
        out.extend(name.as_bytes());
        out.extend((value.len() as u16).to_be_bytes());
        out.extend(value.as_bytes());
    }
    out
}
/// Reads an answer: names and values, each after its length. None: it is something else.
fn answer(data: &[u8]) -> Option<HashMap<String, String>> {
    let mut rest = data.strip_prefix(b"SOOD\x02R")?;
    let mut said = HashMap::new();
    while let Some((&n, more)) = rest.split_first() {
        let (name, more) = more.split_at_checked(n.into())?;
        let (len, more) = more.split_at_checked(2)?;
        let len = u16::from_be_bytes([len[0], len[1]]);
        // (this length stands for no value at all)
        let len = if len == u16::MAX { 0 } else { len };
        let (value, more) = more.split_at_checked(len.into())?;
        let text = |b: &[u8]| String::from_utf8(b.to_vec()).ok();
        said.insert(text(name)?, text(value)?);
        rest = more;
    }
    Some(said)
}
/// From where to ask, and whom. A question without a sender of its own takes the computer's
/// usual way out, and with a VPN that is not the network at home: so each network is asked.
fn networks() -> Vec<(Ipv4Addr, Ipv4Addr)> {
    let mut all = vec![
        (Ipv4Addr::UNSPECIFIED, SEARCH_GROUP),
        (Ipv4Addr::LOCALHOST, Ipv4Addr::LOCALHOST),
    ];
    for i in if_addrs::get_if_addrs().unwrap_or_default() {
        if let if_addrs::IfAddr::V4(v4) = i.addr {
            if let Some(to) = v4.broadcast.filter(|to| *to != v4.ip && !v4.ip.is_loopback()) {
                all.push((v4.ip, to))
            }
        }
    }
    all
}
/// Asks there for a Core and collects who answers, until `wait` is over or `wanted` was heard.
async fn search(ask: &[(Ipv4Addr, Ipv4Addr)], port: u16, wanted: &str, wait: Duration) -> Vec<Found> {
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
    let mut ears = tokio::task::JoinSet::new();
    for &(from, to) in ask {
        let tx = tx.clone();
        ears.spawn(async move {
            let s = UdpSocket::bind((from, 0)).await.ok()?;
            s.set_broadcast(true).ok()?;
            // (twice: such a question may get lost)
            for _ in 0..2 {
                let _ = s.send_to(&question(), (to, port)).await;
                let mut buf = [0; 4096];
                while let Ok(Ok((n, who))) = timeout(wait / 2, s.recv_from(&mut buf)).await {
                    let Some(said) = answer(&buf[..n]) else {
                        continue;
                    };
                    let core = said.get("service_id").is_none_or(|s| s == CORE_SERVICE);
                    let port = said.get("http_port").and_then(|p| p.parse().ok());
                    if let (true, Some(port), IpAddr::V4(host)) = (core, port, who.ip()) {
                        let id = said.get("unique_id").cloned().unwrap_or_default();
                        let _ = tx.send(Found { id, host: host.to_string(), port });
                    }
                }
            }
            Some(())
        });
    }
    drop(tx);
    let mut all: Vec<Found> = vec![];
    let end = tokio::time::Instant::now() + wait;
    while let Ok(Some(f)) = tokio::time::timeout_at(end, rx.recv()).await {
        let done = !wanted.is_empty() && f.id == wanted;
        if done {
            return vec![f];
        }
        if all.iter().all(|a| a.id != f.id) {
            all.push(f)
        }
        // Nobody special is waited for: a moment more for others is enough.
        if wanted.is_empty() {
            let more = timeout(Duration::from_millis(300), rx.recv()).await;
            if let Ok(Some(f)) = more {
                if all.iter().all(|a| a.id != f.id) {
                    all.push(f)
                }
            }
            break;
        }
    }
    all
}
/// What the user typed as the Core's address: the host, and the port if there is one.
pub fn clean_address(text: &str) -> CoreResult<(String, Option<u16>)> {
    let bad = || CoreError::validation("Enter the address of your Roon Core, like 192.168.1.20");
    let text = text.trim().trim_start_matches("http://").trim_end_matches('/');
    let (host, port) = match text.split_once(':') {
        Some((host, port)) => (host, Some(port.parse().ok().filter(|p| *p > 0).ok_or_else(bad)?)),
        None => (text, None),
    };
    let fine = |c: char| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_');
    if host.is_empty() || !host.chars().all(fine) {
        return Err(bad());
    }
    Ok((host.into(), port))
}

type Keep = Arc<dyn Fn(&Kept) + Send + Sync>;
pub struct RoonClient {
    version: String,
    kept: Mutex<Kept>,
    /// Writes `Kept` where the logins are.
    keep: Keep,
    state: watch::Sender<Arc<State>>,
    /// Ends the connection that runs.
    run: Mutex<Option<watch::Sender<bool>>>,
    /// To the connection, while there is one.
    jobs: Mutex<Option<mpsc::UnboundedSender<Job>>>,
    /// The zone whose queue is followed.
    wanted: watch::Sender<String>,
    /// Roon remembers where one is in its library: one walk at a time. Playing doesn't wait for
    /// a page that loads.
    looking: tokio::sync::Mutex<()>,
    putting: tokio::sync::Mutex<()>,
}
impl RoonClient {
    pub fn new(version: &str, kept: Kept, keep: Keep) -> Arc<Self> {
        Arc::new(Self {
            version: version.into(),
            kept: Mutex::new(kept),
            keep,
            state: watch::Sender::new(Arc::default()),
            run: Mutex::new(None),
            jobs: Mutex::new(None),
            wanted: watch::Sender::new(String::new()),
            looking: Default::default(),
            putting: Default::default(),
        })
    }
    /// Follow the queue of this zone; empty: of none.
    pub fn queue_of(&self, zone: &str) {
        self.wanted.send_if_modified(|w| {
            let new = w != zone;
            if new {
                *w = zone.into()
            }
            new
        });
    }
    /// Asks a zone for something. An error says why it can't be done.
    pub async fn order(&self, zone: &str, order: Order) -> CoreResult<()> {
        let now = self.now();
        let gone = || CoreError::not_found("This Roon zone is not there right now");
        let requests = order.requests(now.zone(zone).ok_or_else(gone)?);
        if requests.is_empty() {
            return Err(CoreError::validation("Roon can't do that in this zone right now"));
        }
        let (tx, rx) = oneshot::channel();
        if !self.send(Job::Order(requests, tx)) {
            return Err(gone());
        }
        rx.await.map_err(|_| gone())?
    }
    fn send(&self, job: Job) -> bool {
        self.jobs.lock().unwrap().as_ref().is_some_and(|j| j.send(job).is_ok())
    }
    /// The rows of a place in the library, from row `from` on.
    pub async fn open(&self, place: &Place, from: usize, zone: &str) -> CoreResult<Page> {
        let _one = self.looking.lock().await;
        let walk = Walk { roon: self, list: &place.list, key: "look", zone };
        let list = walk.to(place).await?;
        let count = list["count"].as_u64().unwrap_or(0) as usize;
        let items = walk.load(from, PAGE).await?;
        let end = from + items.len();
        Ok(Page {
            title: plain(&list["title"]),
            sub: plain(&list["subtitle"]),
            image: list["image_key"].as_str().unwrap_or_default().into(),
            rows: entries(place, &items, from),
            count,
            next: (end < count && !items.is_empty()).then_some(end),
        })
    }
    /// Plays something from the library in a zone, or puts it in its queue.
    pub async fn put(&self, place: &Place, zone: &str, how: Put) -> CoreResult<()> {
        let gone = || CoreError::not_found("This Roon zone is not there right now");
        self.now().zone(zone).ok_or_else(gone)?;
        let _one = self.putting.lock().await;
        let walk = Walk { roon: self, list: &place.list, key: "put", zone };
        let no = || CoreError::validation("Roon doesn't offer that here");
        if place.list == "internet_radio" {
            let (last, before) = place.way.split_last().ok_or_else(no)?;
            if how != Put::Now {
                return Err(no());
            }
            walk.to(&Place { way: before.to_vec(), ..place.clone() }).await?;
            let station = walk.find(last).await?;
            return walk.act(&station).await;
        }
        let mut list = walk.to(place).await?;
        // (an album: what is done with all of it is behind its first row)
        if list["hint"] != "action_list" {
            let first = walk.load(0, 1).await?;
            let first = first.first().filter(|i| whole(i)).ok_or_else(no)?;
            list = walk.enter(first).await?;
        }
        if list["hint"] != "action_list" {
            return Err(no());
        }
        let items = walk.load(0, PAGE).await?;
        let named = |name: &&str| items.iter().find(|i| i["title"] == **name && i["hint"] == "action");
        let item = how.names().iter().find_map(|n| named(&n)).ok_or_else(no)?;
        walk.act(item).await
    }
    pub fn now(&self) -> Arc<State> {
        self.state.borrow().clone()
    }
    /// Tells when anything changes.
    pub fn watch(&self) -> watch::Receiver<Arc<State>> {
        self.state.subscribe()
    }
    pub fn signed_in(&self) -> bool {
        self.state.borrow().link == Link::On
    }
    pub fn address(&self) -> String {
        self.kept.lock().unwrap().address.clone()
    }
    /// Look for the Core and stay with it, until `stop`.
    pub fn start(self: &Arc<Self>, rt: &tokio::runtime::Handle) {
        let mut run = self.run.lock().unwrap();
        if run.is_some() {
            return;
        }
        let (tx, rx) = watch::channel(false);
        *run = Some(tx);
        self.set(|s| *s = State { link: Link::Searching, ..State::default() });
        rt.spawn(self.clone().stay(rx));
    }
    pub fn stop(&self) {
        // (under the lock: what still runs changes nothing any more)
        let mut run = self.run.lock().unwrap();
        if let Some(end) = run.take() {
            let _ = end.send(true);
        }
        self.set(|s| *s = State::default())
    }
    /// Forgets the Core as well. What the user allowed stays in Roon until it is removed there.
    pub fn forget(&self) {
        self.stop();
        self.change(|k| *k = Kept::default())
    }
    /// Use the Core at this address. Empty: look for one.
    pub fn set_address(&self, text: &str) -> CoreResult<()> {
        let text = text.trim();
        if !text.is_empty() {
            clean_address(text)?;
        }
        self.stop();
        self.change(|k| {
            k.address = text.into();
            k.core.clear();
            k.last.clear()
        });
        Ok(())
    }
    async fn ask_library(&self, name: &'static str, body: Value) -> CoreResult<Value> {
        let gone = || CoreError::not_found("Not connected to Roon");
        let (tx, rx) = oneshot::channel();
        if !self.send(Job::Library(name, body, tx)) {
            return Err(gone());
        }
        rx.await.map_err(|_| gone())?
    }
    fn change(&self, f: impl FnOnce(&mut Kept)) {
        let mut kept = self.kept.lock().unwrap();
        let before = kept.clone();
        f(&mut kept);
        if *kept != before {
            (self.keep)(&kept)
        }
    }
    fn set(&self, f: impl FnOnce(&mut State)) {
        self.state.send_modify(|s| f(Arc::make_mut(s)))
    }
    /// The same from the connection: only while it is still the one that runs.
    fn tell(&self, end: &watch::Receiver<bool>, f: impl FnOnce(&mut State)) {
        let _run = self.run.lock().unwrap();
        if !*end.borrow() {
            self.set(f)
        }
    }
    async fn stay(self: Arc<Self>, end: watch::Receiver<bool>) {
        let mut over = end.clone();
        let mut missed = 0;
        loop {
            let found = tokio::select! {
                f = self.find() => f,
                _ = over.wait_for(|e| *e) => return,
            };
            let mut why = Link::NotFound;
            if let Some(core) = found {
                match self.talk(&core, &end).await {
                    Ok(true) => return,
                    Ok(false) => (why, missed) = (Link::Lost, 0),
                    Err(_) => {}
                }
            }
            missed += 1;
            self.tell(&end, |s| *s = State { link: why, ..State::default() });
            let pause = Duration::from_secs(if missed < 5 { 2 } else { 15 });
            tokio::select! {
                _ = tokio::time::sleep(pause) => {}
                _ = over.wait_for(|e| *e) => return,
            }
        }
    }
    async fn find(&self) -> Option<Found> {
        let kept = self.kept.lock().unwrap().clone();
        let wait = Duration::from_secs(3);
        if !kept.address.is_empty() {
            let (host, port) = clean_address(&kept.address).ok()?;
            if let Some(port) = port {
                return Some(Found { id: String::new(), host, port });
            }
            // The Core at that address says its port itself.
            let ip = tokio::net::lookup_host((host.as_str(), SEARCH_PORT)).await.ok()?;
            let ip = ip.map(|a| a.ip()).find_map(|ip| match ip {
                IpAddr::V4(ip) => Some(ip),
                _ => None,
            })?;
            let found = search(&[(Ipv4Addr::UNSPECIFIED, ip)], SEARCH_PORT, "", wait).await;
            let port = found.first().map_or(USUAL_PORT, |f| f.port);
            return Some(Found { id: String::new(), host, port });
        }
        let all = search(&networks(), SEARCH_PORT, &kept.core, wait).await;
        let known = all.iter().find(|f| f.id == kept.core).cloned();
        known.or_else(|| {
            // It didn't answer: it may still be where it was.
            let (host, port) = kept.last.rsplit_once(':')?;
            Some(Found { id: kept.core.clone(), host: host.into(), port: port.parse().ok()? })
        })
        .or_else(|| all.into_iter().next())
    }
    /// Everything with one Core. `Ok(true)`: the user ended it; `Ok(false)`: the Core went away.
    async fn talk(&self, core: &Found, end: &watch::Receiver<bool>) -> CoreResult<bool> {
        let at = format!("{}:{}", core.host, core.port);
        // (a host that isn't there would keep the user waiting for minutes)
        let there = tokio::net::TcpStream::connect(&at);
        timeout(Duration::from_secs(4), there)
            .await
            .map_err(|_| CoreError::not_found("Your Roon Core doesn't answer"))??;
        let ping: ServiceHandler = Arc::new(|_, back| {
            tokio::spawn(async move { back.send_complete("Success", None).await });
        });
        let handlers = HashMap::from([("com.roonlabs.ping:1".to_owned(), ping)]);
        let url = format!("ws://{at}/api");
        let open = MooConnection::connect(&url, handlers);
        let c = timeout(Duration::from_secs(8), open)
            .await
            .map_err(|_| CoreError::not_found("Your Roon Core doesn't answer"))?
            .map_err(upstream)?;
        let mut over = end.clone();
        let done = tokio::select! {
            r = self.follow(&c, &at, end) => r.map(|()| false),
            _ = over.wait_for(|e| *e) => Ok(true),
        };
        c.close().await;
        done
    }
    async fn follow(&self, c: &MooConnection, at: &str, end: &watch::Receiver<bool>) -> CoreResult<()> {
        let info = c.send_request("com.roonlabs.registry:1/info", None);
        let info = timeout(Duration::from_secs(8), info)
            .await
            .map_err(|_| CoreError::upstream("Your Roon Core doesn't answer"))?
            .map_err(upstream)?;
        let info = info.json_body().cloned().unwrap_or_default();
        let id = info["core_id"].as_str().unwrap_or_default().to_owned();
        if id.is_empty() {
            return Err(CoreError::upstream("This is not a Roon Core"));
        }
        let name = info["display_name"].as_str().unwrap_or("Roon").to_owned();
        let mut me = json!({
            "extension_id": EXTENSION,
            "display_name": "Soranix",
            "display_version": self.version,
            "publisher": "Soranix",
            "email": "noreply@example.invalid",
            "website": "https://github.com/mixooo/Soranix",
            "required_services": ["com.roonlabs.transport:2", "com.roonlabs.browse:1"],
            "optional_services": [],
            "provided_services": ["com.roonlabs.ping:1"],
        });
        if let Some(token) = self.kept.lock().unwrap().tokens.get(&id) {
            me["token"] = json!(token)
        }
        let register = c.send_request("com.roonlabs.registry:1/register", Some(me));
        tokio::pin!(register);
        // A Core that knows Soranix answers at once. Otherwise it waits for the user.
        let known = timeout(Duration::from_millis(1500), &mut register).await;
        let reply = match known {
            Ok(r) => r,
            Err(_) => {
                self.tell(end, |s| {
                    *s = State { link: Link::Waiting, core: name.clone(), ..State::default() }
                });
                register.await
            }
        }
        .map_err(upstream)?;
        if reply.name != "Registered" {
            return Err(CoreError::auth("Roon did not let Soranix in"));
        }
        if *end.borrow() {
            return Ok(());
        }
        let token = reply.json_body().and_then(|b| b["token"].as_str());
        self.change(|k| {
            if let Some(token) = token {
                k.tokens.insert(id.clone(), token.into());
            }
            k.core = id;
            k.last = at.into()
        });
        let (jobs, waiting) = mpsc::unbounded_channel();
        *self.jobs.lock().unwrap() = Some(jobs);
        // (all three end with the connection)
        let done = tokio::select! {
            r = self.follow_zones(c, &name, at, end) => r,
            r = self.follow_queue(c, end) => r,
            () = pass_on(c, waiting) => Ok(()),
        };
        *self.jobs.lock().unwrap() = None;
        done
    }
    async fn follow_zones(
        &self,
        c: &MooConnection,
        name: &str,
        at: &str,
        end: &watch::Receiver<bool>,
    ) -> CoreResult<()> {
        let ask = json!({"subscription_key": 0});
        let zones = c.subscribe("com.roonlabs.transport:2/subscribe_zones", ask);
        let mut zones = zones.await.map_err(upstream)?;
        while let Some(m) = zones.recv().await {
            if !matches!(m.name.as_str(), "Subscribed" | "Changed") {
                break;
            }
            let Some(news) = m.json_body() else { continue };
            self.tell(end, |s| {
                (s.link, s.core, s.at) = (Link::On, name.into(), at.into());
                hear(&mut s.zones, &m.name, news, Instant::now())
            })
        }
        Ok(())
    }
    /// Follows the queue of the zone that is wanted, whichever that is by then.
    async fn follow_queue(&self, c: &MooConnection, end: &watch::Receiver<bool>) -> CoreResult<()> {
        let mut wanted = self.wanted.subscribe();
        let mut key = 0;
        loop {
            let zone = wanted.borrow_and_update().clone();
            self.tell(end, |s| (s.queue, s.queue_of) = Default::default());
            if zone.is_empty() {
                if wanted.changed().await.is_err() {
                    return Ok(());
                }
                continue;
            }
            key += 1;
            let ask = json!({"zone_or_output_id": zone, "subscription_key": key, "max_item_count": QUEUE});
            let news = c.subscribe("com.roonlabs.transport:2/subscribe_queue", ask);
            let mut news = news.await.map_err(upstream)?;
            let other = loop {
                let m = tokio::select! {
                    m = news.recv() => m,
                    _ = wanted.changed() => break true,
                };
                let Some(m) = m.filter(|m| matches!(m.name.as_str(), "Subscribed" | "Changed")) else {
                    break false;
                };
                let Some(body) = m.json_body() else { continue };
                let mut fits = true;
                self.tell(end, |s| {
                    fits = hear_queue(Arc::make_mut(&mut s.queue), &m.name, body);
                    s.queue_of = zone.clone()
                });
                if !fits {
                    break false;
                }
            };
            let stop = json!({"subscription_key": key});
            let stop = c.send_request("com.roonlabs.transport:2/unsubscribe_queue", Some(stop));
            let _ = timeout(Duration::from_secs(2), stop).await;
            if !other {
                // (a zone that is gone: not at once again)
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(2)) => {}
                    _ = wanted.changed() => {}
                }
            }
        }
    }
}
/// One way through Roon's library, from its start.
struct Walk<'a> {
    roon: &'a RoonClient,
    list: &'a str,
    /// Roon remembers a place for each of these names.
    key: &'static str,
    zone: &'a str,
}
impl Walk<'_> {
    async fn ask(&self, name: &'static str, mut body: Value) -> CoreResult<Value> {
        body["hierarchy"] = json!(self.list);
        body["multi_session_key"] = json!(self.key);
        if !self.zone.is_empty() {
            body["zone_or_output_id"] = json!(self.zone)
        }
        self.roon.ask_library(name, body).await
    }
    /// The list that this opens.
    async fn browse(&self, body: Value) -> CoreResult<Value> {
        let mut said = self.ask("browse", body).await?;
        match said["action"].as_str() {
            Some("list") => Ok(said["list"].take()),
            Some("message") => Err(CoreError::upstream(plain(&said["message"]))),
            _ => Err(CoreError::upstream("Roon has nothing to show here")),
        }
    }
    async fn load(&self, from: usize, count: usize) -> CoreResult<Vec<Value>> {
        let mut said = self.ask("load", json!({"offset": from, "count": count})).await?;
        match said["items"].take() {
            Value::Array(items) => Ok(items),
            _ => Ok(vec![]),
        }
    }
    /// Opens a row that has rows: never one that does something.
    async fn enter(&self, item: &Value) -> CoreResult<Value> {
        if !matches!(item["hint"].as_str(), Some("list" | "action_list")) {
            return Err(CoreError::validation("Roon has nothing to show here"));
        }
        let list = self.browse(json!({"item_key": item["item_key"]})).await?;
        // (what comes from a search is packed once more: a list with only itself in it)
        if list["count"] == 1 && list["hint"] != "action_list" {
            let only = self.load(0, 1).await?;
            let same = |i: &&Value| i["title"] == item["title"] && i["hint"] == item["hint"];
            if let Some(only) = only.first().filter(same) {
                return self.browse(json!({"item_key": only["item_key"]})).await;
            }
        }
        Ok(list)
    }
    async fn to(&self, place: &Place) -> CoreResult<Value> {
        let mut start = json!({"pop_all": true});
        if !place.words.is_empty() {
            start["input"] = json!(place.words)
        }
        let mut list = self.browse(start).await?;
        for step in &place.way {
            let item = self.find(step).await?;
            list = self.enter(&item).await?
        }
        Ok(list)
    }
    /// The row of a step: where it was, or where it is now that the library has changed.
    async fn find(&self, step: &Step) -> CoreResult<Value> {
        let title = |i: &Value| plain(&i["title"]) == step.title;
        let is = |i: &Value| title(i) && plain(&i["subtitle"]) == step.sub;
        let there = self.load(step.at, 1).await?.into_iter().next();
        if let Some(there) = there.as_ref().filter(|i| is(i)) {
            return Ok(there.clone());
        }
        let mut from = 0;
        loop {
            let items = self.load(from, PAGE).await?;
            if let Some(item) = items.iter().find(|i| is(i)) {
                return Ok(item.clone());
            }
            if items.len() < PAGE {
                break;
            }
            from += PAGE
        }
        // (the line below can be a count: "7 Results")
        let counted = step.sub.starts_with(|c: char| c.is_ascii_digit());
        there.filter(|i| counted && title(i)).ok_or_else(|| {
            CoreError::not_found("This is not in Roon's library any more. Open the page again.")
        })
    }
    async fn act(&self, item: &Value) -> CoreResult<()> {
        let said = self.ask("browse", json!({"item_key": item["item_key"]})).await?;
        match said["is_error"] == true {
            true => Err(CoreError::upstream(plain(&said["message"]))),
            false => Ok(()),
        }
    }
}
/// Sends what the user asked for.
async fn pass_on(c: &MooConnection, mut jobs: mpsc::UnboundedReceiver<Job>) {
    let (orders, mut waiting) = mpsc::unbounded_channel();
    let library = async {
        let mut open = FuturesUnordered::new();
        loop {
            tokio::select! {
                job = jobs.recv() => match job {
                    Some(Job::Order(requests, back)) => {
                        let _ = orders.send((requests, back));
                    }
                    Some(Job::Library(name, body, back)) => open.push(async move {
                        let _ = back.send(ask_library(c, name, body).await);
                    }),
                    None => return,
                },
                Some(()) = open.next() => {}
            }
        }
    };
    let zones = async {
        while let Some((requests, back)) = waiting.recv().await {
            let _ = back.send(order(c, requests).await);
        }
    };
    tokio::select! {
        () = library => {}
        () = zones => {}
    }
}
async fn ask_library(c: &MooConnection, name: &str, body: Value) -> CoreResult<Value> {
    let name = format!("com.roonlabs.browse:1/{name}");
    let r = timeout(Duration::from_secs(20), c.send_request(&name, Some(body))).await;
    let m = r.map_err(|_| CoreError::upstream("Your Roon Core doesn't answer"))?.map_err(upstream)?;
    match m.name.as_str() {
        "Success" => Ok(m.json_body().cloned().unwrap_or_default()),
        other => Err(CoreError::upstream(format!("Roon refused: {other}"))),
    }
}
/// One after the other.
async fn order(c: &MooConnection, requests: Vec<(&'static str, Value)>) -> CoreResult<()> {
    let mut said = Ok(());
    for (name, body) in requests {
        // (Roon plays from there at once and never says so: only a refusal has an answer)
        let silent = name == "play_from_here";
        let wait = Duration::from_millis(if silent { 400 } else { 5000 });
        let name = format!("com.roonlabs.transport:2/{name}");
        let r = timeout(wait, c.send_request(&name, Some(body))).await;
        let one = match r {
            Ok(Ok(m)) if m.name == "Success" => Ok(()),
            Ok(Ok(m)) => Err(CoreError::upstream(format!("Roon refused: {}", m.name))),
            Ok(Err(e)) => Err(upstream(e)),
            Err(_) if silent => Ok(()),
            Err(_) => Err(CoreError::upstream("Your Roon Core doesn't answer")),
        };
        // (the other devices of a group still get theirs)
        said = said.and(one)
    }
    said
}
fn upstream(e: roon_moo::MooError) -> CoreError {
    CoreError::upstream(format!("Roon: {e}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn zone(id: &str, state: &str, pos: f64) -> Value {
        json!({"zone_id": id, "display_name": id, "state": state, "now_playing": {
            "seek_position": pos, "length": 100, "image_key": "k/1",
            "three_line": {"line1": "Song", "line2": "One / Two", "line3": "Album"}}})
    }
    #[test]
    fn one_message_can_say_several_things() {
        let at = Instant::now();
        let mut zones = vec![];
        let all = json!({"zones": [zone("a", "playing", 1.), zone("b", "paused", 5.)]});
        hear(&mut zones, "Subscribed", &all, at);
        // Two rooms become a group while the first plays on.
        let news = json!({"zones_removed": ["b"], "zones_added": [zone("ab", "loading", 0.)],
            "zones_seek_changed": [{"zone_id": "a", "seek_position": 7}]});
        hear(&mut zones, "Changed", &news, at);
        let ids: Vec<_> = zones.iter().map(|z| z.id.as_str()).collect();
        assert_eq!(ids, ["a", "ab"]);
        assert_eq!(zones[0].place(at), 7.);
        assert_eq!((&*zones[0].artist, zones[1].play), ("One, Two", Play::Loading));
        hear(&mut zones, "Changed", &json!({"zones_changed": [{"zone_id": "a", "state": "stopped"}]}), at);
        assert_eq!((zones.len(), &*zones[0].title, zones[0].play), (2, "", Play::Stopped));
    }
    #[test]
    fn the_time_runs_only_while_it_plays() {
        let at = Instant::now();
        let later = at + Duration::from_secs(3);
        let read = |state, pos| Zone::read(&zone("a", state, pos), at).unwrap();
        assert_eq!(read("playing", 10.).place(later), 13.);
        assert_eq!(read("paused", 10.).place(later), 10.);
        assert_eq!(read("playing", 99.).place(later), 100.);
    }
    #[test]
    fn broken_answers_are_left_out() {
        let q = question();
        assert!(q.starts_with(b"SOOD\x02Q") && answer(&q).is_none());
        let good = b"SOOD\x02R\x09http_port\x00\x049330\x04none\xff\xff";
        let said = answer(good).unwrap();
        assert_eq!((&*said["http_port"], &*said["none"]), ("9330", ""));
        for n in 7..good.len() - 7 {
            let part = answer(&good[..n]);
            assert!(part.is_none() || n == 22, "{n}");
        }
    }
    fn loud(id: &str, value: f64) -> Value {
        json!({"output_id": id, "volume": {"type": "number", "min": 0, "max": 100, "step": 1, "value": value}})
    }
    #[test]
    fn a_group_keeps_its_proportions_and_the_limits_hold() {
        let read = |outputs: Value| {
            let mut z = zone("a", "playing", 1.);
            z["outputs"] = outputs;
            Zone::read(&z, Instant::now()).unwrap()
        };
        let z = read(json!([loud("x", 40.), loud("y", 20.), {"output_id": "fixed"}]));
        assert_eq!(z.volume(), Some(0.4));
        assert_eq!(z.volumes_at(0.6), [("x".into(), 60.), ("y".into(), 30.)]);
        assert_eq!(z.volumes_at(1.), [("x".into(), 100.), ("y".into(), 50.)]);
        // Decibels, and a limit the user has set: the slider's end is there.
        let z = read(json!([{"output_id": "d", "volume": {"type": "db", "min": -80, "max": 0, "step": 0.5,
            "value": -50, "soft_limit": -20}}]));
        assert_eq!((z.volume(), z.volumes_at(1.)), (Some(0.5), vec![("d".into(), -20.)]));
        // One that knows louder and quieter only, and one that knows nothing.
        let z = read(json!([{"output_id": "i", "volume": {"type": "incremental"}}]));
        assert_eq!((z.volume(), z.fixed_volume()), (None, false));
        assert!(Order::Volume(0.5).requests(&z).is_empty());
        assert_eq!(Order::Louder.requests(&z)[0].1["value"], 1);
        assert!(read(json!([{"output_id": "f"}])).fixed_volume());
    }
    #[test]
    fn a_zone_is_only_asked_for_what_it_can_do() {
        let mut v = zone("a", "playing", 1.);
        let read = |v: &Value| Zone::read(v, Instant::now()).unwrap();
        for o in [Order::Play, Order::Next, Order::Previous, Order::Seek(5.)] {
            assert!(o.requests(&read(&v)).is_empty(), "{o:?}")
        }
        // Radio can't pause: it stops.
        assert_eq!(Order::Pause.requests(&read(&v))[0].1["control"], "stop");
        v["is_pause_allowed"] = json!(true);
        v["is_seek_allowed"] = json!(true);
        assert_eq!(Order::Pause.requests(&read(&v))[0].1["control"], "pause");
        assert_eq!(Order::Seek(900.).requests(&read(&v))[0].1["seconds"], 100);
        assert!(Order::Seek(f64::NAN).requests(&read(&v)).is_empty());
    }
    #[test]
    fn the_queue_follows_its_changes() {
        let item = |id: u64| json!({"queue_item_id": id, "length": 60, "three_line": {"line1": format!("S{id}")}});
        let mut q = vec![];
        let ids = |q: &[Item]| q.iter().map(|i| i.id).collect::<Vec<_>>();
        assert!(hear_queue(&mut q, "Subscribed", &json!({"items": [item(1), item(2), item(3)]})));
        // The next song: the first goes, one more comes at the end.
        let next = json!({"changes": [{"operation": "remove", "index": 0, "count": 1},
            {"operation": "insert", "index": 2, "items": [item(4)]}]});
        assert!(hear_queue(&mut q, "Changed", &next));
        assert_eq!(ids(&q), [2, 3, 4]);
        for odd in [json!({"operation": "remove", "index": 9, "count": 1}), json!({"operation": "turn", "index": 0}),
            json!({"operation": "insert", "index": 0}), json!({})] {
            assert!(!hear_queue(&mut q.clone(), "Changed", &json!({"changes": [odd]})));
        }
        assert!(hear_queue(&mut q, "Changed", &json!({"changes": [{"operation": "remove", "index": 1, "count": 99}]})));
        assert_eq!(ids(&q), [2]);
    }
    #[test]
    fn addresses() {
        let ok = |s| clean_address(s).unwrap();
        assert_eq!(ok(" http://10.0.0.2:9330/ "), ("10.0.0.2".into(), Some(9330)));
        assert_eq!(ok("music-box.local"), ("music-box.local".into(), None));
        for bad in ["", "a b", "host:port", "host:0", "user@host", "host/path"] {
            assert!(clean_address(bad).is_err(), "{bad}")
        }
    }
    #[tokio::test]
    async fn only_a_core_is_found() {
        let core = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let port = core.local_addr().unwrap().port();
        tokio::spawn(async move {
            let mut buf = [0; 999];
            let (_, who) = core.recv_from(&mut buf).await.unwrap();
            let say = |service: &str, id: &str| {
                let mut out = b"SOOD\x02R".to_vec();
                for (k, v) in [("service_id", service), ("unique_id", id), ("http_port", "9330")] {
                    out.push(k.len() as u8);
                    out.extend(k.bytes());
                    out.extend((v.len() as u16).to_be_bytes());
                    out.extend(v.bytes())
                }
                out
            };
            core.send_to(b"noise", who).await.unwrap();
            core.send_to(&say("some-other-service", "x"), who).await.unwrap();
            core.send_to(&say(CORE_SERVICE, "c1"), who).await.unwrap();
        });
        let here = [(Ipv4Addr::LOCALHOST, Ipv4Addr::LOCALHOST)];
        let found = search(&here, port, "", Duration::from_secs(2)).await;
        assert_eq!(found, [Found { id: "c1".into(), host: "127.0.0.1".into(), port: 9330 }]);
    }
    #[test]
    fn library_rows() {
        assert_eq!(plain(&json!("[[12|Buggles]], [[3|Air]] live")), "Buggles, Air live");
        assert_eq!(plain(&json!("[[broken")), "[[broken");
        let items = [
            json!({"hint": "action_list", "title": "Play Album"}),
            json!({"hint": "list", "title": "A", "subtitle": "[[1|B]]", "image_key": "k"}),
            json!({"title": "No Results"}),
            json!({"hint": "list", "title": "Search", "input_prompt": {}}),
            json!({"hint": "action", "title": "Delete"}),
        ];
        let rows = entries(&Place::new("albums"), &items, 100);
        let seen: Vec<_> = rows.iter().map(|r| (&*r.title, &*r.sub, r.what, r.place.way[0].at)).collect();
        assert_eq!(seen, [("Play Album", "", What::Music, 100), ("A", "B", What::List, 101)]);
        assert!(whole(&items[0]) && !whole(&items[1]));
        // Only a radio station is played by opening it, and Roon's settings stay out.
        assert_eq!(entries(&Place::new("internet_radio"), &items[4..], 0)[0].what, What::Radio);
        let settings = [json!({"hint": "list", "title": "Settings"})];
        assert!(entries(&Place::new("browse"), &settings, 0).is_empty());
        // A place can be written down and read again.
        let text = serde_json::to_string(&rows[1].place).unwrap();
        assert_eq!(serde_json::from_str::<Place>(&text).unwrap(), rows[1].place);
    }
}
