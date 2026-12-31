// SPDX-License-Identifier: LGPL-2.1-or-later
use std::collections::{HashMap, HashSet};
use std::fmt::Write;
use unicode_general_category::{GeneralCategory, get_general_category};
use unicode_script::{Script, UnicodeScript};

pub struct Dictionary {
    readings: HashMap<char, String>,
    valid: HashSet<String>,
}

#[derive(Default, Clone, Copy)]
#[repr(C)]
pub struct Session {
    pub lines: u32,
    pub header: u32,
    pub words: u32,
    pub codes: u32,
    pub bad: u32,
}

fn han(c: char) -> bool {
    if cfg!(windows) {
        matches!(c as u32, 0x4e00..=0x9fff | 0x3400..=0x4dbf | 0x20000..=0x3ffff |
            0xf900..=0xfaff | 0x3005 | 0x3007)
    } else {
        c.script() == Script::Han
    }
}

fn whitespace(c: char) -> bool {
    if cfg!(windows) {
        c.is_whitespace()
    } else {
        // Kotlin 的 trim 还接受文件分隔符，但不接受 NEL。
        c != '\u{85}' && (c.is_whitespace() || matches!(c, '\u{1c}'..='\u{1f}'))
    }
}

fn digit(c: char) -> bool {
    c.len_utf16() == 1 && get_general_category(c) == GeneralCategory::DecimalNumber
}

// Android 的数字转换也接受基本平面中的十进制数字，例如全角数字。
fn decimal(text: &str) -> Option<i64> {
    if cfg!(windows) || text.is_ascii() {
        return text.parse().ok();
    }

    let mut ascii = String::new();
    for c in text.chars() {
        if c.is_ascii() {
            ascii.push(c);
        } else if digit(c) {
            let first = (0..c as u32)
                .rev()
                .take_while(|&i| char::from_u32(i).is_some_and(digit))
                .count();
            ascii.push((b'0' + (first % 10) as u8) as char);
        } else {
            return None;
        }
    }
    ascii.parse().ok()
}

fn separator(c: char) -> bool {
    if cfg!(windows) {
        matches!(c, ' ' | '\t' | ',' | '\u{a0}' | '\u{3000}' | '\r' | '\n')
    } else {
        c == ',' || c.is_whitespace()
    }
}

// 两种写法分别是「编码=位置,正文」与「编码,位置=正文」。
fn phrase(line: &str) -> Option<(&str, u16, &str)> {
    let line = line.trim_start();
    if !line.as_bytes().first()?.is_ascii_alphabetic() {
        return None;
    }

    let n = line
        .bytes()
        .take_while(|b| b.is_ascii_alphanumeric() || matches!(b, b';' | b'\''))
        .count();
    if n > 32 {
        return None;
    }
    let (code, rest) = line.split_at(n);
    let rest = rest.trim_start();
    let equal = rest.starts_with('=');
    let rest = rest.strip_prefix(['=', ',', '，'])?.trim_start();
    let number = rest
        .split(|c: char| {
            if cfg!(windows) {
                !c.is_ascii_digit()
            } else {
                !digit(c)
            }
        })
        .next()?;
    if !(1..=3).contains(&number.chars().count()) {
        return None;
    }

    let position = decimal(number)? as u16;
    let rest = rest[number.len()..].trim_start();
    let text = if equal {
        rest.strip_prefix([',', '，'])?
    } else {
        rest.strip_prefix('=')?
    }
    .trim_start();
    if !cfg!(windows) && text.contains(['\u{85}', '\u{2028}', '\u{2029}']) {
        return None;
    }
    if text.is_empty()
        || text.starts_with("#$")
        || text.contains('\t')
        || text.encode_utf16().take(201).count() > 200
    {
        return None;
    }
    Some((code, position, text))
}

impl Dictionary {
    pub fn new(table: &str) -> Self {
        let mut best = HashMap::new();
        let mut valid = HashSet::new();
        for line in table.lines() {
            let mut fields = line.split('\t');
            let mut chars = fields.next().unwrap().chars();
            let (Some(c), None, Some(code)) = (chars.next(), chars.next(), fields.next()) else {
                continue;
            };
            if !han(c) {
                continue;
            }

            let code = code.trim_matches(whitespace);
            let weight = fields
                .next()
                .and_then(|s| decimal(s.trim_matches(whitespace)))
                .unwrap_or(0);
            if code.contains(['a', 'e', 'i', 'o', 'u', 'v']) {
                valid.insert(code.to_owned());
            }
            let current = best.entry(c).or_insert((weight, code));
            if weight > current.0 {
                *current = (weight, code);
            }
        }

        let readings = best
            .into_iter()
            .filter(|(_, (_, s))| valid.contains(*s))
            .map(|(c, (_, s))| (c, s.to_owned()))
            .collect();
        Self { readings, valid }
    }

    fn fix(&self, raw: &str) -> Option<&str> {
        let normalized;
        let s =
            if raw.is_ascii() && !raw.contains(':') && !raw.bytes().any(|b| b.is_ascii_uppercase())
            {
                raw
            } else {
                normalized = raw.to_lowercase().replace('ü', "v").replace("u:", "v");
                &normalized
            }
            .trim_end_matches(|c| matches!(c, '0'..='5'));

        if let Some(s) = self.valid.get(s) {
            return Some(s);
        }
        match s {
            "lue" => Some("lve"),
            "nue" => Some("nve"),
            _ => None,
        }
    }

    // 按原顺序先试最长的音节。用显式栈回溯并记住失败的切分点，长行不递归。
    fn split(&self, raw: &str, count: usize) -> Option<Vec<&str>> {
        if raw.len() > count * 18 {
            return None;
        }
        let code = raw.to_lowercase();
        let mut path = Vec::new();
        let mut failed = HashSet::new();
        let mut at = 0;
        let mut width = 6;
        'search: loop {
            let left = count - path.len();
            if left == 0 && at == code.len() {
                return Some(path.into_iter().map(|(_, _, s)| s).collect());
            }

            let rest = &code[at..];
            if left > 0
                && rest.len() >= left
                && rest.len() <= left * 18
                && !failed.contains(&(at, left))
            {
                // 旧解析器的上限为六个 UTF-16 代码单元，拼音字符都在基本平面。
                let mut ends = [0; 6];
                let mut n = 0;
                for (i, c) in rest.char_indices().take(width) {
                    ends[n] = i + c.len_utf8();
                    n += 1;
                }
                for i in (0..n).rev() {
                    let end = ends[i];
                    if let Some(s) = self.fix(&rest[..end]) {
                        path.push((at, i, s));
                        at += end;
                        width = 6;
                        continue 'search;
                    }
                }
            }

            failed.insert((at, left));
            let (prev, next, _) = path.pop()?;
            at = prev;
            width = next;
        }
    }

    fn pinyin(&self, tokens: &[&str], word: &str) -> Option<Vec<&str>> {
        let mut parts = Vec::new();
        let mut has_code = false;
        for &token in tokens {
            let first = token.chars().next().unwrap();
            if (first == '\'' || get_general_category(first).abbreviation().starts_with('L'))
                && token.chars().all(|c| c <= '\u{2e80}')
            {
                has_code = true;
                parts.extend(token.split('\'').filter(|s| !s.is_empty()));
            }
        }

        if !has_code {
            return word
                .chars()
                .map(|c| self.readings.get(&c).map(String::as_str))
                .collect();
        }
        let count = word.chars().count();
        if parts.len() == count {
            parts.into_iter().map(|s| self.fix(s)).collect()
        } else if parts.len() == 1 {
            self.split(parts[0], count)
        } else {
            None
        }
    }

    pub fn convert(&self, state: &mut Session, batch: &str) -> (String, String) {
        let mut words = String::new();
        let mut codes = String::new();
        for raw in batch.split_terminator('\n') {
            let line = if cfg!(windows) {
                raw.trim_start_matches('\u{feff}')
            } else {
                raw.strip_prefix('\u{feff}').unwrap_or(raw)
            }
            .trim_end_matches(whitespace);
            state.lines += 1;
            if line == "---" && state.lines <= 200 {
                state.header = 1;
            } else if line == "..." {
                state.header = 0;
            } else if state.header == 0 && !line.is_empty() && !line.starts_with(['#', ';']) {
                if line.contains('=')
                    && let Some((code, pos, text)) = phrase(line)
                {
                    writeln!(codes, "{}\t{pos}\t0\t{text}", code.to_ascii_lowercase()).unwrap();
                    state.codes += 1;
                    continue;
                }

                let line = if cfg!(windows) {
                    line
                } else {
                    line.trim_start_matches(whitespace)
                };
                let tokens: Vec<_> = line.split(separator).filter(|s| !s.is_empty()).collect();
                let Some(&word) = tokens.iter().find(|t| t.chars().all(han)) else {
                    continue;
                };
                if let Some(syllables) = self.pinyin(&tokens, word) {
                    writeln!(words, "{word}\t{}", syllables.join(" ")).unwrap();
                    state.words += 1;
                } else if let Some((code, weight)) = table_code(&tokens) {
                    // 同一行的候选共用原始权重，避免把长数字复制到每个候选上。
                    write!(codes, "{code}\t0\t{weight}").unwrap();
                    for text in tokens.iter().filter(|t| t.chars().all(han)) {
                        codes.push('\t');
                        codes.push_str(text);
                        state.codes += 1;
                    }
                    codes.push('\n');
                } else {
                    state.bad += 1;
                }
            }
        }

        (words, codes)
    }
}

// 权重保留原始数字，由宿主按原有浮点规则读写 .codes。
fn table_code<'a>(tokens: &[&'a str]) -> Option<(String, &'a str)> {
    let mut codes = tokens
        .iter()
        .filter(|t| t.len() <= 8 && t.bytes().all(|b| b.is_ascii_alphabetic() || b == b';'));
    let code = codes.next()?.to_ascii_lowercase();
    if codes.next().is_some() {
        return None;
    }

    let mut weight = "0";
    for &t in tokens {
        if digit(t.chars().next()?) {
            weight = t;
        } else if !t.chars().any(digit)
            && !t.chars().all(han)
            && !t.eq_ignore_ascii_case(&code)
            && (cfg!(windows) || t.to_lowercase() != code)
        {
            return None;
        }
    }
    Some((code, weight))
}

#[cfg(test)]
mod tests {
    use super::*;

    const TABLE: &str = include_str!("../../testdata/user_dict/characters.tsv");

    #[test]
    fn shared_import_in_different_batches() {
        let dict = Dictionary::new(TABLE);
        let lines: Vec<_> = include_str!("../../testdata/user_dict/import.txt")
            .split_inclusive('\n')
            .collect();
        for n in [1, 2, 7, 100] {
            let mut session = Session::default();
            let mut words = String::new();
            let mut codes = String::new();
            for group in lines.chunks(n) {
                let (w, c) = dict.convert(&mut session, &group.concat());
                words.push_str(&w);
                codes.push_str(&c);
            }
            assert_eq!(words, include_str!("../../testdata/user_dict/words.tsv"));
            assert_eq!(codes, include_str!("../../testdata/user_dict/grouped.tsv"));
            assert_eq!((session.words, session.codes, session.bad), (12, 6, 1));
        }
    }

    #[test]
    fn multi_candidate_weight_is_written_once() {
        let dict = Dictionary::new(TABLE);
        let mut state = Session::default();
        let weight = format!("{}1", "0".repeat(512));
        let input = format!("xifk {}{weight}\n", "西 先 ".repeat(256));
        let (_, codes) = dict.convert(&mut state, &input);

        assert_eq!(state.codes, 512);
        assert_eq!(codes.len(), input.len() + 2);
        assert_eq!(
            codes,
            format!("xifk\t0\t{weight}{}\n", "\t西\t先".repeat(256))
        );
    }

    #[test]
    fn readings_and_longest_successful_split() {
        let dict = Dictionary::new(&format!("{TABLE}\n啊\ta\n乃\tna\n西\txia\n呢\tne"));
        let mut session = Session::default();
        let (words, codes) = dict.convert(
            &mut session,
            "好\n好 hu\n嗯\n西安 xiana\n西安 xian\n绿 LU:4\n略 LUE\n",
        );
        assert_eq!(
            words,
            "好\thao\n好\thu\n西安\txian a\n西安\txi an\n绿\tlv\n略\tlve\n"
        );
        assert!(codes.is_empty());
        assert_eq!(session.bad, 1);
    }

    #[test]
    fn yaml_line_limit_and_empty_batches() {
        let dict = Dictionary::new(TABLE);
        for before in [199, 200] {
            let mut state = Session::default();
            dict.convert(&mut state, &"\n".repeat(before));
            dict.convert(&mut state, "\u{feff}---\n");
            dict.convert(&mut state, "");
            let (words, _) = dict.convert(&mut state, "你好\n...\n你好\n");
            assert_eq!(state.lines, before as u32 + 4);
            assert_eq!(
                words,
                "你好\tni hao\n".repeat(if before == 199 { 1 } else { 2 })
            );
        }
    }

    #[test]
    fn phrase_utf16_limit_and_syntax() {
        let emoji = "🙂".repeat(100);
        let line = format!(" F'1; ， 003 = {emoji}");
        assert_eq!(phrase(&line), Some(("F'1;", 3, emoji.as_str())));
        assert!(phrase(&(line + "字")).is_none());
        for bad in [
            "x=1,#$datetime",
            "x=1,a\tb",
            "x=0000,abc",
            "1=1,abc",
            "x,1,abc",
            "x=1, ",
        ] {
            assert!(phrase(bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn long_input_does_not_recurse() {
        let dict = Dictionary::new(TABLE);
        let count = 20_000;
        assert_eq!(dict.split(&"ni".repeat(count), count).unwrap().len(), count);
        assert!(dict.split(&"ni".repeat(count), 2).is_none());
        assert!(dict.split(&("ni".repeat(count) + "x"), count).is_none());
    }

    #[test]
    fn platform_specific_tokens() {
        let dict = Dictionary::new(TABLE);
        let mut session = Session::default();
        let (words, _) = dict.convert(
            &mut session,
            "你好\u{3000}ni\u{a0}hao\n你\u{2003}ni\n⼀ ni\n\u{feff}\u{feff}你\n",
        );
        let expected = if cfg!(windows) {
            "你好\tni hao\n你\tni\n"
        } else {
            "你好\tni hao\n你\tni\n⼀\tni\n"
        };
        assert_eq!(words, expected);
        assert_eq!(decimal("２"), if cfg!(windows) { None } else { Some(2) });
    }
}
