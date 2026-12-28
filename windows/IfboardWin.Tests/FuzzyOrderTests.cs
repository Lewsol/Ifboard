using Xunit;
using IfboardWin.Models;
using IfboardWin.Services;

namespace IfboardWin.Tests;

/// <summary>开着模糊音时本来的读音排前面（ifb_fuzzy.lua）：配置里要有、位置要对、认得出每一组规则</summary>
public class FuzzyOrderTests
{
    private static RimePreferences AllGroups() => new()
    {
        FuzzyZZh = true, FuzzyCCh = true, FuzzySSh = true, FuzzyNL = true, FuzzyFH = true, FuzzyRL = true,
        FuzzyAnAng = true, FuzzyEnEng = true, FuzzyInIng = true, FuzzyIanIang = true, FuzzyUanUang = true
    };

    [Fact]
    public void EverySchemaPutsItFirst()
    {
        foreach (var yaml in new[]
                 {
                     RimeConfigService.BuildRimeIceCustomYaml(new RimePreferences()),
                     RimeConfigService.BuildFlypyCustomYaml(new RimePreferences()),
                     RimeConfigService.BuildDoublePinyinCustomYaml(AllGroups())
                 })
        {
            Assert.Contains("  engine/filters/@before 0: lua_filter@*ifb_fuzzy", yaml);
            Assert.Equal(yaml.IndexOf(FuzzyLua.Filter, StringComparison.Ordinal), yaml.LastIndexOf(FuzzyLua.Filter, StringComparison.Ordinal));
        }
    }

    [Fact]
    public void OldConfigsMoveTheCodesFilterBackByOne()
    {
        Assert.Equal("patch:\r\n  engine/filters/@before 8: lua_filter@*ifb_codes\r\n",
            FuzzyLua.ShiftCodes("patch:\r\n  engine/filters/@before 7: lua_filter@*ifb_codes\r\n"));
        Assert.Equal("  engine/filters/@before 6: lua_filter@*ifb_codes",
            FuzzyLua.ShiftCodes("  engine/filters/@before 5: lua_filter@*ifb_codes"));
        const string mine = "  engine/filters/@before 7: lua_filter@*my_filter";
        Assert.Equal(mine, FuzzyLua.ShiftCodes(mine));
    }

    [Fact]
    public void LuaKnowsEveryGroup()
    {
        // 单独开任何一组，写进方案的规则里至少有一条是 Lua 认得的
        foreach (var p in typeof(RimePreferences).GetProperties().Where(p => p.Name.StartsWith("Fuzzy") && p.Name != "FuzzyZhChSh" && p.PropertyType == typeof(bool)))
        {
            var prefs = new RimePreferences();
            foreach (var q in typeof(RimePreferences).GetProperties().Where(q => q.Name.StartsWith("Fuzzy") && q.PropertyType == typeof(bool) && q.CanWrite))
                q.SetValue(prefs, false);
            p.SetValue(prefs, true);
            Assert.Contains(RimeConfigService.BuildFuzzyRules(prefs), r => FuzzyLua.Source.Contains("[\"" + r + "\"]"));
        }
        Assert.Contains(RimeConfigService.BuildFuzzyRules(AllGroups()), r => r == "derive/^([zcs])h/$1/" && FuzzyLua.Source.Contains("[\"" + r + "\"]"));
    }
}
