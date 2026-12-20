use std::path::Path;

/// tauri-build 在 Windows 上要求 icons/icon.ico 存在。
/// 仓库不存放二进制图标，这里在缺失时现场生成一个占位图标
/// （ICO 内嵌 PNG），正式图标可直接放同名文件覆盖。
fn ensure_icon() {
    let dir = Path::new("icons");
    let ico = dir.join("icon.ico");
    if ico.exists() {
        return;
    }
    let _ = std::fs::create_dir_all(dir);
    let png = make_png(256);
    let _ = std::fs::write(dir.join("icon.png"), &png);
    let mut out = Vec::new();
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes());
    out.push(0);
    out.push(0);
    out.push(0);
    out.push(0);
    out.extend_from_slice(&1u16.to_le_bytes());
    out.extend_from_slice(&32u16.to_le_bytes());
    out.extend_from_slice(&(png.len() as u32).to_le_bytes());
    out.extend_from_slice(&22u32.to_le_bytes());
    out.extend_from_slice(&png);
    let _ = std::fs::write(&ico, out);
}

fn make_png(size: u32) -> Vec<u8> {
    let mut raw = Vec::new();
    for y in 0..size {
        raw.push(0u8);
        for x in 0..size {
            let s = size as i32;
            let (x, y) = (x as i32, y as i32);
            let border = x >= s / 5 && x < s * 4 / 5 && y >= s / 5 && y < s * 4 / 5
                && (x < s / 4 || x >= s * 3 / 4 || y < s / 4 || y >= s * 3 / 4);
            let block = (x >= s * 5 / 16 && x < s * 7 / 16 && y >= s * 5 / 16 && y < s * 7 / 16)
                || (x >= s * 9 / 16 && x < s * 11 / 16 && y >= s * 9 / 16 && y < s * 11 / 16);
            let px: [u8; 3] = if border || block { [255, 255, 255] } else { [75, 120, 154] };
            raw.extend_from_slice(&px);
        }
    }
    let mut png = b"\x89PNG\r\n\x1a\n".to_vec();
    let mut ihdr = Vec::new();
    ihdr.extend_from_slice(&size.to_be_bytes());
    ihdr.extend_from_slice(&size.to_be_bytes());
    ihdr.extend_from_slice(&[8, 2, 0, 0, 0]);
    chunk(&mut png, b"IHDR", &ihdr);
    chunk(&mut png, b"IDAT", &zlib_stored(&raw));
    chunk(&mut png, b"IEND", &[]);
    png
}

fn chunk(png: &mut Vec<u8>, tag: &[u8; 4], data: &[u8]) {
    png.extend_from_slice(&(data.len() as u32).to_be_bytes());
    png.extend_from_slice(tag);
    png.extend_from_slice(data);
    let mut crc_data = tag.to_vec();
    crc_data.extend_from_slice(data);
    png.extend_from_slice(&crc32(&crc_data).to_be_bytes());
}

fn zlib_stored(data: &[u8]) -> Vec<u8> {
    let mut out = vec![0x78, 0x01];
    let mut chunks = data.chunks(65535).peekable();
    while let Some(c) = chunks.next() {
        out.push(if chunks.peek().is_none() { 1 } else { 0 });
        out.extend_from_slice(&(c.len() as u16).to_le_bytes());
        out.extend_from_slice(&(!(c.len() as u16)).to_le_bytes());
        out.extend_from_slice(c);
    }
    out.extend_from_slice(&adler32(data).to_be_bytes());
    out
}

fn crc32(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in data {
        crc ^= b as u32;
        for _ in 0..8 {
            crc = if crc & 1 != 0 { (crc >> 1) ^ 0xEDB8_8320 } else { crc >> 1 };
        }
    }
    !crc
}

fn adler32(data: &[u8]) -> u32 {
    let (mut a, mut b) = (1u32, 0u32);
    for &x in data {
        a = (a + x as u32) % 65521;
        b = (b + a) % 65521;
    }
    (b << 16) | a
}

fn main() {
    ensure_icon();
    tauri_build::build()
}
