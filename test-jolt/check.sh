#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
if [ -z "${JOLT:-}" ]; then
  archive=jolt-v0.8.32-x86_64-linux.tar.gz
  (cd "$out"
   curl -fsSL --retry 3 -O "https://github.com/jolt-lang/jolt/releases/download/v0.8.32/$archive"
   echo "947c850f1b8ba3a6b15da8f9584f411729107f30c190738193897289d22bca21  $archive" | sha256sum -c -
   tar -xzf "$archive")
  JOLT="$out/${archive%.tar.gz}/jolt"
fi

version=0.0.0-jolt-test
BORING_VERSION="$version" clojure -T:build jar
jar="boring-$version.jar"
artifact="$out/maven/org/replikativ/boring/$version"
mkdir -p "$artifact" "$out/consumer" "$out/gold"
cp "target/release/$jar" "$artifact/"
unzip -p "$artifact/$jar" META-INF/maven/org.replikativ/boring/pom.xml > "$artifact/boring-$version.pom"
cp test-jolt/canonical_cases.clj test-jolt/indexed_cases.clj test-jolt/record_cases.clj test-jolt/seq_cases.clj test-jolt/number_cases.clj test-jolt/profile_cases.clj test-jolt/hostile_cases.clj test-jolt/api_cases.clj "$out/consumer/"
cat > "$out/consumer/deps.edn" <<EDN
{:paths ["."] :mvn/local-repo "$out/maven"
 :deps {org.replikativ/boring {:mvn/version "$version"}}}
EDN
# The shared cljc suites, against the same jar.
mkdir -p "$out/suites"
cp test-jolt/shared_suites.clj "$out/suites/"
cat > "$out/suites/deps.edn" <<EDN
{:paths ["." "$PWD/test"] :mvn/local-repo "$out/maven"
 :deps {org.replikativ/boring {:mvn/version "$version"}
        org.clojure/test.check {:mvn/version "1.1.1"}}}
EDN

oracle='{:aliases {:oracle {:extra-paths ["test-jolt"]}}}'
clojure -Sdeps "$oracle" -M:oracle -m canonical-cases
clojure -Sdeps "$oracle" -M:oracle -m index-oracle "$out/gold"
clojure -Sdeps "$oracle" -M:oracle -m record-cases write "$out/gold"
clojure -Sdeps "$oracle" -M:oracle -m seq-cases write "$out/gold"
clojure -Sdeps "$oracle" -M:oracle -m number-cases write "$out/gold"
clojure -Sdeps "$oracle" -M:oracle -m profile-cases write "$out/gold/profiles.edn"
clojure -Sdeps "$oracle" -M:oracle -m hostile-cases write "$out/gold/hostile.edn"
clojure -Sdeps "$oracle" -M:oracle -m api-cases write "$out/gold/api.edn"
cd "$out/consumer"
"$JOLT" -m indexed-cases "$out/gold"
"$JOLT" -m record-cases read "$out/gold"
"$JOLT" -m canonical-cases
"$JOLT" -m seq-cases read "$out/gold"
"$JOLT" -m number-cases read "$out/gold"
"$JOLT" -m profile-cases read "$out/gold/profiles.edn"
"$JOLT" -m hostile-cases read "$out/gold/hostile.edn"
"$JOLT" -m api-cases read "$out/gold/api.edn"
cd "$out/suites"
"$JOLT" -m shared-suites
cd - >/dev/null
clojure -Sdeps "$oracle" -M:oracle -m seq-cases verify "$out/gold"
