// SPDX-License-Identifier: LGPL-2.1-or-later
use std::collections::HashSet;
use std::fmt::Write;

struct Entry<'a> {
    code: &'a str,
    position: i32,
    weight: f64,
    text: &'a str,
}

fn parse(line: &str) -> Option<Entry<'_>> {
    let mut fields = line.splitn(4, '\t');
    let code = fields.next()?;
    let position = fields.next()?;
    // Windows 的 int.TryParse 接受位置两侧的空白，Kotlin 的 toIntOrNull 不接受。
    #[cfg(windows)]
    let position = position.trim_ascii();
    let raw = fields.next()?.trim_ascii();
    let text = fields.next()?;
    let position = position.parse().ok()?;

    // 两端都不接受 inf 缩写。Kotlin 支持浮点后缀，特殊值区分大小写。
    let unsigned = raw.trim_start_matches(['+', '-']);
    let mut weight: f64 = if unsigned.starts_with(['i', 'I', 'n', 'N']) {
        if matches!(unsigned, "NaN" | "Infinity")
            || cfg!(windows) && !unsigned.eq_ignore_ascii_case("inf")
        {
            raw.parse().unwrap_or(0.0)
        } else {
            0.0
        }
    } else {
        #[cfg(not(windows))]
        let raw = raw.strip_suffix(['f', 'F', 'd', 'D']).unwrap_or(raw);
        raw.parse().unwrap_or(0.0)
    };

    // total_cmp 将负 NaN 排在所有数字之前，正 NaN 排在之后。
    // .NET 的 NaN 最小且正负零相等，JVM 的 NaN 最大且区分正负零。
    if weight.is_nan() {
        weight = if cfg!(windows) { -f64::NAN } else { f64::NAN };
    } else if cfg!(windows) && weight == 0.0 {
        weight = 0.0;
    }

    Some(Entry {
        code,
        position,
        weight,
        text,
    })
}

pub fn build(input: &str, place: &str) -> (usize, String) {
    let mut entries: Vec<_> = input.split(['\r', '\n']).filter_map(parse).collect();
    let count = entries.len();
    if count == 0 {
        return (0, String::new());
    }

    // 排序键相同的条目沿用文件顺序。位置 0 只在排序时视为 2。
    let rank = |p| if p == 0 { 2 } else { p };
    entries.sort_by(|a, b| {
        a.code
            .cmp(b.code)
            .then_with(|| rank(a.position).cmp(&rank(b.position)))
            .then_with(|| b.weight.total_cmp(&a.weight))
    });

    let mut output = format!("#\t{place}\n");
    let mut seen = HashSet::new();
    let mut previous = "";
    for entry in entries {
        if entry.code != previous {
            seen.clear();
            previous = entry.code;
        }
        if seen.insert(entry.text) {
            writeln!(output, "{}\t{}\t{}", entry.code, entry.position, entry.text).unwrap();
        }
    }

    (count, output)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::Path;

    #[test]
    fn platform_numbers() {
        let input = include_str!("../../testdata/user_dict/numbers.codes");
        let expected = if cfg!(windows) {
            (8, include_str!("../../testdata/user_dict/windows.txt"))
        } else {
            (7, include_str!("../../testdata/user_dict/android.txt"))
        };
        let (count, table) = build(input, "auto");
        assert_eq!((count, table.as_str()), expected);
    }

    #[test]
    fn shared_tables() {
        let root = Path::new("../testdata/user_dict");
        for row in include_str!("../../testdata/user_dict/cases.tsv")
            .lines()
            .skip(1)
        {
            let fields: Vec<_> = row.split('\t').collect();
            let input = fields[3]
                .split(',')
                .map(|file| fs::read_to_string(root.join(file)).unwrap())
                .collect::<Vec<_>>()
                .join("\n");
            let (count, table) = build(&input, fields[0]);

            assert_eq!(count, fields[1].parse::<usize>().unwrap(), "{row}");
            if fields[2] == "-" {
                assert!(table.is_empty());
            } else {
                assert_eq!(
                    table.as_bytes(),
                    fs::read(root.join(fields[2])).unwrap(),
                    "{row}"
                );
            }
        }
    }
}
