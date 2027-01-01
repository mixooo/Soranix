//! Roon's library in the library window: albums, artists, playlists, genres, radio and search.
//! Its music has no lasting name and only Roon can play it, so a row is a place in Roon's menus
//! (see `Place`) and never a song of Soranix: it can't end up in a playlist or in Favorites.
use super::*;
use drag::Drop;
use services::RN;
use soranix_core::roon::{Entry, Link, Page, Place, Put, State as Now, What};

/// Kinds of rows, beside "zone".
const LIST: &str = "roon list";
const MUSIC: &str = "roon music";
const RADIO: &str = "roon radio";

/// The kinds of results of a search, with their places.
type Tabs = Rc<Vec<(String, Place)>>;

fn place(t: &Track) -> Option<Place> {
    let ours = t.service == RN && matches!(&*t.kind, LIST | MUSIC | RADIO);
    ours.then(|| serde_json::from_str(&t.id).ok()).flatten()
}
fn written(p: &Place) -> String {
    serde_json::to_string(p).unwrap_or_default()
}
fn row(e: &Entry, page: &Page, now: &Now) -> Track {
    // (the songs of an album have no picture of their own)
    let image = match e.what {
        What::Music if e.image.is_empty() => &page.image,
        _ => &e.image,
    };
    let of_album = e.what == What::Music && !e.sub.is_empty() && !page.image.is_empty();
    Track {
        service: RN,
        id: written(&e.place),
        kind: match e.what {
            What::List => LIST,
            What::Music => MUSIC,
            What::Radio => RADIO,
        }
        .into(),
        title: e.title.clone(),
        artist: e.sub.clone(),
        album: if of_album { page.title.clone() } else { String::new() },
        cover: now.thumb(image),
        ..Track::empty()
    }
}
/// Pictures side by side, for albums, artists and stations; songs and names are a list.
fn as_cards(rows: &[Entry]) -> bool {
    let pictures = rows.iter().filter(|e| e.what != What::Music && !e.image.is_empty()).count();
    pictures * 2 > rows.len()
}
/// The kinds of results: they have a count and no picture.
fn kinds(rows: &[Entry]) -> Vec<(String, Place)> {
    let kind = |e: &&Entry| {
        e.what == What::List && e.image.is_empty() && e.sub.starts_with(|c: char| c.is_ascii_digit())
    };
    rows.iter().filter(kind).map(|e| (e.title.clone(), e.place.clone())).collect()
}

impl App {
    /// A list of the side bar. False: it is none of Roon's.
    pub(super) fn roon_shelf(self: &Rc<Self>, name: &'static str) -> bool {
        let list = match name {
            "Albums" => "albums",
            "Artists" => "artists",
            "Playlists" => "playlists",
            "Genres" => "genres",
            "Live radio" => "internet_radio",
            "Browse Roon" => "browse",
            _ => return false,
        };
        self.roon_open(Place::new(list), name, Some(name), None, None);
        true
    }
    pub(super) fn roon_search(self: &Rc<Self>, words: &str) {
        self.roon_open(Place::search(words), &format!("Search: {words}"), None, None, None)
    }
    /// What is behind a row.
    pub(super) fn roon_enter(self: &Rc<Self>, t: &Track) {
        if let Some(p) = place(t) {
            self.roon_open(p, &t.title, None, None, None)
        }
    }
    /// The page that is shown: its next rows, or all of it anew.
    pub(super) fn roon_again(self: &Rc<Self>, from: Option<usize>) {
        let Some((p, name)) = self.lib.roon_place() else { return };
        if let Ok(p) = serde_json::from_str(&p) {
            self.roon_open(p, &name, self.lib.page_name(), from, None)
        }
    }
    /// `from`: the next rows of the page that is shown. `tabs`: the kinds of results, and which
    /// one this is.
    fn roon_open(
        self: &Rc<Self>,
        place: Place,
        name: &str,
        page: Option<&'static str>,
        from: Option<usize>,
        tabs: Option<(Tabs, usize)>,
    ) {
        if self.services.roon.now().link != Link::On {
            return self.roon_page();
        }
        let l = &self.lib;
        let id = l.request_id();
        // (a page that is loaded again keeps its tabs)
        let same = l.roon_place().is_some_and(|(p, _)| p == written(&place));
        let keep_tabs = same && tabs.is_none() && l.tabs.is_visible();
        if from.is_none() {
            l.show(vec![], name);
            if let Some(page) = page {
                l.label_page(page)
            }
            if keep_tabs {
                l.tabs.show()
            }
        }
        l.is_roon(&written(&place), name, None);
        self.status("Loading…");
        let (a, roon, name) = (self.clone(), self.services.roon.clone(), name.to_owned());
        let zone = self.roon_target().unwrap_or_default();
        let ask = place.clone();
        self.services.task(
            async move { roon.open(&ask, from.unwrap_or(0), &zone).await },
            move |got| {
                if !a.lib.is_current(id) || a.svc() != RN {
                    return;
                }
                let l = &a.lib;
                let got = match got {
                    Ok(got) => got,
                    Err(e) => {
                        // (it can be asked for again)
                        l.is_roon(&written(&place), &name, from.map(|n| n.to_string()));
                        return a.status(&services::explain(&e));
                    }
                };
                let now = a.services.roon.now();
                let mut rows = if from.is_some() { l.rows.borrow().clone() } else { vec![] };
                let cards = if from.is_some() { l.shows_cards() } else { as_cards(&got.rows) };
                rows.extend(got.rows.iter().map(|e| row(e, &got, &now)));
                let empty = rows.is_empty();
                // (some of Roon's rows are left out)
                let count = if got.next.is_some() { got.count } else { rows.len() };
                if cards {
                    a.show_cards(rows, &name, "")
                } else if from.is_some() {
                    l.show_longer(rows, &name)
                } else {
                    l.show(rows, &name)
                }
                if let Some(page) = page {
                    l.label_page(page)
                }
                l.count.set_text(&format!("{count} item{}", if count == 1 { "" } else { "s" }));
                l.is_roon(&written(&place), &name, got.next.map(|n| n.to_string()));
                let tabs = tabs.or_else(|| {
                    let first = place.list == "search" && place.way.is_empty();
                    let kinds = if first { kinds(&got.rows) } else { vec![] };
                    let all = std::iter::once(("All".to_owned(), place.clone()));
                    (!kinds.is_empty()).then(|| (Rc::new(all.chain(kinds).collect()), 0))
                });
                if let Some((tabs, active)) = tabs {
                    a.roon_tabs(tabs, active, name.clone())
                } else if keep_tabs {
                    l.tabs.show()
                }
                match a.roon_target().and_then(|z| now.zone(&z).map(|z| z.name.clone())) {
                    _ if empty => a.status("No results"),
                    Some(zone) => a.status(&format!("Plays in {zone}")),
                    None => a.status(""),
                }
                a.fill_window(l.look())
            },
        );
    }
    fn roon_tabs(self: &Rc<Self>, tabs: Tabs, active: usize, name: String) {
        let a = self.clone();
        let labels = tabs.iter().map(|t| t.0.clone()).collect();
        self.show_tabs(labels, active, move |i| {
            a.roon_open(tabs[i].1.clone(), &name, None, None, Some((tabs.clone(), i)))
        })
    }
    /// Where music from the library plays: the zone that shows, or the one that did last.
    fn roon_target(&self) -> Option<String> {
        let now = self.services.roon.now();
        let last = self.roon_view.zone.borrow().clone();
        let known = [self.roon_here(), Some(last)].into_iter().flatten();
        let mut there = known.filter(|z| now.zone(z).is_some());
        there.next().or_else(|| match &now.zones[..] {
            [only] => Some(only.id.clone()),
            _ => None,
        })
    }
    /// Plays these, or puts them in the zone's queue. Without a zone the user is asked for one.
    fn roon_put(self: &Rc<Self>, places: Vec<Place>, title: &str, how: Put) {
        if let Some(zone) = self.roon_target() {
            return self.roon_put_in(zone, places, title, how);
        }
        let now = self.services.roon.now();
        let mut zones: Vec<_> = now.zones.iter().map(|z| (z.name.clone(), z.id.clone())).collect();
        zones.sort_by_key(|z| z.0.to_lowercase());
        if zones.is_empty() {
            return self.status("Roon has no zone to play in right now");
        }
        self.status("Where should it play?");
        let choice = |(name, id): (String, String)| {
            let (a, places, title) = (self.clone(), places.clone(), title.to_owned());
            let pick: Box<dyn Fn()> = Box::new(move || {
                a.roon_view.zone.replace(id.clone());
                a.roon_put_in(id.clone(), places.clone(), &title, how)
            });
            (name, pick)
        };
        ui::menu(zones.into_iter().map(choice).collect())
    }
    fn roon_put_in(self: &Rc<Self>, zone: String, places: Vec<Place>, title: &str, how: Put) {
        let n = places.len();
        let what = if n == 1 { title.to_owned() } else { format!("{n} items") };
        let name = self.services.roon.now().zone(&zone).map(|z| z.name.clone()).unwrap_or_default();
        self.status("Loading…");
        let (a, roon, to) = (self.clone(), self.services.roon.clone(), zone.clone());
        self.services.task(
            async move {
                for (place, how) in steps(places, how) {
                    roon.put(&place, &to, how).await?
                }
                Ok(())
            },
            move |done: soranix_core::error::CoreResult<()>| {
                if let Err(e) = done {
                    return a.say(&services::explain(&e), 4000);
                }
                let plays = !matches!(how, Put::Next | Put::Last);
                // (with nothing else in the player, the queue it went to can be seen)
                let idle = {
                    let p = a.p.borrow();
                    p.queue.tracks.is_empty() && p.external.is_none()
                };
                if (plays || idle) && a.roon_here().as_ref() != Some(&zone) {
                    a.roon_zone(&zone)
                }
                a.status(&match how {
                    Put::Next => format!("{what} plays next in {name}"),
                    Put::Last => format!("Added {what} to the queue of {name}"),
                    // (a station can be off the air, and Roon does not say so)
                    _ => format!("Starting {what} in {name}"),
                })
            },
        )
    }
    /// Play, Enqueue or a double-click. False: these rows are not from Roon's library.
    pub(super) fn roon_use(self: &Rc<Self>, enqueue: bool) -> bool {
        let how = if enqueue { Put::Last } else { Put::Now };
        let picked = self.lib.selected();
        let zones = |t: &Track| t.service == RN && t.kind == "zone";
        if picked.is_empty() {
            // (all of the album or the playlist that is open)
            if let Some((p, name)) = self.lib.roon_place() {
                if let Ok(p) = serde_json::from_str(&p) {
                    self.roon_put(vec![p], &name, how)
                }
                return true;
            }
            let zones = self.lib.rows.borrow().first().is_some_and(zones);
            if zones {
                self.status("Pick a zone first")
            }
            return zones;
        }
        if picked.iter().all(zones) {
            if enqueue {
                self.status("Pick music from Roon's library, not a zone")
            }
            return enqueue;
        }
        let places: Vec<Place> = picked.iter().filter_map(place).collect();
        if places.is_empty() {
            return false;
        }
        if let ([one], false) = (&picked[..], enqueue) {
            if one.kind == LIST {
                self.remember_view();
                self.roon_enter(one);
                return true;
            }
        }
        self.roon_put(places, &picked[0].title, how);
        true
    }
    /// The menu of what is picked. False: it is not from Roon's library.
    pub(super) fn roon_more(self: &Rc<Self>, picked: &[Track]) -> bool {
        let places: Vec<Place> = picked.iter().filter_map(place).collect();
        let Some(first) = picked.first().filter(|_| !places.is_empty()) else {
            return self.lib.rows.borrow().first().is_none_or(|t| t.service == RN);
        };
        let mut items: ui::Actions = vec![];
        if first.kind == LIST && picked.len() == 1 {
            let a = self.clone();
            items.push(("Open".into(), Box::new(move || _ = a.roon_use(false))))
        }
        let all = [
            ("Play", Put::Now),
            ("Shuffle", Put::Shuffled),
            ("Play next", Put::Next),
            ("Add to queue", Put::Last),
            ("Start radio", Put::Radio),
        ];
        // (a station can only be played, and several things can't all be shuffled)
        let radio = picked.iter().any(|t| t.kind == RADIO);
        let several = places.len() > 1;
        for (label, how) in all {
            let fits = match how {
                Put::Now => true,
                Put::Next | Put::Last => !radio,
                Put::Shuffled => !radio && !several && first.artist.is_empty() | (first.kind == LIST),
                Put::Radio => !radio && !several,
            };
            if fits {
                let (a, places, title) = (self.clone(), places.clone(), first.title.clone());
                items.push((label.into(), Box::new(move || a.roon_put(places.clone(), &title, how))))
            }
        }
        ui::menu(items);
        true
    }
    /// Something from Roon's library was dragged. False: it wasn't from there.
    pub(super) fn roon_drop(self: &Rc<Self>, to: &Drop) -> bool {
        let picked = self.lib.selected();
        let places: Vec<Place> = picked.iter().filter_map(place).collect();
        if places.is_empty() {
            return false;
        }
        if matches!(to, Drop::Playlist(_)) && self.p.borrow().roon_list() {
            self.roon_put(places, &picked[0].title, Put::Last)
        } else {
            self.status("Music from Roon only plays in Roon: it can't be put in there")
        }
        true
    }
}
/// Several things, in the order they were picked.
fn steps(places: Vec<Place>, how: Put) -> Vec<(Place, Put)> {
    let mut all: Vec<_> = places.into_iter().map(|p| (p, how)).collect();
    match how {
        // (each one goes in front of the last)
        Put::Next => all.reverse(),
        Put::Now => all.iter_mut().skip(1).for_each(|s| s.1 = Put::Last),
        _ => {}
    }
    all
}

#[cfg(test)]
mod tests {
    use super::*;
    fn entry(what: What, title: &str, sub: &str, image: &str) -> Entry {
        let mut place = Place::new("albums");
        place.way.push(soranix_core::roon::Step { at: 3, title: title.into(), sub: sub.into() });
        Entry { place, what, title: title.into(), sub: sub.into(), image: image.into() }
    }
    #[test]
    fn a_row_leads_back_to_its_place_and_is_no_song() {
        let e = entry(What::Music, "1. One", "Band", "");
        let page = Page { title: "Album".into(), image: "pic".into(), ..Page::default() };
        let t = row(&e, &page, &Now::default());
        assert_eq!(place(&t), Some(e.place));
        assert_eq!((&*t.artist, &*t.album), ("Band", "Album"));
        // Nothing takes it for a song that Soranix could play or keep.
        assert_ne!(t.kind, "track");
        assert_eq!(place(&Track { kind: "zone".into(), ..t }), None);
        assert_eq!(place(&Track::empty()), None);
    }
    #[test]
    fn pages_look_like_what_they_hold() {
        let album = entry(What::List, "A", "Band", "pic");
        let song = entry(What::Music, "S", "Band", "pic");
        let play = entry(What::Music, "Play Artist", "", "");
        let genre = entry(What::List, "Jazz", "2 Artists, 3 Albums", "");
        assert!(as_cards(&[play.clone(), album.clone(), album.clone()]));
        assert!(!as_cards(&[play, song.clone(), song.clone()]));
        assert!(!as_cards(std::slice::from_ref(&genre)) && !as_cards(&[]));
        // The best hit of a search is no kind of result.
        let found = [album, entry(What::List, "Tracks", "18 Results", ""), song];
        assert_eq!(kinds(&found).iter().map(|k| &*k.0).collect::<Vec<_>>(), ["Tracks"]);
    }
    #[test]
    fn several_things_keep_their_order() {
        let p = |n: &str| Place::new(n);
        let order = |how| steps(vec![p("a"), p("b")], how).into_iter().map(|s| (s.0.list, s.1)).collect::<Vec<_>>();
        assert_eq!(order(Put::Now), [("a".into(), Put::Now), ("b".into(), Put::Last)]);
        assert_eq!(order(Put::Next), [("b".into(), Put::Next), ("a".into(), Put::Next)]);
        assert_eq!(order(Put::Last), [("a".into(), Put::Last), ("b".into(), Put::Last)]);
    }
}
