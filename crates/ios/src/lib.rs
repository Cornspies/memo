//! C-ABI entry point for iOS (`memo_call` / `memo_free`), wrapping `memo_native::call`.

use std::{mem::ManuallyDrop, slice};

/// Owned byte buffer returned across FFI; must be freed with [`memo_free`].
#[repr(C)]
pub struct MemoBytes {
    pub ptr: *mut u8,
    pub len: usize,
    pub cap: usize,
}

impl MemoBytes {
    fn from_vec(vec: Vec<u8>) -> Self {
        let mut vec = ManuallyDrop::new(vec);
        Self { ptr: vec.as_mut_ptr(), len: vec.len(), cap: vec.capacity() }
    }
}

/// # Safety
/// - When `req_len > 0`, `req_ptr` must be valid for reads of `req_len` bytes.
/// - When `has_data != 0 && data_len > 0`, `data_ptr` must be valid for reads of `data_len` bytes.
/// - The returned [`MemoBytes`] must be released with [`memo_free`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn memo_call(
    req_ptr: *const u8,
    req_len: usize,
    data_ptr: *const u8,
    data_len: usize,
    has_data: u8,
) -> MemoBytes {
    let request = if req_len == 0 || req_ptr.is_null() {
        &[]
    } else {
        // Safety: caller guarantees `req_ptr` is valid for `req_len` bytes.
        unsafe { slice::from_raw_parts(req_ptr, req_len) }
    };
    let data = if has_data == 0 {
        None
    } else if data_len == 0 || data_ptr.is_null() {
        Some(&[][..])
    } else {
        // Safety: caller guarantees `data_ptr` is valid for `data_len` bytes.
        Some(unsafe { slice::from_raw_parts(data_ptr, data_len) })
    };
    MemoBytes::from_vec(memo_native::call(request, data))
}

/// Releases a buffer returned by [`memo_call`].
///
/// # Safety
/// `buf` must have been returned by [`memo_call`] and not freed already.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn memo_free(buf: MemoBytes) {
    if !buf.ptr.is_null() && buf.cap > 0 {
        // Safety: `ptr`, `len`, and `cap` came from `Vec<u8>` in `MemoBytes::from_vec`.
        unsafe {
            drop(Vec::from_raw_parts(buf.ptr, buf.len, buf.cap));
        }
    }
}

#[cfg(test)]
mod tests {
    use std::ptr;

    use super::*;

    fn roundtrip(req: &[u8], data: Option<&[u8]>) -> Vec<u8> {
        let (data_ptr, data_len, has_data) = match data {
            Some(bytes) => (bytes.as_ptr(), bytes.len(), 1),
            None => (ptr::null(), 0, 0),
        };
        let buf = unsafe { memo_call(req.as_ptr(), req.len(), data_ptr, data_len, has_data) };
        let out = unsafe { slice::from_raw_parts(buf.ptr, buf.len) }.to_vec();
        unsafe { memo_free(buf) };
        out
    }

    #[test]
    fn ffi_roundtrip_ok_and_error() {
        let ok = roundtrip(br#"{"call":"password_problem","password":"short"}"#, None);
        assert_eq!(ok[0], 0);
        let len = u32::from_be_bytes([ok[1], ok[2], ok[3], ok[4]]) as usize;
        let json = std::str::from_utf8(&ok[5..5 + len]).unwrap();
        assert!(json.contains("12"), "{json}");

        let err = roundtrip(br#"{"call":"clean_image"}"#, Some(b"not an image"));
        assert_eq!(err[0], 1);
        let len = u32::from_be_bytes([err[1], err[2], err[3], err[4]]) as usize;
        let json = std::str::from_utf8(&err[5..5 + len]).unwrap();
        assert!(json.contains("malformed"), "{json}");
    }
}
