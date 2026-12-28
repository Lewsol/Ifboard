using System.Globalization;
using System.Text;
using System.Windows.Media;
using IfboardWin.Models;

namespace IfboardWin.Services;

/// <summary>
/// 导入的皮肤怎么和控制中心里的选项一起生效：
/// 皮肤自己写了字号 / 圆角 / 间距，就用皮肤的，用户再改就记在这个皮肤上；皮肤没写的，用控制中心里原来的。
/// </summary>
public static class SkinStyle
{
    public const string LightId = "ifb_skin_light";
    public const string DarkId = "ifb_skin_dark";
    public const string FallbackFont = "Microsoft YaHei";

    public static ImportedSkin? Active(AppSettings s) =>
        string.IsNullOrEmpty(s.SkinId) ? null : s.Skins?.FirstOrDefault(k => k.Id == s.SkinId);

    public static int? OwnInt(ImportedSkin? skin, string key) =>
        skin?.Style.GetValueOrDefault(key) is { } v && int.TryParse(SkinImport.CleanStyle(key, v), out var n) ? n : null;

    public static bool OwnsFont(ImportedSkin? skin) => OwnInt(skin, "font_point") != null;
    public static bool OwnsCorner(ImportedSkin? skin) => OwnInt(skin, "layout/corner_radius") != null;
    public static bool OwnsSpacing(ImportedSkin? skin) => skin != null && SkinImport.SpacingKeys.Any(k => OwnInt(skin, k) != null);

    public static int FontPoint(AppSettings s, ImportedSkin? skin) =>
        OwnInt(skin, "font_point") is { } own ? Math.Clamp(skin!.FontPoint ?? own, 6, 48) : s.FontPoint;

    public static int Corner(AppSettings s, ImportedSkin? skin) =>
        OwnInt(skin, "layout/corner_radius") is { } own ? Math.Clamp(skin!.CornerRadius ?? own, 0, 60) : s.CornerRadius;

    /// <summary>null = 用皮肤自己的间距</summary>
    public static LayoutDensity? Density(AppSettings s, ImportedSkin? skin) => OwnsSpacing(skin) ? skin!.Density : s.Density;

    public static int FontMax(ImportedSkin? skin) => Math.Max(18, OwnInt(skin, "font_point") ?? 0);
    public static int FontMin(ImportedSkin? skin) => Math.Min(10, OwnInt(skin, "font_point") ?? 10);
    public static int CornerMax(ImportedSkin? skin) => Math.Max(14, OwnInt(skin, "layout/corner_radius") ?? 0);

    /// <summary>界面上的值写回设置：皮肤自己有的记在皮肤上（和皮肤原来一样就清空），没有的记在通用设置里</summary>
    public static void Store(AppSettings s, ImportedSkin? skin, int font, int corner, LayoutDensity? density)
    {
        if (OwnInt(skin, "font_point") is { } f) skin!.FontPoint = font == f ? null : font;
        else s.FontPoint = Math.Clamp(font, 10, 18);
        if (OwnInt(skin, "layout/corner_radius") is { } c) skin!.CornerRadius = corner == c ? null : corner;
        else s.CornerRadius = Math.Clamp(corner, 0, 14);
        if (OwnsSpacing(skin)) skin!.Density = density;
        else if (density != null) s.Density = density.Value;
    }

    public static bool Changed(ImportedSkin? skin) => skin is { } k && (k.FontPoint != null || k.CornerRadius != null || k.Density != null);

    /// <summary>「间距」两档各是多少（内置皮肤和导入皮肤共用）</summary>
    public static Dictionary<string, string> Spacing(LayoutDensity density)
    {
        var compact = density == LayoutDensity.Compact;
        return new Dictionary<string, string>
        {
            ["layout/margin_x"] = compact ? "8" : "10",
            ["layout/margin_y"] = compact ? "4" : "7",
            ["layout/spacing"] = compact ? "8" : "11",
            ["layout/candidate_spacing"] = compact ? "14" : "18",
            ["layout/hilite_spacing"] = "4",
            ["layout/hilite_padding"] = compact ? "4" : "6",
            ["layout/hilite_padding_x"] = compact ? "7" : "9",
            ["layout/hilite_padding_y"] = compact ? "2" : "4"
        };
    }

    /// <summary>最终写进 weasel.custom.yaml 的排版（键不带 style/ 前缀，按写入顺序）</summary>
    public static List<KeyValuePair<string, string>> Resolve(AppSettings s, ImportedSkin? skin)
    {
        var own = new Dictionary<string, string>();
        if (skin != null)
            foreach (var (k, v) in skin.Style)
                if (SkinImport.CleanStyle(k, v) is { } ok) own[k] = ok;

        var res = new List<KeyValuePair<string, string>>();
        void Set(string k, object v)
        {
            own.Remove(k);
            res.Add(new(k, v as string ?? Convert.ToString(v, CultureInfo.InvariantCulture)!));
        }
        void SetOr(string k, object fallback) => Set(k, own.TryGetValue(k, out var v) ? v : fallback);

        if (!own.ContainsKey("layout/type")) SetOr("horizontal", "true");
        SetOr("inline_preedit", "true");

        // 自己选了字体就都用它（编号和注释也是），没选才用皮肤写的
        var picked = PickedFont(s);
        foreach (var k in SkinImport.FontKeys)
            if (picked != null) Set(k, WithFallbackFont(picked));
            else if (own.TryGetValue(k, out var faces)) Set(k, WithFallbackFont(faces));

        var font = FontPoint(s, skin);
        Set("font_point", font);
        foreach (var k in new[] { "label_font_point", "comment_font_point" })
        {
            // 编号和注释跟着候选字一起变大变小；皮肤写 0（不显示）时保持 0
            if (OwnInt(skin, k) is { } small)
                Set(k, small == 0 ? 0 : Math.Max(6, small + font - (OwnInt(skin, "font_point") ?? font)));
            else Set(k, Math.Max(Math.Min(9, font), font - 1));
        }

        var density = Density(s, skin);
        if (density != null)
        {
            SetOr("layout/border_width", 1);
            foreach (var (k, v) in Spacing(density.Value)) Set(k, v);
        }

        var corner = Corner(s, skin);
        Set("layout/corner_radius", corner);
        if (OwnInt(skin, "layout/round_corner") is { } round && OwnInt(skin, "layout/corner_radius") is { } outer)
            Set("layout/round_corner", corner == outer || outer == 0 ? round : (int)Math.Round((double)round * corner / outer));
        else SetOr("layout/round_corner", Math.Max(2, corner - 2));

        foreach (var (k, v) in own) res.Add(new(k, v));
        return res;
    }

    private static string WithFallbackFont(string faces) =>
        FontFiles.ParseFaces(faces).Any(f => f.Family.Equals(FallbackFont, StringComparison.OrdinalIgnoreCase)) ? faces : faces + ", " + FallbackFont;

    // ---------------------------------------------------------------- 字体

    /// <summary>用户自己选的候选字体；没选或写得不对时是 null</summary>
    public static string? PickedFont(AppSettings s) =>
        s.CandidateFont?.Trim() is { Length: > 0 } f && FontFiles.UsableName(f) ? f : null;

    /// <summary>这个皮肤要用、这台电脑又没有的字体（微软雅黑排在它前面的不算，根本轮不到它）</summary>
    public static List<string> MissingFonts(ImportedSkin skin, IReadOnlyCollection<string> installed)
    {
        var missing = new List<string>();
        foreach (var key in SkinImport.FontKeys)
            foreach (var (family, _) in FontFiles.ParseFaces(skin.Style.GetValueOrDefault(key)))
            {
                if (family.Equals(FallbackFont, StringComparison.OrdinalIgnoreCase)) break;
                if (!installed.Any(i => FontFiles.SameFamily(family, i)) && !missing.Contains(family, StringComparer.OrdinalIgnoreCase)) missing.Add(family);
            }
        return missing;
    }

    /// <summary>包里能补上缺的字体的文件：没指定粗细就只要最接近常规的那一个</summary>
    public static List<SkinImport.PackedFont> FontsToInstall(ImportedSkin skin, IReadOnlyList<SkinImport.PackedFont> packed, IReadOnlyCollection<string> missing)
    {
        var picked = new List<SkinImport.PackedFont>();
        foreach (var key in SkinImport.FontKeys)
            foreach (var (family, weight) in FontFiles.ParseFaces(skin.Style.GetValueOrDefault(key)))
            {
                if (!missing.Contains(family, StringComparer.OrdinalIgnoreCase)) continue;
                var best = packed.Where(p => p.Info.Families.Any(f => FontFiles.SameFamily(family, f)))
                    .OrderBy(p => p.Info.Italic).ThenBy(p => Math.Abs(p.Info.Weight - (weight ?? 400))).FirstOrDefault();
                if (best != null && !picked.Contains(best)) picked.Add(best);
            }
        return picked;
    }

    public static bool UsesFont(ImportedSkin skin, FontFiles.FontInfo font) =>
        SkinImport.FontKeys.Any(k => FontFiles.ParseFaces(skin.Style.GetValueOrDefault(k)).Any(f => font.Families.Any(x => FontFiles.SameFamily(f.Family, x))));

    /// <summary>删一个皮肤会动到什么：一起删的字体、别的皮肤还在用所以留下的字体、「候选字体」要不要改回跟随皮肤</summary>
    public sealed record Removal(List<FontFiles.OwnFont> Delete, List<FontFiles.OwnFont> Keep, bool ResetsPicked);

    /// <summary>skin 是 null 时，指的是没有皮肤在用、以前留下来的字体</summary>
    public static Removal PlanRemoval(AppSettings s, ImportedSkin? skin, IEnumerable<FontFiles.OwnFont> own)
    {
        var others = (s.Skins ?? []).Where(k => k.Id != skin?.Id).ToList();
        var mine = own.Where(f => skin != null ? UsesFont(skin, f.Info) : !others.Any(k => UsesFont(k, f.Info))).ToList();
        var keep = mine.Where(f => others.Any(k => UsesFont(k, f.Info))).ToList();
        var delete = mine.Except(keep).ToList();
        var picked = PickedFont(s);
        return new Removal(delete, keep, picked != null && delete.Any(f => f.Info.Families.Any(x => FontFiles.SameFamily(picked, x))));
    }

    // ---------------------------------------------------------------- 颜色

    /// <summary>补齐没写的颜色，规则和引擎一样</summary>
    public static Dictionary<string, Color> ResolveColors(Dictionary<string, string> raw)
    {
        var map = new Dictionary<string, Color>();
        Color Get(string key, Color fallback) => map[key] =
            SkinImport.ParseColor(raw.GetValueOrDefault(key), "rgba") is { } v
                ? Color.FromArgb((byte)v, (byte)(v >> 24), (byte)(v >> 16), (byte)(v >> 8)) : fallback;
        var none = Color.FromArgb(0, 0, 0, 0);
        var back = Get("back_color", Colors.White);
        Get("shadow_color", none);
        var text = Get("text_color", Colors.Black);
        var cand = Get("candidate_text_color", text);
        var candBack = Get("candidate_back_color", none);
        Get("border_color", text);
        var hiText = Get("hilited_text_color", text);
        var hiBack = Get("hilited_back_color", back);
        var hiCand = Get("hilited_candidate_text_color", hiText);
        var hiCandBack = Get("hilited_candidate_back_color", hiBack);
        var label = Get("label_color", Blend(cand, candBack));
        var hiLabel = Get("hilited_label_color", Blend(hiCand, hiCandBack));
        Get("comment_text_color", label);
        Get("hilited_comment_text_color", hiLabel);
        return map;
    }

    private static Color Blend(Color f, Color b)
    {
        double fa = f.A / 255.0, ba = b.A / 255.0, a = fa + (1 - fa) * ba;
        if (a <= 1e-6) return b;
        byte Mix(byte x, byte y) => (byte)((x * fa + y * ba * (1 - fa)) / a);
        return Color.FromArgb((byte)(a * 255), Mix(f.R, b.R), Mix(f.G, b.G), Mix(f.B, b.B));
    }

    // ---------------------------------------------------------------- 写进配置

    public static void AppendScheme(StringBuilder sb, string id, ImportedSkin skin, Dictionary<string, string> colors)
    {
        sb.AppendLine($"  preset_color_schemes/{id}:");
        sb.AppendLine($"    name: {Quote(skin.Name)}");
        if (!string.IsNullOrEmpty(skin.Author)) sb.AppendLine($"    author: {Quote(skin.Author)}");
        sb.AppendLine("    color_format: rgba");
        foreach (var k in SkinImport.ColorKeys)
            if (SkinImport.ParseColor(colors.GetValueOrDefault(k), "rgba") is { } v) sb.AppendLine($"    {k}: 0x{v:X8}");
        sb.AppendLine();
    }

    public static string Quote(string s) =>
        "\"" + SkinImport.CleanText(s, 1000).Replace("\\", "\\\\").Replace("\"", "\\\"") + "\"";

    /// <summary>数字和 true/false 直接写，其余加引号</summary>
    public static string YamlValue(string v) =>
        v is "true" or "false" || int.TryParse(v, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out _) ? v : Quote(v);
}
