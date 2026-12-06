#!/usr/bin/env python3
"""Executable proof that Python can read boring's output.

This is not an illustrative snippet. It runs in CI against a committed fixture,
so a change to boring's wire format breaks it — which is the only way a
documented example stays true.

    python3 interop/test_read_boring.py

Regenerate the fixture with `bin/regen-interop` after a deliberate wire change.
"""

import datetime
import os
import sys
import uuid
from decimal import Decimal
from fractions import Fraction

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from read_boring import (Keyword, Record, Symbol, iter_load, load,  # noqa: E402
                         load_seq, loads_seq)

HERE = os.path.dirname(os.path.abspath(__file__))
FIXTURE = os.path.join(HERE, "fixture.cbor")
# A CBOR sequence from `write-seq!` at its defaults: three items, then the
# sealed index frame. Written by dev/gen_interop_fixture.clj.
SEQ_FIXTURE = os.path.join(HERE, "seq_fixture.cbor")

K = Keyword

SEQ_EXPECTED = [
    # the header
    {K(":format"): "boring/seq-fixture", K(":version"): 1, K(":count"): 2},
    # The keyword :x and the STRING ":x" are two keys of one map. They are
    # spelled the same on the wire apart from tag 39, so a reader whose Keyword
    # equals its text merges them into one entry.
    {K(":id"): 1,
     K(":name"): "alpha",
     K(":x"): "keyword key",
     ":x": "string key",
     K(":tags"): [K(":a"), K(":b")],          # a seq, 27(["clojure/seq", ...])
     K(":nested"): {K(":inner"): {K(":depth"): 2, K(":ok"): True}}},
    {K(":id"): 2,
     K(":name"): "beta",
     K(":x"): K(":kw-value"),
     K(":tags"): [Symbol("my.ns/sym"), "str", None],
     K(":nested"): {K(":inner"): {K(":depth"): 3, K(":path"): [K(":a"), "a"]}},
     K(":samples"): list(range(150))},
]


def deep_mismatch(path, want, got):
    """The first place `got` differs from `want`, comparing TYPES as well as
    values: `==` alone would accept a plain str where a Keyword belongs, which
    is the confusion this test exists to catch."""
    if type(want) is not type(got):
        return (f"{path}: expected {type(want).__name__} {want!r}, "
                f"got {type(got).__name__} {got!r}")
    if isinstance(want, dict):
        if len(want) != len(got) or set(want) != set(got):
            return f"{path}: keys differ: expected {list(want)!r}, got {list(got)!r}"
        for k in want:
            m = deep_mismatch(f"{path}[{k!r}]", want[k], got[k])
            if m:
                return m
        return None
    if isinstance(want, list):
        if len(want) != len(got):
            return f"{path}: expected {len(want)} elements, got {len(got)}"
        for i, (w, g) in enumerate(zip(want, got)):
            m = deep_mismatch(f"{path}[{i}]", w, g)
            if m:
                return m
        return None
    return None if want == got else f"{path}: expected {want!r}, got {got!r}"


def check_identifiers(failures):
    """Keyword and Symbol never equal, or hash like, the plain string."""
    kw, sym = Keyword(":x"), Symbol("x")
    if kw == ":x" or ":x" == kw or not (kw != ":x"):
        failures.append("Keyword(':x') compares equal to the string ':x'")
    if sym == "x" or "x" == sym:
        failures.append("Symbol('x') compares equal to the string 'x'")
    if len({kw: 1, ":x": 2}) != 2:
        failures.append("{Keyword(':x'): 1, ':x': 2} does not hold two entries")
    if len({sym: 1, "x": 2}) != 2:
        failures.append("{Symbol('x'): 1, 'x': 2} does not hold two entries")
    if Keyword(":x") != Keyword(":x") or hash(Keyword(":x")) != hash(Keyword(":x")):
        failures.append("equal Keywords do not compare or hash equal")
    if Keyword(":x") == Symbol(":x"):
        failures.append("a Keyword equals a Symbol with the same text")
    if not kw.startswith(":") or str(kw) != ":x":
        failures.append("Keyword lost its str behaviour")


def check_sequence(failures):
    """The write-seq! fixture: every item, the index frame consumed."""
    with open(SEQ_FIXTURE, "rb") as fp:
        raw = fp.read()
    with open(SEQ_FIXTURE, "rb") as fp:
        items = load_seq(fp)
    with open(SEQ_FIXTURE, "rb") as fp:
        streamed = list(iter_load(fp))

    # The fixture must actually carry a frame, or the next check proves nothing.
    tail_ptr = int.from_bytes(raw[-8:], "big")
    if raw[-9] != 0x48 or raw[tail_ptr:tail_ptr + 16] != (
            bytes([0xd8, 0x1b, 0x82, 0x6c]) + b"boring/index"):
        failures.append("seq fixture carries no sealed index frame")

    if len(items) != len(SEQ_EXPECTED):
        failures.append(
            f"seq: expected {len(SEQ_EXPECTED)} items, got {len(items)}"
            + (" -- the index frame was returned as data"
               if len(items) == len(SEQ_EXPECTED) + 1 else ""))
    for i, (want, got) in enumerate(zip(SEQ_EXPECTED, items)):
        m = deep_mismatch(f"seq[{i}]", want, got)
        if m:
            failures.append(m)
    # Counted against a literal, not against SEQ_EXPECTED: under a Keyword that
    # equals its text, the expected dict above would collapse the same way.
    if len(items) > 1 and len(items[1]) != 6:
        failures.append(f"seq[1]: expected 6 entries (the keyword :x and the string"
                        f" ':x' apart), got {len(items[1])}")
    if any(isinstance(x, Record) and x.type_name == "boring/index" for x in items):
        failures.append("seq: an index frame was returned as an item")
    if streamed != items:
        failures.append("iter_load and load_seq disagree")

    # The same items with the frame cut off: an unsealed sequence, which
    # `write-seq!` writes under `:index 0`.
    if loads_seq(raw[:tail_ptr]) != items:
        failures.append("the unsealed prefix reads differently from the sealed file")

    # Two copies of the sealed fixture back to back. The final pointer is
    # relative to the start of the LAST copy, so it names the FIRST frame,
    # which does not end at EOF: no frame is stripped, and both come back as
    # items -- exactly as boring's decode-seq reports it.
    twice = loads_seq(raw + raw)
    if len(twice) != 2 * len(SEQ_EXPECTED) + 2:
        failures.append(f"concatenated batches: expected {2 * len(SEQ_EXPECTED) + 2}"
                        f" items, got {len(twice)}")

EXPECTED = {
    # --- things every CBOR library already gives you --------------------
    "string":       "hello",
    "string-utf8":  "héllo wörld 💩",
    "int":          42,
    "int-negative": -7,
    "float":        1.5,
    "bool-true":    True,
    "bool-false":   False,
    "null":         None,
    "vector":       [1, 2, 3],
    "seq":          [1, 2, 3],  # 27(["clojure/seq", [1, 2, 3]]), unwrapped
    "bytes":        b"\x01\x02\xfd",

    # --- registered tags cbor2 handles natively -------------------------
    "uuid":     uuid.UUID("9682952b-fafa-4b41-8e4a-31ae948d6f08"),
    "bignum":   18446744073709551616,
    # Scale is preserved: Decimal("1.50") != Decimal("1.5") under as_tuple().
    "decimal":  Decimal("1.50"),
    "ratio":    Fraction(22, 7),
    "instant":  datetime.datetime(2009, 2, 13, 23, 31, 30, 123000,
                                  tzinfo=datetime.timezone.utc),
    "set":      {1, 2, 3},

    # --- registered tags cbor2 does NOT implement (read_boring does) ----
    "long-array":   [1, -2, 3],
    "double-array": [1.5, -2.5],

    # --- Clojure-specific meaning, via tag 39 and tag 27 ----------------
    "keyword":      Keyword(":user/name"),
    "keyword-bare": Keyword(":simple"),
    "symbol":       Symbol("my.ns/sym"),
    "map":          {Keyword(":a"): 1, Keyword(":b"): "two"},
    "record":       Record("gen-interop-fixture/Point",
                           {Keyword(":x"): 3, Keyword(":y"): 4}),

    # Stringref at the exact threshold: a 3-byte string IS table-eligible.
    # A reader using `>` instead of `>=` desyncs its table here and every
    # later index resolves to the wrong string.
    "sr-threshold": ["abc", "abc", "wxyz", "wxyz"],

    # --- boring's one extension: tag 39649, shaped array ----------------
    "shaped": [{Keyword(":e"): 1, Keyword(":a"): Keyword(":x")},
               {Keyword(":e"): 2, Keyword(":a"): Keyword(":y")}],

    # RAGGED ROWS. The shape's keys are the UNION of every row's, so a row can
    # lack one: `undefined` (0xf7) marks a gap in the middle, and a SHORT ROW
    # marks a missing tail. Neither key appears in the reconstructed map.
    #
    # `:a` in the first row is PRESENT with the value None -- `null` (0xf6) is
    # a value, not absence -- so a reader that filters on falsiness rather than
    # on `cbor2.undefined` fails right here.
    #
    # This case exists because the reader reconstructed rows with
    # `dict(zip(...))`, which is right for a short row by accident and wrong
    # for a gap: it produced a phantom key holding `undefined`. CI was green,
    # because nothing in the fixture had a ragged row.
    "ragged": [{Keyword(":a"): None, Keyword(":b"): 1, Keyword(":c"): 2},
               {Keyword(":a"): 3, Keyword(":c"): 4},
               {Keyword(":a"): 5}],
}


FRAME_PREFIX = bytes([0xd8, 0x1b, 0x82, 0x6c]) + b"boring/index"


def is_frame_record(x):
    return isinstance(x, Record) and x.type_name == "boring/index"


def footer_edge_cases(fixture):
    """Byte strings at the edges of footer recognition, each with what this
    reader must return: a list of items, "raises", or a check function
    returning an error string or None. Mirrored in interop/rust/src/main.rs.

    Where boring's own `decode-seq` differs, the case says so: this reader
    drops exactly the footer boring's writer emits (see read_boring.py)."""
    ptr = lambda off: b"\x48" + off.to_bytes(8, "big")
    p = int.from_bytes(fixture[-8:], "big")

    def frame(members, off):
        """A frame at the start of the file: prefix, six-member payload head,
        the first five members' bytes, then the pointer."""
        return FRAME_PREFIX + b"\x86" + members + ptr(off)

    def one_frame_item(got):
        if len(got) == 1 and is_frame_record(got[0]):
            return None
        return f"expected one boring/index record, got {got!r}"

    def fixture_plus_frame(got):
        if len(got) != 4 or not is_frame_record(got[3]):
            return f"expected 3 items and the frame, got {len(got)} items"
        return deep_mismatch("items", SEQ_EXPECTED, got[:3])

    zeros = b"\x00" * 5
    return [
        # A 31-byte byte string whose content IS a complete frame pointing at
        # offset 2, ending at EOF. The candidate is real, but no top-level item
        # starts at 2, so it is data: one item, the byte string. (boring: same)
        ("frame inside a byte string",
         b"\x58\x1f" + FRAME_PREFIX + b"\x86" + zeros + ptr(2),
         [FRAME_PREFIX + b"\x86" + zeros + ptr(2)]),
        # The last payload member is an ARRAY holding the pointer. The byte
        # test passes and the frame starts at a top-level boundary, so it is
        # the footer. (boring: same)
        ("pointer nested in the payload",
         b"\x00" + FRAME_PREFIX + b"\x86" + zeros + b"\x81" + ptr(1), [0]),
        # Malformed candidates raise, as boring's structural skip does.
        ("indefinite string with a wrong chunk",
         frame(b"\x5f\x00\xff" + b"\x00" * 4, 0), "raises"),
        ("indefinite map ending after a key",
         frame(b"\xbf\x00\xff" + b"\x00" * 4, 0), "raises"),
        # boring's skip bound: 1024 open containers. The frame's own [name,
        # payload] pair and payload array are two, so 1022 more one-element
        # arrays are accepted -- the frame is consumed, no items -- and 1023
        # are refused.
        ("nesting at the skip bound",
         frame(b"\x81" * 1022 + b"\x00" + b"\x00" * 4, 0), []),
        ("nesting past the skip bound",
         frame(b"\x81" * 1023 + b"\x00" + b"\x00" * 4, 0), "raises"),
        # An EMPTY definite array opens no level, an empty definite map does.
        ("empty array at the skip bound",
         frame(b"\x81" * 1022 + b"\x80" + b"\x00" * 4, 0), []),
        ("empty map past the skip bound",
         frame(b"\x81" * 1022 + b"\xa0" + b"\x00" * 4, 0), "raises"),
        # An indefinite STRING is not a container: its chunks are scanned
        # inline and cost no nesting, so one at the bound is accepted.
        ("indefinite byte string at the skip bound",
         frame(b"\x81" * 1022 + b"\x5f\xff" + b"\x00" * 4, 0), []),
        ("indefinite text string at the skip bound",
         frame(b"\x81" * 1022 + b"\x7f\xff" + b"\x00" * 4, 0), []),
        # Consecutive tags: 1024 accepted, 1025 refused.
        ("tag chain at the skip bound",
         frame(b"\xc6" * 1024 + b"\x00" + b"\x00" * 4, 0), []),
        ("tag chain past the skip bound",
         frame(b"\xc6" * 1025 + b"\x00" + b"\x00" * 4, 0), "raises"),
        # boring's decode-seq gives the same answer for every case above.
        #
        # FRAMES boring's WRITER NEVER EMITS are returned as items. boring's
        # decode-seq may drop them through its decoded test; this reader
        # documents that it does not.
        #
        # The fixture with its frame's payload array written indefinite-length:
        # the file ends in 0xff, so the byte test fails. (boring: 3 items)
        ("indefinite-length frame payload",
         fixture[:p + 16] + b"\x9f" + fixture[p + 17:] + b"\xff",
         fixture_plus_frame),
        # A frame under tag 55799 (self-describe CBOR). (boring: 1 item, kept
        # as a tagged value)
        ("frame under tag 55799",
         b"\xd9\xd9\xf7" + frame(zeros, 0), one_frame_item),
        # A frame inside a tag-256 stringref namespace. (boring: 0 items --
        # it unwraps the namespace and its decoded test drops the frame)
        ("frame under tag 256",
         b"\xd9\x01\x00" + frame(zeros, 0), one_frame_item),
    ]


def check_footer_edges(failures):
    """Returns the number of cases checked."""
    with open(SEQ_FIXTURE, "rb") as fp:
        fixture = fp.read()
    cases = footer_edge_cases(fixture)
    for name, data, want in cases:
        try:
            got = loads_seq(data)
        except ValueError as e:
            got = "raises"
            detail = str(e)
        else:
            detail = None
        if callable(want):
            m = "raised: " + detail if got == "raises" else want(got)
            if m:
                failures.append(f"{name}: {m}")
            continue
        if want == "raises" or got == "raises":
            if got != want:
                failures.append(f"{name}: expected {want!r}, got {got!r}"
                                + (f" ({detail})" if detail else ""))
            continue
        m = deep_mismatch(name, want, got)
        if m:
            failures.append(m)
    return len(cases)


def main():
    with open(FIXTURE, "rb") as fp:
        actual = load(fp)

    failures = []

    missing = set(EXPECTED) - set(actual)
    extra = set(actual) - set(EXPECTED)
    if missing:
        failures.append(f"fixture is missing keys: {sorted(missing)}")
    if extra:
        failures.append(
            f"fixture has keys this test does not check: {sorted(extra)} — "
            "add them, do not ignore them")

    for key, want in EXPECTED.items():
        if key not in actual:
            continue
        got = actual[key]
        if got != want:
            failures.append(f"{key}: expected {want!r}, got {got!r}")
        elif type(got) is not type(want) and not isinstance(got, type(want)):
            failures.append(
                f"{key}: value equal but type differs — "
                f"expected {type(want).__name__}, got {type(got).__name__}")

    # Decimal scale survives: 1.50M and 1.5M must stay distinguishable, which
    # `==` alone does NOT check (Decimal("1.50") == Decimal("1.5") is True).
    if actual.get("decimal") is not None:
        if actual["decimal"].as_tuple().exponent != -2:
            failures.append(
                f"decimal lost its scale: {actual['decimal'].as_tuple()!r}")

    # A keyword must not compare equal to the bare string, or a consumer using
    # them as dict keys silently conflates :a with "a" -- nor to the string
    # with its own spelling, ":user/name".
    if actual.get("keyword") in ("user/name", ":user/name"):
        failures.append("Keyword compares equal to a plain string")

    # The committed single-value fixture is also a one-item sequence.
    with open(FIXTURE, "rb") as fp:
        as_seq = load_seq(fp)
    if as_seq != [actual]:
        failures.append(f"fixture.cbor as a sequence: expected 1 item, got {len(as_seq)}")

    check_identifiers(failures)
    check_sequence(failures)
    edge_cases = check_footer_edges(failures)

    if failures:
        print(f"FAIL — {len(failures)} problem(s):")
        for f in failures:
            print(f"  - {f}")
        return 1

    print(f"ok — {len(EXPECTED)} values read from boring's CBOR by Python, "
          f"and a {len(SEQ_EXPECTED)}-item write-seq! sequence with "
          f"{edge_cases} footer edge cases")
    return 0


if __name__ == "__main__":
    sys.exit(main())
