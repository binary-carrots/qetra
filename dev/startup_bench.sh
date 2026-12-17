#!/usr/bin/env bash
# Startup of hello (generated wrappers) against hello-interop (plain java-gi):
# launch to the window closing itself (HELLO_SELF_TEST=1), wall time and max
# RSS from /usr/bin/time -v. Configurations run interleaved, ROUNDS times;
# docs/THIN-LAYER.md reports the best wall time of each.
#
#   dev/startup_bench.sh OUT_DIR [ROUNDS]
#
# Runs from the repo root, after `clojure -M:dev -m generate`. Every
# configuration runs from jars, because AppCDS refuses directories on the
# class path, so the rows differ only in what they say.
set -euo pipefail
OUT=${1:?usage: dev/startup_bench.sh OUT_DIR [ROUNDS]}
ROUNDS=${2:-5}
mkdir -p "$OUT"
OUT=$(realpath "$OUT")

DEPS=$(clojure -Spath | tr ':' '\n' | grep '\.jar$' | paste -sd:)
J=(java --enable-native-access=ALL-UNNAMED -Dclojure.compiler.direct-linking=true)
export HELLO_SELF_TEST=1

# --- build: sources jar, AOT jars, CDS archives, JDK 25 AOT caches --------
rm -f "$OUT"/*.jar "$OUT"/*.jsa "$OUT"/*.aot
for d in src generated examples; do (cd "$d" && zip -qr "$OUT/src.jar" .); done
for ns in hello hello-interop; do
  rm -rf "$OUT/classes-$ns"; mkdir -p "$OUT/classes-$ns"
  "${J[@]}" -cp "$OUT/classes-$ns:$OUT/src.jar:$DEPS" clojure.main \
    -e "(binding [*compile-path* \"$OUT/classes-$ns\"] (compile '$ns))" >/dev/null 2>&1
  (cd "$OUT/classes-$ns" && zip -qr "$OUT/aot-$ns.jar" .)
  for kind in src aot; do
    cp="$OUT/src.jar:$DEPS"; [ $kind = aot ] && cp="$OUT/aot-$ns.jar:$cp"
    "${J[@]}" -XX:ArchiveClassesAtExit="$OUT/$ns-$kind.jsa" -cp "$cp" clojure.main -m $ns >/dev/null 2>&1
    "${J[@]}" -XX:AOTCacheOutput="$OUT/$ns-$kind.aot" -cp "$cp" clojure.main -m $ns >/dev/null 2>&1
  done
done

# --- measure ------------------------------------------------------------
configs=()
for ns in hello hello-interop; do
  for kind in src aot; do
    configs+=("$ns $kind plain" "$ns $kind appcds" "$ns $kind aotcache")
  done
  configs+=("$ns src launcher")
done

run() {  # ns kind mode -> prints "wall_s maxrss_kb"
  local ns=$1 kind=$2 mode=$3 cp="$OUT/src.jar:$DEPS" extra=()
  [ "$kind" = aot ] && cp="$OUT/aot-$ns.jar:$cp"
  case $mode in
    appcds)   extra=(-XX:SharedArchiveFile="$OUT/$ns-$kind.jsa" -Xshare:auto) ;;
    aotcache) extra=(-XX:AOTCache="$OUT/$ns-$kind.aot") ;;
  esac
  if [ "$mode" = launcher ]; then
    /usr/bin/time -v -o "$OUT/time.txt" clojure -M:run -m "$ns" >/dev/null 2>&1
  else
    /usr/bin/time -v -o "$OUT/time.txt" "${J[@]}" "${extra[@]}" -cp "$cp" clojure.main -m "$ns" >/dev/null 2>&1
  fi
  awk -F': ' '/Elapsed \(wall/ {split($2,t,":"); w=t[1]*60+t[2]} /Maximum resident/ {r=$2} END {print w, r}' "$OUT/time.txt"
}

: > "$OUT/runs.txt"
for r in $(seq "$ROUNDS"); do
  for c in "${configs[@]}"; do
    echo "$c $(run $c)" | tee -a "$OUT/runs.txt"
  done
done

echo
echo "ns kind mode | best wall s | max RSS MB at best | median max RSS MB"
for c in "${configs[@]}"; do
  grep "^$c " "$OUT/runs.txt" | sort -k4 -n | awk -v c="$c" '
    {w[NR]=$4; r[NR]=$5} END {
      n=asort(r, rs); printf "%s | %.2f | %.0f | %.0f\n", c, w[1], r[1]/1024, rs[int((n+1)/2)]/1024 }'
done | tee "$OUT/summary.txt"
