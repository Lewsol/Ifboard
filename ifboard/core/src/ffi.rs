// SPDX-License-Identifier: LGPL-2.1-or-later
use crate::codes;
use std::{panic::catch_unwind, ptr, slice, str};

#[repr(C)]
#[derive(Default)]
pub struct IfbCodes {
    data: *const u8,
    len: usize,
    count: usize,
}

unsafe fn utf8<'a>(data: *const u8, len: usize) -> Option<&'a str> {
    if len == 0 {
        return Some("");
    }
    if data.is_null() || len > isize::MAX as usize {
        return None;
    }

    // 调用方保证非空区间在整个调用期间有效且不会被修改。
    str::from_utf8(unsafe { slice::from_raw_parts(data, len) }).ok()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_codes_build(
    input: *const u8,
    input_len: usize,
    place: *const u8,
    place_len: usize,
    out: *mut IfbCodes,
) -> i32 {
    if out.is_null() {
        return 1;
    }

    let result = catch_unwind(|| {
        let input = unsafe { utf8(input, input_len) }?;
        let place = unsafe { utf8(place, place_len) }?;
        let (count, table) = codes::build(input, place);
        let len = table.len();
        let data = if len == 0 {
            ptr::null()
        } else {
            Box::into_raw(table.into_bytes().into_boxed_slice()).cast::<u8>()
        };

        Some(IfbCodes { data, len, count })
    });

    match result {
        Ok(Some(value)) => {
            unsafe { out.write(value) };
            0
        }
        Ok(None) => 1,
        Err(_) => 2,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_buffer_free(out: *mut IfbCodes) {
    let value = unsafe { out.replace(IfbCodes::default()) };
    if !value.data.is_null() {
        // 只接收上面移交给调用方的 Box<[u8]>，还原原始长度后交回 Rust。
        let bytes = ptr::slice_from_raw_parts_mut(value.data.cast_mut(), value.len);
        unsafe { drop(Box::from_raw(bytes)) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::thread;

    #[test]
    fn empty_and_invalid_inputs_are_distinct() {
        let mut out = IfbCodes::default();
        let place = b"auto";
        let build = |data, len, out| unsafe {
            ifb_codes_build(data, len, place.as_ptr(), place.len(), out)
        };

        assert_eq!(build(ptr::null(), 0, &mut out), 0);
        assert!(out.data.is_null());
        assert_eq!((out.len, out.count), (0, 0));
        unsafe { ifb_buffer_free(&mut out) };

        assert_ne!(build(ptr::null(), 1, &mut out), 0);
        assert_ne!(build(b"x".as_ptr(), usize::MAX, &mut out), 0);
        assert_ne!(build([0xff].as_ptr(), 1, &mut out), 0);
        assert_ne!(build(ptr::null(), 0, ptr::null_mut()), 0);
    }

    #[test]
    fn independent_buffers() {
        assert_eq!(size_of::<IfbCodes>(), 3 * size_of::<usize>());
        thread::scope(|scope| {
            for place in ["first", "auto", "second"] {
                scope.spawn(move || {
                    let input = "a\t2\t2\t𠀀🙂\na\t1\t1\t𠀀🙂";
                    for _ in 0..100 {
                        let mut out = IfbCodes::default();
                        unsafe {
                            let status = ifb_codes_build(
                                input.as_ptr(),
                                input.len(),
                                place.as_ptr(),
                                place.len(),
                                &mut out,
                            );
                            assert_eq!(status, 0);
                            assert_eq!(out.count, 2);
                            assert_eq!(
                                slice::from_raw_parts(out.data, out.len),
                                format!("#\t{place}\na\t1\t𠀀🙂\n").as_bytes()
                            );
                            ifb_buffer_free(&mut out);
                            assert!(out.data.is_null());
                            ifb_buffer_free(&mut out);
                        }
                    }
                });
            }
        });
    }
}
