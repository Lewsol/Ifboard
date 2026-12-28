using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32;

namespace IfboardWin.Services;

/// <summary>皮肤用到的字体：读字体文件里的名字、看这台电脑装没装、只给当前用户安装</summary>
public static class FontFiles
{
    /// <summary>Families：这个文件对应的所有家族名（各语言、旧式和新式都算）</summary>
    public sealed record FontInfo(IReadOnlyList<string> Families, string FullName, int Weight, bool Italic, bool OpenTypeCff);

    public static bool IsFontName(string name) =>
        Path.GetExtension(name).ToLowerInvariant() is ".ttf" or ".otf" or ".ttc";

    // ---------------------------------------------------------------- 字体文件里的名字

    /// <summary>读不懂就返回 null（不是字体，或者文件坏了）</summary>
    public static FontInfo? ReadInfo(byte[] d)
    {
        try
        {
            var head = 0;
            var tag = U32(d, 0);
            if (tag == 0x74746366) { head = (int)U32(d, 12); tag = U32(d, head); } // ttcf：看第一个
            if (tag is not (0x00010000 or 0x4F54544F or 0x74727565)) return null;
            int name = 0, os2 = 0, count = U16(d, head + 4);
            for (var i = 0; i < count; i++)
            {
                var rec = head + 12 + i * 16;
                var t = U32(d, rec);
                if (t == 0x6E616D65) name = checked((int)U32(d, rec + 8));
                else if (t == 0x4F532F32) os2 = checked((int)U32(d, rec + 8));
            }
            if (name == 0) return null;
            var families = new List<string>();
            var full = "";
            int n = U16(d, name + 2), store = name + U16(d, name + 4);
            for (var i = 0; i < n; i++)
            {
                var rec = name + 6 + i * 12;
                int platform = U16(d, rec), id = U16(d, rec + 6), len = U16(d, rec + 8), at = store + U16(d, rec + 10);
                if (id is not (1 or 4 or 16 or 21) || at + len > d.Length) continue;
                var text = platform is 0 or 3 ? Encoding.BigEndianUnicode.GetString(d, at, len)
                    : platform == 1 && U16(d, rec + 2) == 0 ? Encoding.Latin1.GetString(d, at, len) : "";
                text = SkinImport.CleanText(text, 80);
                if (text.Length == 0) continue;
                if (id == 4) { if (full.Length == 0 || platform == 3 && U16(d, rec + 4) == 0x409) full = text; }
                else if (!families.Contains(text, StringComparer.OrdinalIgnoreCase)) families.Add(text);
            }
            if (families.Count == 0) return null;
            var weight = os2 > 0 ? U16(d, os2 + 4) : 400;
            var italic = os2 > 0 && (U16(d, os2 + 62) & 1) != 0;
            return new FontInfo(families, full.Length > 0 ? full : families[0], weight is > 0 and <= 1000 ? weight : 400, italic, tag == 0x4F54544F);
        }
        catch (Exception ex) when (ex is IndexOutOfRangeException or ArgumentException or OverflowException)
        {
            return null;
        }
    }

    private static int U16(byte[] d, int p) => d[p] << 8 | d[p + 1];
    private static uint U32(byte[] d, int p) => (uint)(d[p] << 24 | d[p + 1] << 16 | d[p + 2] << 8 | d[p + 3]);

    // ---------------------------------------------------------------- 名字对得上吗

    private static readonly string[] StyleWords =
    [
        "condensed", "semicondensed", "extracondensed", "narrow", "expanded", "regular", "normal", "book", "light",
        "thin", "ultralight", "extralight", "medium", "semibold", "demibold", "bold", "heavy", "black"
    ];

    /// <summary>「D-DIN」和「D-DIN Condensed」算同一种：只多了宽窄、粗细的字眼</summary>
    public static bool SameFamily(string wanted, string actual)
    {
        static string Core(string s)
        {
            var words = s.Trim().Split(' ', StringSplitOptions.RemoveEmptyEntries).ToList();
            while (words.Count > 1 && StyleWords.Contains(words[^1].ToLowerInvariant())) words.RemoveAt(words.Count - 1);
            return string.Join(' ', words);
        }
        return string.Equals(wanted.Trim(), actual.Trim(), StringComparison.OrdinalIgnoreCase)
               || string.Equals(Core(wanted), Core(actual), StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>拆开「PingFang SC:bold, Segoe UI:30:39」：家族名，加上要的粗细（没写是 null）</summary>
    public static IEnumerable<(string Family, int? Weight)> ParseFaces(string? faces)
    {
        foreach (var part in (faces ?? "").Split(','))
        {
            var bits = part.Split(':');
            var family = bits[0].Trim();
            if (family.Length == 0) continue;
            int? weight = null;
            foreach (var b in bits.Skip(1))
                weight ??= b.Trim().ToLowerInvariant().Replace("ultra_", "extra_").Replace("demi_", "semi_") switch
                {
                    "thin" => 100, "extra_light" => 200, "light" => 300, "semi_light" => 350, "medium" => 500,
                    "semi_bold" => 600, "bold" => 700, "extra_bold" => 800, "black" or "heavy" or "extra_black" => 900, _ => null
                };
            yield return (family, weight);
        }
    }

    // ---------------------------------------------------------------- 这台电脑装了哪些

    /// <summary>所有已装字体的家族名。直接问 DirectWrite，和候选窗用的是同一份名单；问不到时返回空</summary>
    public static HashSet<string> InstalledFamilies()
    {
        var names = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            foreach (var f in new System.Drawing.Text.InstalledFontCollection().Families) names.Add(f.Name);
        }
        catch { }
        try { ReadDirectWrite(names); } catch { }
        return names;
    }

    [DllImport("dwrite.dll")]
    private static extern int DWriteCreateFactory(int type, in Guid iid, [MarshalAs(UnmanagedType.Interface)] out IDWriteFactory factory);

    [ComImport, Guid("b859ee5a-d838-4b5b-a2e8-1adc7d93db48"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IDWriteFactory
    {
        void GetSystemFontCollection(out IDWriteFontCollection fonts, [MarshalAs(UnmanagedType.Bool)] bool checkForUpdates);
    }

    [ComImport, Guid("a84cee02-3eea-4eee-a827-87c1a02a0fcc"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IDWriteFontCollection
    {
        [PreserveSig] uint GetFontFamilyCount();
        void GetFontFamily(uint index, out IDWriteFontFamily family);
    }

    [ComImport, Guid("da20d8ef-812a-4c43-9802-62ec4abd7add"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IDWriteFontFamily
    {
        void GetFontCollection(out IntPtr collection);
        [PreserveSig] uint GetFontCount();
        void GetFont(uint index, out IntPtr font);
        void GetFamilyNames(out IDWriteLocalizedStrings names);
    }

    [ComImport, Guid("08256209-099a-4b34-b86d-c22b110e7771"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IDWriteLocalizedStrings
    {
        [PreserveSig] uint GetCount();
        void FindLocaleName([MarshalAs(UnmanagedType.LPWStr)] string name, out uint index, [MarshalAs(UnmanagedType.Bool)] out bool exists);
        void GetLocaleNameLength(uint index, out uint length);
        void GetLocaleName(uint index, [Out, MarshalAs(UnmanagedType.LPArray)] char[] name, uint size);
        void GetStringLength(uint index, out uint length);
        void GetString(uint index, [Out, MarshalAs(UnmanagedType.LPArray)] char[] text, uint size);
    }

    private static void ReadDirectWrite(HashSet<string> into)
    {
        Marshal.ThrowExceptionForHR(DWriteCreateFactory(0, typeof(IDWriteFactory).GUID, out var factory));
        factory.GetSystemFontCollection(out var fonts, true);
        var count = fonts.GetFontFamilyCount();
        for (uint i = 0; i < count; i++)
        {
            fonts.GetFontFamily(i, out var family);
            family.GetFamilyNames(out var names);
            for (uint k = 0, n = names.GetCount(); k < n; k++)
            {
                names.GetStringLength(k, out var len);
                var buf = new char[len + 1];
                names.GetString(k, buf, len + 1);
                into.Add(new string(buf, 0, (int)len));
            }
            Marshal.ReleaseComObject(names);
            Marshal.ReleaseComObject(family);
        }
        Marshal.ReleaseComObject(fonts);
        Marshal.ReleaseComObject(factory);
    }

    // ---------------------------------------------------------------- 只给当前用户安装

    private const string FontsKey = @"Software\Microsoft\Windows NT\CurrentVersion\Fonts";

    [DllImport("gdi32.dll", CharSet = CharSet.Unicode)]
    private static extern int AddFontResourceW(string path);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr SendMessageTimeoutW(IntPtr hwnd, uint msg, IntPtr w, IntPtr l, uint flags, uint timeout, out IntPtr result);

    /// <summary>装一个字体文件；文件名由字体自己的名字生成，不用压缩包里的</summary>
    public static void InstallForCurrentUser(byte[] data, FontInfo info)
    {
        var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Microsoft", "Windows", "Fonts");
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, FileNameFor(info));
        if (!File.Exists(path) || !File.ReadAllBytes(path).AsSpan().SequenceEqual(data))
        {
            if (File.Exists(path)) path = Path.Combine(dir, Path.GetFileNameWithoutExtension(path) + "-" + Guid.NewGuid().ToString("N")[..6] + Path.GetExtension(path));
            File.WriteAllBytes(path, data);
        }
        using (var key = Registry.CurrentUser.CreateSubKey(FontsKey))
            key.SetValue($"{info.FullName} ({(info.OpenTypeCff ? "OpenType" : "TrueType")})", path);
        if (AddFontResourceW(path) == 0) throw new InvalidOperationException($"Windows 没有接受字体「{info.FullName}」。");
    }

    /// <summary>告诉开着的程序字体变了（装完一批后调一次）</summary>
    public static void NotifyFontsChanged() =>
        SendMessageTimeoutW(0xFFFF, 0x001D, 0, 0, 0x0002, 1000, out _);

    internal static string FileNameFor(FontInfo info)
    {
        var safe = new string(info.FullName.Select(c => char.IsLetterOrDigit(c) || c is '-' or ' ' ? c : '_').ToArray()).Trim();
        return "Ifboard-" + (safe.Length > 60 ? safe[..60] : safe) + (info.OpenTypeCff ? ".otf" : ".ttf");
    }
}
