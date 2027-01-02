//! What a Mac expects of an app: a menu bar, and an end when the Dock or the system asks for it.
//! GTK alone makes no menu, and never tells AppKit that the launch is done. Until then AppKit
//! listens to nobody, so "Quit" in the Dock did nothing. And the `soranix://` links of the SoundCloud
//! sign-in: macOS brings them as an event, not on the command line.
use super::*;
use objc2::{
    define_class, msg_send,
    rc::Retained,
    runtime::{AnyObject, NSObject},
    sel, Encoding, MainThreadMarker, MainThreadOnly, RefEncode,
};
use objc2_app_kit::{NSApplication, NSEvent, NSEventModifierFlags, NSEventType, NSMenu, NSMenuItem, NSWorkspace};
use objc2_foundation::{ns_string, NSAppleEventDescriptor, NSAppleEventManager, NSBundle, NSString, NSURL};

type Action = Rc<dyn Fn(&Rc<App>)>;

thread_local! {
    static APP: RefCell<std::rc::Weak<App>> = const { RefCell::new(std::rc::Weak::new()) };
    /// What the menu's items do, by their tag.
    static ACTIONS: RefCell<Vec<Action>> = const { RefCell::new(Vec::new()) };
    static TARGET: RefCell<Option<Retained<Target>>> = const { RefCell::new(None) };
    /// The app that had the `soranix://` links before the sign-in that waits.
    static BEFORE: RefCell<Option<Retained<NSURL>>> = const { RefCell::new(None) };
}

define_class!(
    // SAFETY: NSObject asks nothing of its subclasses, and this one has no Drop.
    #[unsafe(super(NSObject))]
    #[thread_kind = MainThreadOnly]
    #[name = "SoranixMenuTarget"]
    struct Target;

    impl Target {
        #[unsafe(method(pick:))]
        fn pick(&self, item: &NSMenuItem) {
            let action = usize::try_from(item.tag())
                .ok()
                .and_then(|i| ACTIONS.with_borrow(|all| all.get(i).cloned()));
            if let Some(f) = action {
                later(move |a| {
                    // (a question that is open wants its answer first)
                    match asking().last() {
                        Some(d) => d.present(),
                        None => f(a),
                    }
                })
            }
        }
        #[unsafe(method(quit:))]
        fn quit(&self, _: Option<&AnyObject>) {
            later(end)
        }
        /// The Dock, or the system when it shuts down.
        #[unsafe(method(quitEvent:reply:))]
        fn quit_event(&self, _: &AnyObject, _: &AnyObject) {
            later(end)
        }
        /// The browser opened a `soranix://` link.
        #[unsafe(method(linkEvent:reply:))]
        fn link_event(&self, event: &NSAppleEventDescriptor, _: &AnyObject) {
            let what = u32::from_be_bytes(*b"----");
            // SAFETY: takes a keyword, gives a descriptor or nothing.
            let link: Option<Retained<NSAppleEventDescriptor>> =
                unsafe { msg_send![event, paramDescriptorForKeyword: what] };
            let link = link.and_then(|l| l.stringValue()).map(|l| l.to_string());
            if let Some(link) = link.filter(|l| l.starts_with(sc_login::LINKS)) {
                later(move |a| {
                    a.open_args(&[link]);
                })
            }
        }
    }
);

/// Does it when AppKit is done with the menu: an action may open a window that waits.
fn later(f: impl FnOnce(&Rc<App>) + 'static) {
    glib::idle_add_local_once(move || {
        if let Some(a) = APP.with_borrow(|a| a.upgrade()) {
            f(&a)
        }
    });
}
/// The open windows that wait for an answer.
fn asking() -> Vec<gtk::Window> {
    gtk::Window::list_toplevels()
        .into_iter()
        .filter_map(|w| w.downcast::<gtk::Window>().ok())
        .filter(|w| w.is_modal() && w.is_visible())
        .collect()
}
fn end(a: &Rc<App>) {
    // (a dialog that waits would keep the program going)
    for w in asking() {
        if let Ok(d) = w.downcast::<gtk::Dialog>() {
            d.response(gtk::ResponseType::DeleteEvent)
        }
    }
    a.exit()
}

/// What AppKit tells when it is done. Nobody listens here, so there is never one.
#[repr(C)]
struct Done(std::ffi::c_void);
// SAFETY: only used for a pointer to a block, and that one is null.
unsafe impl RefEncode for Done {
    const ENCODING_REF: Encoding = Encoding::Block;
}
/// Another Soranix, like the Electron version, may have the links too: macOS gives them to one app.
fn give_links_to(app: &NSURL) {
    let none: *const Done = std::ptr::null();
    // SAFETY: the types are those of AppKit, and it may have nobody to tell.
    let _: () = unsafe {
        msg_send![
            &NSWorkspace::sharedWorkspace(),
            setDefaultApplicationAtURL: app,
            toOpenURLsWithScheme: ns_string!("soranix"),
            completionHandler: none,
        ]
    };
}
fn has_links() -> Option<Retained<NSURL>> {
    NSWorkspace::sharedWorkspace().URLForApplicationToOpenURL(&*NSURL::URLWithString(ns_string!("soranix://"))?)
}
fn same(a: &NSURL, b: &NSURL) -> bool {
    let place = |u: &NSURL| u.path().map(|p| p.to_string());
    place(a).is_some() && place(a) == place(b)
}
/// `soranix://` links come to this app while a sign-in waits for one, then go where they went before.
pub(super) fn soranix_links(on: bool) -> Result<(), String> {
    let bundle = NSBundle::mainBundle();
    let me = bundle.bundleURL();
    if !on {
        if let Some(before) = BEFORE.take() {
            give_links_to(&before)
        }
        return Ok(());
    }
    // (macOS only knows links from the Info.plist of an app: scripts/build-mac.sh writes it)
    if bundle.objectForInfoDictionaryKey(ns_string!("CFBundleURLTypes")).is_none() {
        return Err("Signing in to SoundCloud needs Soranix.app: the program alone can't get the answer.".into());
    }
    if let Some(other) = has_links().filter(|o| !same(o, &me)) {
        BEFORE.set(Some(other));
    }
    give_links_to(&me);
    Ok(())
}

/// The menu bar while it is made.
struct Bar<'a> {
    app: &'a Rc<App>,
    main: MainThreadMarker,
    target: &'a Target,
    bar: Retained<NSMenu>,
    actions: Vec<Action>,
}
impl Bar<'_> {
    /// (The hints at other keys, like "   (Ctrl+P)", are for the menus inside the windows.)
    fn text(&self, label: &str) -> Retained<NSString> {
        let text = popup::tr(self.app.language(), label);
        NSString::from_str(text.split("   (").next().unwrap_or(&text))
    }
    fn menu(&self, title: &str) -> Retained<NSMenu> {
        let title = self.text(title);
        let menu = NSMenu::initWithTitle(NSMenu::alloc(self.main), &title);
        let holder = NSMenuItem::new(self.main);
        holder.setTitle(&title);
        holder.setSubmenu(Some(&menu));
        self.bar.addItem(&holder);
        menu
    }
    fn line(&self, m: &NSMenu) {
        m.addItem(&NSMenuItem::separatorItem(self.main))
    }
    fn plain(&self, m: &NSMenu, label: &str, key: &str, action: objc2::runtime::Sel) -> Retained<NSMenuItem> {
        // SAFETY: every action given here exists, on `Target` or on NSApplication.
        let item = unsafe {
            NSMenuItem::initWithTitle_action_keyEquivalent(
                NSMenuItem::alloc(self.main),
                &self.text(label),
                Some(action),
                &NSString::from_str(key),
            )
        };
        m.addItem(&item);
        item
    }
    fn item(&mut self, m: &NSMenu, label: &str, key: &str, f: impl Fn(&Rc<App>) + 'static) {
        let item = self.plain(m, label, key, sel!(pick:));
        item.setTag(self.actions.len() as isize);
        // SAFETY: the target lives as long as the program.
        unsafe { item.setTarget(Some(self.target)) };
        self.actions.push(Rc::new(f));
    }
}

/// Makes the menu bar, in the language of the settings.
pub(super) fn menu_bar(a: &Rc<App>) {
    let Some(main) = MainThreadMarker::new() else { return };
    let Some(target) = TARGET.with_borrow(|t| t.clone()) else { return };
    let ns = NSApplication::sharedApplication(main);
    let mut b = Bar { app: a, main, target: &target, bar: NSMenu::new(main), actions: vec![] };

    let m = b.menu("Soranix");
    b.item(&m, "About Soranix", "", |a| a.about());
    b.line(&m);
    b.item(&m, "Settings   (Ctrl+P)", ",", |a| a.settings(Some(true)));
    b.item(&m, "Skin browser...   (Alt+S)", "", |a| a.skin_browser(Some(true)));
    b.line(&m);
    b.plain(&m, "Hide Soranix", "h", sel!(hide:));
    b.plain(&m, "Hide others", "h", sel!(hideOtherApplications:))
        .setKeyEquivalentModifierMask(NSEventModifierFlags::Command | NSEventModifierFlags::Option);
    b.plain(&m, "Show all", "", sel!(unhideAllApplications:));
    b.line(&m);
    let quit = b.plain(&m, "Quit Soranix", "q", sel!(quit:));
    // SAFETY: the target lives as long as the program.
    unsafe { quit.setTarget(Some(&target)) };

    let m = b.menu("File");
    b.item(&m, "Open file(s)...", "o", |a| a.files(false));
    b.item(&m, "Add folder...", "", |a| a.files(true));
    b.line(&m);
    b.item(&m, "Open playlist...", "", |a| a.open_list());
    b.item(&m, "Save playlist...", "s", |a| a.save_list());

    let m = b.menu("Playback");
    b.item(&m, "Play / pause", "", |a| {
        let idle = a.p.borrow().state() == State::Null;
        a.tap(if idle { 1 } else { 2 })
    });
    b.item(&m, "Stop", "", |a| a.tap(3));
    b.item(&m, "Next", "", |a| a.transport(4));
    b.item(&m, "Previous", "", |a| a.transport(0));

    let m = b.menu("Window");
    b.item(&m, "Library", "1", |a| a.windows[3].present());
    b.item(&m, "Playlist", "2", |a| a.toggle(2));
    b.item(&m, "Equalizer window", "3", |a| a.toggle(4));
    b.item(&m, "Visualizer window", "4", |a| a.toggle(5));
    b.item(&m, "Now Playing", "5", |a| {
        if a.windows[6].is_visible() {
            a.toggle(6)
        } else {
            a.lyrics()
        }
    });
    b.item(&m, "Queue window", "6", |a| a.queue_window());
    b.item(&m, "MilkDrop window", "7", |a| a.milkdrop());
    b.line(&m);
    b.item(&m, "Mini mode   (Ctrl+M)", "", |a| a.mini_mode());

    let m = b.menu("Help");
    b.item(&m, "Guide   (F1)", "", |a| a.guide(Some(true)));

    let Bar { bar, actions, .. } = b;
    ACTIONS.set(actions);
    ns.setMainMenu(Some(&bar));
}

/// Gives the menu's shortcuts their turn. GTK takes the keys before AppKit sees them.
unsafe extern "C" fn keys(
    event: *mut gtk::gdk::ffi::GdkXEvent,
    _: *mut gtk::gdk::ffi::GdkEvent,
    _: glib::ffi::gpointer,
) -> gtk::gdk::ffi::GdkFilterReturn {
    // SAFETY: on a Mac, GDK's native event is an NSEvent (or nothing), and it outlives this call.
    let event = unsafe { event.cast::<NSEvent>().as_ref() };
    let taken = event.is_some_and(|e| {
        e.r#type() == NSEventType::KeyDown
            && e.modifierFlags().contains(NSEventModifierFlags::Command)
            && MainThreadMarker::new()
                .and_then(|main| NSApplication::sharedApplication(main).mainMenu())
                .is_some_and(|menu| menu.performKeyEquivalent(e))
    });
    if taken {
        // (after "remove", GDK gives the key to AppKit, and the menu would act twice)
        gtk::gdk::ffi::GDK_FILTER_TRANSLATE
    } else {
        gtk::gdk::ffi::GDK_FILTER_CONTINUE
    }
}

/// Called once, when the windows are there.
pub(super) fn start(a: &Rc<App>) {
    let Some(main) = MainThreadMarker::new() else { return };
    APP.set(Rc::downgrade(a));
    // SAFETY: NSObject's own init.
    let target: Retained<Target> = unsafe { msg_send![Target::alloc(main), init] };
    TARGET.set(Some(target.clone()));
    menu_bar(a);
    NSApplication::sharedApplication(main).finishLaunching();
    // Not AppKit's own way to quit: it ends the program at once, and nothing would be saved.
    let (class, id) = (u32::from_be_bytes(*b"aevt"), u32::from_be_bytes(*b"quit"));
    let link = u32::from_be_bytes(*b"GURL");
    for (action, class, id) in [(sel!(quitEvent:reply:), class, id), (sel!(linkEvent:reply:), link, link)] {
        // SAFETY: both methods take the event and its reply, and the target lives as long as the program.
        let _: () = unsafe {
            msg_send![
                &NSAppleEventManager::sharedAppleEventManager(),
                setEventHandler: &*target,
                andSelector: action,
                forEventClass: class,
                andEventID: id,
            ]
        };
    }
    // SAFETY: no window means every event, and `keys` has the type GDK asks for.
    unsafe { gtk::gdk::ffi::gdk_window_add_filter(std::ptr::null_mut(), Some(keys), std::ptr::null_mut()) };
}
