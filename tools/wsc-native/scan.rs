//! WSC05's first pass over a WebAssembly code section. Keep the immediate
//! widths and counted opcodes in sync with pack_wsc05_parts in scripts/wsc05.py.
//! Unsupported or truncated input declines the fast path before emitting data.

use std::collections::HashMap;
use std::io::{self, Read, Write};

struct Reader<'a>(&'a [u8]);

impl Reader<'_> {
    fn byte(&mut self) -> Option<u8> {
        let (&b, rest) = self.0.split_first()?;
        self.0 = rest;
        Some(b)
    }

    fn skip(&mut self, n: usize) -> Option<()> {
        self.0 = self.0.get(n..)?;
        Some(())
    }

    fn uleb(&mut self) -> Option<u32> {
        let mut n = 0;
        for shift in (0..=28).step_by(7) {
            let b = self.byte()?;
            if shift == 28 && b > 15 {
                return None;
            }
            n |= u32::from(b & 127) << shift;
            if b < 128 {
                return Some(n);
            }
        }
        None
    }

    fn skip_leb(&mut self) -> Option<()> {
        // Signed i64 constants can occupy up to ten bytes.
        for _ in 0..10 {
            if self.byte()? < 128 {
                return Some(());
            }
        }
        None
    }

    fn memarg(&mut self) -> Option<()> {
        if self.uleb()? & 64 != 0 {
            self.skip_leb()?;
        }
        self.skip_leb()
    }

    fn reftype(&mut self) -> Option<()> {
        if matches!(self.byte()?, 0x63 | 0x64) {
            self.skip_leb()?;
        }
        Some(())
    }
}

// Python's Counter.most_common breaks ties in first-seen order. Preserve it
// explicitly and keep storage proportional to the number of distinct indices.
#[derive(Default)]
struct Counts {
    keys: Vec<u32>,
    values: HashMap<u32, u32>,
}

impl Counts {
    fn add(&mut self, index: u32) {
        let count = self.values.entry(index).or_default();
        if *count == 0 {
            self.keys.push(index);
        }
        *count += 1;
    }
}

fn scan(code: &[u8]) -> Option<[Counts; 2]> {
    // The code section length and all indices are u32 in the Wasm format.
    u32::try_from(code.len()).ok()?;
    let mut types = Counts::default();
    let mut calls = Counts::default();
    let mut section = Reader(code);
    for _ in 0..section.uleb()? {
        let len = section.uleb()? as usize;
        let mut r = Reader(section.0.get(..len)?);
        section.skip(len)?;
        for _ in 0..r.uleb()? {
            r.skip_leb()?;
            r.reftype()?;
        }
        while !r.0.is_empty() {
            let op = r.byte()?;
            match op {
                0x00 | 0x01 | 0x05 | 0x0a | 0x0b | 0x0f | 0x19..=0x1b | 0xd1 | 0xd3 | 0xd4 | 0x45..=0xc4 => {}
                0x02..=0x04 | 0x06 | 0x1f => {
                    // Inline block result type, reference type, or signed type index.
                    if matches!(r.0.first()?, 0x63 | 0x64) {
                        r.skip(1)?;
                    }
                    r.skip_leb()?;
                    if op == 0x1f {
                        for _ in 0..r.uleb()? {
                            if r.byte()? <= 1 {
                                r.skip_leb()?;
                            }
                            r.skip_leb()?;
                        }
                    }
                }
                0x10 | 0x12 => calls.add(r.uleb()?),
                0x14 | 0x15 => types.add(r.uleb()?),
                0x07..=0x09 | 0x0c | 0x0d | 0x18 | 0x20..=0x26 | 0x3f..=0x42 | 0xd0 | 0xd2 | 0xd5 | 0xd6 => {
                    r.skip_leb()?
                }
                0x0e => {
                    for _ in 0..=r.uleb()? {
                        r.skip_leb()?;
                    }
                }
                0x11 | 0x13 => {
                    r.skip_leb()?;
                    r.skip_leb()?;
                }
                0x1c => {
                    for _ in 0..r.uleb()? {
                        r.reftype()?;
                    }
                }
                0x28..=0x3e => r.memarg()?,
                0x43 => r.skip(4)?,
                0x44 => r.skip(8)?,
                0xfb => match r.uleb()? {
                    6 | 7 | 11..=14 | 16 => types.add(r.uleb()?),
                    8..=10 | 17..=19 => {
                        types.add(r.uleb()?);
                        r.skip_leb()?;
                    }
                    0 | 1 | 20..=23 => r.skip_leb()?,
                    2..=5 => {
                        r.skip_leb()?;
                        r.skip_leb()?;
                    }
                    15 | 26..=31 => {}
                    24 | 25 => {
                        r.skip(1)?;
                        r.skip_leb()?;
                        r.skip_leb()?;
                        r.skip_leb()?;
                    }
                    _ => return None,
                },
                0xfc => match r.uleb()? {
                    0..=7 => {}
                    8 | 10 | 12 | 14 => {
                        r.skip_leb()?;
                        r.skip_leb()?;
                    }
                    9 | 11 | 13 | 15..=17 => r.skip_leb()?,
                    _ => return None,
                },
                0xfd => match r.uleb()? {
                    0..=11 | 92 | 93 => r.memarg()?,
                    12 | 13 => r.skip(16)?,
                    21..=34 => r.skip(1)?,
                    84..=91 => {
                        r.memarg()?;
                        r.skip(1)?;
                    }
                    _ => {}
                },
                _ => return None,
            }
        }
    }
    section.0.is_empty().then_some([types, calls])
}

fn main() -> io::Result<()> {
    let mut code = Vec::new();
    io::stdin().read_to_end(&mut code)?;
    let tables = scan(&code).ok_or(io::ErrorKind::InvalidData)?;
    let mut out = io::BufWriter::new(io::stdout().lock());
    for table in tables {
        out.write_all(&(table.keys.len() as u32).to_le_bytes())?;
        for index in table.keys {
            out.write_all(&index.to_le_bytes())?;
            out.write_all(&table.values[&index].to_le_bytes())?;
        }
    }
    out.flush()
}
