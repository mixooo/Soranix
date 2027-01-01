//! One song blends into the next, and files of one's own follow each other without a gap.
//!
//! The next song gets a player of its own a few seconds early. When the blend begins that one
//! becomes the main player, with all that belongs to the current song, and the old one only
//! fades out. With "Off" there is never a second player.
use super::*;

/// The choices in Settings, in seconds.
pub(super) const CHOICES: [u32; 6] = [0, 2, 4, 6, 8, 12];
/// How often `App::blend_tick` looks, in milliseconds.
const TICK: u64 = 250;
/// Sound already on its way to the speakers, in nanoseconds.
const FADE_AHEAD: u64 = 150_000_000;
/// An address that was found ahead is used for that long.
const FRESH: Duration = Duration::from_secs(300);

#[derive(Default)]
pub(super) struct Blend {
    next: RefCell<Option<Next>>,
    request: Cell<u64>,
    /// The address of the next song, so its service is asked only once, whatever comes of the
    /// blend: what it was asked for, the song with its address, and when.
    found: RefCell<Option<(String, Track, std::time::Instant)>>,
    /// The next song plays already while the old one is put away.
    pub hands_over: Cell<bool>,
}
struct Next {
    name: String,
    /// The song as its service gave it, and its player.
    ready: Option<(Track, audio::Audio)>,
    /// Kept after putting away the player of a song too short to blend.
    short: Option<u64>,
}
impl Blend {
    /// The song that was got ready is not wanted now. Its address is kept for a while.
    pub fn forget(&self) {
        self.next.take();
    }
    fn start(&self, name: String) -> u64 {
        let request = self.request.get().wrapping_add(1);
        self.request.set(request);
        self.next.replace(Some(Next { name, ready: None, short: None }));
        request
    }
    fn waiting_for(&self, name: &str, request: u64) -> bool {
        self.request.get() == request
            && self.next.borrow().as_ref().is_some_and(|n| n.name == name && n.short.is_none())
    }
    fn remember(&self, name: String, song: Track, request: u64) {
        // The ordinary transition can still use this address after preroll was put away.
        if self.request.get() == request {
            self.found.replace(Some((name, song, std::time::Instant::now())));
        }
    }
    fn discard_address(&self, name: &str) {
        self.found.borrow_mut().take_if(|(key, _, _)| key == name);
    }
}

/// Where the song is, for `step`. All in milliseconds.
struct Here {
    at: u64,
    len: u64,
    blend: u64,
    /// How long before the blend the next song is loaded.
    lead: u64,
    /// The next song's length reported by the player.
    next: Option<u64>,
    /// The length in the list can rule out a short song before it is opened.
    listed: Option<u64>,
    preroll: Preroll,
}
#[derive(Clone, Copy, PartialEq)]
enum Preroll {
    Waiting,
    Ready,
    Failed,
}
#[derive(Debug, PartialEq)]
enum Step {
    Wait,
    Load,
    /// It begins now and takes that long.
    Blend(u64),
    Failed,
    /// This change is one without a blend.
    Never,
}
fn step(h: &Here) -> Step {
    if h.preroll == Preroll::Failed {
        return Step::Failed;
    }
    // (a short piece between two songs stays whole)
    let short = |len: u64| len < 3 * h.blend;
    if h.blend == 0 || short(h.len) || h.next.or(h.listed).is_some_and(short) {
        return Step::Never;
    }
    let left = h.len.saturating_sub(h.at);
    if left > h.blend + h.lead {
        Step::Wait
    } else if left > h.blend + TICK / 2 {
        Step::Load
    } else if left + 1000 > h.blend {
        match h.preroll {
            // The player can be ready before it can report the length. Give it time so a
            // short piece stays whole.
            Preroll::Ready if h.next.is_some() => Step::Blend(left.min(h.blend)),
            _ => Step::Wait,
        }
    } else {
        // (a jump into the last seconds)
        Step::Never
    }
}
/// The name of a song whose sound Soranix plays itself, from a file or an address. `free`:
/// Spotify's songs come from YouTube Music. `video`: YouTube's come with their picture.
fn plain(t: &Track, free: bool, video: bool) -> Option<String> {
    let own = match t.service {
        SP => free && !t.episode(),
        3 | 4 | RN => false,
        YT => !video && !t.exact_video,
        _ => !t.live(),
    };
    t.key().filter(|_| own)
}
fn file(t: &Track) -> bool {
    t.service == 0 && t.uri.scheme() == "file"
}

impl App {
    /// Four times a second while a song plays.
    pub(super) fn blend_tick(self: &Rc<Self>) {
        let finished = {
            let p = self.p.borrow();
            p.fading.as_ref().is_some_and(|old| old.faded(p.a.time().0.saturating_sub(FADE_AHEAD)))
        };
        if finished {
            let old = self.p.borrow_mut().fading.take();
            drop(old)
        }
        let blend = u64::from(self.cfg.borrow().blend) * 1000;
        let Some((next, name, at, len, both)) = self.blend_pair(blend) else {
            self.p.borrow().a.follow_with(None);
            return self.blend.forget();
        };
        let (learned, preroll) = {
            let ready = self.blend.next.borrow();
            let pending = ready.as_ref().filter(|n| n.name == name);
            let song = pending.and_then(|n| n.ready.as_ref());
            let told = song.and_then(|(_, a)| a.confirmed_time().1).map(|len| len / 1_000_000);
            let learned = told.filter(|len| *len > 0).or_else(|| pending.and_then(|n| n.short));
            let preroll = match song {
                Some((_, a)) if a.failed() => Preroll::Failed,
                Some((_, a)) if a.prerolled() => Preroll::Ready,
                _ => Preroll::Waiting,
            };
            (learned, preroll)
        };
        let lead = if both { 4000 } else { 8000 };
        let listed = Some(next.dur).filter(|d| *d > 0);
        let what = step(&Here { at, len, blend, lead, next: learned, listed, preroll });
        // Without a blend the next file can still follow without a gap.
        let gapless = both && what == Step::Never && len > 1000 && at > 0;
        self.p.borrow().a.follow_with(Some(next.uri.as_str()).filter(|_| gapless));
        match what {
            // (a moment more, so a small jump back doesn't load it again)
            Step::Wait if len.saturating_sub(at) > blend + lead + 2000 => self.blend.forget(),
            Step::Wait => {}
            Step::Load => self.blend_load(next, name),
            Step::Blend(time) => self.blend_begin(&name, time),
            Step::Failed => {
                // Keep this attempt on record so a later tick doesn't load it again.
                if let Some(next) = self.blend.next.borrow_mut().as_mut() {
                    next.ready.take();
                }
                self.blend.discard_address(&name);
            }
            Step::Never if blend > 0 && learned.is_some_and(|len| len < blend * 3) => {
                // An unknown length can turn out to be short once the stream is ready. Remember
                // it so the next clock tick doesn't reopen the stream just to find that out again.
                self.blend.next.replace(Some(Next { name, ready: None, short: learned }));
            }
            Step::Never => self.blend.forget(),
        }
    }
    /// The song that comes next, its name, where the current one is and how long it takes
    /// (milliseconds), and whether both are files. None: it is not near its end, or one of them
    /// isn't played by Soranix itself.
    fn blend_pair(&self, blend: u64) -> Option<(Track, String, u64, u64, bool)> {
        let p = self.p.borrow();
        if p.a.state != State::Playing
            || p.a.is_live()
            || p.external.is_some()
            || p.librespot_clock.is_some()
            || p.fading.is_some()
        {
            return None;
        }
        let (at, len) = p.a.transition_time()?;
        let (at, len) = (at / 1_000_000, len / 1_000_000);
        if len == 0 || len.saturating_sub(at) > blend + 20_000 {
            return None;
        }
        if self.sleeps_after_this()
            || self.now.movie.borrow().is_some()
            || self.yt_recovery.get().is_some()
            || self.yt_seek.get().is_some()
            || self.catalog.has_connect_device()
        {
            return None;
        }
        let (free, video) = (self.spotify_is_free_mode(), self.wants_video());
        let (now, next) = (p.queue.current()?, p.queue.follows()?);
        plain(now, free, video)?;
        let name = plain(next, free, video)?;
        Some((next.clone(), name, at, len, file(now) && file(next)))
    }
    /// The song's address, when it was found ahead for a blend.
    pub(super) fn found_ahead(&self, t: &Track) -> Option<(Track, url::Url)> {
        let mut found = self.blend.found.borrow_mut();
        let mine = |f: &(String, Track, std::time::Instant)| {
            !t.exact_video && t.key().as_ref() == Some(&f.0) && f.2.elapsed() < FRESH
        };
        if !found.as_ref().is_some_and(mine) {
            return None;
        }
        found.take().map(|(_, t, _)| (t.clone(), t.uri))
    }
    /// Finds the next song's address and loads it, silently. Once for each change of song.
    fn blend_load(self: &Rc<Self>, next: Track, name: String) {
        if self.blend.next.borrow().as_ref().is_some_and(|n| n.name == name && n.short.is_none()) {
            return;
        }
        let request = self.blend.start(name.clone());
        // The same song once more has its address already.
        let again = {
            let p = self.p.borrow();
            p.queue.current().filter(|now| now.key() == next.key()).and_then(|now| {
                let mut now = now.clone();
                now.uri = p.a.uri().parse().ok()?;
                Some(now)
            })
        };
        if let Some(t) = again.or_else(|| Some(next.clone()).filter(file)) {
            return self.blend_ready(t, name, request);
        }
        if let Some((t, _)) = self.found_ahead(&next) {
            self.blend.remember(name.clone(), t.clone(), request);
            return self.blend_ready(t, name, request);
        }
        let (a, s, id) = (self.clone(), self.services.clone(), self.play_id.get());
        let kept = self.kept_song(&next);
        let known = self.matched(&next.id).filter(|_| next.service == SP);
        self.services.task(
            async move {
                let mut t = next;
                if let Some((mut song, file)) = kept {
                    song.uri = file;
                    return Some((song, None));
                }
                if t.service == SP {
                    let (video, url) = catalog::sound_for(&t, known).await.ok()?;
                    t.uri = url;
                    return Some((t, Some(video)));
                }
                t.uri = s.resolve(&mut t).await.ok()?;
                Some((t, None))
            },
            move |found| {
                // (nothing found: the change is as ever, and says why)
                let Some((t, video)) = found else { return };
                if let Some(video) = video {
                    a.keep_match(t.id.clone(), video)
                }
                if a.play_id.get() == id {
                    a.blend.remember(name.clone(), t.clone(), request);
                    a.blend_ready(t, name, request)
                }
            },
        );
    }
    fn blend_ready(self: &Rc<Self>, t: Track, name: String, request: u64) {
        if !self.blend.waiting_for(&name, request) {
            return;
        }
        let (a, id) = (self.clone(), self.play_id.get());
        self.chosen_sink(move |sink| {
            // Changing outputs can start a new preroll for the same song during this lookup.
            if a.play_id.get() != id || !a.blend.waiting_for(&name, request) {
                return;
            }
            let mut next = a.blend.next.borrow_mut();
            let Some(next) = next.as_mut() else { return };
            let p = a.p.borrow();
            let Ok(mut new) = p.a.beside() else { return };
            new.choose_sink(sink);
            if let (Ok(mut to), Ok(from)) = (new.tone.lock(), p.a.tone.lock()) {
                *to = *from
            }
            new.volume(p.vol * p.attenuation);
            let fade = u64::from(a.cfg.borrow().blend) * 1_000_000_000;
            if new.get_ready(t.uri.as_str(), fade).is_ok() {
                next.ready = Some((t, new))
            } else {
                a.blend.discard_address(&name);
            }
        })
    }
    /// The next song begins, and the current one goes out. When that song isn't there yet, the
    /// current one plays to its end.
    fn blend_begin(self: &Rc<Self>, name: &str, time: u64) {
        let next = self.blend.next.borrow_mut().take_if(|n| {
            n.name == name && n.ready.as_ref().is_some_and(|(_, a)| a.prerolled() || a.failed())
        });
        let Some((t, mut new)) = next.and_then(|n| n.ready) else {
            return;
        };
        // What is on its way to the speakers already stays as it is.
        let time = (time * 1_000_000).saturating_sub(FADE_AHEAD);
        new.fade_in(time);
        if new.play_prerolled().is_err() {
            self.blend.discard_address(name);
            return;
        }
        self.ym_wave_left(true);
        {
            let mut p = self.p.borrow_mut();
            let from = p.a.time().0 + FADE_AHEAD;
            p.a.fade_out(from, time);
            p.a.follow_with(None);
            let old = std::mem::replace(&mut p.a, new);
            p.fading = Some(old)
        }
        self.blend.found.take();
        self.watch_player();
        self.goes_over(t)
    }
    /// The player went over to the next file by itself.
    pub(super) fn file_went_over(self: &Rc<Self>) {
        let Some(uri) = self.p.borrow().a.given() else {
            return;
        };
        let next = {
            let p = self.p.borrow();
            let next = p.queue.follows().filter(|t| file(t) && t.uri.as_str() == uri);
            next.filter(|_| !self.sleeps_after_this()).cloned()
        };
        match next {
            Some(t) => {
                self.p.borrow_mut().a.went_over();
                self.goes_over(t)
            }
            // The list was changed in the last moment, or it is time to sleep.
            None => self.advance(false, true),
        }
    }
    /// The main player has the next song already: everything else follows. (`advance` and `play`
    /// do it for a song that is loaded first.)
    fn goes_over(self: &Rc<Self>, t: Track) {
        self.resume_at.set(None);
        self.p.borrow_mut().queue.advance(false, true);
        self.blend.hands_over.set(true);
        let song = self.open_song();
        self.blend.hands_over.set(false);
        if song.is_none() {
            return;
        }
        self.song_resolved(&t, song.map_or(String::new(), |s| s.id).as_str());
        self.recall_eq(&t);
        self.p.borrow().apply();
        self.began(t)
    }
    /// Only the current song is heard from now on, at its full loudness.
    pub(super) fn end_blend(&self) {
        let old = {
            let mut p = self.p.borrow_mut();
            p.a.no_fade();
            p.fading.take()
        };
        drop(old)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SONG: Here = Here {
        at: 0,
        len: 200_000,
        blend: 6000,
        lead: 8000,
        next: Some(180_000),
        listed: None,
        preroll: Preroll::Ready,
    };

    #[test]
    fn a_displayed_seek_target_does_not_start_a_transition() {
        gst::init().unwrap();
        let player = audio::Audio::new(true).unwrap();
        let requested = (194_000_000_000, 200_000_000_000);
        player.show_jump(requested.0, requested.1);
        assert_eq!(player.time(), requested);
        assert_eq!(player.transition_time(), None);
        assert_eq!(player.time(), requested);
    }

    #[test]
    fn a_paused_sound_replacement_does_not_start_a_transition() {
        gst::init().unwrap();
        let file = audio::signal_file(8, |_| 0);
        let track = Track::file(file.path()).unwrap();
        let mut player = audio::Audio::new(true).unwrap();
        player.load(&track).unwrap();
        player.load_at(track.uri.as_str(), 0, 8_000_000_000).unwrap();
        let (result, state, _) = player.player.state(gst::ClockTime::from_seconds(5));
        result.unwrap();
        assert_eq!(state, State::Paused);
        assert_eq!(player.state, State::Playing);
        assert_eq!(player.confirmed_time().1, Some(8_000_000_000));
        assert_eq!(player.transition_time(), None);
        assert!(player.arrived(0));
        player.player.state(gst::ClockTime::from_seconds(5)).0.unwrap();
        assert_eq!(player.transition_time().map(|(_, len)| len), Some(8_000_000_000));
    }

    #[test]
    fn a_restarted_preroll_ignores_the_previous_output_lookup() {
        let blend = Blend::default();
        let name = "next song";
        let first = blend.start(name.into());
        assert!(blend.waiting_for(name, first));
        blend.forget();
        assert!(!blend.waiting_for(name, first));
        let second = blend.start(name.into());
        assert!(blend.waiting_for(name, second));
        assert!(!blend.waiting_for(name, first));
    }

    #[test]
    fn an_older_blend_lookup_cannot_replace_the_latest_address() {
        let blend = Blend::default();
        let first = blend.start("first".into());
        let second = blend.start("second".into());
        let fresh = Track { title: "Fresh result".into(), ..Track::empty() };
        let stale = Track { title: "Stale result".into(), ..Track::empty() };
        // If preroll timed out, the ordinary transition can still use the address.
        blend.forget();
        blend.remember("second".into(), fresh, second);
        blend.remember("first".into(), stale, first);
        let (name, song, _) = blend.found.take().unwrap();
        assert_eq!((name.as_str(), song.title.as_str()), ("second", "Fresh result"));
    }

    #[test]
    fn a_blend_is_loaded_in_time_and_begins_once() {
        assert_eq!(step(&Here { at: 100_000, ..SONG }), Step::Wait);
        assert_eq!(step(&Here { at: 186_000, ..SONG }), Step::Load);
        // Looked at every quarter of a second, from wherever, it begins when it should. (After
        // that the next song is the current one.)
        for first in 187_000..187_250 {
            let mut looks = (0..).map(|n| step(&Here { at: first + n * TICK, ..SONG }));
            let begins = looks.find(|s| *s != Step::Load).unwrap();
            assert!(matches!(begins, Step::Blend(5875..=6000)), "{first}: {begins:?}");
        }
    }
    #[test]
    fn a_late_preroll_can_still_blend_until_the_window_closes() {
        assert_eq!(step(&Here { at: 194_000, preroll: Preroll::Waiting, ..SONG }), Step::Wait);
        assert_eq!(step(&Here { at: 194_250, preroll: Preroll::Waiting, ..SONG }), Step::Wait);
        assert_eq!(step(&Here { at: 194_500, ..SONG }), Step::Blend(5500));
        assert_eq!(step(&Here { at: 195_000, ..SONG }), Step::Never);
    }
    #[test]
    fn a_crossfade_waits_until_the_next_tracks_length_is_known() {
        assert_eq!(step(&Here { at: 194_000, next: None, ..SONG }), Step::Wait);
        assert_eq!(step(&Here { at: 194_250, next: Some(17_999), ..SONG }), Step::Never);
        assert_eq!(step(&Here { at: 194_250, next: Some(18_000), ..SONG }), Step::Blend(5750));
        assert_eq!(step(&Here { at: 195_000, next: None, ..SONG }), Step::Never);
        assert_eq!(
            step(&Here { at: 194_000, next: None, preroll: Preroll::Failed, ..SONG }),
            Step::Failed,
            "the failed preroll still goes through cleanup"
        );
    }
    #[test]
    fn a_listed_duration_does_not_start_a_crossfade_without_a_measured_length() {
        let next = Here { at: 194_000, next: None, listed: Some(180_000), ..SONG };
        assert_eq!(step(&next), Step::Wait);
        assert_eq!(step(&Here { next: Some(17_999), ..next }), Step::Never);
        assert_eq!(step(&Here { next: Some(18_000), ..next }), Step::Blend(6000));
        assert_eq!(step(&Here { at: 195_000, ..next }), Step::Never);
        assert_eq!(step(&Here { at: 188_000, listed: Some(17_999), ..next }), Step::Never);
    }
    #[test]
    fn a_preroll_failure_is_seen_even_after_the_blend_window() {
        for at in [188_000, 194_000, 195_250] {
            assert_eq!(step(&Here { at, preroll: Preroll::Failed, ..SONG }), Step::Failed);
        }
        let blend = Blend::default();
        let request = blend.start("next".into());
        blend.remember("next".into(), Track::empty(), request);
        blend.discard_address("previous");
        assert!(blend.found.borrow().is_some());
        blend.discard_address("next");
        assert!(blend.found.borrow().is_none());
        assert!(blend.waiting_for("next", request));
    }
    #[test]
    fn off_short_songs_and_a_jump_to_the_end_change_as_ever() {
        for at in [0, 100_000, 190_000, 194_000, 199_000] {
            assert_eq!(step(&Here { at, blend: 0, ..SONG }), Step::Never);
            assert_eq!(step(&Here { at, next: Some(17_000), ..SONG }), Step::Never);
        }
        assert_eq!(step(&Here { at: 5000, len: 17_000, ..SONG }), Step::Never);
        assert_eq!(step(&Here { at: 197_000, ..SONG }), Step::Never);
        // A length that nobody knows yet is no reason.
        assert_eq!(step(&Here { at: 188_000, next: None, ..SONG }), Step::Load);
        // The duration learned at preroll still rules out the blend after the second player goes.
        assert_eq!(
            step(&Here { at: 188_250, next: Some(17_000), preroll: Preroll::Waiting, ..SONG }),
            Step::Never
        );
    }
    #[test]
    fn only_songs_that_soranix_plays_itself_blend() {
        let song = |service, id: &str| Track { service, id: id.into(), kind: "track".into(), dur: 9, ..Track::empty() };
        for service in [1, 2, 5, 6, JF, YM, YT] {
            assert!(plain(&song(service, "x"), false, false).is_some(), "{service}");
        }
        assert!(plain(&song(SP, "x"), true, false).is_some());
        assert!(plain(&song(SP, "x"), false, false).is_none(), "Spotify's own player");
        assert!(plain(&song(3, "x"), true, false).is_none(), "radio");
        assert!(plain(&song(4, "s1"), true, false).is_none(), "TuneIn");
        assert!(plain(&song(YT, "x"), true, true).is_none(), "music video");
        let exact = Track { exact_video: true, ..song(YT, "x") };
        assert!(plain(&exact, true, false).is_none());
        let path = if cfg!(windows) { "C:/a.mp3" } else { "/a.mp3" };
        let own = Track::file(Path::new(path)).unwrap();
        assert!(file(&own) && plain(&own, false, true).is_some());
        assert!(!file(&song(YT, "x")));
        let radio = Track::stream("http://127.0.0.1/live").unwrap();
        assert!(plain(&radio, true, false).is_none(), "a stream of one's own");
    }
    /// The song that blends in is the one that would come anyway.
    #[test]
    fn a_blend_follows_queue_changes_repeat_one_and_the_last_song() {
        let path = |n: &str| Track::file(&Path::new(if cfg!(windows) { "C:/" } else { "/" }).join(n)).unwrap();
        let mut q = Queue::default();
        q.replace(vec![path("1.mp3"), path("2.mp3")]);
        assert_eq!(q.follows().unwrap().title, "2.mp3");
        q.one = true;
        assert_eq!(q.follows().unwrap().title, "1.mp3");
        q.one = false;
        q.select(1);
        assert!(q.follows().is_none(), "the last one plays to its end");
        q.repeat = true;
        assert_eq!(q.follows().unwrap().title, "1.mp3");
        q.play_next(vec![path("3.mp3")]);
        assert_eq!(q.follows().unwrap().title, "3.mp3");
        assert!(q.advance(false, true));
        assert_eq!(q.current().unwrap().title, "3.mp3");
    }
}
