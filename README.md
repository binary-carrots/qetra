# Qetra

GTK4 and libadwaita for Clojure on the JVM, over
[java-gi](https://java-gi.org). The name is Qeṭra, Aramaic for "knot".

Qetra is the JVM sibling of [Tapi](https://github.com/binary-carrots/Tapi)
(Ṭapi, "attach"), which binds GTK to Clojure on Jolt. The two may drift
apart, but they start from the same API:

- **Generated namespaces have GTK's names, in both:** `gtk.button/new-with-label`,
  `widget/visible?`, `set-label!`, `connect-clicked!`. Enums are keywords,
  flags sets of keywords.
- **The layer on top is Qetra's own:** `qetra.class`, `qetra.action`,
  `qetra.property`. With the usual aliases (`class`, `action`, `prop`) an app
  moves between the two runtimes by changing its requires only.

**Status: early.** It started on 2026-12-17 as an experiment in Tapi's
repository, and is not designed yet. See "Design notes" below before
building on it.

Needs JDK 22 or later (tested on 25), Clojure 1.12, GTK 4 and libadwaita,
with the GIR files in `/usr/share/gir-1.0`.

```
clojure -M:dev -m generate        # writes generated/ (958 namespaces, ~2 s; not committed)
clojure -M:dev -m load-check      # compiles all of them
clojure -M:run -m hello           # Tapi's hello, unchanged calls
clojure -M:run -m counter         # a defclass: a GtkBox subclass with atom-backed properties
clojure -M:run -m hello-interop   # hello in plain java-gi interop, no generated/ (docs/THIN-LAYER.md)
clojure -M:run -m counter-interop # counter in plain interop, qetra.class only, on Adw
clojure -M:run -m counters        # Tapi's counters example: class actions, app actions, accels
clojure -M:dev -m counters-check  # drives counters by its actions and prints the state
clojure -M:dev -m bench           # Tapi's benchmark operations through Qetra
HELLO_SELF_TEST=1 / COUNTER_SELF_TEST=1   click, print, close
```

Run `generate` first: `generated/` is built, not committed.

## Layout

| File | Lines | What |
|------|-------|------|
| `dev/generate.clj` | ~400 | reflects over java-gi's classes and writes the binding namespaces |
| `src/qetra/convert.clj` | ~70 | keywords <-> Java enums, sets <-> flags, arrays; reports callback exceptions |
| `src/qetra/property.clj` | ~95 | `prop/get`, `prop/set!` with keywords, via GValue and GLib's enum nicks |
| `src/qetra/class.clj` | ~260 | `defclass` subset: `:parent`, `:properties`, `:actions`, `:class-init`, `:init`, state atom |
| `src/qetra/action.clj` | ~230 | `install!`, `install-class!`, `set-action!`, `set-enabled!`, `qualify`, with few checks |
| `src/qetra/variant.clj` | ~50 | GVariants of the basic types (b s i u x t d) |

The naming rules in `dev/generate.clj` are Tapi's (`tapi.names`), applied
to Java method names.

## How it works

**Bindings.** java-gi's Java names follow GIR, so Tapi's naming rules apply
to them directly: `Button.withLabel` becomes `gtk.button/new-with-label`,
`getVisible` becomes `visible?`, `setLabel` becomes `set-label!`, and
`onClicked` becomes `connect-clicked!`. Java loses parameter names, so the
generator reads them, and the C name for each docstring, from the GIR files.
The result is 958 namespaces and about 12,000 functions. All of them compile
with no reflection warnings. Each function is one type-hinted Java call.
Arities come from Java overloads (`box/new` and `box/new :horizontal 6`).

**Properties.** java-gi's `GObject.getProperty` throws "Unsupported enum
type" for any enum whose Java class has not loaded yet. `qetra.property`
avoids that by going through a GValue and GLib's own enum and flags classes.

**Classes.** java-gi registers a subclass from a Java class: annotations,
plus virtual functions overridden as Java methods that it finds by
reflection and calls through `java.lang.reflect.Method`. A Clojure fn is not
such a method. `gen-class` would need AOT, and `proxy` overrides every
method. So `qetra.class` works as Tapi does:

- It calls `g_type_register_static_simple` itself.
- It writes FFM upcall stubs over Clojure fns into the class structure:
  `set_property`, `get_property`, and `finalize` (which chains up).
- It keeps one atom per instance, by address.
- It registers the type in java-gi's `TypeCache` with the parent's
  constructor. Without that, java-gi wraps a GtkBox subclass as an
  `Accessible`, and GTK warns about finalizing a floating object.

So a Counter is a Box to every generated function, a subclass of a Clojure
class works, and `swap!` notifies GTK.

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

Measured 2026-12-17 against Tapi on Jolt and raw java-gi. The machine was in
its slow state throughout (C append + remove ~1.11 µs, against the fast
state's ~0.83 µs), and the runs alternated:

| Operation | C | Tapi (Jolt) | java-gi raw | Qetra | Qetra, direct-linking |
|---|---|---|---|---|---|
| setter | 11.5 ns | 53.5 ns | 67 ns | 77 ns | 46.5 ns |
| getter | 10.9 ns | 47 ns | 44 ns | 75 ns | 41.6 ns |
| new button + free | 23.5 µs | 33.0 µs | 36.7 µs | 36.9 µs | 37.1 µs |
| emit clicked -> handler | 0.21 µs | 1.97 µs | 1.91 µs | 2.0-2.1 µs | |
| append + remove child | 1.11 µs | 2.96 µs | 1.32 µs | 1.30-1.44 µs | |
| connect a handler | | 4.2 µs | 16.3 µs | 14.5-15.1 µs | |

`-Dclojure.compiler.direct-linking=true` (in `:run` and `:dev`) removes the
var lookup, so a generated function costs nothing over a raw java-gi call.

Startup is where the JVM loses. These are the hello window, from launch to
closing itself, best of 3:

| | wall | max RSS |
|---|---|---|
| Tapi on Jolt (`jolt run`) | 0.58 s | 248 MB |
| Qetra, from source | 2.9 s | 314 MB |
| Qetra, AOT (`:aot`, 3 MB of classes) | 2.05 s | 291 MB |

Shipping a JVM app needs a JDK 22+ runtime or a jlink image, with
`--enable-native-access`. GraalVM native-image with FFM upcalls is untried.

## Design notes

What the experiment taught, for the real design:

- **Exceptions in callbacks.** java-gi drops a callback's exception without
  printing anything: a handler that throws just does nothing. Generated
  callbacks catch, print through `cv/report!`, and hand C a zero. Anything
  else that hands java-gi a Clojure fn (qetra.action, qetra.class) must do
  the same.
- **Callback detection.** A java-gi callback is an interface with
  `toCallback`, not just any interface with one abstract method. GActionGroup
  has one abstract method; an earlier generator skipped it and about 70
  other GObject interfaces.
- **Varargs.** java-gi keeps C's varargs functions
  (`Widget.activateAction(String, String, Object...)`). The generator binds
  them as plain arities, so calling one with fewer arguments fails. The
  `-variant` forms are the usable ones.
- **Instance identity.** Per-widget tables (a widget's action groups) are
  keyed by java-gi's wrapper in a WeakHashMap. That relies on java-gi's
  InstanceCache handing back the same wrapper. Tapi keys by pointer and
  cleans up with a weak ref; that is safer.
- **Not done.** Templates, a class's own signals, interfaces, virtual
  functions other than `set_property`, `get_property` and `finalize`, value
  checks (`:min`), GResources. All of these go through FFM or through java-gi
  calls that take callbacks; none can use java-gi's annotation-based
  subclassing.
- **Startup.** 2-3 s per launch. AOT helps a little; AppCDS or native-image
  are the next things to try.
