//! 令牌加密存储：Windows 上用 DPAPI（CryptProtectData，绑定当前用户），
//! 配置文件中只存 `dpapi:<base64>`；非 Windows 平台回退为明文并在 UI 提示。
//! 兼容原版明文配置：读取到非 dpapi: 前缀的值按明文处理，下次保存时加密。

use base64::{engine::general_purpose::STANDARD, Engine};

pub fn protect(plain: &str) -> String {
    #[cfg(windows)]
    {
        if let Some(bytes) = dpapi_protect(plain.as_bytes()) {
            return format!("dpapi:{}", STANDARD.encode(bytes));
        }
    }
    plain.to_string()
}

pub fn unprotect(stored: &str) -> String {
    if let Some(b64) = stored.strip_prefix("dpapi:") {
        #[cfg(windows)]
        {
            if let Ok(bytes) = STANDARD.decode(b64) {
                if let Some(plain) = dpapi_unprotect(&bytes) {
                    return String::from_utf8_lossy(&plain).into_owned();
                }
            }
        }
        #[cfg(not(windows))]
        {
            let _ = b64;
        }
        return String::new();
    }
    stored.to_string()
}

#[cfg(windows)]
fn dpapi_protect(data: &[u8]) -> Option<Vec<u8>> {
    use windows::Win32::Foundation::LocalFree;
    use windows::Win32::Security::Cryptography::{
        CryptProtectData, CRYPT_INTEGER_BLOB,
    };
    unsafe {
        let input = CRYPT_INTEGER_BLOB {
            cbData: data.len() as u32,
            pbData: data.as_ptr() as *mut u8,
        };
        let mut output = CRYPT_INTEGER_BLOB::default();
        CryptProtectData(&input, windows::core::PCWSTR::null(), None, None, None, 0, &mut output).ok()?;
        let result = std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec();
        let _ = LocalFree(windows::Win32::Foundation::HLOCAL(
            output.pbData as *mut core::ffi::c_void,
        ));
        Some(result)
    }
}

#[cfg(windows)]
fn dpapi_unprotect(data: &[u8]) -> Option<Vec<u8>> {
    use windows::Win32::Foundation::{LocalFree, HLOCAL};
    use windows::Win32::Security::Cryptography::{
        CryptUnprotectData, CRYPT_INTEGER_BLOB,
    };
    unsafe {
        let input = CRYPT_INTEGER_BLOB {
            cbData: data.len() as u32,
            pbData: data.as_ptr() as *mut u8,
        };
        let mut output = CRYPT_INTEGER_BLOB::default();
        CryptUnprotectData(&input, None, None, None, None, 0, &mut output).ok()?;
        let result = std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec();
        let _ = LocalFree(HLOCAL(output.pbData as *mut core::ffi::c_void));
        Some(result)
    }
}
