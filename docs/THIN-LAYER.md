# A thin layer over java-gi: measurements

**Decided 2026-12-18: the wrappers are dropped.** `main` no longer has
`generated/` or its generator. `hello-interop` and `counter-interop` below
are now `hello` and `counter`. The comparison here is kept as the record of
why.

Measured 2026-12-17 on branch `thin-layer`: OpenJDK 25.0.5.1, Clojure 1.12.3,
java-gi 1.0.0-RC3, GTK 4.24.2, libadwaita 1.10.0, GLib 2.90.2, on Wayland.

The question: do the ~12,000 generated wrapper functions in `generated/`
earn their cost, now that Clojure 1.12 calls Java directly and turns fns into
functional interfaces?

**Short answer: drop them.** They cost 0.5 s (hello) to 1.2 s (a Govar-sized
app) per launch from source, and almost nothing once AOT-compiled and cached.
None of the problems plain interop has below is one a per-method wrapper is
needed for. The problems are in callbacks, and a few small functions cover them.

## The two examples

- `examples/hello_interop.clj`: `hello` with java-gi calls only. No generated
  namespace, no `qetra.*`.
- `examples/counter_interop.clj`: `counter` with `qetra.class` for the two
  classes, and java-gi calls for everything else. It runs as an
  `Adw.Application` in an `Adw.ApplicationWindow` with a header bar, so it
  exercises libadwaita too. The original uses `Gtk.Application` and
  `Gtk.Window`, so the window looks different.

```
clojure -M:run -m hello-interop        # HELLO_SELF_TEST=1 to click, print and close
clojure -M:run -m counter-interop      # COUNTER_SELF_TEST=1
```

Both compile with `*warn-on-reflection*` and no warnings. Their self-tests
print the same lines as `hello` and `counter`, except that an enum prints as
`CENTER` and not `:center`.

## 1. Startup and memory

### hello against hello-interop

The window opens, the self-test clicks and prints, and the window closes
itself. The best wall time of 5 runs is shown. The 14 configurations ran
interleaved, round by round, so a change in machine state hits them all alike.
The runs were stable: each configuration's spread was at most 0.12 s.

| | hello (generated) | hello-interop | difference |
|---|---|---|---|
| source, `java` | 2.12 s / 310 MB | 1.64 s / 293 MB | +0.48 s / +17 MB |
| source, `clojure -M:run` launcher | 2.17 s / 312 MB | 1.68 s / 297 MB | +0.49 s |
| source + AppCDS | 1.38 s / 316 MB | 0.93 s / 286 MB | +0.45 s |
| source + JDK 25 AOT cache | 1.10 s / 318 MB | 0.74 s / 298 MB | +0.36 s |
| AOT (`compile`) | 1.49 s / 281 MB | 1.45 s / 282 MB | +0.04 s |
| AOT + AppCDS | 0.83 s / 276 MB | 0.74 s / 267 MB | +0.09 s |
| **AOT + JDK 25 AOT cache** | **0.60 s / 280 MB** | **0.60 s / 273 MB** | **0.00 s** |

Each cell is wall time / max RSS, where the RSS is the one from the best run.
For comparison, the README's Tapi on Jolt figure is 0.58 s / 248 MB.

`hello` loads only 10 namespaces, not 958: `require` loads what is required.
A real app requires more, so the same comparison was run on Govar's set.

### A Govar-sized app

Govar requires 57 binding namespaces. Qetra generates 39 of them; the other
18 are webkit, soup, and `glib.functions.*`/`gio.functions.*`, which have no
namespace here. A namespace `govar-set` requires those 39, 41 with their
dependencies. This measures `(require 'govar-set)` inside the JVM, best of
3–5:

| | load time |
|---|---|
| from source | 1.86 s |
| AOT-compiled (6.6 MB of classes) | 1.00 s |
| AOT + JDK 25 AOT cache | 0.15 s |
| **only the 224 java-gi classes they name** (`Class/forName`, initialized) | 0.74 s |
| the same classes + AOT cache | 0.09 s |

The last two rows are a floor that plain interop also pays, roughly: an
interop app loads the classes it calls. It may load fewer than these 224.
So the wrappers' own cost for an app this size is:

- **+1.1 s** per launch from source, that is, at every launch during development;
- **+0.25 s** AOT-compiled;
- **+0.07 s** with the AOT cache.

### What this says

- The wrappers are not what makes Qetra start slowly. Plain interop from
  source still takes 1.64 s. JVM start, Clojure, and loading and linking
  java-gi's classes are most of the time.
- What fixes startup is AOT plus JDK 25's AOT cache (`-XX:AOTCacheOutput`,
  JEP 514/515). That brings both versions to 0.60 s, Tapi on Jolt's level.
  AppCDS helps less.
- With that, the wrappers are nearly free at run time. Their cost is at
  development time, from source: about 0.5 s for hello and 1.1 s for an app
  Govar's size, on every launch. There is also memory: up to +17 MB RSS from
  source, and 0 to 9 MB when AOT-compiled.
- The README's 2.9 s from source for hello was measured differently, and
  probably in the machine's slow state. Compare only rows within these tables.

### Commands

The whole hello table comes from one script:

```
dev/startup_bench.sh OUT_DIR 5
```

It builds, under OUT_DIR, `src.jar` (src, generated and examples), and an
AOT-compiled jar per example (`(binding [*compile-path* ...] (compile 'hello))`).
It then trains an AppCDS archive and an AOT cache per configuration. It uses
jars throughout, because CDS refuses directories on the class path ("Cannot
have non-empty directory in paths"). Then it runs each configuration once per
round under `/usr/bin/time -v`:

```
J="java --enable-native-access=ALL-UNNAMED -Dclojure.compiler.direct-linking=true"
DEPS=$(clojure -Spath | tr ':' '\n' | grep '\.jar$' | paste -sd:)
export HELLO_SELF_TEST=1

# source
/usr/bin/time -v $J -cp "src.jar:$DEPS" clojure.main -m hello
# AOT
/usr/bin/time -v $J -cp "aot-hello.jar:src.jar:$DEPS" clojure.main -m hello
# AppCDS: train once, then run
$J -XX:ArchiveClassesAtExit=hello-aot.jsa -cp "aot-hello.jar:src.jar:$DEPS" clojure.main -m hello
/usr/bin/time -v $J -XX:SharedArchiveFile=hello-aot.jsa -Xshare:auto -cp "aot-hello.jar:src.jar:$DEPS" clojure.main -m hello
# JDK 25 AOT cache: train once, then run
$J -XX:AOTCacheOutput=hello-aot.aot -cp "aot-hello.jar:src.jar:$DEPS" clojure.main -m hello
/usr/bin/time -v $J -XX:AOTCache=hello-aot.aot -cp "aot-hello.jar:src.jar:$DEPS" clojure.main -m hello
# launcher
/usr/bin/time -v clojure -M:run -m hello
```

Swap in `hello-interop` for the other column. Wall time is "Elapsed (wall
clock)", and RSS is "Maximum resident set size".

For the Govar set, `govar_set.clj` is `(ns govar-set (:require [adw.about-dialog] ...))`
with the 39 namespaces. It was AOT-compiled the same way and run as:

```
$J -cp "govar-set.jar:src.jar:$DEPS" clojure.main -e \
  '(let [t (System/nanoTime)] (require (quote govar-set)) (println (/ (- (System/nanoTime) t) 1e6)))'
```

The classes-only row calls `(Class/forName c true loader)` on every
`org.gnome.*`/`org.javagi.*` class name that appears in those 39 files and in
`qetra/convert.clj`.

## 2. What plain interop cannot do cleanly

Ordered by how often an app hits it. To estimate that, I loaded
klisi (`~/Projects/klisi`) with `*warn-on-reflection*` on. klisi is a 3,000-line
Clojure app on java-gi 0.15.0, written by someone else, and it sets no
reflection warnings itself. The result was 352 reflection warnings.

1. **Reflection, and reflection breaks callbacks.** Every untyped local,
   parameter or return value reflects. Some examples:
   - `getChild` returns `Widget`;
   - `ListStore.getItem` returns `GObject`;
   - `qetra.class/new` returns a `GObject`;
   - every one-argument constructor with an unhinted argument, such as
     `(Label. title)`, because every java-gi class also has a
     `(MemorySegment)` constructor.

   klisi shows how often this happens: `setVisible` 39 times, `getActive` 35,
   `connect` 23. Reflection is not only slow here. **When a fn goes to a
   callback parameter through a reflective call, it breaks.** Clojure wraps
   the fn in a dynamic proxy that sends *every* interface method to the fn,
   java-gi's default `toCallback(Arena)` included. The result is an
   `ArityException: Wrong number of args (1)` the moment the handler is
   connected. Seen with `(.onActivate app (fn [] ...))` when `app` was an
   unhinted var. The fix is a type hint. Every app namespace needs
   `(set! *warn-on-reflection* true)`, and the docs must say why.
   *The layer must smooth this over.* It cannot remove reflection itself, so
   this is docs, plus helpers that type their returns, such as `qetra.class/new`.

2. **A callback that throws.** Through the typed `onX` methods, java-gi
   catches the exception, stores it, and rethrows it as a
   `CallbackInvocationException` when the outer Java-to-C call returns. For a
   handler run from the main loop, that outer call is `Application.run`. So
   while the app runs, a failing handler just stops, with nothing printed.
   Only the *last* exception comes out when the app quits; earlier ones are
   lost. (This changes what the README says: the exception is deferred, not
   dropped.) `GObject.connect(String, Object)` with a fn behaves better: it
   prints a `java-gi-CRITICAL` with the exception at once.
   *The layer must smooth this over:* a wrapper that catches and reports at
   once. qetra.convert's `report!` already does this for generated callbacks.

3. **nil from a callback that returns `boolean`.** Clojure's conversion
   unboxes the fn's result. `nil` gives an NPE inside java-gi's upcall, and
   that NPE is deferred as in item 2, so it is silent while the app runs.
   This hits `close-request`, `GLib.idleAdd` and `timeoutAdd` (a `when`
   handler returns nil), key-pressed controllers, and any signal that returns
   gboolean. A non-Boolean truthy value such as a map would presumably give a
   ClassCastException instead; I did not test that.
   *The layer must smooth this over*, or document "return true or false":
   - The wrapper from item 2 could also turn nil into false, but only for
     interfaces whose method returns `boolean`.
   - A fn alone does not know its target interface, so that would need the
     interface named, such as `(q/callback Window$CloseRequestCallback f)`,
     or a macro.
   - Or use `connect`, whose closure converts through GValue.

4. **Flags.** java-gi takes `Set<Flag>` or `Flag...`. A Clojure set literal
   *is* a `java.util.Set` at run time, but the compiler types it
   `IPersistentSet` and reflects. `^java.util.Set #{...}` does not help,
   because a tag on a literal set is ignored. What works without reflection:
   `(EnumSet/of BindingFlags/SYNC_CREATE)` and `(EnumSet/noneOf ApplicationFlags)`.
   *Already fine,* but the docs need to show it. A small `q/flags` would make
   it shorter.

5. **Varargs.** Clojure 1.12 does not spread varargs. Some examples:
   - `Application.run(String[])`;
   - `setAccelsForAction(String, String...)`;
   - `TextBuffer.createTag(String, String, Object...)`;
   - `GObject.set(String, Object...)`;
   - the `Flag...` overloads.

   These need `into-array` or `object-array`, and `^String/1` hints where the
   result is passed on. klisi has 13 `into-array` calls. *Already fine*, but
   verbose. C's `...` functions are better through their `-variant`/`v`
   forms, as the README says.

6. **Enums.** `Align/CENTER`, `Orientation/HORIZONTAL`: there are no
   keywords, but they are exact, checked by the compiler, and read like the C
   docs. *Already fine.*

7. **`GObject.getProperty` on an enum whose Java class has not loaded yet**
   throws `Unsupported enum type: PangoEllipsizeMode`. This is java-gi
   behavior, not version drift. Typed getters (`getEllipsize`) do not have
   the problem. *The layer should smooth this over* through
   `qetra.property`'s GValue path. It matters for generic code, such as
   templates and builders, and rarely for app code.

8. **Nullable arguments.** `nil` passes fine where there is one overload
   (`setChild nil`, `setTitle nil`). Where there are two, it is ambiguous:
   `(TextBuffer. nil)` matches both `TextTagTable` and `MemorySegment`. A
   literal cannot carry a hint, so `(let [^TextTagTable t nil] (TextBuffer. t))`.
   Rare. *Already fine*, and worth a line in the docs.

9. **Out parameters.** `(let [w (Out.) h (Out.)] (.getSizeRequest label w h) (.get w))`,
   and boxed out-structs such as `(TextIter.)` with `.getBounds`: both work.
   klisi uses `Out` 4 times. *Already fine.*

10. **Callbacks without the emitter.** java-gi's `ClickedCallback.run()`
    takes no arguments, unlike C's `(GtkButton *self, gpointer)`. You close
    over the widget instead. `NotifyCallback` takes the `ParamSpec`. A fn
    with the wrong arity fails when the signal fires, not when it is
    connected. *Already fine*, and arguably cleaner.

What worked with no friction: constructors, `withLabel`/`fromIconName`
factories, setters and getters, `bindProperty` (and its `BindingBuilder`),
`onNotify` with a detail, `emitClicked`, `ListStore` of a given GType, Adw's
`ToolbarView`/`HeaderBar`/`ApplicationWindow`, and `qetra.class`'s classes.
java-gi wraps a class made in Clojure as its parent (a `Box`), so its
`setProperty`/`getProperty`, `bindProperty` and `onNotify` work on Clojure
properties unchanged.

No failure in either experiment looked like version drift between RC3 and the
installed libraries.

## 3. Recommendation

**Drop the generated wrappers. Do not keep a reduced set.** Keep `dev/generate.clj`
in history, and build a small hand-written layer instead.

The numbers behind this:

- **Startup is not a reason to keep them, and it is only a moderate reason
  to drop them.** Shipped with AOT and the JDK 25 AOT cache, the wrappers add
  0.00 s to hello and about 0.07 s to a Govar-sized app. Without the cache,
  AOT-compiled, they add 0.04 s and about 0.25 s. From source, they add 0.48 s
  and about 1.1 s, and they add 6.6 MB of classes to AOT for Govar's set.
  Development runs from source, so that last cost is the one paid most often.
- **The real startup fix applies with or without them.** It is AOT plus
  `-XX:AOTCache`: 2.12 s goes to 0.60 s. Qetra should ship that recipe, a
  training run at build time, whichever way this goes. In a real Flatpak
  (klisi, section 4), it takes the first window from 1.84 s to 0.85 s.
- **None of the problems in section 2 needs a wrapper per method.** The bad
  ones (1–3) are all in callback conversion and reflection, and a generated
  `connect-clicked!` only hides them because the generator hints types. Hints
  in app code, plus `*warn-on-reflection*`, do the same. The rest (flags,
  varargs, enums, nulls, out params) are fine, or are one helper each.
- **The cost of keeping them is not only startup.** That is 12,000 functions
  that rename java-gi's API into Tapi's names. They have to be regenerated
  per java-gi release, and their docs do not match java-gi's, which a user
  can read directly.

A reduced set would bring back the naming layer for whichever classes made
the cut, without solving anything above. The useful part is not the per-method
functions. It is the conventions they enforced, and those are smaller:

| Keep or add | For |
|---|---|
| `qetra.class`, `qetra.action`, `qetra.variant` (unchanged) | subclasses, actions |
| `qetra.property` (unchanged) | keyword/enum-safe property access (item 7) |
| a callback wrapper that catches and reports at once, and maps nil to false for boolean callbacks | items 2–3 |
| `flags` (EnumSet from keywords or constants), maybe `strings` (`String[]`) | items 4–5 |
| docs: `*warn-on-reflection*` in every namespace, why reflection breaks callbacks, `Out`, nil overloads | items 1, 8, 9 |
| `dev/startup_bench.sh`, and a Flatpak recipe that trains an AOT cache without a display, with the jar's mtime at 0 (section 4) | startup |

### Assumptions and open points

- The callback wrapper's form is for the design phase. A fn cannot know the
  interface it will become, so mapping nil to false needs either the
  interface named at the call or a macro. Plain `connect` is the other route:
  it reports exceptions, survives reflection, and converts through GValue.
  But it checks the signal name and arity only at run time, and its
  per-emission cost is not measured here.
- "How often an app hits it" is judged from klisi's code and from what hello
  and counter needed. It is not a survey.
- The Govar comparison uses the 39 namespaces Qetra has. Webkit, soup and
  the `*.functions.*` namespaces would add to the wrapper side.
- klisi's numbers in section 4 are on java-gi 0.15.0, not RC3, because that
  is what it ships.

## 4. Shipping as a Flatpak: klisi

Flatpak is the target that matters. So the startup recipe was tried on a real
app as Flathub ships it: klisi 0.6.5 (`com.ckardaris.Klisi`), on GNOME 51 and
the openjdk25 extension (OpenJDK 25.0.5). It ships an AOT-compiled uberjar
and runs it with plain `java -jar`. The work is on klisi's local branch
`qetra-measurements` (not pushed), in three commits:

- `KLISI_SELF_TEST=1` quits at low priority, after GTK's first redraw, either
  once the window is up ("intro") or once a profile given on the command line
  is shown ("profile"). The profile is a synthetic callgrind file with 500
  functions, because valgrind is not installed here.
- `scripts/startup-bench.sh JAR PROFILE OUT_DIR [ROUNDS]` runs the branch's
  uberjar **inside the installed Flatpak**: its runtime, its `/app/jre`, and
  the flags of its `/app/bin/klisi`. It measures wall time of `flatpak run`
  from the host and java's peak RSS (`VmHWM`) inside the sandbox, over 5
  interleaved rounds.
- `flatpak/install.sh` gains an AOT-cache step, and `flatpak/aot-train.clj`
  is its training run.

| inside the Flatpak, best of 5 | intro | profile | peak RSS (profile) |
|---|---|---|---|
| as shipped: `java -jar` | 1.84 s | 3.02 s | 443 MB |
| AppCDS, trained with a window | 1.02 s | 2.14 s | 369 MB |
| `-XX:+AutoCreateSharedArchive` (written on first launch) | 1.07 s | 2.25 s | 391 MB |
| AOT cache, trained with a window | **0.78 s** | **1.69 s** | 374 MB |
| AOT cache trained with no display: namespaces + profile parse | 0.93 s | 2.26 s | 397 MB |
| the same, + initialize the java-gi classes klisi names (`aot-train.clj`) | 0.85 s | 2.00–2.11 s | |

The last row comes from two separate interleaved runs, 2.00 s and 2.11 s.
In its own run, "as shipped" was 1.77 s / 3.07 s.

What this means for a Flatpak:

- **`flatpak-builder` has no display**, so a training run cannot open a
  window. A cache trained without one still halves the time to the first
  window (1.84 → 0.85 s), and saves about 1 s on loading a profile.
- **OSTree installs every file with mtime 0.** The JVM rejects an AOT or CDS
  archive whose jar's timestamp changed ("This file is not the one used while
  building the AOT cache ... timestamp has changed"). So `install.sh` runs
  `touch -d @0` on the jar *before* training, and trains against the
  installed path, `/app/share/$ID/$ID.jar`. Both were checked inside the
  sandbox: trained at mtime 0, the cache opens; trained first and reset to 0
  after, it is rejected.
- **An unusable cache is not fatal.** The JVM prints `[error][aot]` lines to
  stderr and runs without it. A SerialGC JVM, which the JVM chooses itself on
  small machines, still used a cache trained under G1.
- **Cost:** the cache is 57 MB uncompressed, in `/app/share`.
- **Confirmed in a real `flatpak-builder` build.** I built and installed the
  Devel app (`com.ckardaris.Klisi.Devel`, branch `main`) from the branch, with
  `org.flatpak.Builder` on the host. In the build log, the training ran and
  initialized 104 of 104 java-gi classes. Installed, the jar and the cache
  both have mtime 0, and the JVM opens the cache. The app through its own
  launcher, against the same jar run without `-XX:AOTCache` (best / median
  of 5, interleaved):

  | installed Devel Flatpak | intro | profile |
  |---|---|---|
  | without the cache | 1.72 / 1.76 s | 2.74 / 2.91 s |
  | **with the cache (its launcher)** | **0.82 / 0.85 s** | **2.02 / 2.05 s** |

  The build was run by hand, in place of `scripts/flatpak.sh`, because `just`,
  jinja2 and PyYAML are not in this container. These were the steps:
  - `gen-mvn-dependencies.py`, with a stand-in `yaml` module that writes
    JSON, which is valid YAML;
  - the metainfo template, rendered with `sed`;
  - `flatpak.sh`'s Devel edits to `about.clj`, made and then restored;
  - `flatpak run org.flatpak.Builder --user --install-deps-from=flathub --install --force-clean --default-branch main build flatpak/com.ckardaris.Klisi.Devel.yml`.
- **A cache trained with a window is better** (0.78 / 1.69 s). Getting one
  means training on the user's machine: on first launch, with
  `-XX:AOTCacheOutput` into `$XDG_CACHE_HOME`. That is untested. AppCDS has
  this built in (`-XX:+AutoCreateSharedArchive`, 1.07 / 2.25 s), and it
  regenerates the archive itself when the jar changes.

Other things klisi showed:

- **klisi's own `scripts/create-appcds.sh` trains on nothing.** It passes
  `--warmup`, which klisi removed in b3ebec6 (2026-10-21). Since be967a3
  (2026-11-17), an unknown option makes it exit 1 before any window. The
  Flatpak does not use that archive; only `just run --appcds` does.
- **Every boolean callback in klisi ends in an explicit `true` or `false`**
  (`onKeyPressed`, `onScroll`, `idleAdd`). That is section 2's item 3,
  handled by hand.
- **java-gi 0.15 logs a callback's exception with no message or stack trace.**
  On this host, `libgtksourceview-5.so.0` is missing, so `GtkSource`'s static
  initializer fails. All klisi printed was
  `java-gi-WARNING: java.lang.ExceptionInInitializerError in SourceFunc`, and
  it took `-Xlog:exceptions=info` to find the cause. That is item 2 again.
  The Flatpak runtime has the library, so this happens only when running
  from source on this host.
