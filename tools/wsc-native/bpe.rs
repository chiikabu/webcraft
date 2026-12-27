// Keep the sampled opcode stream here across WSC04/05 BPE rounds. Python still
// chooses every rule and emits the archive. All words use host byte order.
use std::cmp::Reverse;
use std::io::{self, BufReader, BufWriter, Read, Write};

fn word(input: &mut impl Read) -> io::Result<u32> {
    let mut bytes = [0; 4];
    input.read_exact(&mut bytes)?;
    Ok(u32::from_ne_bytes(bytes))
}

fn top_pairs(ids: &[u32], hot: &[u32], output: &mut impl Write) -> io::Result<()> {
    // Map hot IDs to a small dense alphabet. Zero breaks adjacency for
    // cold opcodes and for the u32::MAX sentinel between functions.
    let max = hot.iter().copied().max().unwrap_or(0);
    if max >= 1 << 24 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut labels = vec![0; max as usize + 1];
    for (i, &id) in hot.iter().enumerate() {
        labels[id as usize] = i + 1;
    }
    let width = hot.len() + 1;
    let mut counts = vec![0u32; width * width];
    let mut seen = Vec::new();
    let mut prev = 0;
    for &id in ids {
        let next = labels.get(id as usize).copied().unwrap_or(0);
        if prev != 0 && next != 0 {
            let key = prev * width + next;
            if counts[key] == 0 {
                seen.push(key);
            }
            counts[key] += 1;
        }
        prev = next;
    }
    // Counter.most_common(64) breaks ties by first occurrence, including
    // ties across the cutoff. Stable sort retains that order.
    seen.sort_by_key(|&key| Reverse(counts[key]));
    seen.truncate(64);
    output.write_all(&(seen.len() as u32).to_ne_bytes())?;
    for key in seen {
        output.write_all(&hot[key / width - 1].to_ne_bytes())?;
        output.write_all(&hot[key % width - 1].to_ne_bytes())?;
        output.write_all(&counts[key].to_ne_bytes())?;
    }
    Ok(())
}

fn merge(ids: &mut Vec<u32>, a: u32, b: u32, new: u32) -> u32 {
    let mut src = 0;
    let mut dst = 0;
    let mut count = 0;
    while src < ids.len() {
        let token = ids[src];
        src += 1;
        if token == a && (b == u32::MAX || ids.get(src) == Some(&b)) {
            ids[dst] = new;
            count += 1;
            src += usize::from(b != u32::MAX);
        } else {
            ids[dst] = token;
        }
        dst += 1;
    }
    ids.truncate(dst);
    count
}

fn main() -> io::Result<()> {
    let mut input = BufReader::new(io::stdin().lock());
    let mut output = BufWriter::new(io::stdout().lock());
    let n = word(&mut input)?;
    let mut ids = Vec::new();
    for _ in 0..n {
        ids.push(word(&mut input)?);
    }
    let mut cmd = [0];
    while input.read(&mut cmd)? != 0 {
        match cmd[0] {
            b'P' => {
                let n = word(&mut input)?;
                // Limit the dense table to roughly 64 MiB on unusual inputs.
                if n > 4096 {
                    return Err(io::ErrorKind::InvalidData.into());
                }
                let hot = (0..n)
                    .map(|_| word(&mut input))
                    .collect::<io::Result<Vec<_>>>()?;
                top_pairs(&ids, &hot, &mut output)?;
            }
            b'M' => {
                let a = word(&mut input)?;
                let b = word(&mut input)?;
                let new = word(&mut input)?;
                output.write_all(&merge(&mut ids, a, b, new).to_ne_bytes())?;
            }
            _ => return Err(io::ErrorKind::InvalidInput.into()),
        }
        output.flush()?;
    }
    Ok(())
}
