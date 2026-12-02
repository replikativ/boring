# Jolt

On [Jolt](https://github.com/jolt-lang/jolt), require `[boring.core :as b]` from the ordinary `org.replikativ/boring` Maven dependency. Jolt loads `boring/core.jolt` in place of the JVM namespace. It is a portable codec, `boring.plain`, under the JVM's API. It writes the JVM's bytes and reads them back to the same values.

## What is covered

All of CBOR and every Clojure and Java type the JVM writes, under the same rules:

- **Profiles.** `:clojure`, `:interop`, `:archival`, `:canonical` and `:canonical-rfc7049`, validated by the `boring.options` namespace the JVM and ClojureScript share.
- **Writer options.** Text references, seq markers, metadata, `:float-policy`, shapes, and `:encode-fallback`.
- **Decoding.** The decoders take the JVM's budgets and policies: `:max-depth`, `:max-items`, `:tolerate-unknown-tags`, `:on-unknown-record`, `:instant-type`, `:date-type`, `:validate-utf8`, `:check-duplicate-keys` and `:auto-construct-records?`.
- **CBOR input.** Indefinite-length items, half floats, simple values and unknown tags are read, and errors carry the JVM's `:type`.
- **Types.**
  - Numbers: big integers, decimals and ratios.
  - Time and identifiers: dates, instants, durations, local dates, periods, UUIDs and URIs.
  - Text-like values: regexes and characters.
  - Throwables.
  - Clojure collections: sorted maps and sets, queues, records and tagged literals.
  - Arrays: primitive arrays and matrices (RFC 8746), and boolean, char, String and Object arrays.
- **Registries.** `tag-registry`, `register-tag`, `register-record`, `register-records` and `register-record-class`.
- **API.**
  - Encoding: `encode`, `encode-indexed` and `build-index`.
  - Writers: `writer`, `encode-into!`, `encode-buffered!`, `buffer`, `write-to!`, `write-to-buffer!`, `write-indexed!`, `write-seq!` (which seals the JVM's offset index) and `seal-index!`.
  - Decoding: `decode`, `decode-at`, `reader`, `decode-with`, `decode-seq` and `decode-seq-from`.

Navigation (`boring.nav`), mmap and in-place editing are JVM-only.

## Where Jolt differs

Each difference comes from the Jolt runtime, not from the codec:

- **One integer type.** A big integer that fits a long is a Long on Jolt, so it is written as an integer. The JVM's tag-2 form of such a value is read back as a Long. A tag-30 ratio that reduces to an integer is written as an integer, where the JVM writes a `BigInt`.
- **No lone surrogates.** Jolt strings hold Unicode scalar values. A string built from a lone surrogate already holds U+FFFD, so there is nothing to refuse.
- **Map and set order.** Unsorted maps and sets keep their iteration order, which matches the JVM's for the same keys.

## Tests

Run `test-jolt/check.sh` with a JDK, the Clojure CLI and unzip. On x86-64 Linux it downloads the pinned stock Jolt release and checks its digest. To use an installed runtime, set `JOLT` to an absolute executable path.

The script stages the built jar and its embedded POM in a temporary Maven repository. Consumers with only test code on their source path then check Jolt against the jar:

- **JVM oracles.** The JVM writes fixtures, and Jolt must write the same bytes and read the JVM's bytes back:
  - canonical order and limits;
  - indexes;
  - records;
  - sequences and sealed `write-seq!` files;
  - numbers;
  - `profile_cases.clj`, about a hundred values under ten profile and option sets. Each goes through `encode` and `encode-indexed`, then the JVM's bytes are re-encoded under the same options and under the defaults, and indexed and sealed at a non-zero offset.
  - `hostile_cases.clj`, about 6000 short and mostly malformed inputs. Each goes through `decode`, `decode-seq` and `decode-seq-from`, and Jolt must give the same values and error types as the JVM.
  - `api_cases.clj`, argument handling: bad sources, offsets, borrowed buffers and option and registry validation. Where the JVM lets a raw host exception escape, Jolt must raise a typed error instead.
- **Round trip.** The JVM reads back the sequences Jolt wrote.
- **Shared suites.** The cljc suites the JVM and ClojureScript run (conformance, golden, generative and the rest, listed in `shared_suites.clj`) run on Jolt against the same jar. The suites mark the few places Jolt's runtime differs with a `:jolt` reader branch.
