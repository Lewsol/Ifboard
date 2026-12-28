using System.Text;

namespace IfboardWin.Services;

/// <summary>皮肤文件读不懂时的提示，文字直接给用户看</summary>
public sealed class SkinFormatException(string message) : Exception(message);

/// <summary>
/// 只为读小狼毫皮肤写的小 YAML 解析器：块映射、列表、流式 { } [ ]、引号、注释、| 和 > 文本块。
/// 结果是 string / Dictionary&lt;string, object?&gt; / List&lt;object?&gt; / null；重复的键以后写的为准。
/// </summary>
public static class MiniYaml
{
    private const int MaxDepth = 32;

    public static object? Parse(string text)
    {
        var p = new Parser(text);
        return p.ParseDocument();
    }

    private sealed class Parser
    {
        private readonly string[] _lines;
        private int _i;

        public Parser(string text)
        {
            _lines = text.TrimStart('\uFEFF').Replace("\r\n", "\n").Replace('\r', '\n').Split('\n');
        }

        private Exception Error(string what, int? line = null) =>
            new SkinFormatException($"第 {(line ?? _i) + 1} 行{what}，这个文件可能不完整或被改坏了。");

        public object? ParseDocument()
        {
            if (!NextContent()) return null;
            var value = ParseBlock(Indent(), 0);
            if (NextContent()) throw Error("的缩进不对");
            return value;
        }

        /// <summary>走到下一行有内容的地方；到结尾或文档分隔符返回 false</summary>
        private bool NextContent()
        {
            for (; _i < _lines.Length; _i++)
            {
                var t = _lines[_i].Trim();
                if (t.Length == 0 || t[0] == '#' || _lines[_i][0] == '%') continue;
                if (t == "---") continue;
                if (t == "...") { _i = _lines.Length; return false; }
                return true;
            }
            return false;
        }

        private int Indent()
        {
            var line = _lines[_i];
            var n = 0;
            while (n < line.Length && line[n] == ' ') n++;
            if (n < line.Length && line[n] == '\t') throw Error("用了 Tab 缩进");
            return n;
        }

        private static bool IsDash(string s) => s == "-" || s.StartsWith("- ", StringComparison.Ordinal);

        private object? ParseBlock(int indent, int depth)
        {
            if (depth > MaxDepth) throw Error("嵌套得太深");
            var first = _lines[_i][indent..];
            if (IsDash(first)) return ParseList(indent, depth);
            if (first[0] is '{' or '[' || FindKeyEnd(first) < 0) return ParseValue(first, indent - 1, depth);
            return ParseMap(indent, depth);
        }

        private List<object?> ParseList(int indent, int depth)
        {
            var list = new List<object?>();
            while (NextContent())
            {
                var n = Indent();
                if (n < indent) break;
                var body = _lines[_i][n..];
                if (n > indent) throw Error("的缩进不对");
                if (!IsDash(body)) break;
                var rest = body.Length > 1 ? body[1..] : "";
                var inner = rest.TrimStart(' ');
                if (StripComment(inner).Length == 0)
                {
                    _i++;
                    list.Add(NextContent() && Indent() > indent ? ParseBlock(Indent(), depth + 1) : null);
                }
                else if (inner[0] is not ('{' or '[' or '"' or '\'') && FindKeyEnd(inner) >= 0 || IsDash(inner))
                {
                    // 「- 键: 值」：把「- 」换成空格，当成更深一层的映射来读
                    var at = indent + 1 + (rest.Length - inner.Length);
                    _lines[_i] = new string(' ', at) + inner;
                    list.Add(ParseBlock(at, depth + 1));
                }
                else list.Add(ParseValue(inner, indent, depth + 1));
            }
            return list;
        }

        private Dictionary<string, object?> ParseMap(int indent, int depth)
        {
            var map = new Dictionary<string, object?>(StringComparer.Ordinal);
            while (NextContent())
            {
                var n = Indent();
                if (n < indent) break;
                if (n > indent) throw Error("的缩进不对");
                var body = _lines[_i][n..];
                if (IsDash(body)) break;
                var end = FindKeyEnd(body);
                if (end < 0) throw Error("少了冒号");
                var key = Unquote(body[..end].Trim());
                var rest = body[(end + 1)..].Trim();
                if (StripComment(rest).Length == 0)
                {
                    _i++;
                    if (!NextContent()) map[key] = null;
                    else
                    {
                        var next = Indent();
                        map[key] = next > indent || next == indent && IsDash(_lines[_i][next..]) ? ParseBlock(next, depth + 1) : null;
                    }
                }
                else map[key] = ParseValue(rest, indent, depth + 1);
            }
            return map;
        }

        /// <summary>键结束处的冒号位置；没有返回 -1</summary>
        private static int FindKeyEnd(string s)
        {
            char quote = '\0';
            for (var k = 0; k < s.Length; k++)
            {
                var c = s[k];
                if (quote != '\0')
                {
                    if (c == '\\' && quote == '"') k++;
                    else if (c == quote) quote = '\0';
                }
                else if (k == 0 && c is '"' or '\'') quote = c;
                else if (c == '#' && k > 0 && s[k - 1] == ' ') return -1;
                else if (c == ':' && (k + 1 == s.Length || s[k + 1] is ' ' or '\t')) return k;
            }
            return -1;
        }

        private static string StripComment(string s)
        {
            if (s.StartsWith('#')) return "";
            for (var k = 1; k < s.Length; k++)
                if (s[k] == '#' && s[k - 1] is ' ' or '\t') return s[..k].TrimEnd();
            return s.TrimEnd();
        }

        /// <summary>读当前行里从 s 开始的值，读完停在下一行</summary>
        private object? ParseValue(string s, int parentIndent, int depth)
        {
            // 锚点和标签对皮肤没有意义，去掉就好
            while (s.Length > 0 && s[0] is '&' or '!')
            {
                var sp = s.IndexOf(' ');
                s = sp < 0 ? "" : s[(sp + 1)..].TrimStart();
            }
            if (s.Length == 0) { _i++; return null; }
            if (s[0] is '|' or '>') return ReadTextBlock(s[0] == '>', parentIndent);
            if (s[0] is '{' or '[' or '"' or '\'')
            {
                var start = _i;
                var flow = new Flow(s, () => ++_i < _lines.Length ? _lines[_i] : null, () => Error("的括号或引号没有配对", start), depth);
                var v = flow.ReadAll();
                _i++;
                return v;
            }
            var sb = new StringBuilder(StripComment(s));
            _i++;
            // 换行续写的普通文字
            while (_i < _lines.Length)
            {
                var t = _lines[_i].Trim();
                if (t.Length == 0 || t[0] == '#') break;
                if (Indent() <= parentIndent || t is "---" or "...") break;
                if (IsDash(t) || FindKeyEnd(t) >= 0) throw Error("的缩进不对");
                sb.Append(' ').Append(StripComment(t));
                _i++;
            }
            return Plain(sb.ToString());
        }

        private string ReadTextBlock(bool fold, int parentIndent)
        {
            var sb = new StringBuilder();
            _i++;
            var own = -1;
            for (; _i < _lines.Length; _i++)
            {
                var line = _lines[_i];
                if (line.Trim().Length == 0) { sb.Append('\n'); continue; }
                var n = line.Length - line.TrimStart(' ').Length;
                if (n <= parentIndent) break;
                if (own < 0) own = n;
                sb.Append(line[Math.Min(own, n)..]).Append(fold ? ' ' : '\n');
            }
            return sb.ToString().TrimEnd('\n', ' ');
        }
    }

    private static object? Plain(string s) => s is "" or "~" or "null" or "Null" or "NULL" ? null : s;

    private static string Unquote(string s) =>
        s.Length >= 2 && s[0] is '"' or '\'' && s[^1] == s[0]
            ? (string)new Flow(s, () => null, () => new SkinFormatException("引号没有配对。"), 0).ReadAll()!
            : s;

    /// <summary>{ } [ ] 和引号里的内容，可以跨行</summary>
    private sealed class Flow(string text, Func<string?> nextLine, Func<Exception> error, int depth)
    {
        private string _s = text;
        private int _p;

        public object? ReadAll()
        {
            var v = Value(depth);
            var rest = _s[_p..].Trim();
            if (rest.Length > 0 && rest[0] != '#') throw error();
            return v;
        }

        private void More()
        {
            _s = nextLine() ?? throw error();
            _p = 0;
        }

        private void Skip()
        {
            while (true)
            {
                while (_p < _s.Length && _s[_p] is ' ' or '\t') _p++;
                if (_p < _s.Length && !(_s[_p] == '#' && (_p == 0 || _s[_p - 1] is ' ' or '\t'))) return;
                More();
            }
        }

        private object? Value(int d)
        {
            if (d > MaxDepth) throw error();
            Skip();
            switch (_s[_p])
            {
                case '"' or '\'':
                    return Quoted();
                case '{':
                {
                    _p++;
                    var map = new Dictionary<string, object?>(StringComparer.Ordinal);
                    while (true)
                    {
                        Skip();
                        if (_s[_p] == '}') { _p++; return map; }
                        if (_s[_p] == ',') { _p++; continue; }
                        var key = _s[_p] is '"' or '\'' ? Quoted() : Word(true);
                        Skip();
                        object? v = null;
                        if (_s[_p] == ':') { _p++; Skip(); if (_s[_p] is not (',' or '}')) v = Value(d + 1); }
                        map[key] = v;
                        Skip();
                        if (_s[_p] is not (',' or '}')) throw error();
                    }
                }
                case '[':
                {
                    _p++;
                    var list = new List<object?>();
                    while (true)
                    {
                        Skip();
                        if (_s[_p] == ']') { _p++; return list; }
                        if (_s[_p] == ',') { _p++; continue; }
                        list.Add(Value(d + 1));
                        Skip();
                        if (_s[_p] is not (',' or ']')) throw error();
                    }
                }
                default:
                    return Plain(Word(false));
            }
        }

        private string Word(bool isKey)
        {
            var from = _p;
            while (_p < _s.Length && _s[_p] is not (',' or '}' or ']' or '{' or '[') &&
                   !(_s[_p] == '#' && _p > 0 && _s[_p - 1] == ' ') &&
                   !(isKey && _s[_p] == ':' && (_p + 1 == _s.Length || _s[_p + 1] is ' ' or '\t'))) _p++;
            if (_p == from) throw error();
            return _s[from.._p].Trim();
        }

        private string Quoted()
        {
            var q = _s[_p++];
            var sb = new StringBuilder();
            while (true)
            {
                if (_p >= _s.Length)
                {
                    More();
                    _s = _s.TrimStart();
                    sb.Append(' ');
                    continue;
                }
                var c = _s[_p++];
                if (c == q)
                {
                    if (q == '\'' && _p < _s.Length && _s[_p] == '\'') { sb.Append('\''); _p++; continue; }
                    return sb.ToString();
                }
                if (c != '\\' || q == '\'') { sb.Append(c); continue; }
                if (_p >= _s.Length) continue;
                c = _s[_p++];
                var hex = c switch { 'x' => 2, 'u' => 4, 'U' => 8, _ => 0 };
                if (hex > 0)
                {
                    if (_p + hex > _s.Length ||
                        !int.TryParse(_s.AsSpan(_p, hex), System.Globalization.NumberStyles.HexNumber, null, out var code) ||
                        !Rune.IsValid(code)) throw error();
                    sb.Append(new Rune(code).ToString());
                    _p += hex;
                }
                else sb.Append(c switch { 'n' => '\n', 't' => '\t', 'r' => '\r', '0' => '\0', _ => c });
            }
        }
    }
}
