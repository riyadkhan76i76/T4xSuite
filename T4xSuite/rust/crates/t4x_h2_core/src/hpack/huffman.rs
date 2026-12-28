use crate::H2Error;

// RFC 7541 Appendix B, in symbol order, including the EOS sentinel.
const LENGTHS: [u8; 257] = [
    13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 30, 28,
    28, 28, 28, 28, 28, 28, 28, 28, 6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6, 5, 5,
    5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10, 13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
    7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6, 15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6,
    6, 5, 6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28, 20, 22, 20, 20, 22, 22, 22, 23, 22,
    23, 23, 23, 23, 23, 24, 23, 24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24, 22,
    21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23, 21, 21, 22, 21, 23, 22, 23, 23, 20,
    22, 22, 22, 23, 22, 22, 23, 26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25, 19,
    21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27, 20, 24, 20, 21, 22, 21, 21, 23, 22,
    22, 25, 25, 24, 24, 26, 23, 26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26, 30,
];

const CODES: [u32; 257] = {
    let mut codes = [0; 257];
    let mut next = 0;
    let mut len = 5;
    while len <= 30 {
        let mut i = 0;
        while i < LENGTHS.len() {
            if LENGTHS[i] == len {
                codes[i] = next;
                next += 1;
            }
            i += 1;
        }
        next <<= 1;
        len += 1;
    }
    codes
};

// Four bits can complete at most one symbol. The 256 internal nodes of
// the full binary tree fit in a byte. Leaves are numbered 256..=512.
#[derive(Clone, Copy)]
struct Step {
    node: u8,
    symbol: u16,
    accepting: bool,
}

static DFA: [[Step; 16]; 256] = {
    let mut tree = [[0usize; 2]; 256];
    let mut count = 1;
    let mut sym = 0;
    while sym < 257 {
        let mut bit = LENGTHS[sym];
        let mut node = 0;
        while bit > 0 {
            bit -= 1;
            let b = ((CODES[sym] >> bit) & 1) as usize;
            if bit == 0 {
                tree[node][b] = sym + 256;
            } else if tree[node][b] == 0 {
                tree[node][b] = count;
                count += 1;
            }
            node = tree[node][b];
        }
        sym += 1;
    }
    let mut accepting = [false; 256];
    let mut node = 0;
    let mut depth = 0;
    while depth <= 7 {
        accepting[node] = true;
        node = tree[node][1];
        depth += 1;
    }
    let mut table = [[Step {
        node: 0,
        symbol: 0,
        accepting: false,
    }; 16]; 256];
    let mut state = 0;
    while state < 256 {
        let mut nibble = 0;
        while nibble < 16 {
            let mut cursor = state;
            let mut symbol = 0;
            let mut bit = 4;
            while bit > 0 {
                bit -= 1;
                cursor = tree[cursor][(nibble >> bit) & 1];
                if cursor >= 256 {
                    symbol = cursor as u16;
                    cursor = 0;
                }
            }
            table[state][nibble] = Step {
                node: cursor as u8,
                symbol,
                accepting: accepting[cursor],
            };
            nibble += 1;
        }
        state += 1;
    }
    table
};

pub fn huffman_encode(input: &[u8]) -> Vec<u8> {
    let mut result = Vec::with_capacity(input.len());
    let mut acc = 0u64;
    let mut bits = 0u8;
    for &byte in input {
        let len = LENGTHS[byte as usize];
        acc = (acc << len) | u64::from(CODES[byte as usize]);
        bits += len;
        while bits >= 8 {
            bits -= 8;
            result.push((acc >> bits) as u8);
        }
    }
    if bits != 0 {
        let pad = 8 - bits;
        result.push(((acc << pad) | ((1 << pad) - 1)) as u8);
    }
    result
}

pub fn huffman_decode(input: &[u8]) -> Result<Vec<u8>, H2Error> {
    decode_limited(input, usize::MAX)
}

pub(super) fn decode_limited(input: &[u8], limit: usize) -> Result<Vec<u8>, H2Error> {
    let mut out = Vec::with_capacity(input.len().min(limit));
    let mut step = Step {
        node: 0,
        symbol: 0,
        accepting: true,
    };
    for &byte in input {
        for n in [byte >> 4, byte & 15] {
            step = DFA[step.node as usize][n as usize];
            match step.symbol {
                0 => (),
                512 => return Err(H2Error::CompressionError),
                _ if out.len() >= limit => return Err(H2Error::HeaderListTooLarge),
                s => out.push(s as u8),
            }
        }
    }
    if !step.accepting {
        return Err(H2Error::CompressionError);
    }
    Ok(out)
}
