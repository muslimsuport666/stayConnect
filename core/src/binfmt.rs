//! Бинарный формат docs/PROTOCOL.md: big-endian, длины в LEB128 (порт app/.../p2p/Bin.kt).

#[derive(Debug)]
pub struct BinError(pub String);

pub type BinResult<T> = Result<T, BinError>;

fn err<T>(m: &str) -> BinResult<T> {
    Err(BinError(m.to_string()))
}

#[derive(Default)]
pub struct Writer {
    out: Vec<u8>,
}

impl Writer {
    pub fn new() -> Self {
        Writer { out: Vec::new() }
    }
    pub fn u8(&mut self, v: u32) -> &mut Self {
        self.out.push((v & 0xff) as u8);
        self
    }
    pub fn u16(&mut self, v: u32) -> &mut Self {
        self.u8(v >> 8).u8(v)
    }
    pub fn u32(&mut self, v: u64) -> &mut Self {
        let mut s: i32 = 24;
        while s >= 0 {
            self.u8((v >> s) as u32);
            s -= 8;
        }
        self
    }
    pub fn u64(&mut self, v: u64) -> &mut Self {
        let mut s: i32 = 56;
        while s >= 0 {
            self.u8((v >> s) as u32);
            s -= 8;
        }
        self
    }
    pub fn uv(&mut self, value: u64) -> &mut Self {
        let mut v = value;
        while v & !0x7f != 0 {
            self.u8(((v & 0x7f) | 0x80) as u32);
            v >>= 7;
        }
        self.u8(v as u32)
    }
    pub fn fixed(&mut self, b: &[u8]) -> &mut Self {
        self.out.extend_from_slice(b);
        self
    }
    pub fn bytes(&mut self, b: &[u8]) -> &mut Self {
        self.uv(b.len() as u64);
        self.out.extend_from_slice(b);
        self
    }
    pub fn into_vec(self) -> Vec<u8> {
        self.out
    }
    pub fn to_vec(&self) -> Vec<u8> {
        self.out.clone()
    }
}

pub struct Reader<'a> {
    b: &'a [u8],
    pub pos: usize,
}

impl<'a> Reader<'a> {
    pub fn new(b: &'a [u8]) -> Self {
        Reader { b, pos: 0 }
    }
    fn take(&mut self, n: usize) -> BinResult<&'a [u8]> {
        if self.pos + n > self.b.len() {
            return err("truncated");
        }
        let s = &self.b[self.pos..self.pos + n];
        self.pos += n;
        Ok(s)
    }
    pub fn u8(&mut self) -> BinResult<u32> {
        Ok(self.take(1)?[0] as u32)
    }
    pub fn u16(&mut self) -> BinResult<u32> {
        Ok((self.u8()? << 8) | self.u8()?)
    }
    pub fn u32(&mut self) -> BinResult<u64> {
        let mut v: u64 = 0;
        for _ in 0..4 {
            v = (v << 8) | self.u8()? as u64;
        }
        Ok(v)
    }
    pub fn u64(&mut self) -> BinResult<u64> {
        let mut v: u64 = 0;
        for _ in 0..8 {
            v = (v << 8) | self.u8()? as u64;
        }
        Ok(v)
    }
    pub fn uv(&mut self) -> BinResult<u64> {
        let mut result: u64 = 0;
        let mut shift = 0u32;
        loop {
            let x = self.u8()?;
            result |= ((x & 0x7f) as u64) << shift;
            if x & 0x80 == 0 {
                return Ok(result);
            }
            shift += 7;
            if shift > 63 {
                return err("varint too long");
            }
        }
    }
    pub fn fixed(&mut self, n: usize) -> BinResult<Vec<u8>> {
        Ok(self.take(n)?.to_vec())
    }
    pub fn bytes(&mut self, limit: usize) -> BinResult<Vec<u8>> {
        let n = self.uv()? as usize;
        if n > limit {
            return err("field too long");
        }
        Ok(self.take(n)?.to_vec())
    }
    pub fn magic(&mut self, m: &str) -> BinResult<()> {
        let got = self.take(m.len())?;
        if got != m.as_bytes() {
            return err("bad magic");
        }
        Ok(())
    }
    pub fn has_more(&self) -> bool {
        self.pos < self.b.len()
    }
    pub fn done(&self) -> BinResult<()> {
        if self.pos != self.b.len() {
            return err("trailing bytes");
        }
        Ok(())
    }
}

const HEX: &[u8; 16] = b"0123456789abcdef";

pub fn to_hex(b: &[u8]) -> String {
    let mut s = String::with_capacity(b.len() * 2);
    for &x in b {
        s.push(HEX[(x >> 4) as usize] as char);
        s.push(HEX[(x & 0xf) as usize] as char);
    }
    s
}

pub fn from_hex(s: &str) -> Vec<u8> {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len() / 2);
    let mut i = 0;
    while i + 1 < bytes.len() + 1 && i + 2 <= bytes.len() {
        let hi = (bytes[i] as char).to_digit(16).unwrap_or(0);
        let lo = (bytes[i + 1] as char).to_digit(16).unwrap_or(0);
        out.push(((hi << 4) | lo) as u8);
        i += 2;
    }
    out
}
