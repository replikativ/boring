package org.replikativ.boring;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CBOR writer over a growable byte[].
 *
 * The hot path is byte[] + static final VarHandles, NOT FFM MemorySegment.
 * Measured 1.477 ns/long and 0.327 ns/byte against 1.750 / 0.953 for a heap
 * MemorySegment. Requires JDK 9+, and no flags -- an FFM path would need
 * --enable-native-access on current JDKs.
 *
 * Re-measured since against a NATIVE segment, which that first round never
 * covered. Naively, big-endian access to an off-heap segment costs 5.63 ns
 * against 1.37 for byte[] on stock HotSpot 25 -- but that 4.1x is the JIT
 * declining to intrinsify a non-native ValueLayout, not a cost of off-heap
 * memory, and it vanishes if you access in native order and call
 * Long.reverseBytes (a bswap intrinsic): 1.38 ns, byte-identical output.
 *
 * So FFM is available at parity on stock HotSpot, and byte[] is kept for
 * reasons other than raw scalar speed: no --enable-native-access, JDK 9+
 * rather than 22+, endian-neutrality without a manual swap, and an encode path
 * that already measures 0 bytes/op allocated. Graal additionally penalises
 * native-segment WRITES 1.6x. doc/PERFORMANCE.md has the tables, and the
 * caveat that matters more than any of them: those figures come from a tight
 * loop over a constant layout, where the JIT hoists the bounds and liveness
 * checks out. A recursive decoder does not get that, and measured 14-50%
 * slower when it was actually built that way.
 *
 * This class comment used to end "prototype scope: bignums, ratios, instants,
 * typed arrays and the tag registry are not here yet." All of those ship. See
 * doc/COMPATIBILITY.md for the complete list of what is emitted.
 */
public final class Writer {

    private static final VarHandle SHORT_BE =
        MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle INT_BE =
        MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG_BE =
        MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    // CBOR major types, pre-shifted into the header byte's high 3 bits.
    private static final int UINT   = 0 << 5;
    private static final int NINT   = 1 << 5;
    private static final int BYTES  = 2 << 5;
    private static final int TEXT   = 3 << 5;
    private static final int ARRAY  = 4 << 5;
    private static final int MAP    = 5 << 5;
    private static final int TAG    = 6 << 5;
    private static final int SIMPLE = 7 << 5;

    private static final int TAG_IDENTIFIER = 39;   // keywords / symbols
    private static final int TAG_STRINGREF  = 25;
    private static final int TAG_SR_NS      = 256;
    private static final int TAG_SET        = 258;

    private static final int TAG_POS_BIGNUM = 2;
    private static final int TAG_NEG_BIGNUM = 3;
    private static final int TAG_DATETIME   = 0;   // RFC 3339 string
    private static final int TAG_EPOCH      = 1;   // seconds since 1970
    private static final int TAG_RATIONAL   = 30;  // [numerator denominator]
    // Registered tags for JVM types that would otherwise have no portable
    // representation. All three are standard, so a foreign reader gets a real
    // URI or regex rather than an opaque blob -- which is the whole reason to
    // prefer them over inventing private numbers.
    private static final int TAG_URI        = 32;  // RFC 8949 3.4.5.3
    private static final int TAG_DURATION   = 1002; // RFC 9581 4
    private static final int TAG_FULL_DATE  = 1004; // RFC 8943, RFC 3339 full-date
    private static final int TAG_REGEX      = 35;  // RFC 7049 2.4.4.3
    private static final int TAG_UUID       = 37;
    private static final int TAG_GENERIC_OBJ = 27;  // records

    /**
     * Reserved tag-27 type names for Clojure collections CBOR cannot otherwise
     * distinguish. A sorted map is a CBOR map and a queue is a CBOR array, so
     * without a marker they come back as a plain map and a vector -- value-equal,
     * and the wrong type.
     *
     * The names carry a SLASH, which a JVM class name never does (they use
     * dots), so they cannot collide with a user record's wire name.
     *
     * A foreign reader with no idea what these are still gets the entries, in
     * order, under a self-describing name -- which is the whole argument for
     * tag 27 over a private tag.
     */
    private static final String NAME_SORTED_MAP = "clojure/sorted-map";
    private static final String NAME_SORTED_SET = "clojure/sorted-set";
    private static final String NAME_QUEUE      = "clojure/queue";
    /** A Clojure seq (`seq?`), around an ordinary array -- see {@link #seqs}. */
    private static final String NAME_SEQ        = "clojure/seq";
    private static final String NAME_WITH_META  = "clojure/with-meta";

    /**
     * Reserved names for types CBOR has no registered tag for, where the
     * untagged encoding would be value-WRONG rather than merely type-wide.
     *
     * The prefix names the runtime that owns the type: `clojure/` for Clojure's
     * own, `java/` for a JDK class. Character was previously written as a
     * one-character text string, so `{:c \\a}` came back as `{:c "a"}` -- and
     * `(= \\a "a")` is FALSE, so that is silent corruption, not widening.
     * ClojureScript has no character type at all and reads this back as the
     * one-character string, which is the closest thing that exists there.
     *
     * java.time.Period is a DATE amount (years/months/days), not a time
     * amount, so RFC 9581's tag 1002 (duration, seconds) cannot express it and
     * that RFC's tag 1003 means something else entirely -- a start/end
     * interval. The ISO-8601 form is what java.time itself parses.
     */
    private static final String NAME_CHAR       = "clojure/char";
    private static final String NAME_KEYWORD    = "clojure/keyword";
    private static final String NAME_SYMBOL     = "clojure/symbol";
    private static final String NAME_PERIOD     = "java/period";
    private static final String NAME_INSTANT    = "java/instant";

    /**
     * Array types RFC 8746 does not cover. Its typed arrays are NUMERIC only,
     * so these four had no encoding at all and threw
     * :boring/unsupported-type -- while nippy carries every one of them.
     *
     * A plain CBOR array would lose the type: `(= (boolean-array [true])
     * [true])` is false, so returning a vector is the silent corruption a
     * Character becoming a String was, not the value-preserving widening
     * Byte -> Long is.
     *
     * char[] carries its content as a TEXT STRING rather than an array of
     * one-character frames: same information, a fraction of the bytes, and a
     * foreign reader sees something it can use.
     */
    /**
     * Exceptions as DATA, never as a serialized object.
     *
     * nippy carries a Throwable through Java serialization, which is the
     * mechanism behind the deserialization CVE family and produces bytes no
     * non-JVM reader can interpret. These carry the three fields that survive
     * a process boundary meaningfully -- type, message, cause -- as ordinary
     * CBOR, so a Python peer reads them.
     *
     * The STACK TRACE is deliberately dropped. It is large, it is meaningless
     * in the receiving process, and it leaks absolute source paths and
     * internal class names to whoever receives the message.
     *
     * An `ex-info` keeps its data map and reconstructs as a real ExceptionInfo.
     * Any other Throwable reconstructs as an ExceptionInfo too, carrying the
     * original class name under :boring/throwable-class -- reinstantiating an
     * arbitrary Throwable class would mean resolving a class name from the
     * wire, which is the one thing the reader does not do.
     */
    private static final String NAME_EX_INFO   = "clojure/ex-info";
    private static final String NAME_THROWABLE = "java/throwable";

    private static final String NAME_BOOLEAN_ARRAY = "java/boolean-array";
    private static final String NAME_CHAR_ARRAY    = "java/char-array";
    private static final String NAME_STRING_ARRAY  = "java/string-array";
    private static final String NAME_OBJECT_ARRAY  = "java/object-array";

    /**
     * Shaped array: an array whose elements are all maps sharing one key set,
     * encoded as [keys, [values-per-row...]] so the keys appear ONCE.
     *
     * Measured motivation: stripping per-record keys took datom-maps-200 CLJS
     * decode from 612 to 230 us, and 9952 to 4947 bytes.
     * Per-record key work was the entire remaining gap.
     *
     * Applied at the CONTAINER level rather than per record on purpose: a
     * per-record tag would cost 3-5 bytes 200 times over, one tag for the array
     * costs 3 bytes once.
     *
     * PROVISIONAL, pending IANA registration — see doc/COMPATIBILITY.md.
     *
     * This was 40000 until a check of the IANA registry found 40000 is ALREADY
     * ASSIGNED, to ur:known-value (Blockchain Commons). That was a live
     * collision, not a hypothetical one: two specifications claiming the same
     * tag means a document's meaning depends on who is reading it.
     *
     * 39649 was chosen to be hard to collide with rather than tidy. It is odd
     * and non-round, because registrants take round numbers and contiguous
     * blocks, and it sits mid-gap in 39000-39999 — the one clean First-Come-
     * First-Served span below the dense ur: cluster that occupies most of
     * 40000-40918.
     *
     * A decoder that does not know this tag surfaces a TaggedValue rather than
     * misreading anything, so a future collision degrades to "unrecognised
     * extension", never to silent corruption.
     */
    private static final int TAG_SHAPED_ARRAY = 39649;

    // RFC 8746 typed arrays, little-endian variants. LE is the zero-copy path
    // on both a JVM bulk write and a JS TypedArray view.
    /**
     * RFC 8746 multi-dimensional array, row-major: 40([[dims...], flat-array]).
     *
     * Exists because a 2D primitive array previously had NO encoding at all --
     * `double[][]` threw "no encoding for [[D". The registered form composes
     * with the typed arrays already emitted for the 1D case, so a matrix costs
     * one tag plus a dimensions array on top of a bulk little-endian copy.
     *
     * Only RECTANGULAR arrays take this path -- including a ZERO-ROW one, which
     * is 0x0 and whose element type is known from the array's own class. A
     * ragged array is not a multi-dimensional array in RFC 8746's sense, so it
     * falls back to a plain CBOR array of typed arrays.
     *
     * That fallback preserves the VALUES but not the type: a ragged
     * `double[][]` decodes as a vector of `double[]`, not as `double[][]`. The
     * comment here used to say "still round-trips", which is true of the
     * numbers and false of the type -- the distinction this library otherwise
     * takes care to keep. Declaring it rather than fixing it: a type-preserving
     * frame for ragged matrices would be a private tag, and RFC 8746 has
     * nothing to say about them.
     */
    private static final int TAG_MULTI_DIM_ROW = 40;

    private static final int TAG_ARR_S16_LE = 77;
    private static final int TAG_ARR_S32_LE = 78;
    private static final int TAG_ARR_S64_LE = 79;
    private static final int TAG_ARR_F32_LE = 85;
    private static final int TAG_ARR_F64_LE = 86;

    private static final VarHandle SHORT_LE =
        MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE =
        MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
        MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private byte[] buf;
    private int pos;

    /**
     * Type-preservation policy. When true (the default), a value is encoded in
     * the width of its source type rather than the narrowest form that fits:
     * a Double stays f64, a Float stays f32, a BigInt stays a tagged bignum.
     * When false, RFC 8949 preferred serialisation applies.
     *
     * This governs floats AND bignums — both are cases where the compact
     * encoding silently changes the type on the way back. See
     * datahike's dump requirements, and doc/COMPATIBILITY.md for which
     * profiles accept the loss.
     */
    public boolean preserveWidth = true;
    public boolean stringref = true;

    /**
     * Carry Clojure metadata, as `27(["clojure/with-meta", [meta value]])`.
     *
     * On by default, matching nippy's `*incl-metadata?*`, and for the same
     * reason it matters here: `=` IGNORES metadata in Clojure, so dropping it
     * passes every value-equality test. A limitation no test can see is the
     * dangerous kind -- it is the same shape as Character silently becoming a
     * String.
     *
     * Paid only when metadata is actually present, so a value without it is
     * byte-identical to before.
     *
     * The metadata map must itself be encodable. Attaching a function or a live
     * object to a value now makes that value fail to encode, where previously
     * the metadata was silently discarded. That is the intended trade: loud
     * beats silent. Set false to restore the old behaviour.
     */
    public boolean inclMetadata = true;

    /** Consumed on entry to writeValue, so the wrapper is not re-applied to the
     *  value it just wrapped -- while children still get their own metadata. */
    private boolean metaWrapped = false;

    /**
     * Canonical map key ordering: RFC 8949 §4.2.1, keys sorted bytewise
     * lexicographically by their *encoded* form.
     *
     * NOTE this differs from clj-cbor, which uses RFC 7049's length-first then
     * lexicographic rule (codec.clj:361). Both are deterministic; they are not
     * the same order. Reading old clj-cbor dumps is unaffected (ordering is a
     * writer concern), but a re-export will not be byte-identical to one
     * produced by clj-cbor.
     *
     * Implies stringref off — a stringref makes a key's encoding depend on what
     * was encoded before it, which is incompatible with sorting by encoding.
     * Buffers each key to compare it, so this is not the hot path.
     */
    public boolean canonical = false;

    /**
     * Use clj-cbor's / RFC 7049's length-first-then-lexicographic key order
     * instead of RFC 8949 §4.2.1's bytewise order.
     *
     * Default is the RFC 8949 rule, because signature verification is the point
     * of canonical output and every non-Clojure CBOR canonicaliser implements
     * that rule — the legacy order would make a signed dump verifiable only
     * from Clojure. Set true only to reproduce clj-cbor's exact bytes.
     */
    public boolean legacyCanonicalOrder = false;

    /**
     * Permit emitting simple values 24-31, which RFC 8949 §3.3 forbids
     * ("an encoder MUST NOT issue two-byte sequences that start with 0xf8 and
     * continue with a byte less than 0x20"). Off by default. Turn on only to
     * round-trip a third-party document byte-identically.
     */
    public boolean permitReservedSimpleValues = false;

    /**
     * Emit shaped arrays where an array's elements all share a key set.
     * Off by default: it costs ~3 bytes on an array that turns out not to be
     * homogeneous-and-repetitive, and it is a wire feature a peer must
     * understand. datahike's chunked dumps are the case it exists for.
     */
    /**
     * Resolved encode options, for callers that create the writer once.
     *
     * Held as Object because they are a Clojure map and this class knows
     * nothing about them -- boring.core resolves them at writer construction
     * and reads them back on every 2-arity encode. The point is to stop
     * resolving them PER CALL: `resolve-opts` merges the caller's map over a
     * profile's defaults, which allocated ~230-300 B on every single encode.
     * A navigable log pays that on every event, because navigation requires
     * `:stringref false` and so cannot use the nil-opts fast path.
     */
    public Object opts;

    public boolean shapes = false;

    /**
     * Write a Clojure seq (any {@code ISeq}: lists, lazy seqs, conses, ranges)
     * as tag 27 {@code ["clojure/seq", <array>]}, so it decodes as a seq
     * rather than a vector. The payload is the same array the bare encoding
     * writes, shaped or indexed exactly as it would be, so a reader that does
     * not know the name still gets the elements.
     *
     * Off here, on under {@code :profile :clojure} and {@code :archival}, which
     * is what {@code boring.core} configures. A raw {@code new Writer(n)} keeps
     * the plain-CBOR reading of a sequence. Without the marker {@code '(count ?v)}
     * came back {@code [count ?v]}: equal under {@code =}, but not {@code seq?},
     * and with a different hasch content address.
     */
    public boolean seqs = false;

    /**
     * Write a java.time.Instant as tag 27 {@code ["java/instant", [seconds,
     * nanos]]}. Tag 0, the other form, is read as a java.util.Date, which
     * drops what is below a millisecond. Off here, as {@link #seqs} is.
     */
    public boolean instants = false;

    /**
     * Encode-side nesting cap. The reader has had one since §10j; the writer had
     * nothing, so a 200k-deep vector — or a self-referential java.util.List —
     * threw StackOverflowError, an Error that `catch Exception` does not stop.
     * Reachable whenever a decoded document is re-encoded.
     */
    public int maxDepth = 1024;
    /**
     * Called with a value that has no encoding; its result is written instead.
     * Null (the default) throws :boring/unsupported-type as before.
     */
    public clojure.lang.IFn encodeFallback = null;
    private boolean inFallback = false;

    /** Depth already consumed by the parent, for a canonical scratch writer. */
    private int depthOffset = 0;
    private int depth;

    /** User tag handlers consulted when nothing built-in matches. */
    public TagRegistry registry = TagRegistry.EMPTY;

    /** Reused across canonical maps — allocating one per map made canonical
     *  encoding 4.4x slower than plain on keyword-keyed maps. */
    private Writer canonicalScratch;

    // ---- container index, captured while encoding -------------------------
    //
    // The writer already knows every offset it is about to write to, and it
    // knows a container's entry count before emitting a byte of it. So the
    // index falls out of encoding rather than out of a second pass over the
    // result, which is what `boring.core/index-walk` does. That walk cannot
    // beat 31% of encode time no matter how it is written, because CBOR
    // containers are element-counted and stepping over a subtree means walking
    // it. Nothing here needs a subtree's LENGTH -- only where its entries
    // start -- which is why the same property that makes reading expensive
    // makes writing free.
    //
    // Off unless `setIndex` is called. `idxStride == 0` is the off switch and
    // is checked once per container, never per byte.
    //
    // DELIBERATELY NOT inherited by `canonicalSubWriter`: a scratch writer
    // encodes map keys into its OWN buffer, so any node it recorded would
    // carry offsets into bytes that get copied elsewhere. See the assertion
    // there.

    private int idxStride = 0;
    /**
     * The `:index-min` floor. MUST equal `boring.core/default-index-min` --
     * the two index builders apply it independently and must decide the same
     * way, which is the divergence class of #30, #34 and #43.
     *
     * <p>4, down from 16. See `boring.core/default-index-min` for the
     * measurements and for why the sweep stopped at 4 rather than 2.
     */
    private int idxMinEntries = 4;
    /** Added to every recorded offset, so `write-seq!` gets file offsets. */
    private long idxBase = 0;

    // NULL UNTIL AN INDEX IS ACTUALLY BUILT. These were field initialisers,
    // so every Writer paid for them -- including the ones `encode` builds,
    // which can never index: `encode` emits one CBOR item and refuses to
    // append a frame, by design.
    //
    // Measured against the merge base on one machine, back to back: a Writer
    // cost 9 408 bytes where it had cost 512, and `(writer 256)` went from
    // 0.060 to 1.437 us -- 24x. That is the whole of a 3.9-5.2x regression on
    // small-payload encode, and it is invisible on large ones because a fixed
    // ~1.4 us disappears into an 83 us datom encode. `encode` is the primary
    // API and the one every small message goes through.
    //
    // Lazily allocated at the two points that grow them, `reserveNode` and
    // `idxItem`, both of which already run only while indexing.
    private long[] idxOffs;
    private int[] idxCnts;
    private boolean[] idxSrt;
    private long[][] idxSlots;
    /** Each node's `walk`: the mean number of CBOR items a scan crosses to
     *  reach a random entry of that container. NEVER GOES ON THE WIRE -- it is
     *  a writer-side decision input, read once to decide whether the node is
     *  worth keeping and then discarded. Exposed only so the byte walk can be
     *  held to the same number. */
    private long[] idxWalk;

    /**
     * WHERE A BINARY SEARCH STARTS TO REPAY THE FRAME, in mean prefix items.
     *
     * Derived by measurement, not fitted: on `:archival` (sorted keys) the
     * crossing sits around walk 60 -- walk 31 measured 0.95x, walk 63 1.21x,
     * walk 255 3.51x. A round number off a flat curve. Being off by 2x costs
     * ~10%; being off by the METRIC costs 2-3x, which is what choosing items
     * over bytes and over subtree size was about.
     */
    private static final long WALK_THRESHOLD = 64;

    /**
     * Mean prefix items an unsorted map must cross per ENTRY to earn a node.
     * `walk` is that mean over the whole container, so the test is
     * {@code walk >= UNSORTED_WALK_PER_ENTRY * n}.
     *
     * THE AXIS IS ITEMS, NOT BYTES. This replaces a direct budget on the
     * anchors' size -- "at most a tenth of the container" -- whose javadoc
     * argued that `walk` could not express the trade. It had it backwards:
     * BYTES cannot express it. An unsorted map is usable only at stride 1, so
     * its node buys exactly one thing, skipping each VALUE instead of walking
     * it, and what that is worth depends on how many CBOR items a value is --
     * not on how many bytes.
     *
     * Measured, same n, near-identical bytes per entry, opposite verdicts:
     *
     *   values                    B/entry   n=20    n=64    n=200
     *   400-char strings (1 item)     409  0.30x   0.64x    0.67x
     *   100-int vectors (101 items)   184  0.78x   2.61x   14.21x
     *
     * The old rule admitted both. A big string is the exact shape it cannot
     * help -- one cheap skip either way -- and konserve-shaped records are
     * mostly that, which is why `:index-min 16` had to mask it.
     *
     * Swept over n in {8, 32, 128, 512} x items-per-entry in {1, 4, 16, 64,
     * 256}. Every admitted node at 16 items per entry or more measured at
     * least 1.84x, up to 18.13x; 4 items per entry straddled (0.77x at n=32,
     * 2.62x at n=512), and 1 loses everywhere. 4 mean items per entry -- this
     * constant, against `walk` which is a half-sum -- sits below the clear
     * wins and above every measured loss.
     */
    private static final long UNSORTED_WALK_PER_ENTRY = 4;

    /** Set when a node has been refused, cleared by {@link #compactNodes}. */
    private boolean idxDirty;

    /**
     * Scratch space for a MAP's anchors, used as a stack.
     *
     * A map captures one anchor per ENTRY, because which stride it wants is
     * not known until its last key has been compared. Allocating `long[n]` per
     * map to find that out cost 3.9x to 16.4x more than the old
     * `long[n/stride]`, measured -- and worst on the shape `write-indexed!`
     * exists for: 500 rows of 20-entry maps allocated 88 KB of anchor arrays
     * whose nodes were then all REFUSED, pure per-encode garbage.
     *
     * Containers nest, so this is a stack: each map claims a region, fills it,
     * and pops it. `fillNodeScratch` copies out only the anchors it keeps, at
     * the stride it chose, so the surviving array is right-sized and the
     * speculative part is reused rather than collected.
     *
     * ARRAYS ARE NOT ROUTED THROUGH IT. They capture at the file's stride
     * already -- they can never become unsorted maps -- so they were unchanged
     * by the regression (1.00x measured) and would only pay an extra copy.
     */
    private long[] idxScratch;
    private int idxScratchTop;

    /** Claim `n` longs of scratch, returning the base. */
    private int idxScratchClaim(int n) {
        if (idxScratch == null) idxScratch = new long[Math.max(64, n)];
        else if (idxScratchTop + n > idxScratch.length) {
            int cap = idxScratch.length;
            while (cap < idxScratchTop + n) cap <<= 1;
            idxScratch = java.util.Arrays.copyOf(idxScratch, cap);
        }
        int base = idxScratchTop;
        idxScratchTop += n;
        return base;
    }

    private static final long[] NO_LONGS = new long[0];
    private static final int[] NO_INTS = new int[0];
    private static final boolean[] NO_BOOLS = new boolean[0];
    private static final Object[] NO_OBJS = new Object[0];
    private int idxN = 0;

    /**
     * Begin (or end) a capture session. `stride` of 0 turns capture off.
     *
     * Discards anything captured so far. Index state deliberately survives
     * {@link #reset()} -- `write-seq!` resets the writer once per item while
     * the nodes accumulate across the whole sequence -- so there has to be some
     * other point at which a fresh start is declared, and this is it. Without
     * that, a caller who enabled capture once and then encoded many unrelated
     * values accumulated nodes forever, with offsets from documents that no
     * longer exist.
     *
     * Use {@link #idxBase(long)} to move the base between items of one
     * sequence; that is the operation that must NOT discard.
     */
    public void setIndex(int stride, int minEntries, long base) {
        this.idxStride = stride;
        this.idxMinEntries = minEntries;
        this.idxBase = base;
        idxReset();
    }

    /** Move the offset base without disturbing what has been captured. */

    // ---- sequence offsets -------------------------------------------------
    //
    // `write-seq!` also wants the offset of every Nth top-level ITEM, which it
    // knows from its own running byte count. Two earlier homes for that list
    // both cost more than this one:
    //
    //   java.util.ArrayList  boxes an Integer per item -- at stride 1 that is
    //                        one allocation per record
    //   a Clojure volatile   avoids the boxing and costs MORE: three volatile
    //   holding an int[]     reads and two volatile writes per anchor, and a
    //                        volatile write is a store barrier. Measured, this
    //                        was slower than the boxing it replaced.
    //
    // A plain Java field needs neither. The writer is already the mutable thing
    // in this picture and is not thread-safe anyway, so there is nothing for a
    // barrier to protect.

    /**
     * CBOR items emitted so far, ONE PER HEAD. The input to the `walk` metric.
     *
     * NOT `idxItems` below, which counts top-level SEQUENCE items and is
     * refused at Integer.MAX_VALUE because the frame stores it as an int32.
     * This one counts every head at every depth, is never written to the wire,
     * and is only ever read as a DIFFERENCE between two points in one
     * container -- so it may wrap without consequence and is not bounded.
     *
     * Counted at the emit sites (`head`, `headU64`, `u8`, the three float
     * writers, and the two-byte simple form) rather than once per `writeValue`,
     * because the number has to match what a STRUCTURAL WALK over the same
     * bytes counts -- `Reader.skipCountingFrom` -- and a walker sees heads, not
     * calls. A shaped array is the case that separates the two: its reader
     * consumes the outer, keys, rows and row heads inline, so counting
     * `writeValue` calls would miss four containers per row.
     */
    private long idxItemsWritten;

    /** Null until the first anchored item -- see the node arrays above. 8 KB
     *  on every Writer was the largest single piece of that regression. */
    private long[] idxSeq;
    private int idxSeqN = 0;
    private long idxItems = 0;
    private int idxItemCountdown = 1;

    /**
     * A top-level item begins at `off`. Records an anchor every `stride`th one
     * and counts them all, so the caller needs no per-item state of its own.
     */
    public void idxItem(long off) {
        if (idxStride <= 0) return;
        if (--idxItemCountdown == 0) {
            if (idxSeq == null) idxSeq = new long[1024];
            else if (idxSeqN == idxSeq.length)
                idxSeq = java.util.Arrays.copyOf(idxSeq, idxSeqN * 2);
            idxSeq[idxSeqN++] = checkedOffset(off);   // already file-relative
            idxItemCountdown = idxStride;
        }
        // COUNTED AS A LONG AND REFUSED AT THE BOUNDARY, rather than wrapped.
        //
        // The index frame carries this count in an int32 array, alongside the
        // per-container counts -- widening it would change the wire format of
        // every file, for a limit no in-memory container can reach anyway. So
        // the sequence count keeps the wire type it has and the writer stops at
        // it, HERE, at the item that would overflow rather than at the end of a
        // multi-hour job with a silently wrong footer.
        //
        // Reachable: the offsets went 64-bit precisely so files past 2 GiB
        // work, and 2^31 items is a ~64 GB datom dump, not a theoretical bound.
        // `:index 0` writes such a sequence with no index at all.
        if (idxItems == Integer.MAX_VALUE)
            throw Err.of("index-too-large",
                "boring: a sequence index cannot describe more than "
                + Integer.MAX_VALUE + " items; write this sequence with :index 0");
        idxItems++;
    }

    /** How many top-level items `idxItem` has seen. Never above
     *  {@code Integer.MAX_VALUE}: {@link #idxItem} refuses to go past it. */
    public long idxItemTotal() { return idxItems; }

    /** CBOR items emitted so far, one per head. See {@link #idxItemsWritten}.
     *  Exposed for the property test that holds this count and
     *  {@code Reader.skipCountingFrom} in agreement. */
    public long itemsWritten() { return idxItemsWritten; }

    /** Offsets of every `stride`th top-level item. */
    public long[] idxItemOffsets() {
        return idxSeq == null ? NO_LONGS : java.util.Arrays.copyOf(idxSeq, idxSeqN);
    }

    public void idxReset() {
        // Null the slot references, do not merely forget the count. Each slot
        // is its own int[], so leaving them reachable pins one array per
        // indexed container for the life of the writer -- and a writer is meant
        // to be long-lived and reused. Same reasoning, and the same fix, as the
        // stringref key table below.
        if (idxSlots != null && idxN > 0)
            java.util.Arrays.fill(idxSlots, 0, idxN, null);
        idxN = 0;
        idxDirty = false;
        // The stack unwinds with the containers, but an exception mid-document
        // leaves it wherever it stopped. Both entry points reset on the throw
        // path, so this is where it is put right.
        idxScratchTop = 0;
        idxSuspend = 0;
        idxSeqN = 0;
        idxItems = 0;
        idxItemCountdown = 1;
    }
    // ---- node accessors -----------------------------------------------
    //
    // THESE ARE NOT PURE READS. Each one compacts first, and compaction
    // RENUMBERS slots -- so calling any of them while a container is still
    // being written would renumber under the `int slot` locals that in-flight
    // `writeMapValue`/`writeArrayOf`/`writeRecordFields` frames are holding,
    // and those frames would then fill the wrong node.
    //
    // Safe today because nothing calls them mid-document: both seal paths
    // (`core/write-seq-resolved!`, `core/write-indexed-resolved!`) read them
    // after the value has been written, and a custom tag writer never receives
    // the Writer. Written down because "getter" stopped being an accurate
    // description of them and nothing said so.
    public int idxCount() { compactNodes(); return idxN; }
    // Null-safe because the backing arrays are lazy now: a writer that never
    // indexed has none, and `idxN` is 0, so an empty result is the right
    // answer rather than an NPE.
    public long[] idxContainers() {
        compactNodes();
        return idxOffs == null ? NO_LONGS : java.util.Arrays.copyOf(idxOffs, idxN);
    }
    public int[] idxCounts() {
        compactNodes();
        return idxCnts == null ? NO_INTS : java.util.Arrays.copyOf(idxCnts, idxN);
    }
    public Object[] idxSlots() {
        compactNodes();
        return idxSlots == null ? NO_OBJS : java.util.Arrays.copyOf(idxSlots, idxN);
    }
    public boolean[] idxSorted() {
        compactNodes();
        return idxSrt == null ? NO_BOOLS : java.util.Arrays.copyOf(idxSrt, idxN);
    }
    /** Each node's `walk`. Not written to the wire -- see {@link #idxWalk}. */
    public long[] idxWalks() {
        compactNodes();
        return idxWalk == null ? NO_LONGS : java.util.Arrays.copyOf(idxWalk, idxN);
    }

    /**
     * The referenced stringref slots as interleaved `(index, offset)` pairs,
     * ascending by index; empty when nothing was referenced.
     *
     * Ascending because the reader binary-searches it. Sorting here rather than
     * on the reader is the same trade the rest of the frame makes: the writer
     * sees each document once, a reader may open it a million times.
     *
     * Interleaved in one `long[]` rather than two arrays or a list of pairs,
     * because this crosses into Clojure and every wrapper on that boundary is
     * an allocation the sealer would have to unpick again.
     */
    public long[] stringrefPointers() {
        if (srOffs == null || srCount == 0) return NO_LONGS;
        int n = 0;
        for (int i = 0; i <= srMask; i++) if (srKeys[i] != null && srUsed[i]) n++;
        if (n == 0) return NO_LONGS;
        long[] out = new long[n << 1];
        int j = 0;
        for (int i = 0; i <= srMask; i++) {
            if (srKeys[i] != null && srUsed[i]) {
                out[j++] = srVals[i];
                out[j++] = srOffs[i];
            }
        }
        // Insertion sort on pairs. The table is walked in hash order, so this
        // arrives shuffled; `n` is the number of DISTINCT REFERENCED strings,
        // measured at 3-56 on konserve-shaped data, where insertion sort beats
        // boxing the pairs to hand them to a comparator sort.
        for (int a = 2; a < out.length; a += 2) {
            long ki = out[a], ko = out[a + 1];
            int b = a - 2;
            while (b >= 0 && out[b] > ki) {
                out[b + 2] = out[b];
                out[b + 3] = out[b + 1];
                b -= 2;
            }
            out[b + 2] = ki;
            out[b + 3] = ko;
        }
        return out;
    }

    /** Anchors an indexed container of `n` entries needs at the current stride. */
    private int anchorCount(int n) {
        // An EMPTY container needs no anchors. `((0 - 1) / stride) + 1` is 1 in
        // Java, because integer division truncates toward zero -- so an empty
        // container claimed one anchor, the loop never wrote it, and the slot
        // kept a phantom offset of 0 that pointed at the start of the document.
        // Only reachable with `:index-min 0`, but it is a wrong answer waiting
        // rather than a missing optimisation.
        if (n <= 0) return 0;
        return idxStride == 1 ? n : ((n - 1) / idxStride) + 1;
    }

    /**
     * Capture is SUSPENDED inside a map key and inside a set element.
     *
     * `boring.nav` cannot reach either. A map entry is handed out as
     * `MapEntry(realize(key), cursor(value))` -- the key is realised, never a
     * cursor -- and a set is realised whole, so `(get set-cursor 0)` is nil. A
     * node on a container inside one is therefore unusable by construction,
     * exactly like the tag-27 frame's own `[name, args]` array that
     * `frame-payload-array?` drops for the same reason.
     *
     * It also removes a divergence between the two index builders. Canonical
     * maps and sets stage their keys and elements through a scratch writer
     * that never indexes, so the writer already emitted no node there -- while
     * the byte walk descended and emitted one. Same value, two files. Plain
     * maps had the mirror problem: both builders agreed, and both were
     * emitting nodes nothing could use.
     *
     * A counter rather than a flag, because these nest, and it covers the
     * whole subtree for free since `writeValue` recurses beneath it.
     */
    private int idxSuspend;

    private boolean indexing(int n) {
        return idxStride > 0 && idxSuspend == 0 && n >= idxMinEntries;
    }

    /**
     * Claim this container's slot BEFORE its entries are written, and fill it
     * after.
     *
     * Order is the point. A node is only complete when its container ends, so
     * appending on completion yields post-order -- every child before its
     * parent -- and `read-index` binary-searches the container offsets, so it
     * needs them ascending. Claiming at the head instead makes the array
     * pre-order, and a pre-order DFS visits containers in strictly increasing
     * start offset: a container starts before all of its descendants, and
     * siblings ascend. So the array comes out sorted with no sort.
     */
    private int reserveNode() {
        if (idxOffs == null) {
            idxOffs = new long[32];
            idxCnts = new int[32];
            idxSrt = new boolean[32];
            idxSlots = new long[32][];
            idxWalk = new long[32];
        } else if (idxN == idxOffs.length) {
            int m = idxN * 2;
            idxOffs = java.util.Arrays.copyOf(idxOffs, m);
            idxCnts = java.util.Arrays.copyOf(idxCnts, m);
            idxSrt = java.util.Arrays.copyOf(idxSrt, m);
            idxSlots = java.util.Arrays.copyOf(idxSlots, m);
            idxWalk = java.util.Arrays.copyOf(idxWalk, m);
        }
        // MARKED DEAD UNTIL FILLED. `-1` in `idxCnts` means refused, and a
        // slot claimed but never filled -- an exception between here and
        // `fillNode` -- would otherwise inherit the previous document's count
        // and survive compaction as a live node describing nothing. Both
        // library entry points reset on the throw path; an interop caller
        // driving `setIndex` and `encode-buffered!` by hand is not so lucky.
        idxCnts[idxN] = -1;
        idxDirty = true;
        return idxN++;
    }

    /**
    /**
     * ABSOLUTE offsets are 64-bit. They used to be capped at 2 GiB because the
     * index stored them as int32, which made a mapping larger than that
     * unindexable -- historically fine, and not any more.
     *
     * The wire is unchanged for files that do not need the range: `seal-index!`
     * still emits int32 when every offset fits, so an existing file is
     * byte-identical, and promotes to sint64 only when it must. That is the
     * same narrowest-type-that-fits rule the slot deltas already use, and the
     * CBOR tag carries the width so no flag is needed.
     */
    private long checkedOffset(long v) {
        if (v < 0)
            throw Err.of("index-offset-overflow",
                "boring: an index offset came out negative (" + v + ")");
        return v;
    }

    /** The current position as a FILE offset, unchecked.
     *
     *  Anything the index records has to be captured in these terms at the
     *  moment it is observed. A buffer position resolved later is wrong as soon
     *  as a flush has happened in between -- which is precisely the bug the
     *  buffer-size equivalence property caught: a container's start was stored
     *  as `pos` and turned into a file offset at `fillNode` time, by which point
     *  `flushed` had moved, so the same value indexed a container at 58 with a
     *  16-byte buffer and at 0 with a large one. */
    private long absOffset() { return (long) pos + flushed + idxBase; }

    /** A buffer-relative position as a checked, file-relative index offset.
     *
     *  `flushed` is what makes this work while streaming: `off` is a position in
     *  the CURRENT chunk, and everything handed to the sink already sits in
     *  front of it. `idxBase` does the same job for the non-streaming
     *  `write-seq!` path, where each item is encoded whole and the base moves
     *  between items. Exactly one of the two is ever non-zero -- a streaming
     *  `write-seq!` leaves `idxBase` at 0 and lets `flushed` span the items. */
    private long idxOffset(long off) { return checkedOffset(off + flushed + idxBase); }

    /** `off` is a FILE offset, captured by `absOffset()` when the container
     *  started -- not a buffer position to be resolved now. See absOffset(). */
    /**
     * Every `stride`th element of `all`, which holds one entry per anchor at
     * stride 1.
     *
     * A map is CAPTURED AT STRIDE 1 and narrowed here, because which stride it
     * wants is not known until its last key has been compared -- an unsorted
     * map is usable only at stride 1, a sorted one is better served by the
     * file's stride. Capturing at the finer of the two and dropping what is not
     * needed is the only order that works.
     */

    /**
     * A MAP's node, with its anchors still in the scratch stack at `base`.
     *
     * Chooses the node's stride and copies out only what it keeps, so the
     * speculative capture never becomes garbage. See {@link #idxScratch}.
     */
    private void fillNodeScratch(int slot, long off, int n, int base, boolean sorted,
                                 long walkAcc) {
        long walk = n > 0 ? walkAcc / n : 0;
        if (!keepNode(n, sorted, walk, true)) { cancelNode(slot); return; }
        // An unsorted map is only usable at stride 1; a sorted one takes the
        // file's. The reader derives which from the anchor count alone.
        int stride = sorted ? idxStride : 1;
        int m = stride == 1 ? n : ((n - 1) / stride) + 1;
        long[] anchors = new long[m];
        for (int a = 0; a < m; a++) anchors[a] = idxScratch[base + a * stride];
        idxOffs[slot] = checkedOffset(off);
        idxCnts[slot] = n;
        idxSlots[slot] = anchors;
        idxSrt[slot] = sorted;
        idxWalk[slot] = walk;
    }

    /**
     * AN ARRAY's node. Every call site passes an array, so this cannot be a map
     * and cannot be sorted -- it carried `sorted` and `isMap` parameters that
     * were `false` at all eight, and a `downsample` call behind
     * `if (isMap && sorted)` that no caller could reach. A map's node is built
     * by {@link #fillNodeScratch}, which selects its own stride.
     */
    private void fillNode(int slot, long off, int n, long[] anchors, long walkAcc) {
        // FLOOR DIVISION, and the byte walk must divide the same way. `walkAcc`
        // is the SUM of per-entry prefixes; `walk` is their mean. An empty
        // container has no entries to average over and no scan to shorten.
        long walk = n > 0 ? walkAcc / n : 0;
        if (!keepNode(n, false, walk, false)) { cancelNode(slot); return; }
        idxOffs[slot] = checkedOffset(off);
        idxCnts[slot] = n;
        idxSlots[slot] = anchors;
        idxSrt[slot] = false;
        idxWalk[slot] = walk;
    }

    /**
     * Whether this container is worth a node.
     *
     * TWO RULES, because they answer different questions.
     *
     * <p>An ARRAY or a SORTED MAP is reached by a binary search over the
     * anchors, and that repays the frame from about {@link #WALK_THRESHOLD}
     * mean prefix items -- so among the containers that reach here, `walk`
     * decides and the entry count does not.
     *
     * <p>THE ENTRY COUNT STILL GATES WHAT REACHES HERE. `indexing(n)` refuses
     * anything below `:index-min` before a slot is claimed, so a five-entry map
     * beside a large sibling -- walk in the hundreds, entry count 5 -- is still
     * excluded, and that is exactly the container whose scan is expensive. The
     * floor is a capture guard (it avoids sizing an anchor array for a tiny
     * container) that doubles as a policy it should not be making. Lowering it
     * is a separate decision with its own measurements, because it also admits
     * a flood of unsorted stride-1 nodes; it is not made here.
     *
     * <p>An UNSORTED MAP cannot be binary-searched, so at a stride above 1 the
     * reader REFUSES the node outright -- `boring.nav` checks precisely this,
     * because an anchor loop over an unordered map visits every entry exactly
     * as a plain scan does. Writing one is pure cost: measured at 0.43x-0.81x,
     * the frame's open cost buying nothing. So it is not written. At stride 1
     * the node IS usable and today's behaviour is kept unchanged; gating that
     * on `walk` too is a separate change, because it needs a per-node stride
     * to be worth having and that costs a format version.
     *
     * <p>Not applied to the SEQUENCE node, which is synthesised outside this
     * class: that one answers an explicit `:index N` request on `write-seq!`,
     * and a metric must not silently switch off a feature asked for by name.
     */
    private boolean keepNode(int n, boolean sorted, long walk, boolean isMap) {
        // ONE ANCHOR CANNOT ACCELERATE ANYTHING, whatever the walk says.
        //
        // A container of n <= stride entries gets a single anchor, and that
        // anchor is its own first entry -- which the reader already has from
        // `headEndAt`. The binary search lands on it and then scans the whole
        // container: exactly the plain scan, plus the frame's open cost.
        //
        // This is the `stride < n` clause of the measured rule, and it is
        // PROVABLE rather than economic -- the same class as the two rules the
        // reader already enforces. It was nearly dropped as vacuous, which it
        // is only under a per-node stride; under one global stride it is the
        // clause that catches small-n containers whose entries are large. A
        // 16-entry map of 16-element vectors walks 135, clears the threshold
        // comfortably, and measured 0.74x -- a loss, because 16 entries at
        // stride 16 is one anchor.
        // AT THE STRIDE THIS NODE WILL ACTUALLY USE, not the file's. An
        // unsorted map is written at stride 1 and therefore has `n` anchors --
        // asking `anchorCount` at a file stride of 16 said "one anchor" about a
        // node that will have sixteen, and refused every unsorted map of 16
        // entries or fewer. That is the ordinary Clojure map, so the rule
        // silently cancelled the per-node stride it sits beside.
        int nodeStride = (isMap && !sorted) ? 1 : idxStride;
        int m = n <= 0 ? 0 : (nodeStride == 1 ? n : ((n - 1) / nodeStride) + 1);
        if (m < 2) return false;
        if (!isMap || sorted) return walk >= WALK_THRESHOLD;
        // An unsorted map is written at STRIDE 1 whatever the file's stride --
        // it is the only stride that helps one -- so the file's stride does not
        // enter into the decision. What decides is how many ITEMS the node
        // lets each lookup skip, which is what `walk` measures. See
        // UNSORTED_WALK_PER_ENTRY, and note that `bytes` is no longer read:
        // the rule it fed admitted big strings, the one shape a stride-1
        // anchor cannot help.
        return walk >= UNSORTED_WALK_PER_ENTRY * n;
    }

    /**
     * Give up the slot this container claimed.
     *
     * It cannot simply be dropped: `reserveNode` claims BEFORE the entries are
     * written, so a refused parent's slot sits in the middle of the arrays with
     * its own children already filled in behind it. Marked dead here and
     * squeezed out in one pass by {@link #compactNodes}, which preserves
     * relative order -- and relative order IS ascending container offset, which
     * `read-index` binary-searches.
     *
     * `-1` in `idxCnts` cannot collide with a real value: `fillNode` writes
     * only counts >= 0. (The `-1` that appears in CONTAINER offsets is the
     * sequence node's sentinel, added on the Clojure side, and never reaches
     * these arrays.)
     */
    private void cancelNode(int slot) {
        idxCnts[slot] = -1;
        idxSlots[slot] = null;      // release it now rather than at compaction
        idxDirty = true;
    }

    /**
     * Squeeze out refused nodes, once, in place.
     *
     * O(N) with a write pointer rather than a sort: the array is already in
     * ascending container order because slots are claimed at the container's
     * head, and removing elements cannot disturb the order of what remains.
     * (The byte walk sorts instead, because it appends on COMPLETION and is
     * therefore post-order. Two orders, one invariant.)
     *
     * Idempotent, and called from every accessor rather than left to the caller
     * -- there are five of them and forgetting one would report dead nodes as
     * live, which `pack-slots` would then refuse for a reason that names the
     * wrong thing.
     */
    private void compactNodes() {
        if (!idxDirty) return;
        int w = 0;
        for (int i = 0; i < idxN; i++) {
            if (idxCnts[i] < 0) continue;
            if (w != i) {
                idxOffs[w] = idxOffs[i];
                idxCnts[w] = idxCnts[i];
                idxSrt[w] = idxSrt[i];
                idxSlots[w] = idxSlots[i];
                idxWalk[w] = idxWalk[i];
            }
            w++;
        }
        // NULL THE TAIL. Each slot is its own long[], so leaving references
        // above the new count pins one array per refused container for the life
        // of the writer -- and a writer is meant to be long-lived and reused.
        // Same reasoning, and the same fix, as `idxReset`.
        java.util.Arrays.fill(idxSlots, w, idxN, null);
        idxN = w;
        idxDirty = false;
    }

    private static final clojure.lang.Keyword K_N =
        clojure.lang.Keyword.intern(null, "n");
    private static final clojure.lang.Keyword K_TAG =
        clojure.lang.Keyword.intern(null, "tag");
    private static final clojure.lang.Keyword K_VALUE =
        clojure.lang.Keyword.intern(null, "value");

    /**
     * The boring.data types the encoder must recognise, resolved once at class
     * init of this holder.
     *
     * These used to be plain mutable statics assigned by boring.core at load
     * time. That was a data race on paper and a silent-corruption bug in
     * practice: anything reaching Writer without loading boring.core first
     * observed them null, `c == SIMPLE_VALUE_CLASS` was then simply false, and
     * a SimpleValue fell through to the IRecord branch below and encoded as a
     * 33-byte tag-27 record instead of `f8 c8`. No exception, wrong bytes.
     * `:reload-all` had the same effect, by rebinding the classes out from
     * under existing instances.
     *
     * Resolving them here instead makes them `static final`: safely published
     * without volatile, impossible to observe unset, immune to reload, and
     * constant-foldable by the JIT — which plain mutable statics are not. The
     * holder is a separate class so it initialises on first use rather than
     * with Writer, keeping load order irrelevant.
     */
    static final class Data {
        static final Class<?> SIMPLE_VALUE;
        static final Class<?> TAGGED_VALUE;
        static final Class<?> UNKNOWN_RECORD;
        /** UnknownRecord delegates ILookup to its fields, so its own
         *  type/fields must be read through accessors, not keyword lookup. */
        static final clojure.lang.IFn RECORD_TYPE;
        static final clojure.lang.IFn RECORD_FIELDS;
        /** CBOR `undefined`, simple value 23 -- which a shaped row uses to mean
         *  "this key is absent", and which therefore may not also appear as a
         *  row's VALUE. Identity-compared, so this must be the same singleton
         *  `boring.data/undefined` holds and the Reader returns. */
        static final Object UNDEFINED;

        static {
            try {
                clojure.lang.RT.var("clojure.core", "require")
                    .invoke(clojure.lang.Symbol.intern("boring.data"));
                UNDEFINED = clojure.lang.RT.var("boring.data", "undefined").deref();
                SIMPLE_VALUE = clojure.lang.RT.classForName("boring.data.SimpleValue");
                TAGGED_VALUE = clojure.lang.RT.classForName("boring.data.TaggedValue");
                UNKNOWN_RECORD = clojure.lang.RT.classForName("boring.data.UnknownRecord");
                RECORD_TYPE = clojure.lang.RT.var("boring.data", "record-type");
                RECORD_FIELDS = clojure.lang.RT.var("boring.data", "record-fields");
            } catch (Exception e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    // ---- per-namespace symbol table: open addressing, identity-keyed --------
    private Object[] srKeys;
    private clojure.lang.Keyword[] plainKeywords;   // see readsBack; kept by reset
    private int[] srVals;
    private int srMask;
    private int srCount;
    private int srNextIndex;

    /**
     * Where each table entry's DEFINING LITERAL starts, and whether anything
     * ever referenced it. Parallel to `srKeys`/`srVals`, so `rehash` carries
     * them and `reset` clears them with the rest of the namespace.
     *
     * This is what lets an index and a stringref namespace coexist. A reference
     * is only resolvable by a reader that has decoded every preceding string --
     * which is exactly what an index exists to avoid -- so the frame carries
     * (index -> defining offset) for the referenced entries and the reader
     * resolves by jumping instead of by remembering.
     *
     * ONLY THE REFERENCED ONES ARE EMITTED, which is why `srUsed` exists at all
     * rather than the offsets being written densely: a slot nothing points at
     * costs a reader nothing to be missing. On 200 records of konserve shape
     * that is ~56 pairs against ~256 dense offsets.
     *
     * ALLOCATED ONLY WHEN INDEXING (`idxStride > 0`). A stringref-only writer --
     * every `:clojure` encode -- must not pay a long[] and a boolean[] plus a
     * store per literal for a frame it will never seal. Both arrays stay null
     * and every use below is guarded.
     */
    private long[] srOffs;
    private boolean[] srUsed;

    /**
     * Staging window for the degenerate-frame decision in `write-indexed!`.
     *
     * <p>An indexed write seals a frame whenever it opens a stringref
     * namespace, even with no container worth a node, and on a small value
     * that frame is most of the file. A buffered caller can simply not emit
     * it; a streaming one has to hold the first bytes back to have the choice.
     *
     * <p>ALLOCATED ONCE PER WRITER, not per call. Per-call it measured a 3.4x
     * allocation regression on `write-indexed!` -- 1320 B/op to 4488 -- which
     * is worse than the frame it removes. Reused it is 376 B/op, because the
     * frame is no longer sealed at all. Like every other scratch here it is
     * lazy, kept for the life of the writer, and released by {@link #trim()}.
     */
    private byte[] idxStaging;

    /** The staging window, allocated on first use. */
    public byte[] stagingWindow(int cap) {
        if (idxStaging == null || idxStaging.length < cap) idxStaging = new byte[cap];
        return idxStaging;
    }

    /** What {@link #trim()} goes back to. */
    private final int initialSize;

    public Writer(int initialSize) {
        this.initialSize = Math.max(64, initialSize);
        this.buf = new byte[this.initialSize];
        this.pos = 0;
        // 16, not 256. The table grows by rehash and a reused writer keeps
        // whatever it grew to, so the only cost of starting small is a few
        // rehashes on the FIRST large document -- while starting at 256 cost
        // every writer 2080 B of Object[256] + int[256] whatever it encoded.
        // A fresh writer encoding a three-keyword map allocated 2432 B before
        // writing a byte, against hako's 792 B for the whole operation.
        initSymtab(16);
    }

    private void initSymtab(int cap) {
        srKeys = new Object[cap];
        srVals = new int[cap];
        srMask = cap - 1;
        srCount = 0;
        srNextIndex = 0;
        srOffs = null;
        srUsed = null;
    }

    /**
     * Whether stringref pointers are being captured, allocating the two arrays
     * on the first qualifying literal.
     *
     * Lazy for the reason the symbol table itself is: `setIndex` can be called
     * on a writer that then encodes something with no strings in it at all, and
     * an unconditional allocation here would be paid by every such writer.
     */
    private boolean srTracking() {
        if (idxStride <= 0) return false;
        if (srOffs == null) {
            srOffs = new long[srKeys.length];
            srUsed = new boolean[srKeys.length];
        }
        return true;
    }

    /** Reset for reuse. Keeps the buffer; clears the stringref namespace. */
    public void reset() {
        borrowed = false;              // a new value: the old borrow is over
        // WHILE STREAMING, RESET MEANS "the previous value is finished", so its
        // tail has to reach the sink before `pos` goes to zero -- otherwise a
        // `write-seq!` loop would silently drop the last partial chunk of every
        // item. `flushed` deliberately survives, because it is the running file
        // offset the index is built from and it spans items.
        if (sink != null && pos > 0) flushChunk();
        pos = 0;
        depth = 0;
        metaWrapped = false;
        // srNextIndex is cleared UNCONDITIONALLY, outside the srCount guard.
        //
        // A byte string advances the index counter without adding a lookup key,
        // so srCount stays 0 while srNextIndex does not. Guarding the reset on
        // `srCount > 0` therefore left the counter set after a message whose
        // only qualifying string was a byte string, and the NEXT message's
        // references started at index 1 against a table that begins at 0 --
        // output that does not decode at all. `encode-into!` and `write-seq!`
        // are both advertised reuse paths, so this reached the streaming API.
        srNextIndex = 0;
        if (srCount > 0) {
            java.util.Arrays.fill(srKeys, null);
            srCount = 0;
        }
    }

    /**
     * Give back everything an exceptional job grew, and return the number of
     * bytes of buffer released.
     *
     * A Writer is meant to be long-lived and reused, and every growth it has is
     * one-way: the byte buffer, the stringref symbol table, the index capture
     * arrays, the map anchor stack and the canonical staging writer all keep
     * their PEAK size for the life of the writer. That
     * is the right default -- it is what makes reuse allocation-free -- but a
     * pooled writer that once encoded a 200 MB value then pins a 256 MB buffer
     * forever while it goes back to encoding 200-byte datoms.
     *
     * So the policy is explicit rather than automatic: shrinking on a heuristic
     * would reintroduce exactly the per-message allocation reuse exists to
     * avoid. Call this after a known-large job, not in a loop.
     *
     * Refuses mid-stream, where `buf` holds bytes that have not reached the
     * sink. Safe to call any other time; a trimmed writer is a usable writer.
     */
    public long trim() {
        if (sink != null)
            throw Err.of("bad-argument",
                "boring: trim() during a stream would discard buffered bytes;"
                + " finish the stream first");
        // The same rule, for the same reason, one case wider. `encodeBuffered`
        // lends the caller this buffer; replacing it underneath them is the
        // buffered-mode twin of discarding a stream's tail.
        if (borrowed)
            throw Err.of("bad-argument",
                "boring: trim() would replace a buffer that encode-buffered! has"
                + " lent out. Copy them out first -- encode-into!,"
                + " write-to! or write-to-buffer! all end the borrow -- or"
                + " encode anything else on this writer, which starts a new"
                + " one");
        long freed = buf.length - initialSize;
        if (freed > 0) { buf = new byte[initialSize]; pos = 0; }
        if (srKeys.length > 16) initSymtab(16);
        // Released even when the symbol table was already at its floor, which
        // `initSymtab` above would not have reached: these two are allocated on
        // the first indexed literal, not with the table, so a small table can
        // still be holding them.
        srOffs = null;
        srUsed = null;
        plainKeywords = null;
        idxReset();
        // RELEASED, not reallocated to the default size. `trim()` exists to
        // give memory back, and the arrays are lazy now, so dropping them
        // returns more than shrinking them and costs nothing until the next
        // index is built. A writer that never indexes keeps holding nothing.
        if (idxOffs != null && idxOffs.length > 32) {
            idxOffs = null;
            idxCnts = null;
            idxSrt = null;
            idxSlots = null;
            // AND idxWalk, which was added later and missed here: 262 KB
            // measured, pinned for the life of the writer by the one method
            // whose whole job is to hand memory back. The five arrays grow
            // together in `reserveNode` and must be released together.
            idxWalk = null;
        }
        if (idxSeq != null && idxSeq.length > 1024) idxSeq = null;
        // AND THE STAGING WINDOW, for the same reason as the five above: it is
        // lazy, it is held for the life of the writer, and `trim()` is the one
        // method whose job is to hand memory back. #39 was exactly this
        // omission for `idxWalk`.
        idxStaging = null;
        // THE MAP ANCHOR STACK, which this method's own docstring promised and
        // did not deliver. `idxScratch` grows to the deepest nesting-sum of map
        // entry counts and NEVER shrank: `idxReset` only zeroes the top
        // pointer. Measured on one 200 000-entry indexed map -- buffer 4 MiB ->
        // 256 B, and 1.6 MB of scratch still held afterwards, by the one method
        // whose whole job is to hand memory back.
        //
        // Third time in this method: `idxWalk` above records the second.
        if (idxScratch != null && idxScratch.length > 64) {
            idxScratch = null;
            idxScratchTop = 0;
        }
        // THE CANONICAL STAGING WRITER, for the same reason and with a wider
        // reach: it is a whole Writer, with its own buffer, its own symbol
        // table, and -- because a canonical map can appear inside a canonical
        // map's key -- its own `canonicalScratch`. Dropping the head of that
        // chain drops all of it. It is rebuilt lazily on the next canonical
        // encode, exactly as the index arrays are.
        canonicalScratch = null;
        return Math.max(0, freed);
    }

    public int position() { return pos; }

    /**
     * The internal buffer. Valid bytes are [0, position()). Lets a caller write
     * straight to an OutputStream/channel instead of paying for toByteArray()'s
     * allocate-and-copy on every message — with a reused Writer that copy is
     * the only per-message allocation left, and it is what hako's off-heap
     * `encode-into!` exists to avoid. Contents are overwritten by the next
     * encode; do not retain.
     */
    /**
     * Whether the caller currently holds a BORROWED view of this buffer.
     *
     * `encodeBuffered` hands back a byte count and tells the caller to read the
     * bytes out of `buffer()`; every other entry point copies them out. `pos`
     * cannot tell the two apart -- it is non-zero after both -- and `trim()`
     * replaces the buffer with a fresh, zeroed one. So trimming between an
     * `encode-buffered!` and the `buffer` read it invites gave the caller 25
     * zero bytes for `{:id 7 :name "hello"}`, which `decode` then read as the
     * integer 0. A wrong value out of an ordinary two-call sequence, with no
     * error anywhere.
     */
    public boolean borrowed;

    public byte[] buffer() { return buf; }

    public byte[] toByteArray() {
        borrowed = false;              // copied out: the buffer is ours again
        byte[] out = new byte[pos];
        System.arraycopy(buf, 0, out, 0, pos);
        return out;
    }

    /** Largest array this JVM will reliably allocate. */
    private static final int MAX_BUFFER = Integer.MAX_VALUE - 8;

    // ---- streaming ----------------------------------------------------------
    //
    // With a sink attached the buffer becomes a CHUNK rather than the whole
    // encoding: when it fills, its contents go to the sink and `pos` returns to
    // 0. That makes the memory a document needs bounded by the buffer size
    // instead of by the document, which is the difference between encoding a
    // 1 GB value and holding a second copy of it.
    //
    // The sink is set for the duration of one call and cleared after, rather
    // than living on the writer. `encode`, `encode-buffered!` and `buffer` all
    // depend on the bytes still being present when they return, so a writer
    // that could stream at any moment would quietly break them; a writer only
    // streams while somebody is holding the other end.
    //
    // NOT ATOMIC: once a chunk has gone to the sink it cannot be recalled, so a
    // value that throws part-way leaves a partial prefix on the stream. nippy's
    // `write-typed+meta-to-out!` documents the same property for the same
    // reason. Callers who need all-or-nothing must stage elsewhere.
    private java.io.OutputStream sink;
    private long flushed;

    /**
     * Depth of spans PINNED against flushing: bytes the writer will have to read
     * back, so they must stay in the buffer until it is done with them.
     *
     * This is not about map keys, though they are its only user today. The
     * general hazard while streaming is DEFERRED RESOLUTION -- observing
     * something at one moment and resolving it at a later one, by which point a
     * flush may have invalidated it. There were two instances:
     *
     *   - A container's start, captured as a buffer position and turned into a
     *     file offset at `fillNode` time. That needs no pin: capture it
     *     absolutely when it is observed, which `absOffset()` now does.
     *   - The index's `sorted` flag, which compares the previous key's BYTES
     *     with the current key's. Bytes cannot be made absolute. The previous
     *     key is copied out (see KeyOrder); the current one is read from the
     *     buffer, so it is pinned instead.
     *
     * Without the pin a key split by a flush could not be compared, the
     * container would be marked unsorted, and -- since `sorted` is part of the
     * index frame -- the emitted BYTES would depend on the buffer size. The
     * buffer-size equivalence property caught exactly that.
     *
     * A pinned span larger than the whole buffer grows it, the same concession
     * leaves already get: one CBOR item with a length header cannot be split
     * across chunks.
     */
    private int pinDepth;

    /** Attach `out` and start counting from zero.
     *
     *  `pos` is zeroed here, and that is not tidiness: the first `reset()` of
     *  the stream would otherwise FLUSH whatever a previous unrelated encode
     *  left in the buffer, prefixing the stream with somebody else's bytes. */
    public void beginStream(java.io.OutputStream out) {
        // `sink == null` is ALSO the writer's signal for buffered mode, so a
        // null here did not stream and did not fail: `write-to!` returned 0,
        // wrote nowhere, and left the encoded bytes in the private buffer.
        // False success is the worst of the three outcomes available.
        if (out == null)
            throw Err.of("bad-argument", "boring: the stream sink must not be null");
        sink = out;
        flushed = 0;
        pos = 0;
        pinDepth = 0;
    }

    /** Detach WITHOUT flushing, for a write that threw. Whatever already
     *  reached the sink stays there -- streaming is not atomic -- but the
     *  half-written tail in the buffer must not be appended to it. */
    public void abortStream() {
        sink = null;
        flushed = 0;
        pos = 0;
        pinDepth = 0;
    }

    /** Flush what is left and detach. Returns the total bytes handed to the sink. */
    public long endStream() {
        if (sink != null && pos > 0) flushChunk();
        long n = flushed;
        sink = null;
        flushed = 0;
        return n;
    }

    /** Bytes written for the current value, INCLUDING any already flushed.
     *  `position()` stays buffer-relative because `buffer()` is indexed by it. */
    public long totalWritten() { return flushed + pos; }

    private void flushChunk() {
        try {
            sink.write(buf, 0, pos);
        } catch (java.io.IOException e) {
            throw Err.of("io-error", "boring: writing to the sink failed: " + e.getMessage(), e);
        }
        flushed += pos;
        pos = 0;
    }

    private void ensure(int n) {
        // `pos + n` in int wrapped negative for large values, so ensure()
        // silently skipped the grow and the following write ran off the end.
        long need = (long) pos + (long) n;
        if (need > buf.length) {
            // Hand the finished prefix to the sink instead of growing. Safe at
            // this point specifically: ensure() runs BEFORE the next n bytes are
            // written, so everything in the buffer is a complete emitted prefix.
            if (sink != null && pos > 0 && pinDepth == 0) {
                flushChunk();
                need = n;
            }
            // A span that cannot be handed directly to the sink (for example a
            // pinned key or a typed-array staging span) still has to fit, so
            // growth remains the fallback. Contiguous byte payloads bypass the
            // chunk through writePayload instead.
            if (need > buf.length) grow(need);
        }
    }

    private void grow(long need) {
        if (need > MAX_BUFFER)
            throw Err.of("output-too-large",
                "boring: encoded output would exceed " + MAX_BUFFER + " bytes",
                "needed", need);
        // `cap <<= 1` wrapped to 0 past 2^31 and then looped forever at 100%
        // CPU — a wedged thread rather than an OOM or an exception.
        long cap = buf.length;
        while (cap < need) cap = Math.min(cap << 1, MAX_BUFFER);
        byte[] nb = new byte[(int) cap];
        System.arraycopy(buf, 0, nb, 0, pos);
        buf = nb;
    }

    // ---- primitive emission -------------------------------------------------

    private void u8(int b) {
        idxItemsWritten++;
        ensure(1);
        buf[pos++] = (byte) b;
    }

    /** Header byte for `major` carrying unsigned `val`, shortest form. */
    private void head(int major, long val) {
        idxItemsWritten++;
        // EVERY byte string on the wire consumes a stringref index, wherever it
        // appears -- a bignum magnitude, a UUID's 16 bytes and a typed-array
        // payload all count, which was verified against cbor2. Accounted here
        // rather than at each call site because there are six of them and the
        // failure mode of forgetting one is silent: our index space drifts from
        // the decoder's and a later reference resolves to the wrong entry.
        //
        // Major type 2 IS a byte string in CBOR, always, so this cannot
        // misfire on some other use of the same helper.
        if (major == BYTES) srConsumeIndex(val);
        if (val < 24L) {
            ensure(1);
            buf[pos++] = (byte) (major | (int) val);
        } else if (val < 0x100L) {
            ensure(2);
            buf[pos] = (byte) (major | 24);
            buf[pos + 1] = (byte) val;
            pos += 2;
        } else if (val < 0x10000L) {
            ensure(3);
            buf[pos] = (byte) (major | 25);
            SHORT_BE.set(buf, pos + 1, (short) val);
            pos += 3;
        } else if (val < 0x100000000L) {
            ensure(5);
            buf[pos] = (byte) (major | 26);
            INT_BE.set(buf, pos + 1, (int) val);
            pos += 5;
        } else {
            ensure(9);
            buf[pos] = (byte) (major | 27);
            LONG_BE.set(buf, pos + 1, val);
            pos += 9;
        }
    }

    void writeLong(long n) {
        if (n >= 0) head(UINT, n);
        else head(NINT, -1L - n);
    }

    /** 8-byte argument form, treating `bits` as UNSIGNED. Needed for the top of
     *  the uint64 range, which does not fit a signed long. */
    private void headU64(int major, long bits) {
        idxItemsWritten++;
        ensure(9);
        buf[pos] = (byte) (major | 27);
        LONG_BE.set(buf, pos + 1, bits);
        pos += 9;
    }

    private static final java.math.BigInteger TWO_64 =
        java.math.BigInteger.ONE.shiftLeft(64);
    private static final java.math.BigInteger MAX_U64 =
        TWO_64.subtract(java.math.BigInteger.ONE);

    /**
     * Arbitrary-precision integer. RFC 8949 prefers the basic integer majors
     * wherever the value fits in their range, and only falls back to the
     * bignum tags (2/3) beyond it — so 2^64-1 is `1bffffffffffffffff`, not a
     * tagged bignum, while 2^64 is `c249010000000000000000`.
     */
    void writeBigInteger(java.math.BigInteger v) {
        // Same tension as floats: RFC-preferred encoding is the most compact
        // form, but that erases the distinction between a BigInt and a Long on
        // the way back. Under :preserve-width we always tag, so the type
        // survives the round trip (and datahike's dump requirements ask for
        // tags 2/3 explicitly). Under :shortest we follow the RFC.
        if (v.signum() >= 0) {
            if (!preserveWidth && v.compareTo(MAX_U64) <= 0) {
                headReduced(UINT, v);
                return;
            }
            writeBignumTagged(TAG_POS_BIGNUM, v);
        } else {
            java.math.BigInteger m = v.negate().subtract(java.math.BigInteger.ONE); // -1 - v
            if (!preserveWidth && m.compareTo(MAX_U64) <= 0) {
                headReduced(NINT, m);
                return;
            }
            writeBignumTagged(TAG_NEG_BIGNUM, m);
        }
    }

    /**
     * Emit an argument in the range [0, 2^64) using the SHORTEST form.
     *
     * The reduction path used to call headU64 unconditionally, so a bignum that
     * fit in a byte still went out as nine: BigInteger 0 encoded as
     * `1b0000000000000000` and 255 as `1b00000000000000ff`, where canonical
     * requires `00` and `18ff`. That made the :canonical profile emit
     * non-canonical bytes — invisible until :canonical stopped preserving width
     * and this path became reachable at all.
     *
     * Values at or above 2^63 do not fit a signed long, but the 8-byte form IS
     * their shortest encoding, so headU64 is right for exactly those.
     */
    private void headReduced(int major, java.math.BigInteger magnitude) {
        if (magnitude.bitLength() < 64) head(major, magnitude.longValue());
        else headU64(major, magnitude.longValue());
    }

    private void writeBignumTagged(int tag, java.math.BigInteger magnitude) {
        head(TAG, tag);
        byte[] mag = magnitude.toByteArray();
        // BigInteger.toByteArray is two's-complement and may carry a leading
        // zero sign byte; CBOR wants the unsigned magnitude only.
        int off = (mag.length > 1 && mag[0] == 0) ? 1 : 0;
        head(BYTES, mag.length - off);
        writePayload(mag, off, mag.length - off);
    }

    private static final int TAG_DECIMAL = 4;

    /**
     * Tag 4, decimal fraction: [exponent, mantissa] denoting mantissa*10^exponent.
     *
     * BigDecimal's scale is carried as the negated exponent, so 1.50M and 1.5M
     * encode differently and both survive the round trip — datahike's dump requirements
     * §2 needs this, since 1.50M is not equal to 1.5M for their purposes.
     */
    void writeBigDecimal(java.math.BigDecimal v) {
        nest(2);
        head(TAG, TAG_DECIMAL);
        head(ARRAY, 2);
        writeLong(-(long) v.scale());
        java.math.BigInteger unscaled = v.unscaledValue();
        // The tag already establishes this is a decimal, so the mantissa uses
        // the compact integer form whenever it fits regardless of :preserve-width.
        if (unscaled.bitLength() < 63) {
            writeLong(unscaled.longValue());
        } else if (unscaled.signum() >= 0) {
            writeBignumTagged(TAG_POS_BIGNUM, unscaled);
        } else {
            writeBignumTagged(TAG_NEG_BIGNUM,
                unscaled.negate().subtract(java.math.BigInteger.ONE));
        }
    }

    void writeDouble(double d) {
        if (!preserveWidth) { writeShortestFloat(d); return; }
        writeF64(d);
    }

    private void writeF64(double d) {
        idxItemsWritten++;
        ensure(9);
        buf[pos] = (byte) (SIMPLE | 27);
        LONG_BE.set(buf, pos + 1, Double.doubleToRawLongBits(d));
        pos += 9;
    }

    void writeFloat(float f) {
        if (!preserveWidth) { writeShortestFloat(f); return; }
        writeF32(f);
    }

    private void writeF32(float f) {
        idxItemsWritten++;
        ensure(5);
        buf[pos] = (byte) (SIMPLE | 26);
        INT_BE.set(buf, pos + 1, Float.floatToRawIntBits(f));
        pos += 5;
    }

    private void writeF16(short bits) {
        idxItemsWritten++;
        ensure(3);
        buf[pos] = (byte) (SIMPLE | 25);
        SHORT_BE.set(buf, pos + 1, bits);
        pos += 3;
    }

    /**
     * RFC 8949 §4.2.2 preferred serialisation: emit the narrowest of f16/f32/f64
     * that round-trips to the same value. Only used under :float-policy
     * :shortest — the default :preserve-width deliberately does NOT narrow,
     * because narrowing is what silently turns a Double into a Float
     * (datahike #633).
     */
    private void writeShortestFloat(double d) {
        // ONE representation for NaN, matching ClojureScript and RFC 8949's own
        // examples (0xf97e00).
        //
        // `toHalf` carried a float NaN's payload bits and its sign through, so
        // 7ff8000000000001 emitted f97e00 while 7ffaaaa000000000 emitted f97eaa
        // and a negative NaN emitted f9fe00 -- three encodings of one value
        // under the profile whose entire purpose is that the same value gives
        // the same bytes, on every platform. ClojureScript already normalised.
        //
        // Nothing is lost: boring exposes no NaN-payload or signalling-NaN
        // type, and decoding collapses every half NaN to Float.NaN, so those
        // bits were never observable as a value distinction -- only as a
        // determinism hole. RFC 8949 says a deterministic protocol without
        // intentional NaN-payload support should pick one form.
        //
        // Only on the :shortest path. `:preserve-width` still emits the exact
        // f64 bits, because preserving the width is what it is for.
        if (Double.isNaN(d)) { writeF16((short) 0x7E00); return; }
        float f = (float) d;
        if (Double.compare((double) f, d) != 0) { writeF64(d); return; }
        short h = toHalf(f);
        if (h != NOT_HALF && Float.compare(fromHalf(h), f) == 0) { writeF16(h); return; }
        writeF32(f);
    }

    private static final short NOT_HALF = (short) 0x7FFF; // sentinel: unrepresentable

    /** float -> IEEE binary16 bits, or NOT_HALF if not exactly representable. */
    private static short toHalf(float f) {
        int bits = Float.floatToRawIntBits(f);
        int sign = (bits >>> 16) & 0x8000;
        int exp = (bits >>> 23) & 0xFF;
        int mant = bits & 0x7FFFFF;

        if (exp == 0xFF) {                       // Inf / NaN
            if (mant == 0) return (short) (sign | 0x7C00);
            return (short) (sign | 0x7C00 | (mant >>> 13) | ((mant != 0) ? 0x200 : 0));
        }
        if (exp == 0) return (short) sign;       // +/-0 (subnormal floats: give up below)

        int newExp = exp - 127 + 15;
        if (newExp >= 0x1F) return NOT_HALF;                  // overflows f16
        if (newExp <= 0) {
            // Subnormal f16: no implicit leading 1, value is mant * 2^-24.
            // Reachable and required — vector f90001 is 2^-24.
            if (newExp < -10) return NOT_HALF;                // underflows to zero
            int m = mant | 0x800000;                          // restore implicit bit
            int shift = 14 - newExp;
            if (shift > 31) return NOT_HALF;
            if ((m & ((1 << shift) - 1)) != 0) return NOT_HALF; // would lose bits
            return (short) (sign | (m >>> shift));
        }
        if ((mant & 0x1FFF) != 0) return NOT_HALF;            // needs bits f16 lacks
        return (short) (sign | (newExp << 10) | (mant >>> 13));
    }

    private static float fromHalf(short h) {
        int hb = h & 0xFFFF;
        int sign = (hb >>> 15) & 0x1;
        int exp = (hb >>> 10) & 0x1F;
        int mant = hb & 0x3FF;
        float val;
        if (exp == 0)       val = (float) (mant * Math.pow(2, -24));
        else if (exp != 31) val = (float) ((mant + 1024) * Math.pow(2, exp - 25));
        else                val = (mant == 0) ? Float.POSITIVE_INFINITY : Float.NaN;
        return sign == 1 ? -val : val;
    }

    /** Simple value (major 7). Codes 0-23 inline, 32-255 in the following byte. */
    void writeSimpleValue(int n) {
        // head()'s `val < 24` test is true for negatives, so a negative simple
        // value became a malformed header — (simple-value -1) emitted 0xFF, the
        // break code, producing a document this library then rejects.
        if (n < 0 || n > 255)
            throw Err.of("bad-simple-value",
                "boring: simple value must be 0-255, got " + n, "value", (long) n);
        if (n < 24) { u8(SIMPLE | n); return; }
        // THE ESCAPE HATCH PRODUCES BYTES BORING ITSELF REJECTS. RFC 8949 3.3
        // ends "Such sequences are not well-formed", which binds the decoder as
        // well, so `f8 00`..`f8 1f` now raise :boring/malformed-simple-value on
        // the way back in. The option's original justification -- byte-identical
        // passthrough of something boring had decoded -- no longer exists, since
        // there is no longer a decode path that produces one.
        //
        // Kept anyway, because an explicit opt-in named after the thing it
        // permits is a reasonable way to generate a test vector for a lenient
        // peer, and refusing outright would remove the only way to do it. The
        // message says what you get rather than implying a round trip.
        if (n < 32 && !permitReservedSimpleValues) throw Err.of("reserved-simple-value",
            "boring: RFC 8949 3.3 forbids encoding simple value " + n
            + " (0xf8 followed by a byte < 0x20), and makes such sequences not "
            + "well-formed, so boring will not read the result back; set "
            + ":permit-reserved-simple-values to emit it anyway", "value", (long) n);
        idxItemsWritten++;
        ensure(2);
        buf[pos] = (byte) (SIMPLE | 24);
        buf[pos + 1] = (byte) n;
        pos += 2;
    }

    void writeTag(long tag) {
        if (tag < 0)
            throw Err.of("bad-tag-number",
                "boring: tag must be non-negative, got " + tag, "tag", tag);
        // THE STRINGREF MACHINERY IS THE CODEC'S, NOT THE CALLER'S. Tag 25 is
        // an index into a table this writer builds while encoding, and tag 256
        // is what declares that table's scope. A caller-supplied one cannot be
        // coherent with the numbering, and boring wrote it out anyway:
        //
        //   (encode ["hello-world-string" (tagged-value 25 0)] {:stringref false})
        //     -> bytes boring itself refuses to read, :boring/bad-stringref
        //   (encode ["hello-world-string" (tagged-value 25 0)] {})
        //     -> ["hello-world-string" "hello-world-string"], the TaggedValue
        //        silently RESOLVED to whatever index 0 held. A round-trip that
        //        changes the value's type is not a round-trip.
        //   (encode (tagged-value 256 [1 2 3])) -> [1 2 3], tag swallowed.
        //
        // Refused rather than escaped, because this namespace is exactly what
        // `boring.nav`'s pointer table resolves against: a document with a
        // reference the writer did not number is one no reader can trust.
        // Encode-side refusal is the house rule for values that cannot be
        // represented faithfully -- see doc/SECURITY.md's table.
        //
        // This funnels every CALLER-supplied tag: `writeTagNumber` for a
        // `tagged-value`, and a registered handler's own tag. boring's internal
        // writes go through `head(TAG, ...)` directly and are unaffected.
        if (tag == TAG_STRINGREF || tag == TAG_SR_NS)
            throw Err.of("reserved-tag",
                "boring: tag " + tag + " belongs to the stringref namespace, "
                + "which the encoder manages itself -- a caller-supplied "
                + (tag == TAG_STRINGREF
                   ? "reference cannot be numbered against a table it did not build"
                   : "namespace would collide with the one being written")
                + ". Encode the value it stands for instead.",
                "tag", tag);
        head(TAG, tag);
    }

    /**
     * A CBOR tag number is an unsigned 64-bit integer, so the top half of the
     * range does not fit in a Java long.
     *
     * The reader represents such a tag as a BigInteger, correctly. The writer
     * called `.longValue()` on it, which wrapped 2^64-1 to -1, and then
     * `writeTag` rejected -1 as negative -- so a TaggedValue the reader had
     * just produced could not be written back. An unknown tag from a foreign
     * encoder is exactly the value the passthrough exists to preserve.
     */
    private void writeTagNumber(Object tag) {
        // clojure.lang.BigInt, not java.math.BigInteger: that is what the
        // reader produces for a tag past Long.MAX_VALUE, and checking only for
        // BigInteger silently fell through to the .longValue() path this
        // method exists to avoid.
        if (tag instanceof clojure.lang.BigInt)
            tag = ((clojure.lang.BigInt) tag).toBigInteger();
        if (tag instanceof java.math.BigInteger) {
            java.math.BigInteger b = (java.math.BigInteger) tag;
            if (b.signum() < 0 || b.bitLength() > 64)
                throw Err.of("bad-tag-number",
                    "boring: tag must be an unsigned 64-bit integer, got " + b);
            if (b.bitLength() > 63) { headU64(TAG, b.longValue()); return; }
            head(TAG, b.longValue());
            return;
        }
        if (!(tag instanceof Number))
            throw Err.of("bad-tag-number", "boring: tag must be an integer, got "
                + (tag == null ? "nil" : tag.getClass().getSimpleName()));
        // FRACTIONAL tags were truncated, not refused: `longValue()` turned tag
        // 1.5 into tag 1, so `(tagged-value 1.5 0)` and `(tagged-value 1 0)`
        // both emitted `c1 00`. A tag number is an unsigned integer; anything
        // else is a mistake the caller should hear about, not a value to round.
        if (tag instanceof Double || tag instanceof Float
            || tag instanceof java.math.BigDecimal || tag instanceof clojure.lang.Ratio)
            throw Err.of("bad-tag-number",
                "boring: tag must be an integer, got " + tag);
        writeTag(((Number) tag).longValue());
    }

    /**
     * The shared key set of `l`, or null if its elements are not all maps with
     * the same keys. Membership is checked with containsKey rather than by
     * comparing iteration order, because two maps with equal key sets are not
     * required to iterate in the same order.
     */
    @SuppressWarnings("rawtypes")
    /**
     * A map the shaped-array encoding can represent WITHOUT LOSING ANYTHING.
     *
     * The shape carries keys and values and nothing else, so a map that is more
     * than its entries cannot go in one. Records were already excluded; sorted
     * maps and maps carrying metadata were not, and `writeShapedArray` emitted
     * them as plain maps -- `[(sorted-map "0" 1) (sorted-map "0" 2)]` came back
     * as two PersistentArrayMaps, and `with-meta` maps came back with their
     * metadata gone. `=` still returned true for both, which is why the
     * round-trip tests could not see it: the defect is in what `=` ignores.
     *
     * `:shapes` is an optimisation. An optimisation that silently changes the
     * value is not one.
     */
    private static boolean plainMap(Object o) {
        if (!(o instanceof Map) || o instanceof clojure.lang.IRecord) return false;
        if (o instanceof clojure.lang.Sorted || o instanceof java.util.SortedMap) return false;
        return !(o instanceof clojure.lang.IObj)
               || ((clojure.lang.IObj) o).meta() == null;
    }

    /**
     * The UNION of every row's keys, in first-seen order, or null to decline.
     *
     * THIS USED TO REQUIRE EVERY ROW TO CARRY THE SAME KEYS and returned null
     * the moment one did not, which made shapes all-or-nothing: one ragged row
     * in a thousand cost the whole table its density, and data arriving at a
     * system boundary is exactly the ragged case -- optional fields, schema
     * drift, mixed event types. A row that lacks a key now writes `undefined`
     * in that position instead, and the encoding survives.
     *
     * The idea is draft-ietf-cbor-packed's, whose tag-114 `record` function
     * uses `undefined` for the same purpose. Only the SEMANTICS are borrowed --
     * not the packing framework, and not its tag numbers, which are
     * unassigned. See doc/SHAPES.md.
     *
     * MEASURED, 200 rows, against the same data written plain:
     *
     *   uniform, every row identical         0.50x   (unchanged by this)
     *   90% share a core, 10% carry one more 0.52x   (was 1.00x -- no shape)
     *   5 core keys and 3 optional ones      0.51x   (was 1.00x)
     *   5 event types with disjoint keys     0.90x   (was 1.00x)
     *
     * The last row is the case that argues against a union, and it still WINS:
     * hoisting 25 keys out of 200 rows saves more than one `undefined` byte per
     * absent slot costs. There is no density cliff, so there is no
     * abandon-if-too-sparse guard here.
     */
    /**
     * `m.containsKey(k)` treating a comparison failure as absent.
     *
     * `unionShape` has already declined any map whose keys threw while being
     * traversed, so this should not fire -- but the probe here is a key from a
     * DIFFERENT row, which is the case that threw a raw ClassCastException out
     * of `encode` before. Being wrong here writes `undefined` for a key that is
     * present, which is a lost entry, so it is worth saying plainly that the
     * guard is defensive and not a design.
     */
    /** Whether `v` is CBOR `undefined` -- simple value 23 -- by value. */
    private static boolean isUndefined(Object v) {
        if (v == Data.UNDEFINED) return true;
        if (!Data.SIMPLE_VALUE.isInstance(v)) return false;
        Object n = clojure.lang.RT.get(v, clojure.lang.Keyword.intern(null, "n"));
        return n instanceof Number && ((Number) n).intValue() == 23;
    }

    @SuppressWarnings("rawtypes")
    private static boolean containsKeyQuietly(Map m, Object k) {
        try { return m.containsKey(k); } catch (ClassCastException e) { return false; }
    }

    private Object[] unionShape(List l) {
        int rows = l.size();
        if (rows < 2) return null;               // one row cannot amortise the keys
        java.util.ArrayList<Object> order = new java.util.ArrayList<>();
        java.util.HashMap<Object, Integer> seen = new java.util.HashMap<>();
        long totalEntries = 0;   // key occurrences across all rows
        long totalPadding = 0;   // `undefined` bytes the rows would cost
        for (int i = 0; i < rows; i++) {
            Object o = l.get(i);
            if (!plainMap(o)) return null;
            Map m = (Map) o;
            int maxPos = -1, size = 0;
            // entrySet, not keySet: the VALUES have to be looked at anyway --
            // see the `undefined` check below -- and one traversal answers both
            // questions. This is also strictly less work per row than the
            // containsKey probing it replaces, which was O(keys) lookups
            // against a foreign map.
            try {
                for (Object e : m.entrySet()) {
                    Map.Entry en = (Map.Entry) e;
                    // A ROW THAT ALREADY CONTAINS `undefined` AS A VALUE cannot
                    // go in a shape, because absence is spelled the same way and
                    // the two would be indistinguishable coming back. Declining
                    // is the only honest answer: `:shapes` is an optimisation,
                    // and an optimisation that silently changes the value is not
                    // one.
                    //
                    // BY VALUE, not by identity: `boring.data/undefined` is one
                    // singleton, but `(simple-value 23)` builds an equal-but-
                    // distinct record, and identity would have shaped that row
                    // and silently turned the value into an absent key. The
                    // instance test is what keeps it cheap -- false for every
                    // ordinary value, so the field read almost never runs.
                    if (isUndefined(en.getValue())) return null;
                    Object k = en.getKey();
                    Integer at = seen.get(k);
                    if (at == null) { at = order.size(); seen.put(k, at); order.add(k); }
                    if (at > maxPos) maxPos = at;
                    size++;
                }
            } catch (ClassCastException e) {
                // `containsKey`/`hashCode` on a map whose keys are not mutually
                // comparable threw a raw ClassCastException out of `encode`
                // once. A map that cannot be probed is not part of a shape;
                // that is an answer, not an error.
                return null;
            }
            // A row spans from position 0 to its highest-numbered key; the slots
            // in between that it does not fill cost one `undefined` byte each.
            // Trailing slots cost nothing, because the row is truncated -- which
            // is why this is `maxPos + 1` and not the union size.
            totalPadding += (maxPos + 1) - size;
            totalEntries += size;
        }
        // Two rows can spell one CBOR key differently, `1` and `1N`.
        if (order.isEmpty() || !Reader.distinct(order)) return null;
        return worthShaping(order, totalEntries, totalPadding) ? order.toArray() : null;
    }

    /**
     * Whether the union is dense enough to pay for itself.
     *
     * THE PATHOLOGICAL CASE IS DISJOINT KEY SETS. Keys are numbered in
     * first-seen order, so if row `i` introduces all-new keys it sits at
     * positions `i*M` upward and must be padded past everything before it. The
     * padding is then O(rows^2), and shaping makes the document dramatically
     * BIGGER rather than smaller. Measured, 200 rows of 5 keys each, against
     * the same data written plain:
     *
     *   distinct key sets    1     5    10     20     40    200
     *   shaped / plain    0.21  0.43  0.71   1.19   2.17   9.65
     *
     * An earlier version of this comment claimed there was no cliff. That was
     * measured on schemas that CYCLED, which caps the union at `schemas * M`
     * and hides the quadratic term entirely. Fully disjoint rows are 9.65x
     * WORSE than plain.
     *
     * The bound compares the two quantities directly rather than guessing at a
     * ratio: hoisting the keys saves writing `totalEntries - union` key
     * occurrences, and the padding costs one byte per empty slot. Both are
     * accumulated during the pass the shape needs anyway, so the check is O(1)
     * at the end.
     *
     * Break-even lands between 10 and 20 distinct key sets above, and this rule
     * puts it there without a tuned constant in sight.
     */
    private static boolean worthShaping(java.util.List<Object> union,
                                        long totalEntries, long totalPadding) {
        long unionKeyBytes = 0;
        for (Object k : union) unionKeyBytes += estimatedKeyBytes(k);
        // Average, because the saving is per OCCURRENCE and occurrences are
        // spread across the union's keys in proportions this does not know.
        long avg = Math.max(1, unionKeyBytes / union.size());
        return totalPadding < (totalEntries - union.size()) * avg;
    }

    /**
     * Roughly what key `k` costs on the wire, for the density bound above.
     *
     * An estimate on purpose: the exact figure needs the encoder, stringref
     * state and the profile, none of which exist yet when the shape is chosen.
     * Being wrong here changes only whether an optimisation fires.
     */
    private static long estimatedKeyBytes(Object k) {
        if (k instanceof clojure.lang.Keyword) {
            clojure.lang.Keyword kw = (clojure.lang.Keyword) k;
            String ns = kw.getNamespace();
            // tag 39 (2) + text head (1) + ':' + name, plus "ns/" when present
            return 4 + kw.getName().length() + (ns == null ? 0 : ns.length() + 1);
        }
        if (k instanceof String) return 1 + ((String) k).length();
        if (k instanceof clojure.lang.Symbol) {
            clojure.lang.Symbol s = (clojure.lang.Symbol) k;
            String ns = s.getNamespace();
            return 3 + s.getName().length() + (ns == null ? 0 : ns.length() + 1);
        }
        return 8;
    }

    /**
     * A shaped array, and THE FOUR ARRAYS INSIDE IT ARE INDEXED LIKE ANY OTHER.
     *
     * This method used to emit its arrays through bare `head()` and capture
     * nothing, while the byte walk descended the tag and noded them -- so the
     * two index builders produced different files for the same value. Measured
     * on a 30-row shaped array at the defaults: `write-indexed!` gave 157 bytes
     * and NO FRAME, `encode-indexed` gave 209 and one node. That is the format
     * having two readings, which is the one thing the builders may not do.
     *
     * The walk was right and this side was wrong, which is worth saying because
     * the opposite call was made for the tag-27 frame's own `[name, args]`
     * array (see `frame-payload-array?`): there the node is DROPPED, because
     * `boring.nav` realises a tag-27 payload opaquely and could never use it.
     * A shaped array is different -- `nav` descends it structurally through
     * `shaped-view`, presenting each row as a map -- so a node on the ROWS
     * array is reachable and is exactly the one worth having. Measured on 5000
     * rows, reading the last one: 190.66 us unindexed against 35.80 indexed,
     * 5.3x, for 365 bytes of frame on a 48 KB document.
     *
     * The nodes are reserved in encounter order -- outer, keys, rows, then each
     * row -- which is ascending by container offset, as `reserveNode` requires.
     */
    @SuppressWarnings("rawtypes")
    private void writeShapedArray(List l, Object[] keys) {
        int nk = keys.length, nr = l.size();
        nest(3);
        head(TAG, TAG_SHAPED_ARRAY);

        // The outer [keys, rows] pair. Two entries, so only reachable at
        // `:index-min` <= 2 -- but the walk emits it there and this must too.
        long outerStart = absOffset();
        head(ARRAY, 2);
        long[] outer = indexing(2) ? new long[anchorCount(2)] : null;
        int outerSlot = outer != null ? reserveNode() : -1;
        int oa = 0, oc = 1;
        long outerAtStart = idxItemsWritten, outerWalk = 0;

        if (outer != null && --oc == 0) { outer[oa++] = idxOffset(pos); oc = idxStride; }
        outerWalk += idxItemsWritten - outerAtStart;
        long keysStart = absOffset();
        head(ARRAY, nk);
        long[] ka = indexing(nk) ? new long[anchorCount(nk)] : null;
        int keysSlot = ka != null ? reserveNode() : -1;
        int kai = 0, kc = 1;
        long keysAtStart = idxItemsWritten, keysWalk = 0;
        for (int i = 0; i < nk; i++) {
            if (ka != null && --kc == 0) { ka[kai++] = idxOffset(pos); kc = idxStride; }
            keysWalk += idxItemsWritten - keysAtStart;
            writeValue(keys[i]);
        }
        if (ka != null) fillNode(keysSlot, keysStart, nk, ka, keysWalk);

        if (outer != null && --oc == 0) { outer[oa++] = idxOffset(pos); oc = idxStride; }
        outerWalk += idxItemsWritten - outerAtStart;
        long rowsStart = absOffset();
        head(ARRAY, nr);
        long[] ra = indexing(nr) ? new long[anchorCount(nr)] : null;
        int rowsSlot = ra != null ? reserveNode() : -1;
        int rai = 0, rc = 1;
        long rowsAtStart = idxItemsWritten, rowsWalk = 0;
        for (int r = 0; r < nr; r++) {
            if (ra != null && --rc == 0) { ra[rai++] = idxOffset(pos); rc = idxStride; }
            rowsWalk += idxItemsWritten - rowsAtStart;
            Map m = (Map) l.get(r);
            // TRAILING ABSENCES ARE TRUNCATED, not padded: a row is `nv <= nk`
            // values, and keys nv..nk-1 are absent by virtue of not being there.
            // Interior gaps still need a placeholder, since position is what
            // binds a value to its key.
            //
            // Worth more than it looks. The union is in FIRST-SEEN order, so a
            // row belonging to the first schema encountered tends to fill a
            // prefix and stop, while padding would make every row as long as
            // the widest. It is also what would make a single-pass writer
            // possible later: a row written while the shape had three keys
            // stays a three-element array and still reads correctly once the
            // shape grows, with no back-patching.
            int nv = nk;
            while (nv > 0 && !containsKeyQuietly(m, keys[nv - 1])) nv--;
            long rowStart = absOffset();
            head(ARRAY, nv);
            long[] row = indexing(nv) ? new long[anchorCount(nv)] : null;
            int rowSlot = row != null ? reserveNode() : -1;
            int ri = 0, rcd = 1;
            long rowAtStart = idxItemsWritten, rowWalk = 0;
            for (int i = 0; i < nv; i++) {
                if (row != null && --rcd == 0) { row[ri++] = idxOffset(pos); rcd = idxStride; }
                rowWalk += idxItemsWritten - rowAtStart;
                // containsKey, not `get() != null`: a key present with a nil
                // value is NOT absent, and CBOR spells the two differently --
                // `null` (0xf6) is a value, `undefined` (0xf7) is absence.
                // Collapsing them would lose `{:a nil}` versus `{}`.
                if (containsKeyQuietly(m, keys[i])) writeValue(m.get(keys[i]));
                else writeSimpleValue(23);
            }
            if (row != null) fillNode(rowSlot, rowStart, nv, row, rowWalk);
        }
        if (ra != null) fillNode(rowsSlot, rowsStart, nr, ra, rowsWalk);

        if (outer != null) fillNode(outerSlot, outerStart, 2, outer, outerWalk);
    }

    /**
     * Tag 27, generic object: [type-name, constructor-argument].
     *
     * The spec leaves the shape to sender/receiver agreement ("There are no
     * rules that specify how to serialise or deserialise objects using this
     * tag"), so a single argument is legitimate — and a map is exactly what
     * Clojure's `map->Record` takes.
     *
     * A defrecord always arrives here with a map, written through
     * writeRecordFields so the record branch cannot recurse on it. An
     * UnknownRecord can arrive with anything, because the reader now accepts
     * any argument: a positional type such as datahike's Datom carries a
     * vector. Forcing the cast to Map made re-encoding such a value throw a
     * ClassCastException, which broke the lossless-passthrough guarantee that
     * is the whole reason UnknownRecord keeps the payload at all.
     */
    private void writeRecordFrame(String typeName, Object fields) {
        frame(typeName, fields instanceof Map ? 2 : 1);
        if (fields instanceof Map) writeRecordFields(fields);
        else writeValue(fields);
    }

    /**
     * Write a record's fields in DECLARATION order.
     *
     * java.util.Map.entrySet() on a defrecord is hash order, not declaration
     * order: for (defrecord P [x y]), (seq p) gives ([:x 3] [:y 4]) but
     * .entrySet() gives [[:y 4] [:x 3]]. Iterating entrySet made the JVM emit
     * record fields in an order ClojureScript — which uses declaration order —
     * did not reproduce, so the SAME record encoded to different bytes on the
     * two platforms. The golden corpus caught it on its first run; the
     * cross-platform byte-identity checks had not covered a multi-field record.
     *
     * Declaration order is also the only stable choice available. Hash order is
     * a function of the key set and of Clojure's internals, so it could shift
     * under a Clojure upgrade and silently change the wire format.
     */
    private static void requireDefaultComparator(java.util.Comparator<?> cmp, String what) {
        // RT.DEFAULT_COMPARATOR is what (sorted-map) installs; null means the
        // same thing on some construction paths.
        if (cmp != null && cmp != clojure.lang.RT.DEFAULT_COMPARATOR)
            throw Err.of("unsupported-type",
                "boring: cannot encode a " + what + " with a custom comparator -- the"
                + " comparator is code, and rebuilding with `compare` would sort"
                + " differently. Convert to a plain map/set, or register a handler.");
    }

    /** The same for a sorted collection of Java's or of a library, which would
     *  otherwise be written as a plain one. */
    private static void requireNaturalOrder(Object x) {
        if (x instanceof clojure.lang.Sorted)
            requireDefaultComparator(((clojure.lang.Sorted) x).comparator(), "sorted collection");
        else if (x instanceof java.util.SortedMap)
            requireDefaultComparator(((java.util.SortedMap<?, ?>) x).comparator(), "sorted map");
        else if (x instanceof java.util.SortedSet)
            requireDefaultComparator(((java.util.SortedSet<?>) x).comparator(), "sorted set");
    }

    /**
     * A collection's reported size disagreed with what iterating it yielded.
     *
     * The head is written from `size()` BEFORE the entries, so a mismatch is a
     * malformed document either way -- a head claiming five elements with four
     * behind it. With an index it is worse: the anchor array is sized from the
     * same number, so an over-run walks off it, and an under-fill leaves the
     * following item to be swallowed as the missing element. Refusing beats
     * emitting bytes that do not decode.
     *
     * Reachable from a concurrently mutated map, a weakly consistent
     * collection, or a custom `size()` that lies.
     */
    private void countMismatch(int declared, int actual) {
        throw Err.of("collection-size-mismatch",
            "boring: a collection reported " + declared + " entries and yielded "
            + actual + ". It was probably mutated while being encoded.");
    }

    private void writeSeqAsArray(clojure.lang.ISeq s, int n) {
        long start = absOffset();
        head(ARRAY, n);
        long[] anchors = indexing(n) ? new long[anchorCount(n)] : null;
        int slot = anchors != null ? reserveNode() : -1;
        // AFTER the head: `walk` is the scan INSIDE the container, so the
        // container's own head is not part of any entry's prefix.
        long itemsAtStart = idxItemsWritten, walkAcc = 0;
        int a = 0, countdown = 1, seen = 0;
        for (; s != null; s = s.next()) {
            if (++seen > n) countMismatch(n, seen);
            if (anchors != null && --countdown == 0) {
                anchors[a++] = idxOffset(pos); countdown = idxStride;
            }
            walkAcc += idxItemsWritten - itemsAtStart;
            writeValue(s.first());
        }
        if (seen != n) countMismatch(n, seen);
        if (anchors != null) fillNode(slot, start, n, anchors, walkAcc);
    }

    /** An array of the `n` elements of `it`, indexed if it is big enough. The
     *  array of a set is checked, see wireEqualsOthers. */
    @SuppressWarnings("rawtypes")
    private void writeArrayOf(java.util.Collection it, int n, boolean set) {
        boolean suspect = set && it.getClass() != clojure.lang.PersistentHashSet.class
            && !(it instanceof clojure.lang.IPersistentSet);
        long start = absOffset();
        head(ARRAY, n);
        long[] anchors = indexing(n) ? new long[anchorCount(n)] : null;
        int slot = anchors != null ? reserveNode() : -1;
        long itemsAtStart = idxItemsWritten, walkAcc = 0;
        int a = 0, countdown = 1, seen = 0;
        for (Object o : it) {
            if (++seen > n) countMismatch(n, seen);
            if (anchors != null && --countdown == 0) {
                anchors[a++] = idxOffset(pos); countdown = idxStride;
            }
            walkAcc += idxItemsWritten - itemsAtStart;
            if (set && !suspect) suspect = wireEqualsOthers(o);
            writeValue(o);
        }
        if (seen != n) countMismatch(n, seen);
        if (suspect && !Reader.distinct(it))
            throw Err.of("duplicate-set-element",
                "boring: two elements of this set are ONE element in CBOR, so it cannot"
                + " be encoded without producing a duplicate.");
        if (anchors != null) fillNode(slot, start, n, anchors, walkAcc);
    }

    @SuppressWarnings("rawtypes")
    private void writeRecordFields(Object fields) {
        Map m = (Map) fields;
        if (canonical) { writeMapCanonical(m); return; }
        int n = m.size();
        long start = absOffset();
        head(MAP, n);
        // Iterated as a SEQ rather than an entrySet, so this cannot delegate to
        // writeMapValue without changing field order on some record types.
        // ONE ANCHOR PER ENTRY, always, for a map -- into the scratch stack,
        // not a fresh array. See `idxScratch`.
        boolean cap = indexing(n);
        int base = cap ? idxScratchClaim(n) : -1;
        int slot = cap ? reserveNode() : -1;
        boolean sorted = true;
        int prevK0 = -1, prevK1 = -1;
        KeyOrder ko = null;
        int a = 0;
        // A MAP ENTRY IS KEY AND VALUE TOGETHER: a scan reaching entry j
        // crosses both halves of every earlier entry, so the prefix is taken
        // once per PAIR, before the key.
        long itemsAtStart = idxItemsWritten, walkAcc = 0;
        // Every adjacent pair, for the reason spelled out in writeMapValue: an
        // anchor sample does not establish that the container is ordered.
        int seen = 0;
        for (clojure.lang.ISeq s = clojure.lang.RT.seq(fields); s != null; s = s.next()) {
            Map.Entry e = (Map.Entry) s.first();
            if (++seen > n) countMismatch(n, seen);
            if (cap) idxScratch[base + a++] = idxOffset(pos);
            walkAcc += idxItemsWritten - itemsAtStart;
            int k0 = pos;
            long flushedAtKey = flushed;
            pinDepth++; idxSuspend++;
            try { writeValue(e.getKey()); } finally { pinDepth--; idxSuspend--; }
            if (cap) {
                if (sink == null) {
                    if (prevK0 >= 0 && sorted && cmpInBuf(prevK0, prevK1, k0, pos) >= 0)
                        sorted = false;
                    prevK0 = k0; prevK1 = pos;
                } else {
                    if (ko == null) ko = new KeyOrder();
                    sorted = trackKey(ko, sorted, k0, flushedAtKey);
                }
            }
            writeValue(e.getValue());
        }
        if (seen != n) countMismatch(n, seen);
        if (cap) { fillNodeScratch(slot, start, n, base, sorted, walkAcc);
                   idxScratchTop = base; }
    }

    /**
     * Bytewise comparison of two encoded items already sitting in `buf`,
     * matching {@link Reader#compareItemsAt}: shorter first when one is a
     * prefix of the other.
     */
    /**
     * Key-order tracking that survives a flush.
     *
     * `cmpInBuf` compares the previous key to the current one by pointing at
     * both in the buffer — the ONLY place anything reads emitted bytes back —
     * and while streaming the previous key may already have gone to the sink.
     * So in streaming mode the previous key is copied out instead of pointed
     * at. The copy is per-container (containers nest, so this cannot be writer
     * state) and only allocated for containers big enough to be indexed.
     *
     * If a single key is itself split across a flush there is nothing to compare
     * against, and the container is marked UNSORTED. That is the conservative
     * direction: `sorted` only ever licenses `boring.nav` to binary-search, so
     * losing it costs a scan and can never return a wrong answer.
     */
    private static final class KeyOrder {
        byte[] prev = null;
        int prevLen = -1;
        boolean lost = false;
    }

    /** Returns the new value of `sorted` after accounting for this key. */
    private boolean trackKey(KeyOrder ko, boolean sorted, int k0, long flushedAtKeyStart) {
        boolean spanned = flushed != flushedAtKeyStart;
        if (sorted && ko.prevLen >= 0
            && (spanned || ko.lost || cmpStashed(ko.prev, ko.prevLen, k0, pos) >= 0))
            sorted = false;
        if (spanned) {
            ko.lost = true;
            ko.prevLen = 0;
        } else {
            int len = pos - k0;
            if (ko.prev == null || ko.prev.length < len) ko.prev = new byte[Math.max(len, 32)];
            System.arraycopy(buf, k0, ko.prev, 0, len);
            ko.prevLen = len;
            ko.lost = false;
        }
        return sorted;
    }

    private int cmpStashed(byte[] a, int alen, int b0, int b1) {
        int blen = b1 - b0;
        int m = Math.min(alen, blen);
        for (int i = 0; i < m; i++) {
            int x = a[i] & 0xFF, y = buf[b0 + i] & 0xFF;
            if (x != y) return x - y;
        }
        return alen - blen;
    }

    private int cmpInBuf(int a0, int a1, int b0, int b1) {
        int an = a1 - a0, bn = b1 - b0, n = Math.min(an, bn);
        for (int i = 0; i < n; i++) {
            int x = buf[a0 + i] & 0xFF, y = buf[b0 + i] & 0xFF;
            if (x != y) return x < y ? -1 : 1;
        }
        return Integer.compare(an, bn);
    }

    @SuppressWarnings("rawtypes")
    private void writeMapValue(Map m) {
        if (canonical) { writeMapCanonical(m); return; }
        int n = m.size();
        long start = absOffset();
        head(MAP, n);

        // CONTENT-EQUAL BYTE-STRING KEYS are one key in CBOR (RFC 8949 5.6) and
        // two keys on the JVM, where byte[] uses identity equality. So a
        // perfectly valid host map -- two distinct byte[] holding the same
        // bytes -- encoded to `a2 42 0102 6161 42 0102 6162`, a CBOR map with
        // the same key twice, which this library's own reader now rejects.
        //
        // Checked only when an array or a Java collection is a key, so ordinary
        // maps pay one look at each key and nothing else. The canonical path
        // catches this already, by comparing encoded keys; the ORDINARY path
        // had no equivalent.
        checkMapKeys(m);

        if (!indexing(n)) {                     // the ordinary path
            int seen = 0;
            for (Object o : m.entrySet()) {
                Map.Entry e = (Map.Entry) o;
                if (++seen > n) countMismatch(n, seen);
                // SUSPENDED HERE TOO. This map is not itself indexed, but its
                // KEYS can still hold containers that are -- and a container
                // inside a key is unreachable whether or not its parent earned
                // a node. Missing it here left the writer emitting nodes the
                // byte walk (correctly) did not.
                idxSuspend++;
                try { writeValue(e.getKey()); } finally { idxSuspend--; }
                writeValue(e.getValue());
            }
            if (seen != n) countMismatch(n, seen);
            return;
        }

        // See writeRecordFields: one anchor per entry, into the scratch stack.
        int base = idxScratchClaim(n);
        int slot = reserveNode();
        // EVERY adjacent key pair, not just the anchors.
        //
        // Comparing anchors was unsound and produced wrong answers, not merely
        // missed optimisations. `sorted` licenses `lookup-map` to binary-search
        // the anchors and then scan ONLY the stride it lands in; that is valid
        // just when the whole container is ordered. Ascending anchors do not
        // imply it -- they are a sample. With the default stride of 16 a map of
        // 17-32 entries has two anchors, so an unordered map had a ~50% chance
        // of being marked sorted, and then a present key returned nil.
        // Measured: 105 of 200 random 20-entry maps had at least one such key.
        //
        // The cost is one comparison per entry over key bytes, and only for
        // containers big enough to be indexed at all.
        boolean sorted = true;
        int prevK0 = -1, prevK1 = -1;
        KeyOrder ko = null;
        int a = 0, seen = 0;
        // See writeRecordFields: one prefix per key/value PAIR.
        long itemsAtStart = idxItemsWritten, walkAcc = 0;

        for (Object o : m.entrySet()) {
            Map.Entry e = (Map.Entry) o;
            if (++seen > n) countMismatch(n, seen);
            idxScratch[base + a++] = idxOffset(pos);
            walkAcc += idxItemsWritten - itemsAtStart;
            int k0 = pos;
            long flushedAtKey = flushed;
            pinDepth++; idxSuspend++;
            try { writeValue(e.getKey()); } finally { pinDepth--; idxSuspend--; }
            if (sink == null) {
                if (prevK0 >= 0 && sorted && cmpInBuf(prevK0, prevK1, k0, pos) >= 0)
                    sorted = false;
                prevK0 = k0; prevK1 = pos;
            } else {
                if (ko == null) ko = new KeyOrder();
                sorted = trackKey(ko, sorted, k0, flushedAtKey);
            }
            writeValue(e.getValue());
        }
        if (seen != n) countMismatch(n, seen);
        fillNodeScratch(slot, start, n, base, sorted, walkAcc);
        idxScratchTop = base;
    }

    // ---- time, uuid, rational ----------------------------------------------

    /**
     * Instants use tag 0 (RFC 3339 string), not tag 1 (epoch).
     *
     * datahike's dump requirements offer either. Tag 0 wins on two counts that
     * matter more than compactness: it is lossless (tag 1 as a float has ~0.5µs
     * resolution at current epoch values, so java.time.Instant's nanoseconds
     * would be silently truncated — the same class of bug as float narrowing),
     * and it is friendlier to non-Clojure readers.
     *
     * Note java.util.Date (ms) and java.time.Instant (ns) both encode to tag 0
     * and cannot be told apart on the way back. The reader's :instant-type
     * option picks which one to produce. CBOR has one time concept; the
     * distinction is a JVM artifact.
     */
    /** RFC 3339's `date-fullyear` is `4DIGIT`, so there is no conforming tag-0
     *  or tag-1004 text for a year outside 0000-9999.
     *
     *  java.time renders those in ISO-8601's EXPANDED form -- `+12013-03-21`,
     *  `-0001-03-21` -- which boring happily emitted and happily read back, so
     *  round-trip tests saw nothing while a foreign reader got a string no
     *  conforming parser accepts. The sign prefix is exactly the marker: the
     *  4-digit form never carries one.
     *
     *  Refused rather than silently rerouted to tag 1. Tag 1 as a float has
     *  ~0.5us resolution at present epochs and worse at extreme ones, so
     *  quietly switching would trade an interop bug for a precision bug -- and
     *  a caller who genuinely wants year 12013 can write the epoch themselves. */
    private static String rfc3339(String s, long tag) {
        char c0 = s.charAt(0);
        if (c0 == '+' || c0 == '-')
            throw Err.of("unrepresentable-date",
                "boring: " + s + " has a year outside 0000-9999, which RFC 3339 cannot "
                + "express, so there is no valid tag " + tag + " text for it; encode the "
                + "epoch value yourself if you need this range", "value", s, "tag", tag);
        return s;
    }

    private void writeInstantFrame(java.time.Instant t) {
        frame(NAME_INSTANT, 3);
        head(ARRAY, 2);
        writeLong(t.getEpochSecond());
        writeLong(t.getNano());
    }

    void writeInstant(java.time.Instant t) {
        String s = rfc3339(java.time.format.DateTimeFormatter.ISO_INSTANT.format(t),
                           TAG_DATETIME);
        taggedText(TAG_DATETIME, s);
    }

    void writeUUID(java.util.UUID u) {
        head(TAG, TAG_UUID);
        head(BYTES, 16);
        ensure(16);
        LONG_BE.set(buf, pos, u.getMostSignificantBits());
        LONG_BE.set(buf, pos + 8, u.getLeastSignificantBits());
        pos += 16;
    }

    /** Tag 30, rational number: [numerator, denominator]. */
    void writeRatio(clojure.lang.Ratio r) {
        nest(2);
        head(TAG, TAG_RATIONAL);
        head(ARRAY, 2);
        writeBigIntegerCompact(r.numerator);
        writeBigIntegerCompact(r.denominator);
    }

    /** Integer in the most compact valid form, ignoring :preserve-width — used
     *  inside composite tags where the wrapper already fixes the type. */
    private void writeBigIntegerCompact(java.math.BigInteger v) {
        if (v.bitLength() < 63) { writeLong(v.longValue()); return; }
        boolean neg = v.signum() < 0;
        java.math.BigInteger m = neg ? v.negate().subtract(java.math.BigInteger.ONE) : v;
        if (m.compareTo(MAX_U64) <= 0) { headU64(neg ? NINT : UINT, m.longValue()); return; }
        writeBignumTagged(neg ? TAG_NEG_BIGNUM : TAG_POS_BIGNUM, m);
    }

    // ---- RFC 8746 typed arrays ---------------------------------------------

    private void typedArrayHeader(int tag, long byteLen) {
        // `ensure((int) byteLen)` truncated while head(BYTES, byteLen) wrote the
        // true length, and the element loops index with int shifts that wrap.
        if (byteLen > MAX_BUFFER - pos)
            throw Err.of("output-too-large",
                "boring: typed array of " + byteLen + " bytes exceeds the buffer limit",
                "bytes", byteLen);
        head(TAG, tag);
        head(BYTES, byteLen);
        ensure((int) byteLen);
    }

    void writeLongArray(long[] a) {
        typedArrayHeader(TAG_ARR_S64_LE, (long) a.length * 8);
        for (int i = 0; i < a.length; i++) LONG_LE.set(buf, pos + (i << 3), a[i]);
        pos += a.length << 3;
    }

    void writeIntArray(int[] a) {
        typedArrayHeader(TAG_ARR_S32_LE, (long) a.length * 4);
        for (int i = 0; i < a.length; i++) INT_LE.set(buf, pos + (i << 2), a[i]);
        pos += a.length << 2;
    }

    void writeShortArray(short[] a) {
        typedArrayHeader(TAG_ARR_S16_LE, (long) a.length * 2);
        for (int i = 0; i < a.length; i++) SHORT_LE.set(buf, pos + (i << 1), a[i]);
        pos += a.length << 1;
    }

    /**
     * Classes the writer emits BEFORE consulting the registry, so a handler
     * registered for one of them can never run.
     *
     * These are the hottest scalars, dispatched first on purpose. The registry
     * lookup was moved above the other built-ins precisely so that an explicit
     * registration wins -- but it cannot be moved above these without putting a
     * map lookup in front of every string and every long.
     *
     * So the registration is REFUSED instead. Silently doing nothing is the one
     * unacceptable state: the same API worked or did not depending only on
     * which class you named, and nothing said which.
     */
    static boolean isRegisterableClass(Class<?> c) {
        return !(c == String.class || c == Long.class || c == Integer.class
                 || c == Short.class || c == Byte.class
                 || c == Double.class || c == Float.class
                 || c == Boolean.class || c == byte[].class
                 || c == clojure.lang.Keyword.class
                 || c == clojure.lang.Symbol.class);
    }

    /** Refuse a map with two keys that are one key in CBOR. See writeMapValue
     *  and wireEqualsOthers. */
    @SuppressWarnings("rawtypes")
    private static void checkMapKeys(Map m) {
        boolean suspect = m.getClass() != clojure.lang.PersistentArrayMap.class
            && m.getClass() != clojure.lang.PersistentHashMap.class
            && !(m instanceof clojure.lang.IPersistentMap);
        if (!suspect)
            for (Object o : m.entrySet())
                if (wireEqualsOthers(((Map.Entry) o).getKey())) { suspect = true; break; }
        if (suspect && !Reader.distinct(m.keySet()))
            throw Err.of("duplicate-map-key",
                "boring: two keys of this map have the same content, which is ONE key in"
                + " CBOR (RFC 8949 5.6). This map cannot be encoded without producing a"
                + " duplicate key.");
    }

    private static void requireFlagsFromSource(java.util.regex.Pattern p) {
        int flags;
        try { flags = java.util.regex.Pattern.compile(p.pattern()).flags(); }
        catch (java.util.regex.PatternSyntaxException e) { flags = -1; }   // LITERAL
        if (flags != p.flags())
            throw Err.of("unsupported-type",
                "boring: cannot encode a pattern compiled with flags -- tag 35 carries"
                + " the source alone. Write them into the source, as in (?i)abc.",
                "class", java.util.regex.Pattern.class.getName());
    }

    /**
     * Whether Clojure tells `k` from another value that decodes the same: arrays
     * with the same content, or a list and a vector with the same elements. A
     * set or the keys of a map with such a pair would be written with a
     * duplicate, which the reader refuses. A Clojure collection of anything
     * else cannot hold one, so it costs one look at each element.
     */
    private static boolean wireEqualsOthers(Object k) {
        if (k instanceof clojure.lang.Keyword || k instanceof String || k instanceof Long)
            return false;                       // nearly every key there is
        return k != null && (k.getClass().isArray()
            || ((k instanceof java.util.Collection || k instanceof Map)
                && !(k instanceof clojure.lang.IPersistentCollection)));
    }

    /** Length of a primitive row, without knowing which primitive it is. */
    private static int rowLen(Object row) { return java.lang.reflect.Array.getLength(row); }

    /**
     * A rectangular 2D primitive array as RFC 8746 tag 40; a ragged one as a
     * plain array of rows.
     */
    private void writeMatrix(Object[] rows, Class<?> rowType) {
        // `rows[0]` is inspected only AFTER it is known non-null. The length was
        // read before the loop's own null check, so a null FIRST row threw a raw
        // NullPointerException and the documented null-row fallback was
        // unreachable for exactly the row most likely to be null.
        boolean rectangular = rows.length > 0 && rows[0] != null;
        int cols = rectangular ? rowLen(rows[0]) : 0;
        if (rectangular) {
            for (Object r : rows) {
                // A null row is not a shape, and a differing length is not a
                // rectangle. Either way tag 40 does not apply.
                if (r == null || rowLen(r) != cols) { rectangular = false; break; }
            }
        }
        // A ZERO-ROW matrix takes the fallback, NOT tag 40.
        //
        // I had made it rectangular so its type survived -- and that emitted
        // `d8 28 82 82 00 00 ...`, dimensions [0,0], which RFC 8746 3.1.1
        // forbids: dimensions must be unsigned integers DISTINCT FROM ZERO.
        // Our own reader accepted it, so a round-trip test blessed output that
        // violates the registered tag's content rules -- the worst way to be
        // wrong, because the suite says you are right.
        //
        // There is no standard tag-40 encoding of a zero extent, so the type is
        // the thing that has to give. It is a 0x0 matrix: it carries no values
        // to lose, and inventing a private tag to preserve its class would be a
        // poor trade against emitting invalid CBOR.
        if (cols == 0) rectangular = false;      // dims must be non-zero, both of them
        if (!rectangular) {
            head(ARRAY, rows.length);
            for (Object r : rows) writeValue(r);
            return;
        }
        nest(2);
        head(TAG, TAG_MULTI_DIM_ROW);
        head(ARRAY, 2);
        head(ARRAY, 2);                 // dimensions, row-major
        writeLong(rows.length);
        writeLong(cols);
        // The flat payload is one typed array, so the whole matrix is a single
        // bulk copy per row rather than a value-at-a-time encode.
        // long before narrowing: `rows.length * cols` could wrap negative and slip
        // past the size check in typedArrayHeader, which takes a long.
        long n = (long) rows.length * cols;
        if (n > Integer.MAX_VALUE)
            throw Err.of("value-too-large",
                "boring: matrix of " + rows.length + "x" + cols
                + " elements exceeds what one typed array can hold");
        if (rowType == double[].class) {
            typedArrayHeader(TAG_ARR_F64_LE, n * 8);
            for (Object r : rows) { double[] d = (double[]) r;
                for (int i = 0; i < cols; i++) { LONG_LE.set(buf, pos, Double.doubleToRawLongBits(d[i])); pos += 8; } }
        } else if (rowType == long[].class) {
            typedArrayHeader(TAG_ARR_S64_LE, n * 8);
            for (Object r : rows) { long[] d = (long[]) r;
                for (int i = 0; i < cols; i++) { LONG_LE.set(buf, pos, d[i]); pos += 8; } }
        } else if (rowType == int[].class) {
            typedArrayHeader(TAG_ARR_S32_LE, n * 4);
            for (Object r : rows) { int[] d = (int[]) r;
                for (int i = 0; i < cols; i++) { INT_LE.set(buf, pos, d[i]); pos += 4; } }
        } else if (rowType == float[].class) {
            typedArrayHeader(TAG_ARR_F32_LE, n * 4);
            for (Object r : rows) { float[] d = (float[]) r;
                for (int i = 0; i < cols; i++) { INT_LE.set(buf, pos, Float.floatToRawIntBits(d[i])); pos += 4; } }
        } else {
            typedArrayHeader(TAG_ARR_S16_LE, n * 2);
            for (Object r : rows) { short[] d = (short[]) r;
                for (int i = 0; i < cols; i++) { SHORT_LE.set(buf, pos, d[i]); pos += 2; } }
        }
    }

    void writeDoubleArray(double[] a) {
        typedArrayHeader(TAG_ARR_F64_LE, (long) a.length * 8);
        for (int i = 0; i < a.length; i++)
            LONG_LE.set(buf, pos + (i << 3), Double.doubleToRawLongBits(a[i]));
        pos += a.length << 3;
    }

    void writeFloatArray(float[] a) {
        typedArrayHeader(TAG_ARR_F32_LE, (long) a.length * 4);
        for (int i = 0; i < a.length; i++)
            INT_LE.set(buf, pos + (i << 2), Float.floatToRawIntBits(a[i]));
        pos += a.length << 2;
    }

    /** RFC 8949 §4.2.1: bytewise lexicographic, shorter-is-a-prefix first. */
    private static int compareBytes(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int d = (a[i] & 0xFF) - (b[i] & 0xFF);
            if (d != 0) return d;
        }
        return a.length - b.length;
    }

    /** RFC 7049 / clj-cbor: shorter keys sort first, then bytewise. */
    private static int compareBytesLengthFirst(byte[] a, byte[] b) {
        if (a.length != b.length) return a.length - b.length;
        for (int i = 0; i < a.length; i++) {
            int d = (a[i] & 0xFF) - (b[i] & 0xFF);
            if (d != 0) return d;
        }
        return 0;
    }

    /**
     * Canonical sets: elements sorted by their canonical encoded bytes.
     *
     * RFC 8949 §4.2 defines deterministic ordering for MAP KEYS and says
     * nothing about tag 258, because tag 258 is not part of core CBOR. That
     * left set elements in iteration order, so two sets that are `=` -- a
     * LinkedHashSet built [1,2] and one built [2,1] -- produced DIFFERENT
     * canonical bytes, and a persistent set could iterate differently across
     * platforms. The profile's whole promise is that equal values encode
     * identically, which is what a signature over the bytes rests on.
     *
     * The rule has to be defined by this library since no RFC defines it. It
     * is the one already used for map keys, applied to elements, so there is
     * one canonical ordering rather than two.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void writeSetCanonical(Set s) {
        int n = s.size();
        final byte[][] encoded = new byte[n][];
        Object[] items = new Object[n];
        // What the scratch writer counted for each staged element. `reset()`
        // does not clear the tally -- it is a running counter, not per-value --
        // so the count for one element is the DIFFERENCE across its encode.
        final long[] encodedItems = new long[n];

        Writer scratch = canonicalSubWriter();
        int i = 0;
        for (Object o : s) {
            if (i >= n) countMismatch(n, i + 1);    // staging arrays are size()d
            scratch.reset();
            long before = scratch.idxItemsWritten;
            scratch.writeValue(o);
            encodedItems[i] = scratch.idxItemsWritten - before;
            encoded[i] = scratch.toByteArray();
            items[i] = o;
            i++;
        }
        if (i != n) countMismatch(n, i);

        Integer[] order = new Integer[n];
        for (int j = 0; j < n; j++) order[j] = j;
        final boolean legacy = legacyCanonicalOrder;
        java.util.Arrays.sort(order, (p, q) -> legacy
            ? compareBytesLengthFirst(encoded[p], encoded[q])
            : compareBytes(encoded[p], encoded[q]));

        // Two DISTINCT host values can encode identically under canonical
        // reduction -- 1 and 1N both become `01`. Emitting both would produce
        // a CBOR set with a repeated element, which a strict decoder rejects
        // and a lenient one silently collapses, so the two sides would
        // disagree about the set's size.
        for (int j = 1; j < n; j++)
            if (compareBytes(encoded[order[j - 1]], encoded[order[j]]) == 0)
                throw Err.of("canonical-duplicate",
                    "boring: two set elements encode identically under :canonical ("
                    + items[order[j - 1]] + " and " + items[order[j]] + ")");

        head(TAG, TAG_SET);
        head(ARRAY, n);
        // NO INDEX CAPTURE HERE, and none is reachable. This method's only
        // caller raises idxSuspend around the call (see writeValueInner's
        // "A SET IS INDEXED NOWHERE"), and `indexing(n)` requires
        // idxSuspend == 0 -- so the anchor array, the reserved node and the
        // fillNode that used to sit in this loop were inert on every path.
        // Twenty-eight lines that read live and could not run.
        for (int j = 0; j < n; j++) {
            // The STAGED bytes, not a second `writeValue`. Re-encoding asked a
            // registered handler for the value twice, and a handler may be
            // stateful or read the clock -- so the bytes that decided the sort
            // order need not be the bytes emitted, and a canonical set could go
            // out DESCENDING. Canonical maps already copy their staged keys;
            // this is the same fix, and it also restores one handler call per
            // value.
            byte[] eb = encoded[order[j]];
            // THE STAGED BYTES CARRY NO EMIT SITE, so nothing has counted the
            // items inside them -- the scratch writer counted them into ITS
            // own tally and this one never saw them. Carried over explicitly;
            // a per-emit counter alone reads zero items for a whole canonical
            // set, which is unbounded error rather than an off-by-one.
            idxItemsWritten += encodedItems[order[j]];
            ensure(eb.length);
            System.arraycopy(eb, 0, buf, pos, eb.length);
            pos += eb.length;
        }
    }

    /**
     * The shared scratch writer, configured to encode a canonical sub-item.
     *
     * EVERY behaviour-affecting option is inherited. Three were not, and each
     * omission turned an option into a lie under `:profile :canonical`:
     * `:incl-metadata? false` still emitted the metadata wrapper on a map key,
     * and `:max-depth` was not enforced inside a key at all -- the scratch
     * writer used the 1024 default, so a nesting cap the caller set as a
     * SECURITY bound was silently bypassed by putting the deep value in key
     * position.
     *
     * The parent's current depth carries over too, so a deep value does not get
     * a fresh budget merely for being a map key.
     */
    private Writer canonicalSubWriter() {
        if (canonicalScratch == null) canonicalScratch = new Writer(256);
        Writer scratch = canonicalScratch;
        scratch.preserveWidth = this.preserveWidth;
        scratch.canonical = true;
        scratch.stringref = false;
        scratch.registry = this.registry;
        scratch.legacyCanonicalOrder = this.legacyCanonicalOrder;
        scratch.seqs = this.seqs;
        scratch.instants = this.instants;
        scratch.permitReservedSimpleValues = this.permitReservedSimpleValues;
        scratch.inclMetadata = this.inclMetadata;
        scratch.maxDepth = this.maxDepth;
        // ACCUMULATE the parent's own offset. A scratch writer made by a scratch
        // writer -- a canonical map nested inside a canonical map key -- reset
        // the budget to the inner parent's local depth, so nesting through key
        // position got a fresh allowance each time.
        scratch.depthOffset = this.depth + this.depthOffset;
        // The claim above is "EVERY behaviour-affecting option is inherited",
        // and this one was not: an :encode-fallback configured to rescue an
        // unsupported value worked everywhere except in a map KEY or a set
        // ELEMENT under :canonical, where those are pre-encoded here. The
        // option silently did not apply exactly where the document was hardest
        // to fix by hand.
        scratch.encodeFallback = this.encodeFallback;
        // And the RE-ENTRY GUARD with it. `inFallback` is what stops a fallback
        // whose result still contains the unsupported value from recursing
        // forever; copying the fallback without it meant every hop into a
        // scratch writer handed back a fresh, un-guarded budget. A fallback
        // returning a map keyed by the very object it was called for then
        // overflowed the stack instead of raising the typed unsupported-value
        // error -- a failure introduced by inheriting the fallback at all.
        scratch.inFallback = this.inFallback;
        // The index fields are the one group DELIBERATELY not inherited, and
        // this is checked rather than commented because getting it wrong is
        // silent: the scratch writer encodes keys into its own buffer, so any
        // node it recorded would carry offsets into bytes that are then copied
        // somewhere else entirely -- a plausible-looking index pointing at the
        // wrong places, which no round-trip test would catch.
        if (scratch.idxStride != 0)
            throw Err.of("index-scratch-leak",
                "boring: the canonical scratch writer must never index");
        return scratch;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void writeMapCanonical(Map m) {
        int n = m.size();
        final byte[][] encodedKeys = new byte[n][];
        // See writeSetCanonical: the scratch writer's tally, per staged key.
        final long[] encodedKeyItems = new long[n];
        Object[] keys = new Object[n];
        Object[] vals = new Object[n];

        Writer scratch = canonicalSubWriter();

        int i = 0;
        for (Object o : m.entrySet()) {
            Map.Entry e = (Map.Entry) o;
            // Checked BEFORE indexing the staging arrays, which are sized from
            // size(): a map yielding more entries than it reported threw a raw
            // ArrayIndexOutOfBoundsException from here rather than the typed
            // error the other container paths give.
            if (i >= n) countMismatch(n, i + 1);
            scratch.reset();
            long before = scratch.idxItemsWritten;
            scratch.writeValue(e.getKey());
            encodedKeyItems[i] = scratch.idxItemsWritten - before;
            encodedKeys[i] = scratch.toByteArray();
            keys[i] = e.getKey();
            vals[i] = e.getValue();
            i++;
        }
        if (i != n) countMismatch(n, i);

        Integer[] order = new Integer[n];
        for (int j = 0; j < n; j++) order[j] = j;
        final boolean legacy = legacyCanonicalOrder;
        java.util.Arrays.sort(order, (p, q) -> legacy
            ? compareBytesLengthFirst(encodedKeys[p], encodedKeys[q])
            : compareBytes(encodedKeys[p], encodedKeys[q]));

        // Distinct keys can encode identically -- Long 1 and BigInteger.ONE
        // both reduce to `01` -- and a map with two identical CBOR keys is
        // output that boring's OWN decoder rejects as :boring/duplicate-map-key.
        // Canonical SETS have always checked this; maps did not, so the same
        // hazard produced an unreadable document instead of an error. Only
        // reachable from a map that considers such keys distinct (an
        // IdentityHashMap, a custom comparator), which is why it survived.
        //
        // The same sweep answers `sorted` below, which is why it is one loop
        // and not two.
        //
        // `sorted` is the claim "these keys are in BYTEWISE ascending order",
        // because bytewise is what `Reader.compareItemsAt` -- the comparator the
        // navigator's binary search actually uses -- compares. Under
        // `legacyCanonicalOrder` (:profile :canonical-rfc7049) the sort above
        // ran LENGTH FIRST, which is a different order, so the sort's comparator
        // is not the answer and this loop is. Reading it off the emitted key
        // bytes is what `build-index`'s byte walk has always done; taking
        // `!legacyCanonicalOrder` instead made the two builders disagree about
        // the same file, which `the-two-index-builders-agree` asserts they
        // cannot. The conservative answer is SAFE -- it only ever gives up a
        // binary search -- but it was given up for every `:canonical-rfc7049`
        // file, including the many whose keys are bytewise ascending anyway.
        boolean sorted = true;
        for (int j = 1; j < n; j++) {
            int c = compareBytes(encodedKeys[order[j - 1]], encodedKeys[order[j]]);
            if (c == 0)
                throw Err.of("canonical-duplicate",
                    "boring: two map keys encode identically under :canonical ("
                    + keys[order[j - 1]] + " and " + keys[order[j]] + ")");
            if (c > 0) sorted = false;
        }

        long start = absOffset();
        head(MAP, n);
        // See writeRecordFields: one anchor per entry, into the scratch stack.
        boolean cap = indexing(n);
        int base = cap ? idxScratchClaim(n) : -1;
        int slot = cap ? reserveNode() : -1;
        long itemsAtStart = idxItemsWritten, walkAcc = 0;
        int a = 0;
        for (int j = 0; j < n; j++) {
            int k = order[j];
            if (cap) idxScratch[base + a++] = idxOffset(pos);
            walkAcc += idxItemsWritten - itemsAtStart;
            // See writeSetCanonical: staged bytes bypass every emit site.
            idxItemsWritten += encodedKeyItems[k];
            ensure(encodedKeys[k].length);
            System.arraycopy(encodedKeys[k], 0, buf, pos, encodedKeys[k].length);
            pos += encodedKeys[k].length;
            writeValue(vals[k]);
        }
        if (cap) { fillNodeScratch(slot, start, n, base, sorted, walkAcc);
                   idxScratchTop = base; }
    }

    void writeBoolean(boolean b) { u8(SIMPLE | (b ? 21 : 20)); }
    void writeNull()             { u8(SIMPLE | 22); }

    void writeBytes(byte[] bs) {
        head(BYTES, bs.length);
        writePayload(bs, 0, bs.length);
    }

    /**
     * A payload that is already a contiguous byte range, emitted AFTER its head.
     *
     * While streaming, a payload larger than the buffer goes STRAIGHT TO THE
     * SINK instead of growing the buffer to hold it. A comment here used to
     * claim that one CBOR item with a length header cannot be split across
     * chunks, and that is simply wrong: a chunk boundary is a write-call
     * boundary and has no CBOR meaning at all. The header has already been
     * emitted and says how many bytes follow; where those bytes are handed to
     * the OutputStream is nobody's business but ours.
     *
     * Concretely: a 1 MB byte array through a 64-byte writer used to leave that
     * writer holding a 1 MiB buffer -- a second full-size copy of something the
     * caller already had -- and now leaves it at 64 bytes.
     *
     * Not streaming, or small enough to fit: the ordinary buffered path, which
     * keeps `buffer()`/`encode-buffered!` working exactly as before.
     */
    private void writePayload(byte[] src, int off, int len) {
        if (sink != null && pinDepth == 0 && len >= buf.length) {
            if (pos > 0) flushChunk();
            try {
                sink.write(src, off, len);
            } catch (java.io.IOException e) {
                throw Err.of("io-error",
                    "boring: writing to the sink failed: " + e.getMessage(), e);
            }
            flushed += len;
            return;
        }
        ensure(len);
        System.arraycopy(src, off, buf, pos, len);
        pos += len;
    }

    /**
     * Write a String as a CBOR text string, participating in the stringref
     * namespace: a repeat emits tag 25(n) instead of the literal.
     *
     * The index space covers EVERY text string above the length threshold, not
     * just keywords — the decoder registers on every literal it reads, so the
     * encoder must register on every literal it writes or the two diverge.
     */
    void writeString(String s) {
        if (!stringref) { writeStringLiteral(s, -1); return; }

        // Single probe for lookup-or-insert. The previous version probed twice
        // — srLookup, then srRegister after writing — which is the dominant
        // cost when strings do not repeat (measured: string-100 encode 2.5x
        // behind hako, datom-vec-1k 1.5x, both payloads with unique strings).
        int h = s.hashCode();                  // String caches its hash
        h ^= (h >>> 16);
        int i = h & srMask;
        while (true) {
            Object cur = srKeys[i];
            if (cur == null) break;            // miss; `i` is the insert slot
            if (cur == s || cur.equals(s)) {
                head(TAG, TAG_STRINGREF);
                head(UINT, srVals[i]);
                // THE ONLY PLACE A REFERENCE IS EMITTED, so it is the only place
                // that can mark a slot worth a pointer. Slots that are merely
                // registered are not emitted: nothing will ever ask for them.
                if (srTracking()) srUsed[i] = true;
                return;
            }
            i = (i + 1) & srMask;
        }
        writeStringLiteral(s, i);
    }

    /** Insert `s` at the slot a miss landed on, if it earns an index. */
    private void srInsertAt(int slot, String s, int byteLen, long off) {
        if (byteLen < minLenForIndex(srNextIndex)) return;
        if (srCount + 1 > (srMask + 1) * 3 / 4) {
            rehash();                          // slot is stale after a rehash
            srRegister(s, byteLen, off);
            return;
        }
        srKeys[slot] = s;
        srVals[slot] = srNextIndex++;
        // `srUsed` is cleared HERE rather than in `reset`, because `reset` nulls
        // `srKeys` and leaves these two arrays alone -- so a slot reused by the
        // next document would otherwise inherit the previous one's "referenced"
        // bit and emit a pointer nothing points at.
        if (srTracking()) { srOffs[slot] = off; srUsed[slot] = false; }
        srCount++;
    }

    @SuppressWarnings("deprecation")
    private void writeStringLiteral(String s, int slot) {
        int n = s.length();
        // CAPTURED BEFORE `ensure`, and that is safe rather than lucky:
        // `absOffset` is `pos + flushed + idxBase`, so a flush inside `ensure`
        // moves both halves by the same amount and leaves the sum alone. This
        // is the offset a reader will jump to, so it must name the HEAD of the
        // literal, not its payload.
        long off = absOffset();
        // A string that cannot fit the buffer skips the speculative path
        // entirely. Speculating means reserving the whole payload up front so
        // the loop can bail out to writeStringSlow on the first non-ASCII
        // character -- which is exactly the growth streaming exists to avoid,
        // and cannot be retracted once part of it has gone to the sink.
        // writeStringSlow streams the payload after its head.
        if (sink != null && pinDepth == 0 && (long) n + 5 > buf.length) {
            writeStringSlow(s, slot, off);
            return;
        }
        // Speculate ASCII: reserve worst-case-for-ASCII and bail out if wrong.
        ensure(n + 5);
        int hdrStart = pos;
        int hdrLen = headLen(n);
        int p = hdrStart + hdrLen;
        // SCAN, THEN BULK COPY -- not one fused char-at-a-time write loop.
        // The fused loop was a scalar read+branch+store per character, and
        // `writeString` was 25% of a whole-payload encode profile with a 3 KB
        // string paying ~3000 iterations. Split, the scan is a read-only
        // compare loop and the copy is `String.getBytes(int,int,byte[],int)`,
        // which on a Latin-1 compact string is a single System.arraycopy.
        //
        // That getBytes overload is deprecated because it TRUNCATES chars to
        // bytes -- which is exactly wrong for non-ASCII and exactly right
        // after the scan has proven every char < 0x80. The slow path keeps
        // the careful streaming encoder, unpaired-surrogate refusal included.
        for (int i = 0; i < n; i++) {
            if (s.charAt(i) >= 0x80) { writeStringSlow(s, slot, off); return; }
        }
        s.getBytes(0, n, buf, p);
        // ASCII: byte length == char length, so the reserved header size is right.
        pos = hdrStart;
        head(TEXT, n);
        pos = p + n;
        if (slot >= 0) srInsertAt(slot, s, n, off);
    }

    private static int headLen(long v) {
        if (v < 24L) return 1;
        if (v < 0x100L) return 2;
        if (v < 0x10000L) return 3;
        if (v < 0x100000000L) return 5;
        return 9;
    }

    /**
     * Reject UTF-16 that cannot be encoded as UTF-8.
     *
     * `String.getBytes(UTF_8)` REPLACES an unpaired surrogate with '?' rather
     * than failing, so a string holding a lone U+D800 encoded as the one-byte
     * text string "?" and decoded as U+003F -- a different string, silently.
     * ClojureScript's TextEncoder does the same substitution with U+FFFD, so
     * the two platforms silently disagreed about the same input as well.
     *
     * A lone surrogate is not a character; it is half of one. There is no
     * correct UTF-8 for it, so the only options are to corrupt or to refuse.
     */
    private void checkWellFormedUtf16(String s) {
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c < 0xD800 || c > 0xDFFF) continue;
            if (Character.isHighSurrogate(c) && i + 1 < n
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                i++;                                  // a well-formed pair
                continue;
            }
            throw Err.of("invalid-utf16",
                "boring: string contains an unpaired UTF-16 surrogate (0x"
                + Integer.toHexString(c) + ") at index " + i
                + " and has no UTF-8 encoding",
                "index", (long) i);
        }
    }

    private void writeStringSlow(String s, int slot, long off) {
        checkWellFormedUtf16(s);
        byte[] utf = s.getBytes(StandardCharsets.UTF_8);
        head(TEXT, utf.length);
        // Streams past the buffer, like any other payload. `getBytes` still
        // allocates the whole UTF-8 form first, so this halves the peak rather
        // than removing it -- an incremental CharsetEncoder would be needed for
        // that, and is not worth the complexity until someone has a string
        // large enough to care.
        writePayload(utf, 0, utf.length);
        // Byte length differs from char length here, so the slot from the
        // char-length probe is still valid but the threshold uses utf.length.
        if (slot >= 0) srInsertAt(slot, s, utf.length, off);
    }

    // ---- stringref ----------------------------------------------------------

    /**
     * Register `s` against the next index, if its encoded length pays for the
     * reference. The threshold is the stringref spec's: index 0-23 needs >=3
     * octets, 24-255 needs >=4, and so on. The decoder applies the identical
     * rule, so the two index spaces stay in lockstep.
     */
    private void srRegister(String s, int byteLen, long off) {
        if (!stringref) return;
        if (byteLen < minLenForIndex(srNextIndex)) return;
        if (srCount + 1 > (srMask + 1) * 3 / 4) rehash();
        int h = s.hashCode();
        h ^= (h >>> 16);
        int i = h & srMask;
        while (srKeys[i] != null) {
            if (srKeys[i].equals(s)) return;   // already present
            i = (i + 1) & srMask;
        }
        srKeys[i] = s;
        srVals[i] = srNextIndex++;
        if (srTracking()) { srOffs[i] = off; srUsed[i] = false; }
        srCount++;
    }

    /**
     * Advance the index space for a byte string, which we never add to the
     * lookup table: emitting a back-reference to a repeated byte string is a
     * size optimisation with no correctness content, and hashes and UUIDs do
     * not repeat. The COUNTER still has to move, because the decoder registers
     * every byte string it reads.
     *
     * The threshold test must be identical to `srRegister`'s or the two sides
     * disagree about whether this string took an index at all.
     */
    private void srConsumeIndex(long byteLen) {
        if (!stringref) return;
        if (byteLen < minLenForIndex(srNextIndex)) return;
        srNextIndex++;
    }

    /** stringref: index 0-23 needs >=3 octets, 24-255 needs >=4, etc. */
    private static int minLenForIndex(int idx) {
        if (idx < 24) return 3;
        if (idx < 256) return 4;
        if (idx < 65536) return 5;
        return 7;
    }

    private void rehash() {
        Object[] ok = srKeys;
        int[] ov = srVals;
        // Doubling. Growing 4x was tried, on the reasoning that a table
        // starting at 16 rehashes more on the way up and fewer steps would
        // cost less. Measured, it was far worse -- datom-maps-200 went from
        // 34.8 KB to 67.2 KB allocated on a fresh writer and from 8.1 KB to
        // 48.0 KB on a reused one -- so the reasoning is recorded as wrong
        // rather than repeated.
        int newCap = (srMask + 1) << 1;
        // CARRIED, NOT DROPPED. `srOffs`/`srUsed` are indexed by table slot, and
        // a rehash moves every entry -- so rebuilding the table without them
        // would silently lose the defining offset of every string registered so
        // far, and the frame would then omit pointers for references it really
        // emits. That is a document a reader cannot resolve, produced only for
        // documents big enough to rehash.
        long[] oo = srOffs;
        boolean[] ou = srUsed;
        srKeys = new Object[newCap];
        srVals = new int[newCap];
        if (oo != null) {
            srOffs = new long[newCap];
            srUsed = new boolean[newCap];
        }
        srMask = newCap - 1;
        srCount = 0;
        for (int j = 0; j < ok.length; j++) {
            if (ok[j] != null) {
                int h = ok[j].hashCode();
                h ^= (h >>> 16);
                int i = h & srMask;
                while (srKeys[i] != null) i = (i + 1) & srMask;
                srKeys[i] = ok[j];
                srVals[i] = ov[j];
                if (oo != null) { srOffs[i] = oo[j]; srUsed[i] = ou[j]; }
                srCount++;
            }
        }
    }

    /** Open a stringref namespace: tag 256 wrapping the next value. */
    public void writeStringrefNamespace() {
        head(TAG, TAG_SR_NS);
        depth++;
    }

    /**
     * Keyword/symbol as tag 39 over its string form, with the payload replaced
     * by tag 25(n) on repeat. Verified byte-identical to what Python cbor2
     * emits — see doc/INTEROP.md.
     */
    private void writeIdent(String s) {
        head(TAG, TAG_IDENTIFIER);
        writeString(s);   // writeString handles the stringref substitution
    }

    /**
     * Whether the printed text of `s` reads back as `s`. Tag 39 holds that text,
     * and a reader splits it at the FIRST slash, so {@code (keyword
     * "http://a.org" "b")} would come back with the namespace "http:".
     */
    private static boolean readsBack(clojure.lang.Symbol s) {
        String ns = s.getNamespace();
        if (ns != null) return ns.indexOf('/') < 0 && !(ns.isEmpty() && s.getName().isEmpty());
        String name = s.getName();
        return name.indexOf('/') < 0 || name.equals("/");
    }

    /**
     * The same for a keyword, remembering those that did, two to a hash. A
     * keyword is one object however often it occurs, and most occurrences are a
     * two-byte reference: looking for a slash again for each of them took half
     * as long as writing it.
     */
    private boolean readsBack(clojure.lang.Keyword k) {
        if (plainKeywords == null) plainKeywords = new clojure.lang.Keyword[1024];
        int slot = k.hasheq() & 1022;
        if (plainKeywords[slot] == k || plainKeywords[slot + 1] == k) return true;
        if (!readsBack(k.sym)) return false;
        plainKeywords[slot + 1] = plainKeywords[slot];
        plainKeywords[slot] = k;
        return true;
    }

    /** An identifier tag 39 cannot hold, as its two parts. See readsBack. */
    private void writeIdentFrame(String marker, clojure.lang.Symbol s) {
        frame(marker, 3);
        head(ARRAY, 2);
        if (s.getNamespace() == null) writeNull(); else writeString(s.getNamespace());
        writeString(s.getName());
    }

    /**
     * A symbol whose printed text starts with ':' -- `(symbol ":a")`, or a
     * namespace starting with ':' as in `(symbol ":a" "b")` -- is refused.
     *
     * Tag 39 tells a keyword from a symbol by exactly that leading ':', so
     * writing one would read back as the KEYWORD with the same spelling: a
     * different value, with nothing raised. It is not valid EDN or Clojure
     * syntax either -- `(read-string (pr-str (symbol ":a")))` is `:a` too --
     * so there is no faithful encoding to choose, and boring declines to write
     * an approximation, as it does for a sorted map with a custom comparator.
     */
    private static RuntimeException colonSymbol(String s) {
        return Err.of("unsupported-type",
            "boring: cannot encode the symbol " + s + " -- its text starts with"
            + " ':', which tag 39 reserves for keywords, so it would decode as the"
            + " keyword " + s + ". Such a symbol is not readable as a symbol in"
            + " Clojure or EDN either; use a keyword or a string.",
            "class", clojure.lang.Symbol.class.getName());
    }

    // ---- dispatch -----------------------------------------------------------

    /**
     * Per-value dispatch. Ordered by measured frequency in datom-shaped data:
     * Long and Keyword dominate, then String.
     */
    @SuppressWarnings("rawtypes")
    public void writeValue(Object x) {
        if (x == null) { writeNull(); return; }

        // Consume the flag on ENTRY. Resetting it here rather than after the
        // inner write is what keeps children eligible for their own metadata:
        // leaving it set would suppress meta on every nested value too.
        boolean wrapped = metaWrapped;
        metaWrapped = false;
        int outer = depth;
        if (inclMetadata && !wrapped && x instanceof clojure.lang.IObj) {
            clojure.lang.IPersistentMap m = ((clojure.lang.IObj) x).meta();
            if (m != null && m.count() > 0) {
                head(TAG, TAG_GENERIC_OBJ);
                head(ARRAY, 2);
                writeString(NAME_WITH_META);
                head(ARRAY, 2);
                nest(3);
                writeValue(m);
                metaWrapped = true;
                writeValue(x);
                depth = outer;
                return;
            }
        }
        nest(1);
        // No try/finally. The exception table around EVERY value write is not
        // free -- this is the hottest method in the encoder, 25.5% of samples
        // on datom-maps-200 -- and the invariant it protects is already
        // guaranteed elsewhere: `write-root!` calls reset() before every
        // encode, and reset() sets depth = 0. A writer whose encode threw is
        // therefore clean before it is used again.
        //
        // That is the same invariant the ClojureScript reset! was fixed to
        // uphold, after a depth left raised by a failed encode poisoned every
        // later call on a reused writer.
        writeValueInner(x);
        depth = outer;
    }

    /**
     * Count `levels` of nesting for the value being written. `writeValue`
     * counts one per value and restores the count after it; a value written as
     * more than one tag or container adds the others here, because the reader
     * counts each of them. Counting only values let a list 342 deep, whose
     * marker makes three levels of every one, be written and never read back.
     */
    private void nest(int levels) {
        if ((depth += levels) + depthOffset > maxDepth) {
            depth = 0;
            throw Err.of("max-depth-exceeded",
                "boring: value nested deeper than maxDepth (" + maxDepth + ")",
                "max-depth", (long) maxDepth);
        }
    }

    /** A tag on a string, which can be a reference, a tag of its own. */
    private void taggedText(long tag, String s) {
        nest(1);
        head(TAG, tag);
        writeString(s);
    }

    /** Tag 27 {@code [name, argument]}, and the `levels` it adds with what the
     *  caller writes in place as the argument. */
    private void frame(String name, int levels) {
        nest(2);                  // the pair, and the name, which can be a reference
        head(TAG, TAG_GENERIC_OBJ);
        head(ARRAY, 2);
        writeString(name);
        nest(levels - 2);
    }

    @SuppressWarnings("rawtypes")
    private void writeValueInner(Object x) {
        Class<?> c = x.getClass();

        if (c == Long.class)    { writeLong((Long) x); return; }
        if (c == String.class)  { writeString((String) x); return; }
        if (c == clojure.lang.Keyword.class) {
            clojure.lang.Keyword k = (clojure.lang.Keyword) x;
            if (readsBack(k)) writeIdent(k.toString());   // ":ns/name"; Keyword caches this
            else writeIdentFrame(NAME_KEYWORD, k.sym);
            return;
        }
        if (c == Double.class)  { writeDouble((Double) x); return; }
        if (c == Boolean.class) { writeBoolean((Boolean) x); return; }

        if (c == Integer.class) { writeLong(((Integer) x).longValue()); return; }
        if (c == Short.class)   { writeLong(((Short) x).longValue()); return; }
        if (c == Byte.class)    { writeLong(((Byte) x).longValue()); return; }
        if (c == Float.class)   {
            if (preserveWidth) writeFloat((Float) x);
            else writeDouble(((Float) x).doubleValue());
            return;
        }
        if (c == clojure.lang.Symbol.class) {
            String s = x.toString();   // "ns/name"; Symbol caches this
            if (!s.isEmpty() && s.charAt(0) == ':') throw colonSymbol(s);
            if (readsBack((clojure.lang.Symbol) x)) writeIdent(s);
            else writeIdentFrame(NAME_SYMBOL, (clojure.lang.Symbol) x);
            return;
        }
        if (c == byte[].class)  { writeBytes((byte[]) x); return; }

        // The registry is consulted BEFORE the built-in concrete types below,
        // not after. It used to sit at the bottom, which meant a caller who
        // registered a handler for a type boring happens to know natively --
        // UUID, Instant, and now URI and Pattern -- had that registration
        // SILENTLY IGNORED. That is the same defect already fixed once for
        // types implementing Set or IRecord, in a branch that was missed.
        //
        // An explicit registration is an instruction, so it wins. Nobody can be
        // broken by this who was not already being ignored.
        TagRegistry.TagWriter handler = registry.hasWriters() ? registry.writerFor(c) : null;
        if (handler != null) {
            writeTag(handler.tag);                        // validated, not raw head
            {
                // The write side has the same hole: a tag writer that throws
                // escaped `encode` raw. Less exposed than the read side --
                // the value is the caller's own -- but the same guarantee.
                Object converted;
                try { converted = handler.fn.invoke(x); }
                catch (Exception e) { throw Err.fromHandler("tag writer", handler.tag, e); }
                writeValue(converted);
            }
            return;
        }

        // Arbitrary-precision integers. clojure.lang.BigInt wraps either a long
        // or a BigInteger; normalise to BigInteger.
        if (c == java.math.BigInteger.class) { writeBigInteger((java.math.BigInteger) x); return; }
        if (c == clojure.lang.BigInt.class) {
            writeBigInteger(((clojure.lang.BigInt) x).toBigInteger());
            return;
        }
        if (c == java.math.BigDecimal.class) {
            writeBigDecimal((java.math.BigDecimal) x);
            return;
        }
        if (c == clojure.lang.Ratio.class) { writeRatio((clojure.lang.Ratio) x); return; }

        // RFC 8746 typed arrays — bulk little-endian copy, no per-element boxing
        if (c == long[].class)   { writeLongArray((long[]) x); return; }
        if (c == double[].class) { writeDoubleArray((double[]) x); return; }
        if (c == double[][].class) { writeMatrix((Object[]) x, double[].class); return; }
        if (c == long[][].class)   { writeMatrix((Object[]) x, long[].class); return; }
        if (c == int[][].class)    { writeMatrix((Object[]) x, int[].class); return; }
        if (c == float[][].class)  { writeMatrix((Object[]) x, float[].class); return; }
        if (c == short[][].class)  { writeMatrix((Object[]) x, short[].class); return; }
        if (c == int[].class)    { writeIntArray((int[]) x); return; }
        if (c == float[].class)  { writeFloatArray((float[]) x); return; }
        if (c == short[].class)  { writeShortArray((short[]) x); return; }

        if (c == java.util.UUID.class) { writeUUID((java.util.UUID) x); return; }
        if (c == java.time.Instant.class) {
            if (instants) writeInstantFrame((java.time.Instant) x);
            else writeInstant((java.time.Instant) x);
            return;
        }
        if (c == java.util.Date.class) {
            writeInstant(java.time.Instant.ofEpochMilli(((java.util.Date) x).getTime()));
            return;
        }
        if (c == java.time.Duration.class) {
            // RFC 9581 4: structurally a tag-1001 time value, keyed map. Key 1 is
            // the base in seconds; key -9 the nanosecond fraction, omitted when
            // zero so a whole-second duration costs one entry rather than two.
            java.time.Duration d = (java.time.Duration) x;
            nest(1);
            head(TAG, TAG_DURATION);
            int nanos = d.getNano();
            head(MAP, nanos == 0 ? 1 : 2);
            writeLong(1); writeLong(d.getSeconds());
            if (nanos != 0) { writeLong(-9); writeLong(nanos); }
            return;
        }
        if (c == java.time.LocalDate.class) {
            // ISO-8601 == RFC 3339 full-date, but only inside 0000-9999; see rfc3339.
            String s = rfc3339(x.toString(), TAG_FULL_DATE);
            taggedText(TAG_FULL_DATE, s);
            return;
        }
        if (c == java.sql.Date.class) {
            // A calendar date, not an instant: java.sql.Date's time-of-day is
            // meaningless and its toInstant() throws. Tag 1004 is the registered
            // full-date form, so it goes there rather than through tag 0.
            String s = rfc3339(((java.sql.Date) x).toLocalDate().toString(), TAG_FULL_DATE);
            taggedText(TAG_FULL_DATE, s);
            return;
        }
        if (c == java.net.URI.class) {
            taggedText(TAG_URI, x.toString());
            return;
        }
        if (c == java.util.regex.Pattern.class) {
            // Tag 35 carries the pattern SOURCE, not the flags. A pattern that
            // means something else without its flags is refused; flags written
            // inside the source, `(?i)`, are part of it.
            java.util.regex.Pattern p = (java.util.regex.Pattern) x;
            if (p.flags() != 0) requireFlagsFromSource(p);
            taggedText(TAG_REGEX, x.toString());
            return;
        }
        if (c == Character.class) {
            frame(NAME_CHAR, 2);
            writeString(String.valueOf(((Character) x).charValue()));
            return;
        }
        if (x instanceof Throwable) {
            Throwable t = (Throwable) x;
            boolean exInfo = x instanceof clojure.lang.ExceptionInfo;
            frame(exInfo ? NAME_EX_INFO : NAME_THROWABLE, 3);
            head(ARRAY, 3);
            if (exInfo) {
                writeString(t.getMessage() == null ? "" : t.getMessage());
                writeValue(((clojure.lang.ExceptionInfo) t).getData());
            } else {
                writeString(c.getName());
                if (t.getMessage() == null) writeNull(); else writeString(t.getMessage());
            }
            Throwable cause = t.getCause();
            if (cause == null || cause == t) writeNull(); else writeValue(cause);
            return;
        }
        if (c == boolean[].class) {
            boolean[] a = (boolean[]) x;
            frame(NAME_BOOLEAN_ARRAY, 2);
            head(ARRAY, a.length);
            for (boolean b : a) writeBoolean(b);
            return;
        }
        if (c == char[].class) {
            frame(NAME_CHAR_ARRAY, 2);
            writeString(new String((char[]) x));
            return;
        }
        if (c == String[].class) {
            String[] a = (String[]) x;
            frame(NAME_STRING_ARRAY, 3);
            head(ARRAY, a.length);
            for (String v : a) { if (v == null) writeNull(); else writeString(v); }
            return;
        }
        if (c == Object[].class) {
            Object[] a = (Object[]) x;
            frame(NAME_OBJECT_ARRAY, 2);
            head(ARRAY, a.length);
            for (Object v : a) writeValue(v);
            return;
        }
        if (c == java.time.Period.class) {
            frame(NAME_PERIOD, 2);
            writeString(x.toString());               // ISO-8601, e.g. "P1Y1M1D"
            return;
        }

        // Sorted collections and queues, before the structural Map/Set/List
        // branches below would flatten them.
        //
        // A custom comparator is REFUSED rather than dropped. `(sorted-map-by
        // my-cmp ...)` is a map plus a function, and the function is code: no
        // encoding can carry it. Writing the entries and silently rebuilding
        // with `compare` would produce a collection that sorts differently from
        // the one that was stored, which is worse than not storing it.
        if (x instanceof clojure.lang.PersistentTreeMap) {
            requireDefaultComparator(((clojure.lang.PersistentTreeMap) x).comparator(), "sorted-map");
            frame(NAME_SORTED_MAP, 2);
            writeMapValue((Map) x);
            return;
        }
        if (x instanceof clojure.lang.PersistentTreeSet) {
            requireDefaultComparator(((clojure.lang.PersistentTreeSet) x).comparator(), "sorted-set");
            frame(NAME_SORTED_SET, 2);
            writeSeqAsArray(clojure.lang.RT.seq(x), ((java.util.Set) x).size());
            return;
        }
        if (x instanceof clojure.lang.PersistentQueue) {
            frame(NAME_QUEUE, 2);
            writeSeqAsArray(clojure.lang.RT.seq(x), ((java.util.Collection) x).size());
            return;
        }

        // CBOR types with no Clojure counterpart. These MUST be tested before
        // the Map branch: they are defrecords, so they are also java.util.Maps,
        // and would otherwise silently encode as maps of their own fields.
        if (c == Data.SIMPLE_VALUE) {
            Object n = ((clojure.lang.ILookup) x).valAt(K_N);
            writeSimpleValue(((Number) n).intValue());
            return;
        }
        if (c == Data.TAGGED_VALUE) {
            clojure.lang.ILookup l = (clojure.lang.ILookup) x;
            writeTagNumber(l.valAt(K_TAG));
            writeValue(l.valAt(K_VALUE));
            return;
        }

        // A TaggedLiteral is what an unregistered tag-27 frame with a
        // NON-map payload decodes to. It has to re-encode to the same frame or
        // the passthrough guarantee holds for record-shaped frames only.
        if (x instanceof clojure.lang.TaggedLiteral) {
            clojure.lang.TaggedLiteral tl = (clojure.lang.TaggedLiteral) x;
            writeRecordFrame(tl.tag.toString(), tl.form);
            return;
        }

        // An UnknownRecord round-trips as the record it stood for, so a
        // decode/encode passthrough of an unregistered type is byte-identical.
        if (c == Data.UNKNOWN_RECORD) {
            writeRecordFrame((String) Data.RECORD_TYPE.invoke(x), Data.RECORD_FIELDS.invoke(x));
            return;
        }

        // User handlers beat STRUCTURAL inference AND the record branch.
        //
        // This sat below BOTH for a while, then was hoisted above only the
        // structural branches -- which left the identical defect in place for
        // defrecords: a registered write handler for a record type silently
        // did nothing, because IRecord matched first and emitted a tag-27
        // frame of the record's raw fields.
        //
        // That is not academic. A handler for a record is usually registered
        // precisely to TRANSFORM the value before writing -- stripping live
        // caches, connections or lazy roots that must not go on a wire. Being
        // ignored there means shipping exactly the state the handler existed
        // to remove, with no error.
        //
        // This lookup used to sit below the instanceof cascade, so registering
        // a handler for any type that happens to implement Map, Set,
        // Collection or List did nothing at all -- silently. PSS's
        // PersistentSortedSet implements java.util.Set, so a root handler for
        // it was ignored and the root encoded as tag 258, a set of its
        // elements: structurally valid CBOR, completely wrong value, and no
        // error anywhere.
        //
        // An explicit registration is a statement about a type that structure
        // cannot override. It stays BELOW the concrete-class fast paths above
        // (Keyword, PersistentVector, and friends), so the hot path is
        // unchanged -- this costs one hash lookup only for foreign types that
        // were about to take a generic branch anyway.
        // Records before Maps: a defrecord IS a java.util.Map, and would
        // otherwise flatten to a plain map and lose its type — the exact
        // failure mode incognito exists to work around.
        if (x instanceof clojure.lang.IRecord) {
            writeRecordFrame(registry.recordName(c), x);
            return;
        }

        // These four delegated to inline copies of the loops in writeMapValue
        // and writeSeqAsArray. Duplicated loops meant the index hook had to be
        // written four more times, and the first attempt missed exactly this
        // one -- plain Clojure maps never reached the instrumented method, so
        // every map came back unindexed while the named method looked correct.
        if (c != clojure.lang.PersistentVector.class && c != clojure.lang.PersistentArrayMap.class
                && c != clojure.lang.PersistentHashMap.class && c != clojure.lang.PersistentHashSet.class)
            requireNaturalOrder(x);
        if (x instanceof Map) { writeMapValue((Map) x); return; }
        if (x instanceof Set) {
            Set s = (Set) x;
            // A SET IS INDEXED NOWHERE, not even its own array. `boring.nav`
            // realises a set whole -- `(get set-cursor 0)` is nil -- so no
            // offset inside one is reachable, and a node there is bytes that
            // nothing can read. Same argument, and the same conclusion, as the
            // tag-27 frame's `[name, args]` array.
            //
            // It also settles a divergence: a CANONICAL set stages its
            // elements through a scratch writer that never indexes, so the two
            // builders disagreed about every container inside one.
            idxSuspend++;
            try {
                if (canonical) { writeSetCanonical(s); return; }
                head(TAG, TAG_SET);
                writeArrayOf(s, s.size(), true);
            } finally { idxSuspend--; }
            return;
        }
        if (x instanceof List) {
            List l = (List) x;
            // The marker wraps the array below; it does not replace it. Inside
            // this branch rather than before it so that only an ISeq that is
            // also a List is marked -- a head written for something that then
            // turns out unencodable would leave a half-written frame.
            if (seqs && x instanceof clojure.lang.ISeq) {
                frame(NAME_SEQ, 2);
            }
            if (shapes && !canonical) {
                Object[] shape = unionShape(l);
                if (shape != null) { writeShapedArray(l, shape); return; }
            }
            int n = l.size();
            long start = absOffset();
            head(ARRAY, n);
            long[] anchors = indexing(n) ? new long[anchorCount(n)] : null;
            int slot = anchors != null ? reserveNode() : -1;
            int a = 0, countdown = 1, seen = 0;
            long itemsAtStart = idxItemsWritten, walkAcc = 0;
            // NOT PersistentVector, although it is RandomAccess: its `get(i)`
            // is `nth(i)`, and nth re-descends the trie to find the leaf array
            // for EVERY element -- `arrayFor` alone was 8% of a whole-payload
            // encode profile. Its iterator walks leaf arrays chunked, 32
            // elements per descent, so PV takes the iterator branch below
            // (whose seen>n guard is redundant for an immutable vector but
            // harmless). ArrayList and friends keep the indexed branch, where
            // get(i) is a flat array read.
            if (x instanceof java.util.RandomAccess
                    && !(x instanceof clojure.lang.PersistentVector)) {
                // Indexed by position, so it cannot yield more or fewer than n.
                for (int i = 0; i < n; i++) {
                    if (anchors != null && --countdown == 0) {
                        anchors[a++] = idxOffset(pos); countdown = idxStride;
                    }
                    walkAcc += idxItemsWritten - itemsAtStart;
                    writeValue(l.get(i));
                }
            } else {
                for (Object o : l) {
                    if (++seen > n) countMismatch(n, seen);
                    if (anchors != null && --countdown == 0) {
                        anchors[a++] = idxOffset(pos); countdown = idxStride;
                    }
                    walkAcc += idxItemsWritten - itemsAtStart;
                    writeValue(o);
                }
                if (seen != n) countMismatch(n, seen);
            }
            if (anchors != null) fillNode(slot, start, n, anchors, walkAcc);
            return;
        }
        if (x instanceof java.util.Collection) {
            java.util.Collection col = (java.util.Collection) x;
            writeArrayOf(col, col.size(), false);
            return;
        }
        // A fallback turns "one bad field kills the document" into "one bad
        // field is replaced". On a wire that is usually the better trade: a
        // message that arrives with a placeholder beats a message that does
        // not arrive.
        //
        // Guarded against recursion: if the REPLACEMENT is also unencodable we
        // throw rather than calling the fallback again, because a fallback
        // that returns something unencodable would otherwise loop forever.
        if (encodeFallback != null && !inFallback) {
            inFallback = true;
            try {
                {
                    Object converted;
                    try { converted = encodeFallback.invoke(x); }
                    catch (Exception e) {
                        throw Err.fromHandler(":encode-fallback", x.getClass().getName(), e);
                    }
                    writeValue(converted);
                }
                return;
            } finally {
                inFallback = false;
            }
        }
        throw Err.of("unsupported-type", "boring: no encoding for " + c.getName(), "class", c.getName());
    }
}
