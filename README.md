# Qetra

GTK4 and libadwaita for Clojure on the JVM, over
[java-gi](https://java-gi.org). The name is Qeṭra, Aramaic for "knot".

Qetra is a thin layer. You call java-gi directly, through Clojure's Java
interop, with java-gi's names and docs. Qetra adds what interop cannot do
cleanly: GObject classes defined in Clojure, actions declared as data,
properties by keyword, and helpers where callbacks and interop get awkward.
It generates no wrapper functions (see "Why no wrappers").

Qetra is a sibling of [Tapi](https://github.com/binary-carrots/Tapi) (Ṭapi,
"attach"), which binds GTK to Clojure on Jolt. They share no code and are not
API-compatible: Tapi has its own generated API and follows its own runtime.
Tapi is parked until Jolt reaches 1.0 or a stable release.
Where the ideas carry over (`defclass`, actions as data), Qetra reimplements
them for java-gi.

**Status: early.** The design is being worked out. Govar, a feed reader, is
its test bench, shipped as a Flatpak from the start.

Needs JDK 22 or later (tested on 25), Clojure 1.12, GTK 4 and libadwaita.

```
clojure -M:run -m hello           # a button that counts its clicks: java-gi only
clojure -M:run -m counter         # a defclass: a GtkBox subclass with atom-backed properties, on Adw
clojure -M:run -m counters        # class actions, a subclass of a Clojure class, app actions, accels
clojure -M:dev -m counters-check  # drives counters by its actions and prints the state
clojure -M:dev -m template-check  # :type-name, :implements ListModel, a template with children and handlers
clojure -M:dev -m gc-check        # instances held only by GLib survive garbage collection
clojure -M:dev -m bench           # Tapi's benchmark operations in java-gi interop
HELLO_SELF_TEST=1 / COUNTER_SELF_TEST=1   click, print, close
dev/startup_bench.sh OUT_DIR [ROUNDS] [NS...]   startup: source, AOT, AppCDS, AOT cache
```

## Using it

Qetra is not on Clojars. Take it from git, pinned to a commit:

```clojure
{:deps {io.github.binary-carrots/qetra
        {:git/url "https://github.com/binary-carrots/qetra.git"
         :git/sha "<commit>"}}}
```

It brings in java-gi's `gtk` and `adw` artifacts. Run with
`--enable-native-access=ALL-UNNAMED`. Only `src` is on the classpath; the
examples come with the `:run` and `:dev` aliases.

## Writing an app

Every app namespace starts with `(set! *warn-on-reflection* true)` and
fixes every warning. Reflection is slow, and it also **breaks callbacks**. When a fn
reaches a callback parameter through a reflective call, Clojure wraps it in
a proxy that sends every interface method to the fn, and java-gi's
`toCallback` with it. The result is an `ArityException` as soon as the
handler is connected. A type hint fixes it. The usual places are `getChild`,
`ListStore.getItem`, `qetra.class/new` (hint the parent class, `^Box`), and
one-argument constructors (`(Label. ^String title)`), because every java-gi
class also has a `(MemorySegment)` constructor.

The rest, briefly (details in [docs/THIN-LAYER.md](docs/THIN-LAYER.md),
section 2):

- **Callbacks:** a fn becomes java-gi's callback interface:
  `(.onClicked b (fn [] ...))`. java-gi's callbacks do not pass the emitter,
  so close over it.
- **A callback that throws** fails silently until `Application.run` returns,
  and then only the last exception comes out. Write java-gi callbacks with
  `qetra.callback/fn`, which prints what they throw:
  `(.onClicked b (cb/fn [] ...))`. A callback returning `boolean` must
  return `true` or `false`, not nil: `(cb/fn :or false [] ... false)`.
- **One-shot sources:** `(GLib/idleAddOnce (cb/fn [] ...))` and
  `(GLib/timeoutAddSecondsOnce 30 (cb/fn [] ...))` run once and return
  nothing, so there is no boolean to get wrong. This is the way to hand
  work back to GTK's thread from a `future`. Keep `idleAdd` and
  `timeoutAdd` for sources that repeat, or that need another priority.
- **Signals by name:** `(.connect entry "search-changed" (fn [] ...))`,
  or with a detail, `(.connect settings "changed::hide-read" (fn [k] ...))`.
  This is `g_signal_connect` as the C docs show it. The fn needs no hint,
  because `connect` takes any object. It gets the signal's arguments
  without the emitter, and its arity must match them. A wrong arity, or a
  throw, is logged at once as a GLib CRITICAL, with the message only and
  no stack trace. Then the next handler runs. java-gi calls the fn by
  reflection on each emission, so prefer `on...` for signals that fire
  often.
- **Flags:** `(EnumSet/of BindingFlags/SYNC_CREATE)`,
  `(EnumSet/noneOf ApplicationFlags)`. A set literal makes the call reflect.
- **Varargs:** `(.run app ^String/1 (into-array String args))`; an array
  of flags too, `^FileTest/1 (into-array FileTest [FileTest/EXISTS])`.
- **Enums:** `Align/CENTER`, `Orientation/HORIZONTAL`.
- **Out parameters:** `(let [w (Out.) h (Out.)] (.getSizeRequest label w h) (.get w))`.
- **nil for an overloaded parameter:** hint a local, as in
  `(let [^TextTagTable t nil] (TextBuffer. t))`.
- **Async results:** `AsyncReadyCallback` gets the result alone, with no
  source object: `(.sendAndReadAsync session msg 0 nil (fn [^AsyncResult r] ...))`.
  A two-argument fn throws, and the throw is swallowed, so nothing seems to
  happen (Govar's first fetch "hung" this way).
- **A constructor whose C function can return NULL** (`soup_message_new`
  for an address it cannot use) still gives a Java object, around NULL,
  with GObject criticals. Check the input first, or use a factory that
  takes parsed input (`Message/fromUri`).
- **A C library with no GIR file** (libxml2): `qetra.ffi`, `deflib` and
  `defc`, over FFM.
- **Template children** are typed by `class/defchildren`, `{:split
  NavigationSplitView ...}`, given to defclass as `:children`: then
  `(class/child self :split)` needs no hint. It must come above the code
  that uses it.
- **Templates:** a handler named in the UI file (`:callbacks`) gets the
  signal's arguments *with* the emitter, then the instance, as in C; a
  java-gi `on...` callback gets them without the emitter.

## Translations

Not yet tried in Qetra. klisi, a java-gi app in Clojure, uses gettext
through java-gi's `org.javagi.util.Intl`, which 1.0 still has:

```clojure
(Intl/bindtextdomain app-id "/app/share/locale")   ; where the .mo files are
(Intl/textdomain app-id)
(Intl/i18n "Add Feed")                             ; a string from code
(.setTranslationDomain builder app-id)             ; strings in a UI file
```

A defclass template takes its domain from its class instead
(`gtk_widget_class_set_translation_domain`, from `:class-init`).

The `.mo` files are built from `po/` with `msgfmt` and installed under
`share/locale/LANG/LC_MESSAGES/`. In a Flatpak, klisi also copies
`libgettextlib-*.so` from the SDK into `/app/lib` and runs java with
`-Djava.library.path=/app/lib`, because java-gi loads it.

## Layout

| File | Lines | What |
|------|-------|------|
| `src/qetra/class.clj` | ~340 | `defclass`: `:type-name`, `:parent`, `:properties`, `:actions`, `:implements`, `:template`/`:children`/`:callbacks`, `:class-init`, `:init`, state atom; `defchildren`, `child` |
| `src/qetra/callback.clj` | ~40 | `cb/fn`: a callback that prints what it throws |
| `src/qetra/iface.clj` | ~100 | interfaces a class implements, with Clojure functions in the C vtable (GListModel known; `register!` more) |
| `src/qetra/template.clj` | ~170 | templates: a GtkBuilderScope finding handlers in `:callbacks`, one marshaller for every signal |
| `src/qetra/native.clj` | ~100 | FFM downcalls and upcalls for the above |
| `src/qetra/ffi.clj` | ~120 | `deflib`, `defc`: C functions of a library with no GIR file |
| `src/qetra/action.clj` | ~230 | `install!`, `install-class!`, `set-action!`, `set-enabled!`, `qualify`, with few checks |
| `src/qetra/property.clj` | ~95 | `prop/get`, `prop/set!` with keywords, via GValue and GLib's enum nicks |
| `src/qetra/variant.clj` | ~50 | GVariants of the basic types (b s i u x t d) |
| `src/qetra/convert.clj` | ~70 | keywords <-> Java enums, sets <-> flags, for the namespaces above |
| `examples/` | | hello, counter, counters |
| `dev/` | | counters-check, template-check, gc-check, bench, startup_bench.sh |

[Giran](https://github.com/binary-carrots/Giran), the GIR reader Tapi uses,
is available should Qetra need GIR data (parameter names, docs, C names),
which java-gi's classes do not carry.

## How it works

**Properties.** java-gi's `GObject.getProperty` throws "Unsupported enum
type" for any enum whose Java class has not loaded yet. `qetra.property`
avoids that by going through a GValue and GLib's own enum and flags classes.

**Classes.** java-gi registers a subclass from a Java class: annotations,
plus virtual functions overridden as Java methods that it finds by
reflection and calls through `java.lang.reflect.Method`. A Clojure fn is not
such a method. `gen-class` would need AOT, and `proxy` overrides every
method. So `qetra.class` registers the class itself:

- It calls `g_type_register_static_simple` itself.
- It writes FFM upcall stubs over Clojure fns into the class structure:
  `set_property`, `get_property`, and `finalize` (which chains up).
- It keeps one atom per instance, by address.
- It registers the type in java-gi's `TypeCache` with the parent's
  constructor. Without that, java-gi wraps a GtkBox subclass as an
  `Accessible`, and GTK warns about finalizing a floating object.

So to java-gi a Counter is a Box (`.append`, `.bindProperty`, `.onNotify`
and `GObject.setProperty` all work on it), a subclass of a Clojure class
works, and `swap!` notifies GTK.

**Actions.** Class actions are built on java-gi's own calls.
`WidgetClass.installAction` takes a java-gi callback, so they need no FFM of
their own. `dev/counters_check.clj` checks counters' behavior:

- increment, +5 and star work
- reset disables that counter's decrement
- a goal counter at its goal ignores increment
- `goal.raise` exists on GoalCounter only
- Ctrl+N and Ctrl+G's app actions work
- remove works

## Speed, startup, memory

Per call, measured 2026-12-17 against Tapi on Jolt and C, with the machine
in its slow state throughout and the runs alternating. An app's calls are
java-gi's, so its column applies to Qetra:

| Operation | C | Tapi (Jolt) | java-gi |
|---|---|---|---|
| setter | 11.5 ns | 53.5 ns | 67 ns |
| getter | 10.9 ns | 47 ns | 44 ns |
| new button + free | 23.5 µs | 33.0 µs | 36.7 µs |
| emit clicked -> handler | 0.21 µs | 1.97 µs | 1.91 µs |
| append + remove child | 1.11 µs | 2.96 µs | 1.32 µs |
| connect a handler | | 4.2 µs | 16.3 µs |

`clojure -M:dev -m bench` measures the java-gi column again.

Startup is where the JVM loses, and where AOT plus JDK 25's AOT cache
(`-XX:AOTCache`, JEP 514/515) wins it back. Hello, from launch to closing
itself, best of 5 (docs/THIN-LAYER.md):

| | wall | max RSS |
|---|---|---|
| from source | 1.64 s | 293 MB |
| AOT-compiled | 1.45 s | 282 MB |
| **AOT + JDK 25 AOT cache** | **0.60 s** | **273 MB** |
| Tapi on Jolt (`jolt run`), for comparison | 0.58 s | 248 MB |

In a Flatpak, a cache trained at build time with no display took a real
java-gi app (klisi) from 1.84 s to 0.85 s to its first window. The recipe
(train against the installed jar, with its mtime set to 0 first, as OSTree
installs it) is in docs/THIN-LAYER.md, section 4.

## Why no wrappers

Until 2026-12-18 Qetra generated about 12,000 functions in Tapi's names
(`gtk.button/new-with-label`, `connect-clicked!`), from java-gi's classes and
the GIR files. They were dropped:

- Shipped with AOT and the AOT cache, they cost nothing at run time, but
  they bought nothing either.
- From source, they added 0.5 s (hello) to 1.1 s (an app Govar's size) to
  every launch during development.
- The problems that plain interop has are in callbacks and reflection. The
  wrappers only hid them through their type hints, and hints plus
  `*warn-on-reflection*` do the same.
- They renamed java-gi's documented API into names only Qetra documented,
  and had to be regenerated for each java-gi release.

The generator is in the history (`dev/generate.clj`, before 2026-12-18).

## Design notes

- **Exceptions in callbacks.** Through the typed `onX` methods, java-gi
  defers a callback's exception until the outer Java-to-C call returns, so
  a failing handler is silent while the app runs. Everything Qetra hands
  java-gi as a callback (qetra.action, qetra.class) catches and prints at
  once. App callbacks need the same. That is the next helper, likely a
  macro, which can also turn nil into false for `boolean` callbacks.
- **Callback detection.** A java-gi callback is an interface with
  `toCallback`, not just any interface with one abstract method.
- **Instance identity.** Per-widget tables (a widget's action groups) are
  keyed by java-gi's wrapper in a WeakHashMap. That relies on java-gi's
  InstanceCache handing back the same wrapper. Tapi keys by pointer and
  cleans up with a weak ref, which is safer.
- **Not done.** Templates, a class's own signals, interfaces, virtual
  functions other than `set_property`, `get_property` and `finalize`, value
  checks (`:min`), GResources. All of these go through FFM or through java-gi
  calls that take callbacks. None can use java-gi's annotation-based
  subclassing.
- **Shipping.** A JDK 22+ runtime (in a Flatpak, the openjdk extension) with
  `--enable-native-access`, an AOT-compiled jar, and an AOT cache trained at
  build time. GraalVM native-image with FFM upcalls is untried.
