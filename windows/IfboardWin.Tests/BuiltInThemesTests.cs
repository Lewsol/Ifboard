using System.Windows.Media;
using IfboardWin.Models;
using IfboardWin.Services;
using IfboardWin.Theme;
using Xunit;

namespace IfboardWin.Tests;

public class BuiltInThemesTests
{
    public static TheoryData<ThemePresetKind, string> SixNewPresets => new()
    {
        { ThemePresetKind.MistBlue, "ifboard_mist_blue" },
        { ThemePresetKind.PineGreen, "ifboard_pine_green" },
        { ThemePresetKind.RosePink, "ifboard_rose_pink" },
        { ThemePresetKind.GrapePurple, "ifboard_grape_purple" },
        { ThemePresetKind.LakeTeal, "ifboard_lake_teal" },
        { ThemePresetKind.GraphiteGray, "ifboard_graphite_gray" }
    };

    [Theory]
    [MemberData(nameof(SixNewPresets))]
    public void NewPresets_RoundTripThroughYaml(ThemePresetKind kind, string expectedLightId)
    {
        var settings = new AppSettings { WeaselTheme = kind };
        var yaml = WeaselSkinService.BuildCustomYaml(settings);

        Assert.Contains($"  style/color_scheme: {expectedLightId}", yaml);
        Assert.Contains($"  style/color_scheme_dark: {expectedLightId}_dark", yaml);
        Assert.Contains($"  preset_color_schemes/{expectedLightId}:", yaml);
        Assert.Contains($"  preset_color_schemes/{expectedLightId}_dark:", yaml);

        var loaded = new AppSettings();
        WeaselSkinService.ReadIntoSettings(yaml, loaded);
        Assert.Equal(kind, loaded.WeaselTheme);
    }

    [Fact]
    public void LegacyThreePresets_KeepExactOutputAndEnumOrder()
    {
        // 老用户设置按序号或名字保存，原有三个枚举值顺序不能变
        Assert.Equal(0, (int)ThemePresetKind.ClaudeTerracotta);
        Assert.Equal(1, (int)ThemePresetKind.SystemAccent);
        Assert.Equal(2, (int)ThemePresetKind.WarmAmber);

        // 陶土橙与暖纸琥珀的配色定义与 YAML 块保持不变
        var terracotta = WeaselSkinService.GetTerracottaSchemes();
        Assert.Equal("claude_terracotta", terracotta.Light.Id);
        Assert.Equal(Color.FromRgb(0xD9, 0x77, 0x57), terracotta.Light.HilitedBackColor);
        Assert.Equal("claude_terracotta_dark", terracotta.Dark.Id);
        Assert.Equal(Color.FromRgb(0x26, 0x26, 0x24), terracotta.Dark.BackColor);

        var amber = WeaselSkinService.GetWarmAmberSchemes();
        Assert.Equal("ifboard_warm_amber", amber.Light.Id);
        Assert.Equal(Color.FromRgb(0xB8, 0x6B, 0x22), amber.Light.HilitedBackColor);
        Assert.Equal("ifboard_warm_amber_dark", amber.Dark.Id);
        Assert.Equal(Color.FromRgb(0xD9, 0x82, 0x2B), amber.Dark.HilitedBackColor);

        // 跟随 Windows 主体色即使拿到灰色，也保持原有 ClampLightness 行为，不被石墨灰特判影响
        var gray = Color.FromRgb(0x5E, 0x5E, 0x5A);
        var sysGray = SystemThemeService.BuildSystemAccentSchemes(gray);
        Assert.Equal(SystemThemeService.ClampLightness(gray, 0.34, 0.52), sysGray.Light.HilitedBackColor);
        Assert.Equal(SystemThemeService.ClampLightness(gray, 0.48, 0.66), sysGray.Dark.HilitedBackColor);
        var sysSpan = MaxChannelSpan(sysGray.Light.HilitedBackColor);
        Assert.True(sysSpan > 8, $"跟随系统主体色应维持原有饱和度下限 0.28，实际通道差为 {sysSpan}");

        // 旧三套写出去再读回来一致，且各自的 YAML 选定 Id 与块头未变
        foreach (var (kind, lightId, darkId) in new[]
        {
            (ThemePresetKind.ClaudeTerracotta, "claude_terracotta", "claude_terracotta_dark"),
            (ThemePresetKind.SystemAccent, "ifboard_system_accent", "ifboard_system_accent_dark"),
            (ThemePresetKind.WarmAmber, "ifboard_warm_amber", "ifboard_warm_amber_dark")
        })
        {
            var yaml = WeaselSkinService.BuildCustomYaml(new AppSettings { WeaselTheme = kind });
            Assert.Contains($"  style/color_scheme: {lightId}", yaml);
            Assert.Contains($"  style/color_scheme_dark: {darkId}", yaml);
            var back = new AppSettings();
            WeaselSkinService.ReadIntoSettings(yaml, back);
            Assert.Equal(kind, back.WeaselTheme);
        }
    }

    [Fact]
    public void GraphiteGray_StaysNeutralInLightAndDark()
    {
        var (light, dark) = WeaselSkinService.ResolveActiveSchemes(ThemePresetKind.GraphiteGray);
        Assert.True(MaxChannelSpan(light.HilitedBackColor) <= 8,
            $"浅色石墨灰高亮色偏色：{light.HilitedBackColor}");
        Assert.True(MaxChannelSpan(dark.HilitedBackColor) <= 8,
            $"深色石墨灰高亮色偏色：{dark.HilitedBackColor}");
    }

    [Theory]
    [MemberData(nameof(SixNewPresets))]
    public void NewPresets_HiliteContrastMeetsWcag3(ThemePresetKind kind, string _)
    {
        var (light, dark) = WeaselSkinService.ResolveActiveSchemes(kind);

        var lightContrast = Accent.Contrast(light.HilitedBackColor, light.HilitedTextColor);
        Assert.True(lightContrast >= 3.0,
            $"{kind} 浅色高亮对比度不足：{lightContrast:F2}");

        var darkContrast = Accent.Contrast(dark.HilitedBackColor, dark.HilitedTextColor);
        Assert.True(darkContrast >= 3.0,
            $"{kind} 深色高亮对比度不足：{darkContrast:F2}");
    }

    private static int MaxChannelSpan(Color c) =>
        Math.Max(c.R, Math.Max(c.G, c.B)) - Math.Min(c.R, Math.Min(c.G, c.B));
}
