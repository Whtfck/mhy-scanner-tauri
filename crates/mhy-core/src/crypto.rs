use anyhow::{Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use hmac::{Hmac, Mac};
use rsa::{pkcs8::DecodePublicKey, Pkcs1v15Encrypt, RsaPublicKey};
use sha2::Sha256;

pub fn md5_hex(input: &str) -> String {
    format!("{:x}", md5::compute(input.as_bytes()))
}

pub fn hmac_sha256_hex(message: &str, key: &str) -> String {
    let mut mac = Hmac::<Sha256>::new_from_slice(key.as_bytes()).expect("hmac key");
    mac.update(message.as_bytes());
    hex::encode(mac.finalize().into_bytes())
}

mod hex {
    pub fn encode(bytes: impl AsRef<[u8]>) -> String {
        bytes.as_ref().iter().map(|b| format!("{b:02x}")).collect()
    }
}

/// 米哈游 DS 签名（Gen2 / x6 salt），与原版 DataSignAlgorithmVersionGen2 一致
pub fn ds_sign(body: &str, query: &str) -> String {
    const SALT_X6: &str = "t0qEgfub6cvueAPgR5m9aQWWVciEer7v";
    let t = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let r: u32 = rand::Rng::gen_range(&mut rand::thread_rng(), 100_001..=200_000);
    let m = format!("salt={SALT_X6}&t={t}&r={r}&b={body}&q={query}");
    format!("{t},{r},{}", md5_hex(&m))
}

/// RSA PKCS#1 v1.5 公钥加密后 Base64，与原版 rsaEncrypt 一致
pub fn rsa_encrypt_base64(message: &str, public_key_pem: &str) -> Result<String> {
    let key = RsaPublicKey::from_public_key_pem(public_key_pem)
        .context("parse RSA public key")?;
    let mut rng = rand::thread_rng();
    let encrypted = key
        .encrypt(&mut rng, Pkcs1v15Encrypt, message.as_bytes())
        .context("RSA encrypt")?;
    Ok(STANDARD.encode(encrypted))
}

pub const MIHOYO_PUBLIC_KEY: &str = "-----BEGIN PUBLIC KEY-----\n\
MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDDvekdPMHN3AYhm/vktJT+YJr7\n\
cI5DcsNKqdsx5DZX0gDuWFuIjzdwButrIYPNmRJ1G8ybDIF7oDW2eEpm5sMbL9zs\n\
9ExXCdvqrn51qELbqj0XxtMTIpaCHFSI50PfPpTFV9Xt/hmyVwokoOXFlAEgCn+Q\n\
CgGs52bFoYMtyi+xEQIDAQAB\n\
-----END PUBLIC KEY-----";

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn md5_known_vector() {
        assert_eq!(md5_hex("abc"), "900150983cd24fb0d6963f7d28e17f72");
    }

    #[test]
    fn hmac_known_vector() {
        // RFC 4231 test case 1
        let key = "\x0b".repeat(20);
        assert_eq!(
            hmac_sha256_hex("Hi There", &key),
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"
        );
    }

    #[test]
    fn ds_sign_format() {
        let ds = ds_sign("{}", "");
        let parts: Vec<&str> = ds.split(',').collect();
        assert_eq!(parts.len(), 3);
        assert_eq!(parts[2].len(), 32);
    }

    #[test]
    fn rsa_encrypt_mihoyo_key() {
        let out = rsa_encrypt_base64("+86", MIHOYO_PUBLIC_KEY).unwrap();
        // 1024-bit RSA -> 128 bytes -> base64 172 chars
        assert_eq!(out.len(), 172);
    }
}
