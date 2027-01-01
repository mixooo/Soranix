//! Roon in the player. Roon plays in its own zones; Soranix shows what one of them plays, the
//! way it shows a song in the Spotify app. The buttons, the volume and the order are the zone's
//! then, and the playlist window shows its queue. Soranix's own wait untouched.
use super::*;
use services::RN;
use soranix_core::roon::{Item, Kept, Link, Play, Repeat, RoonClient, Zone};
use std::time::Instant;

/// What the player shows of a zone.
#[derive(Default)]
pub(super) struct View {
    /// Roon's names for the rows of the playlist window. None: only known from the zone.
    rows: RefCell<Vec<Option<u64>>>,
    /// The list as it was put there.
    version: Cell<u64>,
    /// The volume that was just asked for. It shows until Roon says the same.
    volume: Cell<Option<(f64, Instant)>>,
    /// The zone that was shown last: music from the library plays there.
    pub(super) zone: RefCell<String>,
}

fn file() -> PathBuf {
    root().join("roon.json")
}
pub(super) fn client(version: &str) -> Arc<RoonClient> {
    let kept: Kept = vault::load(&file()).unwrap_or_default();
    RoonClient::new(version, kept, Arc::new(|k| vault::save(&file(), k)))
}
/// The song a zone plays. Roon has no lasting name for a song, so it gets one from its texts:
/// that is only good for telling two songs apart and for finding its lyrics again.
fn song(z: &Zone, cover: String) -> Track {
    let none = z.title.is_empty();
    Track {
        service: RN,
        id: match none {
            true => z.id.clone(),
            false => name_of(&z.title, &z.artist, &z.album),
        },
        // (a zone without a song is none: nobody is asked for its lyrics or its cover)
        kind: if none { "zone" } else { "track" }.into(),
        title: if none { "Nothing is playing".into() } else { z.title.clone() },
        artist: if none { z.name.clone() } else { z.artist.clone() },
        album: z.album.clone(),
        dur: (z.len * 1000.) as u64,
        cover,
        // (the zone, for when play is pressed again)
        station: z.id.clone(),
        ..Track::empty()
    }
}
/// A name for a song made from its texts (see `song`).
fn name_of(title: &str, artist: &str, album: &str) -> String {
    cache::name(&format!("{title}\n{artist}\n{album}"))
}
/// The rows of the playlist window: what plays now, and what comes after it. Roon says that the
/// next song plays a moment before the queue has moved on, so the song is looked for near its
/// start. (Radio is in no queue at all.)
fn listed(now: &Track, queue: &[Item]) -> Vec<Option<u64>> {
    let is = |i: &Item| name_of(&i.title, &i.artist, &i.album) == now.id;
    let at = queue.iter().take(3).position(is);
    let rest = queue[at.unwrap_or(0)..].iter().map(|i| Some(i.id));
    at.is_none().then_some(None).into_iter().chain(rest).collect()
}
/// How loud the zone is on the slider. One that doesn't say stands in the middle, so that it can
/// go both ways, and a fixed one at the end.
fn loudness(z: &Zone) -> f64 {
    match z.volume() {
        _ if z.muted() => 0.,
        Some(v) => v,
        None if z.fixed_volume() => 1.,
        None => 0.5,
    }
}
/// A zone in the library.
fn card(z: &Zone, cover: String) -> Track {
    let now = song(z, cover);
    let doing = match z.play {
        Play::Playing | Play::Loading => "Playing",
        Play::Paused => "Paused",
        Play::Stopped => "Stopped",
    };
    Track {
        id: z.id.clone(),
        kind: "zone".into(),
        artist: if z.title.is_empty() { now.title.clone() } else { format!("{doing}: {}", now.label()) },
        album: String::new(),
        title: z.name.clone(),
        ..now
    }
}
fn state(z: &Zone) -> State {
    match z.play {
        Play::Playing => State::Playing,
        // (nothing is heard while it loads, and the time stands)
        Play::Paused | Play::Loading => State::Paused,
        Play::Stopped => State::Null,
    }
}
fn nanos(seconds: f64) -> u64 {
    (seconds * 1e9) as u64
}

impl App {
    /// The library's page: the zones, or why there are none.
    pub(super) fn roon_page(self: &Rc<Self>) {
        self.services.roon.start(self.services.rt.handle());
        self.roon_show();
        if self.roon_watched.replace(true) {
            return;
        }
        let weak = Rc::downgrade(self);
        let mut news = self.services.roon.watch();
        glib::MainContext::default().spawn_local(async move {
            let mut before = None;
            while news.changed().await.is_ok() {
                let Some(a) = weak.upgrade() else { return };
                // (the time of a song comes every second: that is no news for this page)
                let now = a.roon_cards();
                let same = before.as_ref() == Some(&now);
                if !same && a.svc() == RN && a.lib.title() == "Zones" {
                    a.roon_show()
                }
                before = Some(now)
            }
        });
    }
    fn roon_cards(&self) -> (Link, Vec<(String, String, String, String)>) {
        let now = self.services.roon.now();
        let row = |z: &Zone| {
            let t = card(z, now.cover(&z.image));
            (t.id, t.title, t.artist, t.cover)
        };
        (now.link, now.zones.iter().map(row).collect())
    }
    fn roon_show(self: &Rc<Self>) {
        let now = self.services.roon.now();
        let says = match now.link {
            Link::On if now.zones.is_empty() => "Roon has no zones. Turn on an audio device in Roon under Settings > Audio.",
            Link::On => {
                let mut rows: Vec<Track> = now.zones.iter().map(|z| card(z, now.cover(&z.image))).collect();
                rows.sort_by_key(|t| t.title.to_lowercase());
                self.show_cards_page(rows, "Zones", &now.core);
                self.status("Pick a zone to see what it plays");
                return;
            }
            Link::Waiting => "Roon asks you to allow Soranix.\nIn Roon, open Settings > Extensions and press Enable next to Soranix.",
            // (macOS blocks the search without a word until the user allows it)
            Link::NotFound if cfg!(target_os = "macos") => "No Roon Core was found. Is it on, and in the same network?\nAllow Soranix in System Settings > Privacy & Security > Local Network,\nor type the address: Roon Core address… on the left.",
            Link::NotFound => "No Roon Core was found. Is it on, and in the same network?\nYou can also type its address: Roon Core address… on the left.",
            Link::Lost => "The connection to Roon was lost. Looking for it again…",
            Link::Off => "Not connected to Roon.",
            Link::Searching => "Looking for your Roon Core…",
        };
        self.lib.request_id();
        self.lib.show_page(vec![], "Zones");
        self.lib.say_instead(says);
    }
    pub(super) fn roon_address(self: &Rc<Self>) {
        let roon = self.services.roon.clone();
        let old = roon.address();
        let fields = ["Address (empty: search for it)"];
        let Some(v) = self.prompt_with_values("Roon Core address", &fields, false, &[&old]) else {
            return;
        };
        if let Err(e) = roon.set_address(v[0].as_str().unwrap_or_default()) {
            return self.status(&services::explain(&e));
        }
        self.forget_name(RN);
        self.roon_page()
    }
    pub(super) fn roon_disconnect(self: &Rc<Self>) {
        self.services.roon.forget();
        self.forget_name(RN);
        self.roon_show();
        self.status("Disconnected. To take back your permission, remove Soranix in Roon under Settings > Extensions.")
    }
    /// Shows this zone in the player. The user's own playlist waits meanwhile.
    pub(super) fn roon_zone(self: &Rc<Self>, id: &str) {
        let now = self.services.roon.now();
        match now.zone(id) {
            Some(z) => self.play_apart(vec![song(z, now.cover(&z.image))], Some(0)),
            None => self.status("This zone is gone"),
        }
    }
    /// Shows what the zone plays for as long as it is the player's song.
    pub(super) fn roon_follow(self: &Rc<Self>, mut t: Track) {
        // (after a restart nobody has opened the library's page yet)
        self.services.roon.start(self.services.rt.handle());
        self.services.roon.queue_of(&t.station);
        self.roon_view.zone.replace(t.station.clone());
        self.media_asked.take();
        self.roon_view.volume.take();
        self.song_cover(&t);
        self.lib.status.set_text(&t.label());
        let mut id = self.play_id.get();
        let weak = Rc::downgrade(self);
        glib::MainContext::default().spawn_local(async move {
            let (mut shown, mut second, mut set) = (None, u64::MAX, None);
            loop {
                let Some(a) = weak.upgrade() else { return };
                if a.play_id.get() != id {
                    return;
                }
                let now = a.services.roon.now();
                let zone = now.zone(&t.station).cloned();
                let new = zone.as_ref().map(|z| song(z, now.cover(&z.image)));
                if let Some(new) = new.filter(|n| n.id != t.id || n.cover != t.cover || n.dur != t.dur) {
                    let other = new.id != t.id;
                    t = new;
                    a.roon_view.version.set(0);
                    // (the user's own playlist is there again, and the zone still plays)
                    let mut p = a.p.borrow_mut();
                    if !p.roon_list() {
                        if let Some(row) = p.queue.current_mut() {
                            *row = t.clone()
                        }
                        drop(p);
                        a.refresh_queue()
                    } else {
                        drop(p)
                    }
                    if other {
                        // (lyrics and pictures of the last song that still arrive are too late)
                        id += 1;
                        a.play_id.set(id);
                        a.p.borrow_mut().scroll_start = std::time::Instant::now();
                        a.notify_song(&t);
                        a.lib.status.set_text(&t.label());
                        shown = None
                    }
                    if a.windows[6].is_visible() || a.lyrics_on_top() {
                        a.update_song(&t)
                    } else {
                        a.song_cover(&t)
                    }
                }
                if zone.is_some() {
                    a.roon_queue(&t, &now)
                }
                let (is, at) = match &zone {
                    Some(z) => a.roon_shows(state(z), nanos(z.place(Instant::now()))),
                    None => (State::Null, 0),
                };
                let own = zone.as_ref().map(|z| {
                    let order = (z.shuffle, z.repeat != Repeat::Off, z.repeat == Repeat::One);
                    (a.roon_loudness(z), order)
                });
                {
                    let mut p = a.p.borrow_mut();
                    p.starting = None;
                    p.external = zone.as_ref().map(|z| {
                        let mut e = media::External::shown(t.clone(), is, at, nanos(z.len));
                        (e.vol, e.order) = own.unzip();
                        e
                    })
                }
                if std::mem::replace(&mut set, own) != own {
                    a.redraw()
                }
                if shown.replace((is, zone.is_some())) != Some((is, zone.is_some())) {
                    a.update_timer();
                    if zone.is_none() && now.link != Link::Searching {
                        a.status("This Roon zone is not there right now")
                    }
                }
                a.tick_lyrics();
                if std::mem::replace(&mut second, at / 1_000_000_000) != second {
                    a.update_title();
                    a.views[0].queue_draw();
                    a.views[2].queue_draw()
                }
                drop(a);
                glib::timeout_future(Duration::from_millis(250)).await
            }
        });
    }
    /// The state and the place to show: what a button just asked for, until Roon has done it.
    fn roon_shows(&self, is: State, at: u64) -> (State, u64) {
        let over = self.media_asked.get().and_then(|a| a.over(is, at, Instant::now()));
        if over.is_none() {
            self.media_asked.take();
        }
        over.unwrap_or((is, at))
    }
    fn roon_loudness(&self, z: &Zone) -> f64 {
        let (is, asked) = (loudness(z), self.roon_view.volume.get());
        match asked {
            Some((v, at)) if at.elapsed().as_millis() < 1500 && (v - is).abs() > 0.004 => v,
            _ => {
                self.roon_view.volume.take();
                is
            }
        }
    }
    /// The zone's queue in the playlist window, when that shows Roon's.
    fn roon_queue(&self, now: &Track, state: &soranix_core::roon::State) {
        let none = Arc::default();
        let queue = state.queue(&now.station).unwrap_or(&none);
        let rows = listed(now, queue);
        let view = &self.roon_view;
        {
            let mut p = self.p.borrow_mut();
            let same = view.version.get() == p.queue.version && *view.rows.borrow() == rows;
            if same || !p.roon_list() {
                return;
            }
            let after = &queue[queue.len() + 1 - rows.len()..];
            let mut list = vec![now.clone()];
            list.extend(after.iter().map(|i| Track {
                service: RN,
                id: name_of(&i.title, &i.artist, &i.album),
                title: i.title.clone(),
                artist: i.artist.clone(),
                album: i.album.clone(),
                dur: (i.len * 1000.) as u64,
                cover: state.cover(&i.image),
                station: now.station.clone(),
                ..Track::empty()
            }));
            p.queue.replace(list);
            view.version.set(p.queue.version)
        }
        view.rows.replace(rows);
        self.refresh_queue()
    }
    /// The zone that the player shows.
    pub(super) fn roon_here(&self) -> Option<String> {
        let p = self.p.borrow();
        let now = match &p.external {
            Some(e) => Some(e.track()),
            None => p.queue.current(),
        };
        now.filter(|t| t.service == RN).map(|t| t.station.clone())
    }
    /// Asks the zone that shows for something. False: none shows.
    pub(super) fn roon_order(self: &Rc<Self>, order: Order) -> bool {
        let Some(zone) = self.roon_here() else {
            return false;
        };
        let (a, roon) = (self.clone(), self.services.roon.clone());
        self.services.task(
            async move { roon.order(&zone, order).await },
            move |done| {
                if let Err(e) = done {
                    a.media_asked.take();
                    a.roon_view.volume.take();
                    a.say(&services::explain(&e), 4000)
                }
            },
        );
        true
    }
    /// A button of the player while a zone shows.
    pub(super) fn roon_command(self: &Rc<Self>, action: &str, seek: Option<f64>) {
        let Some(player) = self.p.borrow().external.clone() else {
            return;
        };
        let (playing, len) = {
            let p = self.p.borrow();
            (p.state() == State::Playing, p.time().1 as f64 / 1e9)
        };
        let order = match (action, seek) {
            ("PlayPause", _) if playing => Order::Pause,
            ("PlayPause" | "Play", _) => Order::Play,
            ("Pause", _) => Order::Pause,
            ("Next", _) => Order::Next,
            ("Previous", _) => Order::Previous,
            ("Stop", _) => Order::Stop,
            ("Seek", Some(f)) => Order::Seek(len * f.clamp(0., 1.)),
            _ => return,
        };
        if let Some(asked) = media::Asked::new(action, seek, &player, Instant::now()) {
            self.show_asked(asked)
        }
        if seek.is_none() {
            self.roon_order(order);
            return;
        }
        // (once the slider rests)
        let n = self.media_serial.get().wrapping_add(1);
        self.media_serial.set(n);
        let (a, id) = (self.clone(), self.play_id.get());
        glib::timeout_add_local_once(Duration::from_millis(85), move || {
            if a.play_id.get() == id && a.media_serial.get() == n {
                a.roon_order(order);
            }
        });
    }
    /// Stop: the zone stops and stays in the player. Beside the user's own playlist it goes, so
    /// that play starts that one again. False: no zone shows.
    pub(super) fn roon_stop(self: &Rc<Self>) -> bool {
        if !self.roon_order(Order::Stop) {
            return false;
        }
        if !self.p.borrow().roon_list() {
            self.stop();
            self.p.borrow_mut().queue.settle();
            self.refresh_queue()
        }
        true
    }
    fn roon_now(&self) -> Option<Zone> {
        self.services.roon.now().zone(&self.roon_here()?).cloned()
    }
    /// The volume slider while a zone shows: it is the zone's. False: none shows.
    pub(super) fn roon_volume(self: &Rc<Self>, v: f64) -> bool {
        if self.roon_here().is_none() {
            return false;
        }
        let Some(z) = self.roon_now() else {
            self.say("This Roon zone is not there right now", 3000);
            return true;
        };
        if z.fixed_volume() {
            self.say("Roon can't change the volume of this zone", 3000);
            self.redraw();
            return true;
        }
        let order = match z.volume() {
            Some(_) => {
                self.roon_view.volume.set(Some((v, Instant::now())));
                if let Some(e) = self.p.borrow_mut().external.as_mut() {
                    e.vol = Some(v)
                }
                self.flash(&format!("VOLUME: {:.0}%", v * 100.), 1000);
                Order::Volume(v)
            }
            None if v > loudness(&z) => Order::Louder,
            None => Order::Quieter,
        };
        self.redraw();
        // (once the slider rests)
        let n = self.controls.volume_serial.get().wrapping_add(1);
        self.controls.volume_serial.set(n);
        let (a, zone) = (self.clone(), z.id);
        glib::timeout_add_local_once(Duration::from_millis(100), move || {
            // (another zone may show by now: its volume is not meant)
            if a.controls.volume_serial.get() == n && a.roon_here().as_ref() == Some(&zone) {
                a.roon_order(order);
            }
        });
        true
    }
    pub(super) fn roon_mute(self: &Rc<Self>) -> bool {
        if self.roon_here().is_none() {
            return false;
        }
        let muted = self.roon_now().is_some_and(|z| z.muted());
        self.roon_view.volume.take();
        self.roon_order(Order::Mute(!muted));
        self.flash(if muted { "UNMUTED" } else { "MUTED  (CTRL+SHIFT+DOWN AGAIN TO UNMUTE)" }, 1800);
        true
    }
    /// A song of the zone's queue was chosen in the playlist window. False: it is not Roon's.
    pub(super) fn roon_row(self: &Rc<Self>, row: usize) -> bool {
        // (no zone is there: then the player looks for it again)
        if !self.p.borrow().roon_list() || self.p.borrow().external.is_none() {
            return false;
        }
        let song = self.roon_view.rows.borrow().get(row).copied();
        match song {
            Some(Some(id)) => self.roon_order(Order::From(id)),
            Some(None) => self.roon_order(Order::Play),
            None => true,
        }
    }
    /// The list in the playlist window is Roon's and can only be changed there: say so.
    pub(super) fn roon_keeps(&self) -> bool {
        let is = self.p.borrow().roon_list();
        if is {
            self.say("This is Roon's queue: change it in Roon. For your own songs, choose Back to my playlist under LIST OPTS.", 6000)
        }
        is
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn a_roon_song_is_shown_but_never_kept() {
        // Every service has its texts and its colour.
        assert_eq!((NAMES[RN], SHORT_NAMES[RN]), ("Roon", "rn"));
        assert!(ORDER.contains(&RN));
        let t = Track {
            service: RN,
            title: "Song".into(),
            cover: "http://10.0.0.2:9330/api/image/k".into(),
            ..Track::empty()
        };
        let kept = SavedTrack::from_track(&t);
        // The address of the user's own Core stays off the disk, and the song is gone next time.
        assert_eq!(kept.cover, "");
        assert!(kept.to_track().is_none());
        // But two covers are two pictures to the cache, which tells them apart by this.
        let [a, b] = ["k1", "k2"].map(|k| cache::public_cover(RN, &format!("http://10.0.0.2/api/image/{k}?width=9")));
        assert_ne!(a, b);
    }
    #[test]
    fn the_playlist_starts_with_what_plays() {
        let item = |id: u64| Item {
            id,
            title: format!("S{id}"),
            artist: String::new(),
            album: String::new(),
            image: String::new(),
            len: 60.,
        };
        let queue = [item(1), item(2), item(3)];
        let now = |title: &str| Track { id: name_of(title, "", ""), ..Track::empty() };
        assert_eq!(listed(&now("S1"), &queue), [Some(1), Some(2), Some(3)]);
        // The next one plays already, and the queue hasn't moved yet.
        assert_eq!(listed(&now("S2"), &queue), [Some(2), Some(3)]);
        // Radio, or one before the queue's start.
        assert_eq!(listed(&now("Radio"), &queue), [None, Some(1), Some(2), Some(3)]);
        assert_eq!(listed(&now("S1"), &[]), [None]);
    }
    #[test]
    fn a_zone_leaves_the_players_own_settings_alone() {
        let mut p = Player::for_tests();
        let song = |service| Track { service, ..Track::empty() };
        p.vol = 0.3;
        let mut e = media::External::shown(song(RN), State::Playing, 0, 1);
        (e.vol, e.order) = (Some(0.9), Some((true, true, false)));
        p.external = Some(e);
        assert_eq!((p.level(), p.order(), p.vol), (0.9, (true, true, false), 0.3));
        // Back to the user's own playlist: it is played as before.
        p.queue.replace(vec![song(RN)]);
        let mut own = Queue::default();
        own.repeat = true;
        own.replace(vec![song(0)]);
        p.own = Some(own);
        p.back_to_own();
        assert!(p.queue.repeat && !p.roon_list());
        p.external = None;
        assert_eq!((p.level(), p.order()), (0.3, (false, true, false)));
    }
}
