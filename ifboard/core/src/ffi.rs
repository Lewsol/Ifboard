// SPDX-License-Identifier: LGPL-2.1-or-later
use crate::{
    codes,
    dict::{Dictionary, Session},
    pins,
};
use std::{panic::catch_unwind, ptr, slice, str};

#[repr(C)]
#[derive(Default)]
pub struct IfbBuffer {
    data: *const u8,
    len: usize,
    count: usize,
}

impl IfbBuffer {
    fn new(bytes: Vec<u8>, count: usize) -> Self {
        let len = bytes.len();
        let data = if len == 0 {
            ptr::null()
        } else {
            Box::into_raw(bytes.into_boxed_slice()).cast::<u8>()
        };
        Self { data, len, count }
    }
}

unsafe fn bytes<'a>(data: *const u8, len: usize) -> Option<&'a [u8]> {
    if len == 0 {
        return Some(&[]);
    }
    if data.is_null() || len > isize::MAX as usize {
        return None;
    }

    // 调用方保证非空区间在整个调用期间有效且不会被修改。
    Some(unsafe { slice::from_raw_parts(data, len) })
}

unsafe fn utf8<'a>(data: *const u8, len: usize) -> Option<&'a str> {
    str::from_utf8(unsafe { bytes(data, len) }?).ok()
}

fn export<T>(out: *mut T, compute: impl FnOnce() -> Option<T> + std::panic::UnwindSafe) -> i32 {
    if out.is_null() {
        return 1;
    }

    match catch_unwind(compute) {
        Ok(Some(value)) => {
            unsafe { out.write(value) };
            0
        }
        Ok(None) => 1,
        Err(_) => 2,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_codes_build(
    input: *const u8,
    input_len: usize,
    place: *const u8,
    place_len: usize,
    out: *mut IfbBuffer,
) -> i32 {
    export(out, || {
        let input = unsafe { utf8(input, input_len) }?;
        let place = unsafe { utf8(place, place_len) }?;
        let (count, table) = codes::build(input, place);
        Some(IfbBuffer::new(table.into_bytes(), count))
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_dict_new(
    table: *const u8,
    len: usize,
    out: *mut *mut Dictionary,
) -> i32 {
    export(out, || {
        let table = unsafe { utf8(table, len) }?;
        Some(Box::into_raw(Box::new(Dictionary::new(table))))
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_dict_free(dict: *mut Dictionary) {
    unsafe { drop(Box::from_raw(dict)) };
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_dict_convert(
    dict: *const Dictionary,
    state: *mut Session,
    input: *const u8,
    len: usize,
    words: *mut IfbBuffer,
    codes: *mut IfbBuffer,
) -> i32 {
    if state.is_null() || codes.is_null() {
        return 1;
    }

    export(words, || {
        let dict = unsafe { dict.as_ref() }?;
        let input = unsafe { utf8(input, len) }?;
        // 失败时不提交行号、头部状态或计数。
        let mut next = unsafe { *state };
        let (word_lines, code_lines) = dict.convert(&mut next, input);
        let word_buf = IfbBuffer::new(word_lines.into_bytes(), next.words as usize);
        let code_buf = IfbBuffer::new(code_lines.into_bytes(), next.codes as usize);
        unsafe {
            state.write(next);
            codes.write(code_buf);
        }
        Some(word_buf)
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_pins_merge(
    input: *const u8,
    len: usize,
    now_ms: i64,
    out: *mut IfbBuffer,
) -> i32 {
    export(out, || {
        let indices = pins::merge(unsafe { bytes(input, len) }?, now_ms)?;
        let count = indices.len() / 4;
        Some(IfbBuffer::new(indices, count))
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_pins_digest(input: *const u8, len: usize, out: *mut IfbBuffer) -> i32 {
    export(out, || {
        let digest = pins::digest(unsafe { bytes(input, len) }?)?;
        Some(IfbBuffer::new(digest, 1))
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ifb_buffer_free(out: *mut IfbBuffer) {
    let value = unsafe { out.replace(IfbBuffer::default()) };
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
        let mut out = IfbBuffer::default();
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
    fn failure_preserves_outputs_and_session() {
        let mut value = 7;
        assert_eq!(export(&mut value, || panic!("测试导出边界")), 2);
        assert_eq!(value, 7);

        let mut state = Session::default();
        let mut w = IfbBuffer::default();
        let mut c = IfbBuffer::default();
        let table = "你\tni\n";
        let mut dict = ptr::null_mut();
        unsafe {
            assert_eq!(ifb_dict_new(table.as_ptr(), table.len(), &mut dict), 0);
            let input = "你\nx=1,a\n";
            assert_eq!(
                ifb_dict_convert(
                    dict,
                    &mut state,
                    input.as_ptr(),
                    input.len(),
                    &mut w,
                    &mut c
                ),
                0
            );
            assert_eq!((w.count, c.count), (1, 1));
            ifb_buffer_free(&mut w);
            ifb_buffer_free(&mut c);
            assert_eq!(
                ifb_dict_convert(dict, &mut state, [0xff].as_ptr(), 1, &mut w, &mut c),
                1
            );
            assert_eq!((state.lines, state.words, state.codes), (2, 1, 1));
            ifb_dict_free(dict);

            assert_eq!(ifb_pins_merge([0xff].as_ptr(), 1, 0, &mut w), 1);
            assert_eq!(ifb_pins_digest([0xff].as_ptr(), 1, &mut c), 1);
            assert!(w.data.is_null() && c.data.is_null());
        }
    }

    #[test]
    fn independent_buffers() {
        assert_eq!(size_of::<IfbBuffer>(), 3 * size_of::<usize>());
        thread::scope(|scope| {
            for place in ["first", "auto", "second"] {
                scope.spawn(move || {
                    let input = "a\t2\t2\t𠀀🙂\na\t1\t1\t𠀀🙂";
                    for _ in 0..100 {
                        let mut out = IfbBuffer::default();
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
