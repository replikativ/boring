"""Reference reader: consuming boring's CBOR from Python.

boring emits standard CBOR (RFC 8949). Every tag it uses is either registered
with IANA or, in one case, a documented extension. `cbor2` already handles most
of them natively; this module adds the handful that carry Clojure-specific
meaning, plus the one extension.

Nothing here is required to *parse* boring's output -- CBOR is self-describing,
so plain `cbor2.loads` never fails on it. These helpers only turn the tagged
values into idiomatic Python.

    from read_boring import loads, load_seq
    value = loads(open("data.cbor", "rb").read())     # one value
    items = load_seq(open("events.cbor", "rb"))       # a write-seq! file

Run the tests with:

    python3 interop/test_read_boring.py
"""

import struct
from fractions import Fraction

import cbor2

# --- tags -------------------------------------------------------------------
#
# Handled natively by cbor2, listed for completeness:
#   0, 1    date/time            -> datetime
#   2, 3    bignum               -> int
#   4       decimal fraction     -> Decimal
#   30      rational             -> Fraction
#   37      UUID                 -> uuid.UUID
#   258     set                  -> set
#
# Handled below, because they carry meaning cbor2 cannot guess -- or, in the
# case of typed arrays, because cbor2 simply does not implement them:
TAG_STRINGREF_NAMESPACE = 256   # boring wraps its output in this
TAG_STRINGREF = 25              # back-reference into that namespace
TAG_IDENTIFIER = 39             # keyword or symbol
TAG_GENERIC_OBJECT = 27         # record: [type-name, field-map]
TAG_SET = 258                   # a set
TAG_SHAPED_ARRAY = 39649        # extension: [keys, [row-values...]]

# RFC 8746 typed arrays, little-endian. These are REGISTERED, standard tags,
# but cbor2 does not decode them -- it hands back a raw CBORTag. Unpacking is
# one struct call, and it is by far the fastest thing boring emits: the payload
# is a plain little-endian memory image, so a homogeneous numeric column costs
# one bulk read instead of one decode per element.
TYPED_ARRAYS = {
    77: ("h", 2),   # sint16
    78: ("i", 4),   # sint32
    79: ("q", 8),   # sint64
    85: ("f", 4),   # float32
    86: ("d", 8),   # float64
}


class _Ident(str):
    """Tag 39's text, as a type of its own.

    Subclasses str for the convenience -- `kw.startswith(":user/")`, slicing,
    printing -- but NOT for equality. A plain `str` subclass compares and
    hashes as its text, so `Keyword(":x") == ":x"` was True and
    `{Keyword(":x"): 1, ":x": 2}` collapsed to ONE entry: a keyword key and a
    string key with the same spelling merged silently, which is exactly the
    conflation tag 39 exists to prevent. Equal only to the same type with the
    same text, and hashed apart from the plain string.
    """
    __slots__ = ()

    def __eq__(self, other):
        return type(other) is type(self) and str.__eq__(self, other)

    def __ne__(self, other):
        return not self.__eq__(other)

    def __hash__(self):
        return hash((type(self).__name__, str.__str__(self)))

    def __repr__(self):
        return f"{type(self).__name__}({str.__repr__(self)})"


class Keyword(_Ident):
    """A Clojure keyword. The leading ':' is kept, so the text is what tag 39
    carries; it never equals a plain str, so ':a' the keyword and ':a' the
    string stay two dict keys."""
    __slots__ = ()


class Symbol(_Ident):
    """A Clojure symbol. Distinguished from Keyword by the absence of ':', and
    never equal to a plain str."""
    __slots__ = ()


class Record:
    """A Clojure record: a named map. boring writes these as CBOR tag 27,
    the registered 'language-independent object with type name and
    constructor arguments'."""

    __slots__ = ("type_name", "fields")

    def __init__(self, type_name, fields):
        self.type_name = type_name
        self.fields = fields

    def __eq__(self, other):
        return (isinstance(other, Record)
                and self.type_name == other.type_name
                and self.fields == other.fields)

    def __repr__(self):
        return f"Record({self.type_name!r}, {self.fields!r})"


def _shaped_array(payload):
    """Tag 39649: [keys, [row-values, ...]] -> [dict, ...].

    An array of maps written with the keys ONCE. This is boring's only
    non-registered tag; reconstructing it needs no state beyond the tag's own
    contents, so this function is the entire implementation.

    THE KEYS ARE THE UNION OF EVERY ROW'S, so a row need not carry all of
    them, and absence has two spellings:

      a SHORT row -- every key past its length is absent
      `undefined` -- simple value 23, for a gap in the middle

    `null` is NOT absence: it is a key that is present with a nil value, and
    the two are different maps. CBOR spells them differently on purpose --
    0xf6 is null, 0xf7 is undefined -- so this distinction survives the wire
    and must survive the reconstruction.

    A plain `dict(zip(keys, row))` gets the short-row case right by accident,
    since zip stops at the shorter sequence, and the mid-row case WRONG: it
    produces a phantom key holding `undefined`. That is what this used to do.
    """
    keys, rows = payload
    return [
        {k: v for k, v in zip(keys, row) if v is not cbor2.undefined}
        for row in rows
    ]


def _tag_hook(*args):
    """cbor2 calls this with the CBORTag, but WHERE in the argument list has
    moved between releases -- CI installed a newer cbor2 than the machine this
    was written on and passed a bool where the tag was expected, so tag 39
    failed to decode with `'bool' object has no attribute 'tag'`. Pick the
    CBORTag out of whatever we are handed rather than pinning a signature."""
    tag = next((a for a in args if isinstance(a, cbor2.CBORTag)), None)
    if tag is None:
        raise TypeError(
            "cbor2 called tag_hook without a CBORTag: %r" % (args,))
    if tag.tag == TAG_IDENTIFIER:
        s = tag.value
        return Keyword(s) if s.startswith(":") else Symbol(s)
    if tag.tag == TAG_GENERIC_OBJECT:
        type_name, fields = tag.value
        if type_name == "clojure/seq":
            # A Clojure seq (list, lazy seq). Python has one sequence type, so
            # the marker only says "this was not a vector": the argument IS the
            # array, and that is the idiomatic reading.
            return fields
        return Record(type_name, fields)
    if tag.tag == TAG_SET:
        # Values may be unhashable (a decoded list); fall back to a list rather
        # than raising, so a document never fails to load over this.
        try:
            return frozenset(tag.value)
        except TypeError:
            return tag.value
    if tag.tag == TAG_SHAPED_ARRAY:
        return _shaped_array(tag.value)
    if tag.tag in TYPED_ARRAYS:
        fmt, width = TYPED_ARRAYS[tag.tag]
        raw = tag.value
        return list(struct.unpack(f"<{len(raw) // width}{fmt}", raw))
    return tag


def loads(data):
    """Decode ONE value of boring's CBOR into idiomatic Python. For a file
    written by `write-seq!` -- several items, usually followed by an index
    frame -- use `loads_seq` instead: this returns the first item only."""
    return cbor2.loads(data, tag_hook=_tag_hook)


def load(fp):
    return loads(fp.read())


# --- sequences (RFC 8742) ---------------------------------------------------
#
# `write-seq!` writes a CBOR sequence: items back to back, no enclosing array.
# By default it then SEALS an offset index after them -- one more top-level
# item, tag 27 `["boring/index", [..., data-end]]`, whose last element is an
# 8-byte byte string holding the offset the frame starts at. That frame is
# metadata, never data: a reader that returns it as an item reads a file of N
# records as N+1.
#
# The rules below are boring's own `decode-seq` (`boring.core/decode-seq`,
# `boring.frame/footer-start` and `index-frame?`), so this returns the items
# boring returns.
#
# THE CANDIDATE, found from the end without decoding anything, so a forged
# frame cannot make this allocate:
#
#   1. the final 9 bytes are 0x48 and an 8-byte big-endian pointer p;
#   2. p lies inside the file, before those 9 bytes;
#   3. the bytes at p are the frame's fixed prefix -- tag 27, a 2-array, the
#      text "boring/index" -- and a payload array head of 6 to 15 elements;
#   4. the item starting at p ends exactly at the end of the file, found by
#      walking heads with boring's structural checks and bounds. A malformed
#      or too deeply nested item there RAISES, as it does in boring.
#
# THE CANDIDATE ONLY ENDS THE SEQUENCE AT A TOP-LEVEL BOUNDARY. Items are read
# from the start; when one would START at p, the rest of the file is the frame
# and reading stops. An item that spans p is ordinary data and is read whole:
# a 31-byte byte string can hold a perfect frame, pointer and all.
#
# THE FALLBACK. A frame whose payload array is written indefinite-length
# (`9f ... ff`) fails the byte test, since the file then ends in 0xff. So the
# LAST item is also dropped if it decodes to a `boring/index` record whose
# payload is a list of 6 to 15 elements ending in an 8-byte pointer to the
# offset that item starts at. boring's writers never produce this; boring's
# readers accept it, and so does this one.
#
# Concatenated sealed files keep every frame. The final pointer is relative to
# the start of the LAST file, so in the joined file it does not name the final
# frame's offset: neither test passes, and each frame comes back as a
# `Record("boring/index", ...)` item, as boring's `decode-seq` returns it.

_FRAME_PREFIX = bytes([0xd8, 0x1b, 0x82, 0x6c]) + b"boring/index"
_FRAME_PAYLOAD_HEADS = range(0x86, 0x90)    # arrays of 6..15 elements


# boring's structural-skip bound (`Reader.skipLimit`, at the default
# `maxDepth`): at most this many open containers, and at most this many
# consecutive tags. An EMPTY definite array opens no level; an empty definite
# map does -- mirrored from `Reader.skipStructural` and `boring.reader/skip-from`.
_SKIP_LIMIT = 1024


def _item_end(buf, pos):
    """Where the CBOR item starting at `pos` ends, walking heads only.

    Checks what boring's structural skip (`Reader.skipFrom`) checks, and raises
    `ValueError` where it does: a truncated item, a reserved head, a break
    outside an indefinite-length item, a chunk of an indefinite-length string
    that is not a definite string of the same major type, an indefinite-length
    map that ends after a key, more than `_SKIP_LIMIT` nested containers, and a
    chain of more than `_SKIP_LIMIT` consecutive tags. Iterative, and its stack
    is bounded by `_SKIP_LIMIT`."""
    n = len(buf)
    # Open levels: ["def", items still owed], ["iarr", 0], ["imap", items
    # seen], or ["istr", major]. The bottom entry is the item itself, so
    # container nesting is len(stack) - 1.
    stack = [["def", 1]]
    chain = 0   # consecutive tags just read; their payload settles the parent

    def push(level):
        stack.append(level)
        if len(stack) - 1 > _SKIP_LIMIT:
            raise ValueError(f"nesting deeper than the skip bound ({_SKIP_LIMIT})")

    while stack:
        top = stack[-1]
        if top[0] == "def" and top[1] == 0:
            stack.pop()
            continue
        if pos >= n:
            raise ValueError("truncated CBOR item")
        ib = buf[pos]
        pos += 1
        major, ai = ib >> 5, ib & 0x1f
        if ib == 0xff:
            if top[0] == "def" or chain:
                raise ValueError("break byte outside an indefinite-length item")
            if top[0] == "imap" and top[1] % 2:
                raise ValueError("indefinite-length map ends after a key")
            stack.pop()
            continue
        if top[0] == "istr":
            if major != top[1] or ai == 31:
                raise ValueError(f"indefinite-length string contains a chunk of "
                                 f"major {major}")
        elif major == 6:
            chain += 1
            if chain > _SKIP_LIMIT:
                raise ValueError(f"tag chain longer than the skip bound ({_SKIP_LIMIT})")
        else:
            chain = 0
            if top[0] == "def":
                top[1] -= 1
            else:
                top[1] += 1
        if ai < 24:
            arg = ai
        elif ai <= 27:
            width = 1 << (ai - 24)
            if pos + width > n:
                raise ValueError("truncated CBOR head")
            arg = int.from_bytes(buf[pos:pos + width], "big")
            pos += width
        elif ai == 31 and major in (2, 3, 4, 5):
            arg = None
        else:
            raise ValueError(f"malformed CBOR head 0x{ib:02x}")
        if major in (2, 3):
            if arg is None:
                push(["istr", major])
            elif arg > n - pos:
                raise ValueError("truncated CBOR string")
            else:
                pos += arg
        elif major == 4:
            if arg is None:
                push(["iarr", 0])
            elif arg:
                push(["def", arg])
        elif major == 5:
            push(["imap", 0] if arg is None else ["def", 2 * arg])
        # a tag's payload is the next head; majors 0, 1 and 7 end here
    return pos


def _frame_start(buf):
    """Where boring's index frame starts in `buf`, or None: the candidate
    described above. Raises `ValueError` if the candidate is malformed."""
    n = len(buf)
    if n < 9 or buf[n - 9] != 0x48:
        return None
    p = int.from_bytes(buf[n - 8:], "big")
    k = len(_FRAME_PREFIX)
    if not (0 <= p < n - 9 and p + k < n):
        return None
    if buf[p:p + k] != _FRAME_PREFIX or buf[p + k] not in _FRAME_PAYLOAD_HEADS:
        return None
    return p if _item_end(buf, p) == n else None


def _is_index_frame(v, start):
    """The fallback: `v`, decoded from the last item at `start`, is a frame."""
    if not (isinstance(v, Record) and v.type_name == "boring/index"):
        return False
    payload = v.fields
    if not (isinstance(payload, list) and 6 <= len(payload) <= 15):
        return False
    ptr = payload[-1]
    return (isinstance(ptr, bytes) and len(ptr) == 8
            and int.from_bytes(ptr, "big") == start)


def iter_loads(data):
    """Yield each value of a CBOR sequence written by boring (RFC 8742), with a
    trailing index frame, if any, consumed rather than yielded. Each item is
    decoded on its own, so its stringref namespace is its own."""
    buf = bytes(data)
    n = len(buf)
    frame_at = _frame_start(buf)
    pos = 0
    while pos < n:
        if pos == frame_at:
            return
        nxt = _item_end(buf, pos)
        v = loads(buf[pos:nxt])
        if nxt == n and _is_index_frame(v, pos):
            return
        yield v
        pos = nxt


def loads_seq(data):
    """Every value of a CBOR sequence, as a list. See `iter_loads`."""
    return list(iter_loads(data))


def iter_load(fp):
    """`iter_loads` over a binary file. The whole file is read first: boring's
    index frame is found from the END, so a sequence cannot be told apart from
    its trailing frame until the last byte has been seen."""
    return iter_loads(fp.read())


def load_seq(fp):
    """Every value of a CBOR sequence in a binary file, as a list."""
    return list(iter_load(fp))
