#!/usr/bin/env bash
# Check the gateway's classic XML wire against the XML library classic ASes link against.
#
#   tools/classic-xml-oracle/run.sh            # both libraries, both directions
#
# Needs in ~/.m2 (built once from the old trees, not on Maven Central):
#   pristine  org.mobicents.ussd:xml:3.0.0-SNAPSHOT + org.mobicents.protocols.ss7:*:3.0.1336 +
#             javolution 5.5.1 — the 2016 Restcomm ussdgateway
#   fork      org.mobicents.ussd:xml:7.3.1-SNAPSHOT (../../../../ussdgateway/core/xml) + jSS7 9.5.0
# and `mvn compile` done in this repo. Writes to a temp dir; prints one line per body.
# A FAIL line or a wrong field is a wire break: fix the codec, then refresh
# src/test/resources/classic-oracle/gw/ from $OUT/gw-bodies.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
M2="${M2:-$HOME/.m2/repository}"
OLD_XML_TREE="${OLD_XML_TREE:-$REPO/../../../ussdgateway/core/xml}"
OUT="$(mktemp -d)"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"; JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"

pristine_cp="$(find "$M2/org/mobicents/protocols/ss7" -path '*3.0.1336*' -name '*.jar' ! -name '*sources*' ! -name '*tests*' | tr '\n' ':')"
pristine_cp+="$M2/org/mobicents/ussd/xml/3.0.0-SNAPSHOT/xml-3.0.0-SNAPSHOT.jar:$M2/javolution/javolution/5.5.1/javolution-5.5.1.jar:$M2/log4j/log4j/1.2.17/log4j-1.2.17.jar"
pristine_cp+=":$(ls "$M2"/org/mobicents/protocols/asn/asn/2.0.2.FINAL/*.jar | head -1)"
(cd "$OLD_XML_TREE" && mvn -q -o dependency:build-classpath -Dmdep.outputFile="$OUT/fork.cp" >/dev/null)
fork_cp="$M2/org/mobicents/ussd/xml/7.3.1-SNAPSHOT/xml-7.3.1-SNAPSHOT.jar:$(cat "$OUT/fork.cp")"
(cd "$REPO" && mvn -q -o dependency:build-classpath -Dmdep.outputFile="$OUT/new.cp" >/dev/null)
new_cp="$REPO/target/classes:$(cat "$OUT/new.cp")"

"$JAVAC" -nowarn -d "$OUT/p" -cp "$pristine_cp" "$HERE/OldOracle.java"
"$JAVAC" -nowarn -d "$OUT/f" -cp "$fork_cp" "$HERE/ForkOracle.java"
"$JAVAC" -nowarn -d "$OUT/n" -cp "$new_cp" "$HERE/NewSide.java"

"$JAVA" -cp "$OUT/n:$new_cp" NewSide encode "$OUT/gw-bodies"
for lib in pristine fork; do
  if [[ $lib == pristine ]]; then cp="$OUT/p:$pristine_cp"; main=OldOracle; else cp="$OUT/f:$fork_cp"; main=ForkOracle; fi
  echo "== $lib library parses what the gateway sends"
  "$JAVA" -cp "$cp" "$main" decode "$OUT"/gw-bodies/* 2>/dev/null | grep '|'
  mkdir -p "$OUT/as-$lib"
  "$JAVA" -cp "$cp" "$main" encode "$OUT/as-$lib" 2>/dev/null
  for turn in gw-pull-mo gw-pull-digit; do
    for kind in end-gsm7 end-ucs2 menu-gsm7 menu-ucs2 abort; do
      "$JAVA" -cp "$cp" "$main" reply "$OUT/gw-bodies/$turn.xml" "$OUT/as-$lib/$lib-$turn-$kind.xml" "$kind" 2>/dev/null
    done
  done
  echo "== gateway decodes what a $lib-library AS sends"
  "$JAVA" -cp "$OUT/n:$new_cp" NewSide decode "$OUT"/as-$lib/* 2>/dev/null | grep '|'
done
echo "output: $OUT"
