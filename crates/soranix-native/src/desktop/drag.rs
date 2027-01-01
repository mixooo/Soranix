//! Drag songs: up and down in the playlist, and from the library to the playlist or to a mixed
//! playlist in the side bar. The pointer is followed directly, the same way on every system.
use super::*;
use gtk::gdk;

/// A press on a song that may become a drag.
pub(super) struct Drag {
    start: (f64, f64),
    row: usize,
    version: u64,
    /// Moved far enough to be one.
    on: bool,
    /// The press was on one of several picked songs: they stay picked until it is let go.
    several: bool,
}

impl Drag {
    fn row(&self, version: u64) -> Option<usize> {
        // A list can change while the pointer is held down.
        (self.version == version).then_some(self.row)
    }
}

fn cancel_drag(drag: &mut Option<Drag>, held: bool, version: u64) -> Option<Drag> {
    drag.take_if(|d| !held || d.row(version).is_none())
}

fn release_drag(drag: &mut Option<Drag>, button: u32) -> Option<Drag> {
    drag.take_if(|_| button == 1)
}

#[test]
fn releasing_another_button_keeps_the_primary_drag() {
    let mut drag = Some(Drag { start: (0., 0.), row: 1, version: 3, on: true, several: true });
    assert!(release_drag(&mut drag, 2).is_none());
    assert_eq!(release_drag(&mut drag, 1).map(|d| d.row), Some(1));
    assert!(drag.is_none());
}

#[test]
fn moving_without_the_primary_button_cancels_a_lost_drag() {
    for on in [false, true] {
        let mut drag = Some(Drag { start: (0., 0.), row: 1, version: 3, on, several: true });
        assert!(cancel_drag(&mut drag, true, 3).is_none());
        assert_eq!(cancel_drag(&mut drag, false, 3).map(|d| d.on), Some(on));
        assert!(drag.is_none());
    }
}

#[test]
fn a_drag_cannot_move_a_different_row_after_the_playlist_changes() {
    let song = |title: &str| Track { title: title.into(), ..Track::empty() };
    let mut q = Queue::default();
    q.replace(vec![song("First"), song("Second"), song("Third")]);
    let drag = Drag { start: (0., 0.), row: 1, version: q.version, on: true, several: false };
    assert_eq!(drag.row(q.version), Some(1));
    assert!(q.advance(false, true));
    assert_eq!(drag.row(q.version), Some(1));
    q.remove(&[0]);
    assert_eq!(q.tracks[1].title, "Third");
    assert_eq!(drag.row(q.version), None);
}
/// The songs that are dragged, as a small label beside the pointer.
#[derive(Default)]
pub(super) struct Label(std::cell::OnceCell<(gtk::Window, gtk::Label)>);
impl Label {
    fn parts(&self) -> &(gtk::Window, gtk::Label) {
        self.0.get_or_init(|| {
            let w = gtk::Window::new(gtk::WindowType::Popup);
            w.set_widget_name("dragged");
            w.set_accept_focus(false);
            w.set_keep_above(true);
            w.set_resizable(false);
            let l = gtk::Label::new(None);
            l.set_ellipsize(gtk::pango::EllipsizeMode::End);
            l.set_max_width_chars(48);
            l.show();
            w.add(&l);
            (w, l)
        })
    }
    fn say(&self, text: &str) {
        self.parts().1.set_text(text)
    }
    fn at(&self, (x, y): (f64, f64)) {
        let (w, _) = self.parts();
        // (Wayland doesn't let a window choose its place)
        if w.display().type_().name().contains("Wayland") {
            return;
        }
        w.move_(x as i32 + 14, y as i32 + 12);
        if !w.is_visible() {
            w.show();
            w.set_opacity(0.88)
        }
    }
    fn hide(&self) {
        if let Some((w, _)) = self.0.get() {
            w.hide()
        }
    }
}
/// What is dragged: the song, or how many.
fn dragged(rows: &[usize], all: &[Track]) -> String {
    match rows {
        [one] => match all.get(*one) {
            Some(t) if t.artist.is_empty() => t.title.clone(),
            Some(t) => format!("{} • {}", t.title, t.artist),
            None => String::new(),
        },
        _ => format!("{} songs", rows.len()),
    }
}
pub(super) enum Drop {
    /// Between the songs of the playlist, before this row.
    Playlist(usize),
    Mix(String),
    /// Between the songs of the library's list: a playlist of the user's at a service.
    List(usize),
    /// Another such playlist in the side bar: its id and name.
    Own(String, String),
}
/// Where a widget is on the screen.
fn area(w: &impl IsA<gtk::Widget>) -> Option<gdk::Rectangle> {
    if !w.is_mapped() {
        return None;
    }
    let top = w.toplevel()?;
    let (_, x0, y0) = top.window()?.origin();
    let (x, y) = w.translate_coordinates(&top, 0, 0)?;
    let size = w.allocation();
    Some(gdk::Rectangle::new(
        x0 + x,
        y0 + y,
        size.width(),
        size.height(),
    ))
}
/// The place of an event of a list on the screen. (Asking the event itself fails on Wayland.)
fn on_screen(tree: &gtk::TreeView, (x, y): (f64, f64)) -> (f64, f64) {
    let (_, x0, y0) = tree.bin_window().map_or((0, 0, 0), |w| w.origin());
    (x0 as f64 + x, y0 as f64 + y)
}
fn inside(r: &gdk::Rectangle, (x, y): (f64, f64)) -> bool {
    let (x, y) = (x as i32, y as i32);
    (r.x()..r.x() + r.width()).contains(&x) && (r.y()..r.y() + r.height()).contains(&y)
}
/// The row of a list that songs let go at this place of the screen would go in front of.
fn row_at(list: &Table, at: (f64, f64), rows: usize) -> Option<usize> {
    use gtk::TreeViewDropPosition::{Before, IntoOrBefore};
    let r = area(&list.tree).filter(|r| inside(r, at))?;
    let (x, y) = (at.0 as i32 - r.x(), at.1 as i32 - r.y());
    Some(match list.tree.dest_row_at_pos(x, y) {
        Some((Some(path), side)) => {
            if let Some(row) = path
                .indices()
                .first()
                .copied()
                .and_then(|i| usize::try_from(i).ok())
            {
                row + usize::from(!matches!(side, Before | IntoOrBefore))
            } else {
                rows
            }
        }
        _ => rows,
    })
}
#[test]
#[ignore = "uses GTK's display backend to render offscreen"]
fn dropping_into_an_inset_list_uses_the_row_under_the_pointer() {
    gtk::init().unwrap();
    let list = Table::new(true);
    list.tree.set_margin_top(32);
    let songs = (1..=4).map(|n| Track { title: format!("Song {n}"), ..Track::empty() });
    list.fill(&songs.collect::<Vec<_>>());
    let window = gtk::OffscreenWindow::new();
    window.set_default_size(480, 240);
    window.add(&list.scroll);
    window.show_all();
    window.check_resize();
    while gtk::events_pending() {
        gtk::main_iteration_do(false);
    }
    let path = gtk::TreePath::from_indicesv(&[1]);
    let row = list.tree.background_area(Some(&path), gtk::TreeViewColumn::NONE);
    assert!(row.height() > 0);
    let before = on_screen(&list.tree, (40., f64::from(row.y() + 1)));
    let after = on_screen(&list.tree, (40., f64::from(row.y() + row.height() - 2)));
    assert_eq!(row_at(&list, before, 4), Some(1));
    assert_eq!(row_at(&list, after, 4), Some(2));
}
/// A line before this row of a list, or none.
fn line_at(tree: &gtk::TreeView, row: Option<usize>, rows: usize) {
    use gtk::TreeViewDropPosition::{After, Before};
    let Some(row) = row.filter(|_| rows > 0) else {
        return tree.set_drag_dest_row(None, Before);
    };
    let path = gtk::TreePath::from_indicesv(&[row.min(rows - 1) as i32]);
    let side = if row >= rows { After } else { Before };
    tree.set_drag_dest_row(Some(&path), side)
}
impl App {
    fn drag_version(&self, library: bool) -> u64 {
        if library { self.lib.rows_version() } else { self.p.borrow().queue.version }
    }

    /// Let songs of a list be dragged.
    pub(super) fn drag_from(self: &Rc<Self>, table: &Table, library: bool) {
        let tree = &table.tree;
        let picking = Rc::new(Cell::new(true));
        let free = picking.clone();
        tree.selection()
            .set_select_function(Some(Box::new(move |_, _, _, _| free.get())));
        let (a, free) = (Rc::downgrade(self), picking.clone());
        tree.connect_button_press_event(move |tree, e| {
            use gdk::ModifierType as Mod;
            let Some(a) = a.upgrade() else {
                return glib::Propagation::Proceed;
            };
            if a.pulled.take().is_some_and(|d| d.on) {
                a.drag_over(tree)
            }
            free.set(true);
            let (x, y) = e.position();
            let plain = !e.state().intersects(Mod::CONTROL_MASK | Mod::SHIFT_MASK);
            let here = tree.bin_window() == e.window();
            let row = tree.path_at_pos(x as i32, y as i32).and_then(|p| p.0);
            if let Some(path) = row.filter(|_| here && plain && e.button() == 1) {
                let table = if library { &a.lib.table } else { &a.playlist };
                if let Some(row) = table.row_index(&path) {
                    let picks = tree.selection();
                    let single = e.event_type() == gdk::EventType::ButtonPress;
                    let several =
                        single && picks.path_is_selected(&path) && picks.count_selected_rows() > 1;
                    free.set(!several);
                    a.pulled.replace(Some(Drag {
                        start: on_screen(tree, e.position()),
                        row,
                        version: a.drag_version(library),
                        on: false,
                        several,
                    }));
                }
            }
            glib::Propagation::Proceed
        });
        let (a, free) = (Rc::downgrade(self), picking.clone());
        tree.connect_motion_notify_event(move |tree, e| {
            let Some(a) = a.upgrade() else {
                return glib::Propagation::Proceed;
            };
            let at = on_screen(tree, e.position());
            let mut begins = None;
            {
                let mut drag = a.pulled.borrow_mut();
                let held = e.state().contains(gdk::ModifierType::BUTTON1_MASK);
                if let Some(old) = cancel_drag(&mut drag, held, a.drag_version(library)) {
                    drop(drag);
                    free.set(true);
                    if old.on {
                        a.drag_over(tree);
                    }
                    return if held { glib::Propagation::Stop } else { glib::Propagation::Proceed };
                }
                let Some(d) = drag.as_mut() else {
                    return glib::Propagation::Proceed;
                };
                if !d.on && (at.0 - d.start.0).abs().max((at.1 - d.start.1).abs()) < 5. {
                    return glib::Propagation::Stop;
                }
                if !d.on {
                    d.on = true;
                    begins = Some(d.row);
                    let hand = gdk::Cursor::from_name(&tree.display(), "grabbing");
                    if let Some(w) = tree.bin_window() {
                        w.set_cursor(hand.as_ref())
                    }
                }
            }
            if let Some(row) = begins {
                a.pulled_label.say(&a.dragged_songs(row, library))
            }
            a.pulled_label.at(at);
            a.scroll_list(at, library);
            a.drop_line(a.drop_at(at, library).as_ref());
            glib::Propagation::Stop
        });
        let a = Rc::downgrade(self);
        tree.connect_button_release_event(move |tree, e| {
            let Some(a) = a.upgrade() else {
                return glib::Propagation::Proceed;
            };
            if e.button() == 1 {
                picking.set(true);
            }
            let Some(d) = release_drag(&mut a.pulled.borrow_mut(), e.button()) else {
                return glib::Propagation::Proceed;
            };
            if d.on {
                a.drag_over(tree);
            }
            let Some(row) = d.row(a.drag_version(library)) else {
                return glib::Propagation::Stop;
            };
            if !d.on {
                let table = if library { &a.lib.table } else { &a.playlist };
                if let Some(path) = d.several.then(|| table.row_path(row)).flatten() {
                    // Only a click: now this song is the one picked.
                    tree.selection().unselect_all();
                    tree.selection().select_path(&path)
                }
                return glib::Propagation::Proceed;
            }
            match a.drop_at(on_screen(tree, e.position()), library) {
                Some(to) => a.drop_songs(row, to, library),
                None if library && a.lib.sorted.get() && a.over_list(on_screen(tree, e.position())) => {
                    a.status("The list is sorted. Open the playlist again to move its songs.")
                }
                None => {}
            }
            glib::Propagation::Stop
        });
    }
    fn dragged_songs(&self, row: usize, library: bool) -> String {
        let list = if library { &self.lib.table } else { &self.playlist };
        let mut rows = list.selected();
        if !rows.contains(&row) {
            rows = vec![row]
        }
        if library {
            dragged(&rows, &self.lib.rows.borrow())
        } else {
            dragged(&rows, &self.p.borrow().queue.tracks)
        }
    }
    fn drag_over(&self, tree: &gtk::TreeView) {
        self.pulled_label.hide();
        if let Some(w) = tree.bin_window() {
            w.set_cursor(None)
        }
        self.drop_line(None)
    }
    fn drop_at(&self, at: (f64, f64), library: bool) -> Option<Drop> {
        if library {
            // (what is scrolled out of the side bar is not there)
            let side = self.lib.side.parent().and_then(|w| area(&w));
            let hit = |b: &gtk::Button| {
                side.is_some_and(|s| inside(&s, at)) && area(b).is_some_and(|r| inside(&r, at))
            };
            if let Some(m) = self.lib.mixes.borrow().iter().find(|m| hit(&m.0)) {
                return Some(Drop::Mix(m.1.clone()));
            }
            if let Some(p) = self.lib.own_lists.borrow().iter().find(|p| hit(&p.0)) {
                return Some(Drop::Own(p.1.clone(), p.2.clone()));
            }
            if self.open_to_move().is_some() {
                let rows = self.lib.rows.borrow().len();
                if let Some(row) = row_at(&self.lib.table, at, rows) {
                    return Some(Drop::List(row));
                }
            }
        }
        let rows = self.p.borrow().queue.tracks.len();
        row_at(&self.playlist, at, rows).map(Drop::Playlist)
    }
    /// On a playlist that could be changed, if it were in its own order?
    fn over_list(&self, at: (f64, f64)) -> bool {
        self.lib.sorted.replace(false)
            && {
                let own = self.open_to_move().is_some();
                self.lib.sorted.set(true);
                own && area(&self.lib.table.scroll).is_some_and(|r| inside(&r, at))
            }
    }
    /// Show where the songs would go.
    fn drop_line(&self, to: Option<&Drop>) {
        let row = match to {
            Some(Drop::Playlist(row)) => Some(*row),
            _ => None,
        };
        let rows = self.p.borrow().queue.tracks.len();
        line_at(&self.playlist.tree, row, rows);
        let row = match to {
            Some(Drop::List(row)) => Some(*row),
            _ => None,
        };
        line_at(&self.lib.table.tree, row, self.lib.rows.borrow().len());
        let light = |b: &gtk::Button, on: bool| {
            if on {
                b.set_state_flags(gtk::StateFlags::PRELIGHT, false)
            } else if self.pulled.borrow().is_some() || to.is_none() {
                b.unset_state_flags(gtk::StateFlags::PRELIGHT)
            }
        };
        for (b, name) in &*self.lib.mixes.borrow() {
            light(b, matches!(to, Some(Drop::Mix(n)) if n == name))
        }
        for (b, id, _) in &*self.lib.own_lists.borrow() {
            light(b, matches!(to, Some(Drop::Own(i, _)) if i == id))
        }
    }
    /// Near the edges of a list it moves along.
    fn scroll_list(&self, at: (f64, f64), library: bool) {
        let place = |t: &Table| area(&t.scroll).filter(|r| inside(r, at));
        let (list, r) = if let Some(r) = place(&self.playlist) {
            (&self.playlist, r)
        } else if let Some(r) = place(&self.lib.table).filter(|_| library) {
            (&self.lib.table, r)
        } else {
            return;
        };
        let y = at.1 as i32 - r.y();
        let by = match () {
            _ if y < 14 => -10.,
            _ if y > r.height() - 14 => 10.,
            _ => return,
        };
        let adj = list.scroll.vadjustment();
        adj.set_value((adj.value() + by).clamp(0., (adj.upper() - adj.page_size()).max(0.)))
    }
    fn drop_songs(self: &Rc<Self>, row: usize, to: Drop, library: bool) {
        if !library {
            let Drop::Playlist(before) = to else {
                return;
            };
            if self.roon_keeps() {
                return;
            }
            let mut rows = self.playlist.selected();
            if !rows.contains(&row) {
                rows = vec![row]
            }
            self.move_playlist_rows(&rows, before);
            return;
        }
        if let Drop::List(before) = to {
            let mut rows = self.lib.table.selected();
            if !rows.contains(&row) {
                rows = vec![row]
            }
            return self.move_in_list(&rows, before);
        }
        if self.roon_drop(&to) {
            return;
        }
        let songs: Vec<Track> = self
            .lib
            .selected()
            .into_iter()
            .filter(|t| t.kind == "track")
            .collect();
        let n = songs.len();
        if n == 0 {
            self.status("Only songs can be dragged. Open it first.");
            return;
        }
        let s = if n == 1 { "" } else { "S" };
        match to {
            Drop::List(_) => {}
            Drop::Own(id, name) => {
                let svc = self.svc();
                if songs.iter().any(|t| t.service != svc) {
                    let name = NAMES.get(svc).copied().unwrap_or("");
                    self.status(&format!("Only songs from {name} can go in there"));
                    return;
                }
                let ids: Vec<&String> = songs.iter().map(|t| &t.id).collect();
                self.act(
                    "addToPlaylist",
                    vec![json!(id), json!(ids)],
                    format!("Added to {name}"),
                    None,
                )
            }
            Drop::Mix(name) => {
                self.add_to_mix(&name, &songs);
                self.flash(&format!("ADDED {n} SONG{s} TO {name}"), 1800)
            }
            Drop::Playlist(before) => {
                {
                    let mut p = self.p.borrow_mut();
                    let q = &mut p.queue;
                    let old = q.tracks.len();
                    q.append(songs);
                    q.move_rows(&(old..old + n).collect::<Vec<_>>(), before);
                }
                self.refresh_queue();
                self.playlist.select_rows(before..before + n);
                self.flash(&format!("ADDED {n} SONG{s} TO THE PLAYLIST"), 1800)
            }
        }
    }
    pub(super) fn move_playlist_rows(&self, rows: &[usize], before: usize) -> usize {
        let moved = self.p.borrow_mut().queue.move_rows(rows, before);
        self.refresh_queue();
        self.playlist.select_rows(moved.clone());
        moved.start
    }
}
