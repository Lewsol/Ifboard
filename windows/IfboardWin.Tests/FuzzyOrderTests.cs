using Xunit;
using IfboardWin.Models;
using IfboardWin.Services;

namespace IfboardWin.Tests;

public class FuzzyOrderTests
{
    [Fact]
    public void FuzzySpellingKeepsRimeCandidateOrder()
    {
        var prefs = new RimePreferences { FuzzyZhChSh = true };

        foreach (var yaml in new[]
                 {
                     RimeConfigService.BuildRimeIceCustomYaml(prefs),
                     RimeConfigService.BuildFlypyCustomYaml(prefs),
                     RimeConfigService.BuildDoublePinyinCustomYaml(prefs)
                 })
        {
            Assert.Contains("derive/^([zcs])h/$1/", yaml);
            Assert.DoesNotContain("ifb_fuzzy", yaml);
        }
    }

    [Theory]
    [InlineData(8, 7, "\r\n")]
    [InlineData(6, 5, "\n")]
    public void UpgradeRemovesOnlyTheOldRankingAndRestoresCodesPosition(int before, int after, string nl)
    {
        var old = $"  # 模糊音：本来的读音排前面\n  engine/filters/@before 0: lua_filter@*ifb_fuzzy{nl}";
        var prefix = $"patch:{nl}  speller/algebra/@before 0: derive/^([zcs])h/$1/{nl}";
        var suffix = $"  engine/filters/@before 9: lua_filter@*my_filter{nl}";
        var yaml = prefix + $"  engine/filters/@before {before}: lua_filter@*ifb_codes{nl}" + old + suffix;
        var expected = prefix + $"  engine/filters/@before {after}: lua_filter@*ifb_codes{nl}" + suffix;

        Assert.Equal(expected, RimeConfigService.RemoveLegacyFuzzyFilter(yaml));
        Assert.Equal(expected, RimeConfigService.RemoveLegacyFuzzyFilter(expected));
    }

    [Fact]
    public void UnrelatedFiltersKeepTheirPositions()
    {
        const string yaml = "patch:\n  engine/filters/@before 0: lua_filter@*my_filter\n  engine/filters/@before 6: lua_filter@*ifb_codes";
        Assert.Equal(yaml, RimeConfigService.RemoveLegacyFuzzyFilter(yaml));
    }
}
