//! Roon against a stand-in Core that speaks its protocol.
use futures_util::{SinkExt, StreamExt};
use roon_moo::{parse, serialize, MooBody, MooMessage, MooVerb};
use serde_json::{json, Value};
use soranix_core::roon::{Kept, Link, Order, Place, Play, Put, Repeat, RoonClient, State, What};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::{net::TcpListener, sync::watch};
use tokio_tungstenite::tungstenite::Message;

#[derive(Default)]
struct Seen {
    asked: Vec<String>,
    /// What was sent along with the requests that change something.
    told: Vec<(String, Value)>,
    /// The album that is now in front of all others.
    added: bool,
    /// What was played from the library.
    played: Vec<String>,
    tokens: Vec<Option<String>>,
}
struct Core {
    address: String,
    seen: Arc<Mutex<Seen>>,
    /// The user allowed it in Roon.
    allowed: watch::Sender<bool>,
    /// Counts up: every connection is cut.
    cut: watch::Sender<u32>,
}
fn say(verb: MooVerb, name: &str, id: u32, body: Value) -> Message {
    let m = MooMessage { verb, name: name.into(), request_id: id, headers: Default::default(),
        body: Some(MooBody::Json(body)) };
    Message::Binary(serialize(&m).into())
}
/// The library: what is in the row with this path of titles.
fn shelf(way: &[String], added: bool) -> Vec<Value> {
    let row = |hint: &str, title: &str, sub: Value| json!({"hint": hint, "title": title, "subtitle": sub});
    let way: Vec<&str> = way.iter().map(String::as_str).collect();
    let actions = |names: &[&str]| names.iter().map(|n| row("action", n, Value::Null)).collect();
    match way[..] {
        ["albums"] => {
            let new = added.then(|| row("list", "New", json!("Someone")));
            new.into_iter().chain((0..250).map(|n| row("list", &format!("A{n}"), json!("Band")))).collect()
        }
        ["albums", _] => vec![row("action_list", "Play Album", Value::Null), row("action_list", "1. One", json!("Band"))],
        ["albums", _, _] => actions(&["Play Now", "Add Next", "Queue", "Start Radio"]),
        ["search"] => vec![row("list", "Tracks", json!("1 Result"))],
        // (packed once more, as Roon does)
        ["search", "Tracks"] | ["search", "Tracks", "Hit"] => vec![row("action_list", "Hit", json!("[[7|Band]]"))],
        ["search", "Tracks", "Hit", "Hit"] => actions(&["Play Now", "Queue"]),
        ["internet_radio"] => actions(&["Radio One"]),
        _ => vec![],
    }
}
async fn core() -> Core {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap().to_string();
    let seen = Arc::new(Mutex::new(Seen::default()));
    let (allowed, cut) = (watch::Sender::new(false), watch::Sender::new(0));
    let (log, allow, ends) = (seen.clone(), allowed.clone(), cut.clone());
    tokio::spawn(async move {
        while let Ok((tcp, _)) = listener.accept().await {
            let (log, mut allow, mut end) = (log.clone(), allow.subscribe(), ends.subscribe());
            end.mark_unchanged();
            tokio::spawn(async move {
                // (Soranix first looks whether anybody is there at all)
                let Ok(mut ws) = tokio_tungstenite::accept_async(tcp).await else { return };
                let mut queue = 0;
                let mut at: std::collections::HashMap<String, Vec<String>> = Default::default();
                loop {
                    let m = tokio::select! { m = ws.next() => m, _ = end.changed() => return };
                    let Some(Ok(Message::Binary(b))) = m else { return };
                    let m = parse(&b).unwrap();
                    let (id, body) = (m.request_id, m.json_body().cloned().unwrap_or_default());
                    if !m.name.ends_with("/ping") {
                        log.lock().unwrap().asked.push(m.name.clone())
                    }
                    let out = match m.name.as_str() {
                        "com.roonlabs.registry:1/info" =>
                            say(MooVerb::Complete, "Success", id, json!({"core_id": "c1", "display_name": "Attic"})),
                        "com.roonlabs.registry:1/register" => {
                            let token = body["token"].as_str().map(str::to_owned);
                            let known = token.as_deref() == Some("secret");
                            log.lock().unwrap().tokens.push(token);
                            if !known && allow.wait_for(|a| *a).await.is_err() { return }
                            say(MooVerb::Continue, "Registered", id, json!({"core_id": "c1", "token": "secret"}))
                        }
                        "com.roonlabs.transport:2/subscribe_zones" => say(MooVerb::Continue, "Subscribed", id,
                            json!({"zones": [{"zone_id": "z1", "display_name": "Kitchen", "state": "playing",
                                "is_pause_allowed": true, "is_next_allowed": true, "is_seek_allowed": true,
                                "outputs": [{"output_id": "o1", "volume":
                                    {"type": "number", "min": 0, "max": 50, "value": 10, "step": 1, "is_muted": false}}],
                                "now_playing": {"seek_position": 12, "length": 200, "image_key": "pic",
                                "three_line": {"line1": "Song", "line2": "Artist", "line3": "Album"}}}]})),
                        "com.roonlabs.transport:2/subscribe_queue" => {
                            queue = id;
                            let zone = body["zone_or_output_id"].as_str() == Some("z1");
                            let all = [1, 2, 3].map(|n| json!({"queue_item_id": n, "length": 60,
                                "three_line": {"line1": format!("S{n}")}}));
                            match zone {
                                true => say(MooVerb::Continue, "Subscribed", id, json!({"items": all})),
                                false => say(MooVerb::Complete, "ZoneNotFound", id, json!({})),
                            }
                        }
                        "com.roonlabs.browse:1/browse" => {
                            let list = body["hierarchy"].as_str().unwrap().to_owned();
                            let way = at.entry(body["multi_session_key"].to_string()).or_default();
                            let mut log = log.lock().unwrap();
                            let mut done = false;
                            if body["pop_all"] == true { *way = vec![list] } else {
                                let i = body["item_key"].as_u64().unwrap() as usize;
                                let row = shelf(way, log.added)[i].clone();
                                let title = row["title"].as_str().unwrap().to_owned();
                                done = row["hint"] == "action";
                                if done { log.played.push(format!("{} > {title} @ {}", way.join(" > "), body["zone_or_output_id"])) }
                                else { way.push(title) }
                            }
                            let rows = shelf(way, log.added);
                            let hint = rows.iter().all(|r| r["hint"] == "action").then_some("action_list");
                            let list = json!({"title": way.last(), "count": rows.len(), "hint": hint});
                            say(MooVerb::Complete, "Success", id, if done { json!({"action": "none"}) } else { json!({"action": "list", "list": list}) })
                        }
                        "com.roonlabs.browse:1/load" => {
                            let rows = shelf(&at[&body["multi_session_key"].to_string()], log.lock().unwrap().added);
                            let (from, n) = (body["offset"].as_u64().unwrap() as usize, body["count"].as_u64().unwrap() as usize);
                            let rows: Vec<Value> = rows.into_iter().enumerate().skip(from).take(n)
                                .map(|(i, mut r)| { r["item_key"] = json!(i); r }).collect();
                            say(MooVerb::Complete, "Success", id, json!({"items": rows}))
                        }
                        other => {
                            let what = other.rsplit('/').next().unwrap_or_default().to_owned();
                            let refuse = body["queue_item_id"] == 99;
                            log.lock().unwrap().told.push((what, body.clone()));
                            if body["control"] == "next" {
                                let news = json!({"changes": [{"operation": "remove", "index": 0, "count": 1}]});
                                if ws.send(say(MooVerb::Continue, "Changed", queue, news)).await.is_err() { return }
                            }
                            // (as Roon does: it plays from there without a word)
                            if m.name.ends_with("/play_from_here") && !refuse { continue }
                            say(MooVerb::Complete, if refuse { "InvalidRequest" } else { "Success" }, id, json!({}))
                        }
                    };
                    if ws.send(out).await.is_err() { return }
                }
            });
        }
    });
    Core { address, seen, allowed, cut }
}
async fn until(c: &RoonClient, link: Link) -> Arc<State> {
    let mut w = c.watch();
    let s = tokio::time::timeout(Duration::from_secs(10), w.wait_for(|s| s.link == link)).await;
    let s = s.unwrap_or_else(|_| panic!("never {link:?}: {:?}", c.now()));
    let s = s.unwrap().clone();
    s
}
fn client(kept: Kept) -> (Arc<RoonClient>, Arc<Mutex<Kept>>) {
    let disk = Arc::new(Mutex::new(kept.clone()));
    let d = disk.clone();
    (RoonClient::new("1", kept, Arc::new(move |k: &Kept| *d.lock().unwrap() = k.clone())), disk)
}

#[tokio::test]
async fn allowed_once_then_remembered() {
    let core = core().await;
    let rt = tokio::runtime::Handle::current();
    let (c, disk) = client(Kept::default());
    c.set_address(&core.address).unwrap();
    c.start(&rt);
    c.start(&rt); // (asked twice, it still connects once)
    assert_eq!(until(&c, Link::Waiting).await.core, "Attic");
    assert!(!c.signed_in());
    core.allowed.send_replace(true);
    let s = until(&c, Link::On).await;
    let z = s.zone("z1").unwrap();
    assert_eq!((&*z.name, &*z.title, z.play), ("Kitchen", "Song", Play::Playing));
    let cover = format!("http://{}/api/image/pic?", core.address);
    assert!(s.cover(&z.image).starts_with(&cover));
    // Only this Core is asked for pictures, and for nothing else.
    let has = |address: &str| s.has_picture(&url::Url::parse(address).unwrap());
    assert!(has(&s.cover(&z.image)) && has(&s.thumb(&z.image)));
    assert!(!has(&format!("http://{}/other", core.address)));
    assert!(!has("http://127.0.0.1:1/api/image/pic") && !has("http://192.168.1.1/api/image/pic"));
    c.stop();
    assert!(!c.now().has_picture(&url::Url::parse(&cover).unwrap()));
    assert_eq!((c.now().link, c.now().zones.len()), (Link::Off, 0));

    // The next start: nobody has to allow it again.
    core.allowed.send_replace(false);
    let kept = disk.lock().unwrap().clone();
    let (again, _) = client(kept);
    again.start(&rt);
    until(&again, Link::On).await;
    assert_eq!(core.seen.lock().unwrap().tokens, [None, Some("secret".into())]);
    again.stop();

    // Following is all it does: Roon was asked for nothing that changes what plays.
    let asked = core.seen.lock().unwrap().asked.clone();
    let quiet = |n: &String| ["/info", "/register", "/subscribe_zones"].iter().any(|e| n.ends_with(e));
    assert!(asked.iter().all(quiet), "{asked:?}");
}
#[tokio::test]
async fn a_core_that_restarts_is_found_again() {
    let core = core().await;
    core.allowed.send_replace(true);
    let (c, _) = client(Kept::default());
    c.set_address(&core.address).unwrap();
    c.start(&tokio::runtime::Handle::current());
    until(&c, Link::On).await;
    core.cut.send_modify(|n| *n += 1);
    assert!(until(&c, Link::Lost).await.zones.is_empty());
    until(&c, Link::On).await;
    c.stop();
}
#[tokio::test]
async fn forgetting_and_a_wrong_address() {
    let core = core().await;
    core.allowed.send_replace(true);
    let (c, disk) = client(Kept::default());
    c.set_address("127.0.0.1:1").unwrap();
    c.start(&tokio::runtime::Handle::current());
    until(&c, Link::NotFound).await;
    assert!(c.set_address("not an address").is_err());
    c.set_address(&core.address).unwrap();
    c.start(&tokio::runtime::Handle::current());
    until(&c, Link::On).await;
    assert_ne!(*disk.lock().unwrap(), Kept::default());
    c.forget();
    assert_eq!(*disk.lock().unwrap(), Kept::default());
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert_eq!(c.now().link, Link::Off)
}
#[tokio::test]
async fn orders_reach_the_zone_and_the_queue_follows() {
    let core = core().await;
    core.allowed.send_replace(true);
    let (c, _) = client(Kept::default());
    assert!(c.order("z1", Order::Next).await.is_err()); // (nobody is there yet)
    c.set_address(&core.address).unwrap();
    c.start(&tokio::runtime::Handle::current());
    until(&c, Link::On).await;
    let ids = |s: &State| s.queue("z1").map(|q| q.iter().map(|i| i.id).collect::<Vec<_>>());
    let queue = |want: Option<Vec<u64>>| {
        let mut w = c.watch();
        async move {
            let got = tokio::time::timeout(Duration::from_secs(5), w.wait_for(|s| ids(s) == want)).await;
            got.expect("the queue").unwrap();
        }
    };
    // Connecting asks for no queue and touches nothing.
    assert_eq!(ids(&c.now()), None);
    assert!(core.seen.lock().unwrap().told.is_empty());
    c.queue_of("z1");
    queue(Some(vec![1, 2, 3])).await;
    c.order("z1", Order::Next).await.unwrap();
    queue(Some(vec![2, 3])).await;
    for o in [Order::Pause, Order::Seek(30.7), Order::Volume(0.5), Order::Shuffle(true),
        Order::Repeat(Repeat::One), Order::Mute(true), Order::From(3)] {
        c.order("z1", o).await.unwrap()
    }
    // What the zone can't do is not even sent, and a refusal is told.
    assert!(c.order("z1", Order::Previous).await.is_err());
    assert!(c.order("elsewhere", Order::Next).await.is_err());
    assert!(c.order("z1", Order::From(99)).await.is_err());
    let told = core.seen.lock().unwrap().told.clone();
    let zone = |more: Value| {
        let mut all = json!({"zone_or_output_id": "z1"});
        all.as_object_mut().unwrap().extend(more.as_object().unwrap().clone());
        all
    };
    let want = [
        ("control", zone(json!({"control": "next"}))),
        ("control", zone(json!({"control": "pause"}))),
        ("seek", zone(json!({"how": "absolute", "seconds": 30}))),
        ("change_volume", json!({"output_id": "o1", "how": "absolute", "value": 25.0})),
        ("change_settings", zone(json!({"shuffle": true}))),
        ("change_settings", zone(json!({"loop": "loop_one"}))),
        ("mute", json!({"output_id": "o1", "how": "mute"})),
        ("play_from_here", zone(json!({"queue_item_id": 3}))),
        ("play_from_here", zone(json!({"queue_item_id": 99}))),
    ];
    assert_eq!(told, want.map(|(n, b)| (n.to_owned(), b)));
    // Another zone, or none: the songs of the last one are not shown for it.
    c.queue_of("z2");
    queue(None).await;
    c.queue_of("z1");
    queue(Some(vec![1, 2, 3])).await;
    c.stop();
    assert!(c.order("z1", Order::Next).await.is_err());
}
#[tokio::test]
async fn the_library_opens_and_plays() {
    let core = core().await;
    core.allowed.send_replace(true);
    let (c, _) = client(Kept::default());
    let albums = Place::new("albums");
    assert!(c.open(&albums, 0, "").await.is_err()); // (nobody is there yet)
    c.set_address(&core.address).unwrap();
    c.start(&tokio::runtime::Handle::current());
    until(&c, Link::On).await;
    // A long list comes in parts.
    let mut rows = vec![];
    let mut next = Some(0);
    while let Some(from) = next {
        let page = c.open(&albums, from, "z1").await.unwrap();
        rows.extend(page.rows);
        next = page.next
    }
    assert_eq!((rows.len(), &*rows[249].title), (250, "A249"));
    let album = c.open(&rows[120].place, 0, "z1").await.unwrap();
    let seen: Vec<_> = album.rows.iter().map(|r| (&*r.title, r.what)).collect();
    assert_eq!((&*album.title, seen), ("A120", vec![("Play Album", What::Music), ("1. One", What::Music)]));
    assert!(core.seen.lock().unwrap().played.is_empty()); // (looking plays nothing)
    // The whole album by its row in the list, by its first row, and one song of it.
    c.put(&rows[120].place, "z1", Put::Now).await.unwrap();
    c.put(&album.rows[0].place, "z1", Put::Last).await.unwrap();
    // A new album moved the others by one: it is still the same one.
    core.seen.lock().unwrap().added = true;
    c.put(&album.rows[1].place, "z1", Put::Next).await.unwrap();
    // A search, and a station.
    let found = c.open(&Place::search("hit"), 0, "z1").await.unwrap();
    let songs = c.open(&found.rows[0].place, 0, "z1").await.unwrap();
    assert_eq!((&*songs.rows[0].title, &*songs.rows[0].sub), ("Hit", "Band"));
    c.put(&songs.rows[0].place, "z1", Put::Now).await.unwrap();
    let radio = c.open(&Place::new("internet_radio"), 0, "z1").await.unwrap();
    assert!(c.open(&radio.rows[0].place, 0, "z1").await.is_err());
    c.put(&radio.rows[0].place, "z1", Put::Now).await.unwrap();
    // What isn't offered, isn't there or has no zone plays nothing.
    assert!(c.put(&radio.rows[0].place, "z1", Put::Last).await.is_err());
    assert!(c.put(&songs.rows[0].place, "z1", Put::Next).await.is_err());
    assert!(c.put(&songs.rows[0].place, "gone", Put::Now).await.is_err());
    let mut lost = rows[120].place.clone();
    lost.way[0].title = "Sold".into();
    assert!(c.put(&lost, "z1", Put::Now).await.is_err());
    let played = core.seen.lock().unwrap().played.clone();
    assert_eq!(played, [
        "albums > A120 > Play Album > Play Now @ \"z1\"",
        "albums > A120 > Play Album > Queue @ \"z1\"",
        "albums > A120 > 1. One > Add Next @ \"z1\"",
        "search > Tracks > Hit > Hit > Play Now @ \"z1\"",
        "internet_radio > Radio One @ \"z1\"",
    ]);
    c.stop();
}
