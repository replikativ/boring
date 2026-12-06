//! Read boring's CBOR from Rust.
//!
//! A companion to `interop/read_boring.py`, and here for the same reason:
//! an interop claim that nobody executes is a claim about intentions. This
//! reads the same committed fixtures and checks the same values, so the two
//! languages agree or CI says so.
//!
//!     cargo run --manifest-path interop/rust/Cargo.toml --bin read-boring -- \
//!         interop/fixture.cbor interop/seq_fixture.cbor
//!
//! Every file is read as a CBOR SEQUENCE (RFC 8742) -- all its items, with
//! boring's trailing index frame consumed rather than returned. A file from
//! `encode` is a one-item sequence; one from `write-seq!` has several items
//! and, by default, the frame after them.
//!
//! Everything below is plain `ciborium::value::Value` walking. There is no
//! boring-specific library involved -- that is the point.

use std::collections::BTreeMap;
use std::process::ExitCode;

use ciborium::value::Value;

/// What boring's tags mean once decoded. A generic CBOR reader gives back
/// `Tag(n, payload)`; this is the whole translation table.
#[derive(Debug, Clone, PartialEq)]
enum Clj {
    /// Tag 39, "identifier". A keyword is the string with a leading `:`, a
    /// symbol the same string without one. Kept DISTINCT from `Str`: in
    /// Clojure `:a` and `"a"` are different map keys, and collapsing them
    /// silently merges entries.
    Keyword(String),
    Symbol(String),
    Str(String),
    Int(i128),
    Float(f64),
    Bool(bool),
    Null,
    Bytes(Vec<u8>),
    Array(Vec<Clj>),
    Map(Vec<(Clj, Clj)>),
    Set(Vec<Clj>),
    /// Tag 27, `[type-name, argument]`.
    Record(String, Box<Clj>),
    /// Anything this reader does not translate, kept rather than dropped so a
    /// mismatch is visible instead of silently absent.
    Other(u64, Box<Clj>),
}

fn convert(v: &Value) -> Clj {
    match v {
        Value::Integer(i) => Clj::Int((*i).into()),
        Value::Float(f) => Clj::Float(*f),
        Value::Text(s) => Clj::Str(s.clone()),
        Value::Bool(b) => Clj::Bool(*b),
        Value::Null => Clj::Null,
        Value::Bytes(b) => Clj::Bytes(b.clone()),
        Value::Array(a) => Clj::Array(a.iter().map(convert).collect()),
        Value::Map(m) => Clj::Map(m.iter().map(|(k, v)| (convert(k), convert(v))).collect()),
        Value::Tag(tag, inner) => convert_tag(*tag, inner),
        _ => Clj::Other(u64::MAX, Box::new(Clj::Null)),
    }
}

fn convert_tag(tag: u64, inner: &Value) -> Clj {
    match tag {
        // 25 and 256 are stringref: a compression detail, and ciborium does
        // NOT implement it. Handled below in `resolve_stringrefs`, before
        // this conversion runs, so nothing here has to know about it.
        39 => match inner {
            Value::Text(s) => {
                if let Some(rest) = s.strip_prefix(':') {
                    Clj::Keyword(rest.to_string())
                } else {
                    Clj::Symbol(s.clone())
                }
            }
            other => Clj::Other(39, Box::new(convert(other))),
        },
        27 => match inner {
            Value::Array(a) if a.len() == 2 => match &a[0] {
                // A Clojure seq. The marker only says "this was not a vector";
                // its argument IS the array, which is the idiomatic reading here.
                Value::Text(name) if name == "clojure/seq" => match &a[1] {
                    Value::Array(_) => convert(&a[1]),
                    _ => Clj::Other(27, Box::new(convert(inner))),
                },
                Value::Text(name) => Clj::Record(name.clone(), Box::new(convert(&a[1]))),
                _ => Clj::Other(27, Box::new(convert(inner))),
            },
            _ => Clj::Other(27, Box::new(convert(inner))),
        },
        258 => match inner {
            Value::Array(a) => Clj::Set(a.iter().map(convert).collect()),
            _ => Clj::Other(258, Box::new(convert(inner))),
        },
        // RFC 8746 typed arrays. The payload is a plain little-endian memory
        // image, so a homogeneous numeric column is one bulk read rather than
        // one decode per element -- the fastest thing boring emits.
        //
        // 75 = uint64 LE is absent on purpose: a u64 above i64::MAX has no
        // lossless i128-free representation here and boring refuses to write
        // one, so seeing it means the input is not from boring.
        71 | 72 | 77 | 78 | 79 | 80 | 81 | 82 => match inner {
            Value::Bytes(b) => Clj::Array(typed_ints(tag, b)),
            _ => Clj::Other(tag, Box::new(convert(inner))),
        },
        85 | 86 => match inner {
            Value::Bytes(b) => Clj::Array(typed_floats(tag, b)),
            _ => Clj::Other(tag, Box::new(convert(inner))),
        },
        // 39649: boring's shaped array, [keys, [row-values...]]. Provisional,
        // off by default, and it needs no state outside the tag, which is what
        // makes it cheap to support here.
        //
        // THE KEYS ARE THE UNION OF EVERY ROW'S, so a row need not carry all
        // of them and absence has two spellings: a SHORT row, where every key
        // past its length is absent, and `undefined` (simple value 23) for a
        // gap in the middle.
        //
        // `null` is NOT absence -- it is a key present with a nil value, and
        // CBOR spells the two differently on purpose (0xf6 null, 0xf7
        // undefined), so the distinction has to survive reconstruction.
        //
        // A SHORT ROW IS HANDLED HERE AND A MID-ROW GAP CANNOT BE, and the
        // reason is ciborium's, not boring's: it DECODES `undefined` TO
        // `Value::Null`. Verified against ciborium 0.2 --
        //
        //   from_reader(&[0xf7]) -> Null
        //   from_reader(&[0xf6]) -> Null
        //   equal?               -> true
        //
        // -- so at the `Value` layer the information the format carries has
        // already been destroyed, and no amount of care in this function gets
        // it back. RFC 8949 makes simple values 22 and 23 distinct; collapsing
        // them loses data.
        //
        // `zip` stopping at the shorter side is what makes the short-row case
        // correct, and that is the common one: the writer truncates trailing
        // absences, so a row only carries `undefined` for a gap it must span.
        // A gap decodes here as a key present with a nil value.
        //
        // A reader that must be exact needs a decoder that keeps the two
        // apart. Python's cbor2 does (`cbor2.undefined`), and
        // `interop/read_boring.py` filters on it. See doc/INTEROP.md.
        39649 => match inner {
            Value::Array(a) if a.len() == 2 => {
                let keys: Vec<Clj> = match &a[0] {
                    Value::Array(k) => k.iter().map(convert).collect(),
                    _ => return Clj::Other(39649, Box::new(convert(inner))),
                };
                let rows: Vec<Clj> = match &a[1] {
                    Value::Array(rows) => rows
                        .iter()
                        .map(|row| match row {
                            Value::Array(vals) => Clj::Map(
                                keys.iter().cloned().zip(vals.iter().map(convert)).collect(),
                            ),
                            other => convert(other),
                        })
                        .collect(),
                    _ => return Clj::Other(39649, Box::new(convert(inner))),
                };
                Clj::Array(rows)
            }
            _ => Clj::Other(39649, Box::new(convert(inner))),
        },
        _ => Clj::Other(tag, Box::new(convert(inner))),
    }
}

fn typed_ints(tag: u64, b: &[u8]) -> Vec<Clj> {
    let (width, signed, be) = match tag {
        71 => (2, false, false),
        72 => (1, true, false),
        77 => (2, true, false),
        78 => (4, true, false),
        79 => (8, true, false),
        80 => (2, false, false),
        81 => (4, false, false),
        82 => (8, false, false),
        _ => unreachable!(),
    };
    b.chunks_exact(width)
        .map(|c| {
            let mut buf = [0u8; 8];
            if be {
                buf[8 - width..].copy_from_slice(c);
            } else {
                buf[..width].copy_from_slice(c);
            }
            let raw = if be {
                u64::from_be_bytes(buf)
            } else {
                u64::from_le_bytes(buf)
            };
            if signed {
                // Sign-extend from the element width. Skipping this reads -2 as
                // a large positive number, which `==` on the fixture catches
                // but a "looks like numbers" eyeball would not.
                let shift = 64 - (width * 8);
                Clj::Int(((raw << shift) as i64 >> shift) as i128)
            } else {
                Clj::Int(raw as i128)
            }
        })
        .collect()
}

fn typed_floats(tag: u64, b: &[u8]) -> Vec<Clj> {
    match tag {
        85 => b
            .chunks_exact(4)
            .map(|c| Clj::Float(f32::from_le_bytes(c.try_into().unwrap()) as f64))
            .collect(),
        86 => b
            .chunks_exact(8)
            .map(|c| Clj::Float(f64::from_le_bytes(c.try_into().unwrap())))
            .collect(),
        _ => unreachable!(),
    }
}

/// Stringref (tags 25 and 256, the schmorp extension) is how boring stops
/// paying for the same keyword 500 times. ciborium does not implement it, so
/// it is resolved here, over the raw `Value` tree, BEFORE any of the
/// translation above runs.
///
/// The rule: tag 256 opens a namespace; inside it, every text or byte string
/// long enough to be worth referencing is appended to a table in the order
/// encountered, and tag 25(n) means "the n-th entry of that table".
struct Namespace {
    table: Vec<Value>,
}

impl Namespace {
    /// A string is added to the table if referencing it is no LONGER than
    /// repeating it, so the comparison is `>=`, not `>`.
    ///
    /// This was `>` and it was wrong. A 3-byte string encodes as 4 bytes and a
    /// reference to index 0..23 costs 3, so it IS worth referencing -- boring
    /// registers it and so does cbor2 (verified: `cbor2.dumps(["abc","abc"],
    /// string_referencing=True)` emits `d819 00`). Skipping it here desynced
    /// the table, and since the tables must agree exactly, EVERY index after
    /// the first 3-byte string would have resolved to the wrong string.
    ///
    /// It passed anyway: the committed fixture happened to contain no 3-byte
    /// string in a referencing position. A reader used as an oracle needs the
    /// rule to be right for reasons the fixture does not happen to exercise --
    /// interop/fixture.cbor now carries that case.
    fn worth_referencing(len: usize, next_index: usize) -> bool {
        match next_index {
            0..=23 => len >= 3,
            24..=255 => len >= 4,
            256..=65535 => len >= 5,
            65536..=4294967295 => len >= 7,
            _ => len >= 11,
        }
    }

    fn observe(&mut self, v: &Value) {
        let len = match v {
            Value::Text(s) => s.len(),
            Value::Bytes(b) => b.len(),
            _ => return,
        };
        if Self::worth_referencing(len, self.table.len()) {
            self.table.push(v.clone());
        }
    }
}

fn resolve_stringrefs(v: &Value, ns: &mut Option<Namespace>) -> Result<Value, String> {
    match v {
        Value::Tag(256, inner) => {
            // A nested namespace shadows the outer one and is discarded on the
            // way out, so an index never leaks across a boundary.
            let mut fresh = Some(Namespace { table: Vec::new() });
            resolve_stringrefs(inner, &mut fresh)
        }
        Value::Tag(25, inner) => {
            let idx = match &**inner {
                Value::Integer(i) => i128::from(*i) as usize,
                _ => return Err("stringref index is not an integer".into()),
            };
            match ns {
                Some(n) => n
                    .table
                    .get(idx)
                    .cloned()
                    .ok_or_else(|| format!("stringref {idx} past end of table ({})", n.table.len())),
                None => Err(format!("stringref {idx} outside any tag-256 namespace")),
            }
        }
        Value::Text(_) | Value::Bytes(_) => {
            if let Some(n) = ns {
                n.observe(v);
            }
            Ok(v.clone())
        }
        Value::Array(a) => {
            let mut out = Vec::with_capacity(a.len());
            for x in a {
                out.push(resolve_stringrefs(x, ns)?);
            }
            Ok(Value::Array(out))
        }
        Value::Map(m) => {
            let mut out = Vec::with_capacity(m.len());
            for (k, val) in m {
                let k = resolve_stringrefs(k, ns)?;
                let val = resolve_stringrefs(val, ns)?;
                out.push((k, val));
            }
            Ok(Value::Map(out))
        }
        Value::Tag(t, inner) => Ok(Value::Tag(*t, Box::new(resolve_stringrefs(inner, ns)?))),
        other => Ok(other.clone()),
    }
}

// ------------------------------------------------------------- sequences
//
// `write-seq!` writes an RFC 8742 sequence and, by default, seals an offset
// index after the items: one more top-level item,
// `27(["boring/index", [..., data-end]])`, whose last element is an 8-byte
// byte string holding the offset the frame starts at -- the final 9 bytes of
// the file. It is metadata, never data; a reader that returns it reads N
// records as N+1.
//
// THE FOOTER THIS READER DROPS is any final top-level item that passes the
// byte check for the frame `seal-index!` appends -- the check boring's
// `decode-seq` makes first (`boring.frame/footer-start`):
//
// - THE CANDIDATE is found from the end, on bytes alone: trailer `0x48` and a
//   pointer p before it, the frame prefix and a 6-to-15 payload head at p, and
//   a structural walk from p, with boring's checks and bounds, ending exactly
//   at EOF. A malformed or too deeply nested item at p is an error, as in
//   boring. Nothing is decoded: the footer's payload is never materialised,
//   and the walk's own storage is bounded by the skip limit.
// - THE CANDIDATE ONLY ENDS THE SEQUENCE AT A TOP-LEVEL BOUNDARY. Items are
//   decoded from the start; when one would START at p, reading stops and the
//   frame is never decoded. An item spanning p is ordinary data.
// - EVERY OTHER ITEM IS DECODED AS USUAL, with this reader's tag handling,
//   stringref resolution and errors -- including a frame spelled in a way the
//   byte check does not accept. boring's `decode-seq` also has a decoded test
//   (`boring.frame/index-frame?`) that can drop a last item spelled
//   differently -- an indefinite-length payload, a frame inside tag 256 -- but
//   matching it means reproducing boring's semantic decode. boring's writer
//   never emits those spellings, so this reader does not try.
//
// Concatenated sealed files: the final pointer is relative to the start of
// the LAST file. For two copies of one sealed file -- the case tested -- it
// names the first frame, which does not end at EOF, so nothing is dropped. In
// general that holds when the bytes it lands on fail the prefix test or walk
// cleanly; if they pass the prefix test and walk malformed, this is an error,
// as in boring.

/// The fixed bytes a sealed frame starts with: tag 27, a 2-array, the text
/// `boring/index`. A payload array head of 6 to 15 elements follows.
const FRAME_PREFIX: &[u8] = b"\xd8\x1b\x82\x6cboring/index";

/// boring's structural-skip bound (`Reader.skipLimit` at the default
/// `maxDepth`): at most this many open containers, and at most this many
/// consecutive tags. An EMPTY definite array opens no level; an empty definite
/// map does -- mirrored from `Reader.skipStructural`.
const SKIP_LIMIT: usize = 1024;

/// An open container of the structural walk. An indefinite STRING is not
/// one: its chunks are scanned inline, as `Reader.skipIndefiniteChunks` does,
/// and cost no nesting.
enum Level {
    /// A definite container: items still owed.
    Def(u64),
    /// An indefinite array.
    IArr,
    /// An indefinite map: items seen, so a break after a key is refused.
    IMap(u64),
}

/// The argument of head byte `ib`, whose extra bytes start at `pos`: the
/// argument (None for an indefinite length) and the position after the head.
fn head(buf: &[u8], pos: usize, ib: u8) -> Result<(Option<u64>, usize), String> {
    let (major, ai) = (ib >> 5, ib & 0x1f);
    match ai {
        0..=23 => Ok((Some(ai as u64), pos)),
        24..=27 => {
            let w = 1usize << (ai - 24);
            let bytes = buf.get(pos..pos + w).ok_or("truncated CBOR head")?;
            Ok((Some(bytes.iter().fold(0u64, |acc, b| (acc << 8) | *b as u64)), pos + w))
        }
        31 if (2..=5).contains(&major) => Ok((None, pos)),
        _ => Err(format!("malformed CBOR head 0x{ib:02x}")),
    }
}

/// Where the item starting at `pos` ends, walking heads only. Refuses what
/// boring's structural skip (`Reader.skipFrom`) refuses: truncation, reserved
/// heads, a stray break, a wrong chunk in an indefinite string, an indefinite
/// map ending after a key, more than `SKIP_LIMIT` nested containers and a
/// chain of more than `SKIP_LIMIT` tags. Iterative; the stack holds at most
/// `SKIP_LIMIT + 1` entries.
fn item_end(buf: &[u8], mut pos: usize) -> Result<usize, String> {
    let n = buf.len();
    // The bottom entry is the item itself, so nesting is `stack.len() - 1`.
    let mut stack = vec![Level::Def(1)];
    // Consecutive tags just read. A tag owes its payload, and the payload's
    // head settles the parent, so a tag opens no level.
    let mut chain = 0usize;
    fn push(stack: &mut Vec<Level>, level: Level) -> Result<(), String> {
        stack.push(level);
        if stack.len() - 1 > SKIP_LIMIT {
            return Err(format!("nesting deeper than the skip bound ({SKIP_LIMIT})"));
        }
        Ok(())
    }
    while let Some(top) = stack.last_mut() {
        if let Level::Def(0) = top {
            stack.pop();
            continue;
        }
        let ib = *buf.get(pos).ok_or("truncated CBOR item")?;
        pos += 1;
        let major = ib >> 5;
        if ib == 0xff {
            match top {
                _ if chain > 0 => {
                    return Err("break byte outside an indefinite-length item".into())
                }
                Level::Def(_) => return Err("break byte outside an indefinite-length item".into()),
                Level::IMap(seen) if *seen % 2 == 1 => {
                    return Err("indefinite-length map ends after a key".into())
                }
                _ => {}
            }
            stack.pop();
            continue;
        }
        if major == 6 {
            chain += 1;
            if chain > SKIP_LIMIT {
                return Err(format!("tag chain longer than the skip bound ({SKIP_LIMIT})"));
            }
        } else {
            chain = 0;
            match top {
                Level::Def(k) => *k -= 1,
                Level::IMap(seen) => *seen += 1,
                Level::IArr => {}
            }
        }
        let (arg, next) = head(buf, pos, ib)?;
        pos = next;
        match (major, arg) {
            (2 | 3, None) => loop {
                let c = *buf.get(pos).ok_or("truncated CBOR item")?;
                pos += 1;
                if c == 0xff {
                    break;
                }
                if c >> 5 != major || c & 0x1f == 31 {
                    return Err(format!("indefinite-length string contains a chunk of major {}", c >> 5));
                }
                let (len, next) = head(buf, pos, c)?;
                pos = next;
                let len = len.unwrap_or(0);
                if len > (n - pos) as u64 {
                    return Err("truncated CBOR string".into());
                }
                pos += len as usize;
            },
            (2 | 3, Some(len)) => {
                if len > (n - pos) as u64 {
                    return Err("truncated CBOR string".into());
                }
                pos += len as usize;
            }
            (4, None) => push(&mut stack, Level::IArr)?,
            (4, Some(0)) => {}
            (4, Some(k)) => push(&mut stack, Level::Def(k))?,
            (5, None) => push(&mut stack, Level::IMap(0))?,
            (5, Some(k)) => push(&mut stack, Level::Def(k.saturating_mul(2)))?,
            _ => {} // a tag's payload is the next head; 0, 1 and 7 end here
        }
    }
    Ok(pos)
}

/// Where boring's index frame starts, judged on bytes alone, or None.
fn frame_start(bytes: &[u8]) -> Result<Option<usize>, String> {
    let n = bytes.len();
    if n < 9 || bytes[n - 9] != 0x48 {
        return Ok(None);
    }
    let p = u64::from_be_bytes(bytes[n - 8..].try_into().unwrap());
    let k = FRAME_PREFIX.len();
    if p >= (n - 9) as u64 || p as usize + k >= n {
        return Ok(None);
    }
    let p = p as usize;
    if !bytes[p..].starts_with(FRAME_PREFIX) || !(0x86..=0x8f).contains(&bytes[p + k]) {
        return Ok(None);
    }
    Ok(if item_end(bytes, p)? == n { Some(p) } else { None })
}

/// A boring file as the values it holds: every item, stringrefs resolved per
/// item (each opens its own namespace), the writer's index frame dropped
/// without being decoded.
fn read_seq(bytes: &[u8]) -> Result<Vec<Clj>, String> {
    let n = bytes.len();
    let frame_at = frame_start(bytes)?;
    let mut out = Vec::new();
    let mut rest = bytes;
    while !rest.is_empty() {
        let start = n - rest.len();
        if Some(start) == frame_at {
            break;
        }
        let v: Value = ciborium::from_reader(&mut rest)
            .map_err(|e| format!("item at offset {start}: {e}"))?;
        let r = resolve_stringrefs(&v, &mut None)
            .map_err(|e| format!("item at offset {start}: stringref resolution failed: {e}"))?;
        out.push(convert(&r));
    }
    Ok(out)
}

/// What a footer edge case must produce.
enum Want {
    Items(Vec<Clj>),
    Error,
    Check(Box<dyn Fn(&[Clj]) -> Option<String>>),
}

fn is_frame_record(c: &Clj) -> bool {
    match c {
        Clj::Record(name, _) => name == "boring/index",
        Clj::Other(_, inner) => is_frame_record(inner),
        _ => false,
    }
}

/// Byte strings at the edges of footer recognition, each with what this reader
/// must return. The same cases as `footer_edge_cases` in
/// interop/test_read_boring.py, where boring's own answers are noted.
fn footer_edge_cases(fixture: &[u8], seq_want: &[Clj]) -> Vec<(&'static str, Vec<u8>, Want)> {
    let ptr = |off: u64| -> Vec<u8> { [&[0x48u8][..], &off.to_be_bytes()[..]].concat() };
    // A frame at the start of the file: prefix, six-member payload head, the
    // given member bytes, then the pointer.
    let frame = |members: &[u8], off: u64| -> Vec<u8> {
        [FRAME_PREFIX, &[0x86][..], members, &ptr(off)[..]].concat()
    };
    let nested = |head: u8, k: usize, inner: u8| -> Vec<u8> {
        let mut m = vec![head; k];
        m.push(inner);
        m.extend_from_slice(&[0, 0, 0, 0]);
        m
    };
    // 1022 one-element arrays around an empty indefinite string of `head`.
    let nested2 = |head: u8| -> Vec<u8> {
        let mut m = vec![0x81u8; 1022];
        m.extend_from_slice(&[head, 0xff, 0, 0, 0, 0]);
        m
    };
    let p = u64::from_be_bytes(fixture[fixture.len() - 8..].try_into().unwrap()) as usize;
    let indefinite = [&fixture[..p + 16], &[0x9f][..], &fixture[p + 17..], &[0xff][..]].concat();
    let zeros = [0u8; 5];
    let in_bstr = frame(&zeros, 2);
    let one_frame_item = || -> Want {
        Want::Check(Box::new(|got: &[Clj]| {
            if got.len() == 1 && is_frame_record(&got[0]) {
                None
            } else {
                Some(format!("expected one boring/index record, got {got:?}"))
            }
        }))
    };
    let first3 = seq_want.to_vec();
    vec![
        // A 31-byte byte string whose content IS a complete frame pointing at
        // offset 2. No top-level item starts there, so it is data.
        (
            "frame inside a byte string",
            [&[0x58, 0x1f][..], &in_bstr[..]].concat(),
            Want::Items(vec![Clj::Bytes(in_bstr.clone())]),
        ),
        // The pointer nested in an array as the last payload member. The byte
        // test passes and the frame starts at a top-level boundary.
        (
            "pointer nested in the payload",
            [&[0x00][..], &frame(&[0, 0, 0, 0, 0, 0x81], 1)[..]].concat(),
            Want::Items(vec![Clj::Int(0)]),
        ),
        // Malformed candidates are errors, as in boring's structural skip.
        ("indefinite string with a wrong chunk", frame(&[0x5f, 0x00, 0xff, 0, 0, 0, 0], 0), Want::Error),
        ("indefinite map ending after a key", frame(&[0xbf, 0x00, 0xff, 0, 0, 0, 0], 0), Want::Error),
        // 1024 open containers: the frame's pair and payload are two, so 1022
        // more are accepted (frame consumed, no items) and 1023 refused.
        ("nesting at the skip bound", frame(&nested(0x81, 1022, 0x00), 0), Want::Items(vec![])),
        ("nesting past the skip bound", frame(&nested(0x81, 1023, 0x00), 0), Want::Error),
        // An empty definite array opens no level, an empty definite map does.
        ("empty array at the skip bound", frame(&nested(0x81, 1022, 0x80), 0), Want::Items(vec![])),
        ("empty map past the skip bound", frame(&nested(0x81, 1022, 0xa0), 0), Want::Error),
        // An indefinite STRING is not a container: its chunks are scanned
        // inline and cost no nesting, so one at the bound is accepted.
        ("indefinite byte string at the skip bound", frame(&nested2(0x5f), 0), Want::Items(vec![])),
        ("indefinite text string at the skip bound", frame(&nested2(0x7f), 0), Want::Items(vec![])),
        // Consecutive tags: 1024 accepted, 1025 refused.
        ("tag chain at the skip bound", frame(&nested(0xc6, 1024, 0x00), 0), Want::Items(vec![])),
        ("tag chain past the skip bound", frame(&nested(0xc6, 1025, 0x00), 0), Want::Error),
        // Frames boring's WRITER never emits are returned as items; boring's
        // decode-seq may drop them through its decoded test.
        (
            "indefinite-length frame payload",
            indefinite,
            Want::Check(Box::new(move |got: &[Clj]| {
                if got.len() == 4
                    && is_frame_record(&got[3])
                    && first3.iter().zip(got).all(|(a, b)| clj_eq(a, b))
                {
                    None
                } else {
                    Some(format!("expected 3 items and the frame, got {} items", got.len()))
                }
            })),
        ),
        ("frame under tag 55799", [&[0xd9, 0xd9, 0xf7][..], &frame(&zeros, 0)[..]].concat(), one_frame_item()),
        ("frame under tag 256", [&[0xd9, 0x01, 0x00][..], &frame(&zeros, 0)[..]].concat(), one_frame_item()),
    ]
}

/// Equality with maps compared as maps -- unordered -- all the way down. The
/// derived `PartialEq` compares a map's entries positionally, which is right
/// for pinning one file's bytes but not what a map means.
fn clj_eq(a: &Clj, b: &Clj) -> bool {
    match (a, b) {
        (Clj::Map(x), Clj::Map(y)) => {
            x.len() == y.len()
                && x.iter().all(|(k, v)| {
                    y.iter().any(|(k2, v2)| clj_eq(k, k2) && clj_eq(v, v2))
                })
        }
        (Clj::Array(x), Clj::Array(y)) => {
            x.len() == y.len() && x.iter().zip(y).all(|(p, q)| clj_eq(p, q))
        }
        (Clj::Record(n, x), Clj::Record(m, y)) => n == m && clj_eq(x, y),
        _ => a == b,
    }
}

fn kw(s: &str) -> Clj {
    Clj::Keyword(s.into())
}

fn map(entries: Vec<(Clj, Clj)>) -> Clj {
    Clj::Map(entries)
}

/// The `write-seq!` fixture: a header and two items, sealed with an index.
fn check_seq_fixture(bytes: &[u8], failures: &mut Vec<String>, edge_cases: &mut usize) {
    // The fixture must carry a frame, or what follows proves nothing about it.
    match frame_start(bytes) {
        Ok(Some(_)) => {}
        _ => failures.push("seq fixture carries no sealed index frame".into()),
    }

    let items = match read_seq(bytes) {
        Ok(i) => i,
        Err(e) => {
            failures.push(format!("seq fixture: {e}"));
            return;
        }
    };
    let want = vec![
        map(vec![
            (kw("format"), Clj::Str("boring/seq-fixture".into())),
            (kw("version"), Clj::Int(1)),
            (kw("count"), Clj::Int(2)),
        ]),
        // The keyword :x and the STRING ":x" are two keys of one map.
        map(vec![
            (kw("id"), Clj::Int(1)),
            (kw("name"), Clj::Str("alpha".into())),
            (kw("x"), Clj::Str("keyword key".into())),
            (Clj::Str(":x".into()), Clj::Str("string key".into())),
            (kw("tags"), Clj::Array(vec![kw("a"), kw("b")])),
            (
                kw("nested"),
                map(vec![(
                    kw("inner"),
                    map(vec![(kw("depth"), Clj::Int(2)), (kw("ok"), Clj::Bool(true))]),
                )]),
            ),
        ]),
        map(vec![
            (kw("id"), Clj::Int(2)),
            (kw("name"), Clj::Str("beta".into())),
            (kw("x"), kw("kw-value")),
            (
                kw("tags"),
                Clj::Array(vec![
                    Clj::Symbol("my.ns/sym".into()),
                    Clj::Str("str".into()),
                    Clj::Null,
                ]),
            ),
            (
                kw("nested"),
                map(vec![(
                    kw("inner"),
                    map(vec![
                        (kw("depth"), Clj::Int(3)),
                        (kw("path"), Clj::Array(vec![kw("a"), Clj::Str("a".into())])),
                    ]),
                )]),
            ),
            (kw("samples"), Clj::Array((0..150).map(Clj::Int).collect())),
        ]),
    ];
    if items.len() != want.len() {
        failures.push(format!(
            "seq: expected {} items, got {}{}",
            want.len(),
            items.len(),
            if items.len() == want.len() + 1 { " -- the index frame was returned as data" } else { "" }
        ));
    }
    for (i, (w, g)) in want.iter().zip(&items).enumerate() {
        if !clj_eq(w, g) {
            failures.push(format!("seq[{i}]: expected {w:?}, got {g:?}"));
        }
    }
    // The two :x keys stay two entries.
    if let Some(Clj::Map(m)) = items.get(1) {
        if m.len() != 6 {
            failures.push(format!("seq[1]: expected 6 entries, got {}", m.len()));
        }
    }

    // Two copies of the sealed fixture back to back. The final pointer is
    // relative to the start of the LAST copy, so it names the FIRST frame,
    // which does not end at EOF: no frame is stripped and both come back as
    // items, as boring's own decode-seq reports them.
    let twice = [bytes, bytes].concat();
    match read_seq(&twice) {
        Ok(t) if t.len() == 2 * want.len() + 2 => {}
        Ok(t) => failures.push(format!(
            "concatenated batches: expected {} items, got {}",
            2 * want.len() + 2,
            t.len()
        )),
        Err(e) => failures.push(format!("concatenated batches: {e}")),
    }

    let cases = footer_edge_cases(bytes, &want);
    *edge_cases = cases.len();
    for (name, data, want) in cases {
        match (read_seq(&data), want) {
            (Err(_), Want::Error) => {}
            (Ok(got), Want::Items(w)) => {
                if got.len() != w.len() || !w.iter().zip(&got).all(|(a, b)| clj_eq(a, b)) {
                    failures.push(format!("{name}: expected {w:?}, got {got:?}"));
                }
            }
            (Ok(got), Want::Check(f)) => {
                if let Some(m) = f(&got) {
                    failures.push(format!("{name}: {m}"));
                }
            }
            (Ok(got), Want::Error) => failures.push(format!("{name}: expected an error, got {got:?}")),
            (Err(e), _) => failures.push(format!("{name}: unexpected error {e}")),
        }
    }
}

// ------------------------------------------------------------------ checking

fn as_map(v: &Clj) -> BTreeMap<String, Clj> {
    let mut out = BTreeMap::new();
    if let Clj::Map(entries) = v {
        for (k, val) in entries {
            if let Clj::Str(s) = k {
                out.insert(s.clone(), val.clone());
            }
        }
    }
    out
}

fn read_file(path: &str) -> Result<Vec<u8>, ExitCode> {
    std::fs::read(path).map_err(|e| {
        eprintln!("cannot read {path}: {e}");
        ExitCode::from(2)
    })
}

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.len() != 2 {
        eprintln!("usage: read-boring <fixture.cbor> <seq_fixture.cbor>");
        return ExitCode::from(2);
    }
    let bytes = match read_file(&args[0]) {
        Ok(b) => b,
        Err(c) => return c,
    };
    let seq_bytes = match read_file(&args[1]) {
        Ok(b) => b,
        Err(c) => return c,
    };

    let mut failures: Vec<String> = Vec::new();

    // The single-value fixture, read as what every boring file is: a
    // sequence. `encode` writes one item and no frame.
    let items = match read_seq(&bytes) {
        Ok(i) => i,
        Err(e) => {
            eprintln!("{}: {e}", args[0]);
            return ExitCode::from(1);
        }
    };
    if items.len() != 1 {
        failures.push(format!("{}: expected 1 item, got {}", args[0], items.len()));
    }
    let top = items.first().map(as_map).unwrap_or_default();

    let mut edge_cases = 0usize;
    check_seq_fixture(&seq_bytes, &mut failures, &mut edge_cases);
    // A macro rather than a closure: a closure capturing `failures` mutably
    // would hold that borrow for the rest of the function, and the set check
    // below needs to push too.
    macro_rules! check {
        ($key:expr, $want:expr $(,)?) => {
            match top.get($key) {
                Some(got) if *got == $want => {}
                Some(got) => failures.push(format!(
                    "{}: expected {:?}, got {:?}", $key, $want, got)),
                None => failures.push(format!("{}: missing from fixture", $key)),
            }
        };
    }

    check!("string", Clj::Str("hello".into()));
    check!("string-utf8", Clj::Str("héllo wörld 💩".into()));
    check!("int", Clj::Int(42));
    check!("int-negative", Clj::Int(-7));
    check!("float", Clj::Float(1.5));
    check!("bool-true", Clj::Bool(true));
    check!("bool-false", Clj::Bool(false));
    check!("null", Clj::Null);
    check!("vector", Clj::Array(vec![Clj::Int(1), Clj::Int(2), Clj::Int(3)]));
    check!("seq", Clj::Array(vec![Clj::Int(1), Clj::Int(2), Clj::Int(3)]));
    check!("bytes", Clj::Bytes(vec![0x01, 0x02, 0xfd]));

    // Tag 39 is where Clojure shows through, and the reason it matters is that
    // a keyword must NOT arrive as the bare string.
    check!("keyword", Clj::Keyword("user/name".into()));
    check!("keyword-bare", Clj::Keyword("simple".into()));
    check!("symbol", Clj::Symbol("my.ns/sym".into()));
    check!(
        "map",
        Clj::Map(vec![
            (Clj::Keyword("a".into()), Clj::Int(1)),
            (Clj::Keyword("b".into()), Clj::Str("two".into())),
        ]),
    );
    check!(
        "record",
        Clj::Record(
            "gen-interop-fixture/Point".into(),
            Box::new(Clj::Map(vec![
                (Clj::Keyword("x".into()), Clj::Int(3)),
                (Clj::Keyword("y".into()), Clj::Int(4)),
            ])),
        ),
    );

    // RAGGED SHAPED ROWS, and this assertion deliberately pins a WRONG answer.
    //
    // The shape's keys are the union of every row's, so a row can lack one:
    // `undefined` (0xf7) marks a gap in the middle and a short row marks a
    // missing tail. ciborium decodes `undefined` to `Value::Null` -- verified
    // against 0.2, both 0xf6 and 0xf7 give Null and compare equal -- so by the
    // time this program sees the row, absence and null are indistinguishable.
    //
    // Row 2 below therefore gains a phantom `:b` bound to nil, where boring and
    // Python's cbor2 both report `:b` ABSENT. Asserting the correct value would
    // just fail; asserting nothing would let the limitation drift out of
    // doc/INTEROP.md unnoticed. So it is written down here as what ciborium
    // actually produces, and IF CIBORIUM EVER DISTINGUISHES THE TWO THIS TEST
    // FAILS -- which is the signal to fix the reader and the doc together.
    //
    // The short row (row 3) is handled correctly, because `zip` stops at the
    // shorter side. That is the common case: the writer truncates trailing
    // absences, so `undefined` only ever spans a gap.
    check!(
        "ragged",
        Clj::Array(vec![
            Clj::Map(vec![
                (Clj::Keyword("a".into()), Clj::Null),      // present, null
                (Clj::Keyword("b".into()), Clj::Int(1)),
                (Clj::Keyword("c".into()), Clj::Int(2)),
            ]),
            Clj::Map(vec![
                (Clj::Keyword("a".into()), Clj::Int(3)),
                (Clj::Keyword("b".into()), Clj::Null),      // ABSENT in truth
                (Clj::Keyword("c".into()), Clj::Int(4)),
            ]),
            Clj::Map(vec![(Clj::Keyword("a".into()), Clj::Int(5))]),
        ]),
    );

    // RFC 8746 typed arrays: registered, standard, and the thing generic
    // readers most often leave as raw bytes.
    check!(
        "long-array",
        Clj::Array(vec![Clj::Int(1), Clj::Int(-2), Clj::Int(3)]),
    );
    check!(
        "double-array",
        Clj::Array(vec![Clj::Float(1.5), Clj::Float(-2.5)]),
    );

    // Tag 258 wraps an ARRAY, and a Clojure hash-set has no meaningful
    // iteration order -- this fixture emits 1, 3, 2. A foreign reader that
    // compares set contents positionally will pass on some values and fail on
    // others, which is worse than failing consistently. Compared as an
    // unordered collection, which is what the tag means.
    match top.get("set") {
        Some(Clj::Set(items)) => {
            let mut got: Vec<i128> = items
                .iter()
                .filter_map(|x| match x {
                    Clj::Int(i) => Some(*i),
                    _ => None,
                })
                .collect();
            got.sort_unstable();
            if got != vec![1, 2, 3] {
                failures.push(format!("set: expected {{1,2,3}}, got {got:?}"));
            }
        }
        other => failures.push(format!("set: expected a tag-258 set, got {other:?}")),
    }

    // The threshold boundary. With `>` instead of `>=` above, "wxyz" gets
    // index 0 here instead of 1 and this reads ["abc","abc","wxyz","abc"].
    check!(
        "sr-threshold",
        Clj::Array(vec![
            Clj::Str("abc".into()),
            Clj::Str("abc".into()),
            Clj::Str("wxyz".into()),
            Clj::Str("wxyz".into()),
        ]),
    );

    check!(
        "shaped",
        Clj::Array(vec![
            Clj::Map(vec![
                (Clj::Keyword("e".into()), Clj::Int(1)),
                (Clj::Keyword("a".into()), Clj::Keyword("x".into())),
            ]),
            Clj::Map(vec![
                (Clj::Keyword("e".into()), Clj::Int(2)),
                (Clj::Keyword("a".into()), Clj::Keyword("y".into())),
            ]),
        ]),
    );

    // A keyword must not equal the plain string, or a consumer using them as
    // map keys silently conflates :a with "a".
    if top.get("keyword") == Some(&Clj::Str("user/name".into())) {
        failures.push("Keyword compares equal to the un-prefixed string".into());
    }

    if failures.is_empty() {
        println!(
            "ok — 22 values read from boring's CBOR by Rust/ciborium, \
             a 3-item write-seq! sequence and {edge_cases} footer edge cases"
        );
        ExitCode::SUCCESS
    } else {
        println!("FAIL — {} problem(s):", failures.len());
        for f in &failures {
            println!("  - {f}");
        }
        ExitCode::from(1)
    }
}
