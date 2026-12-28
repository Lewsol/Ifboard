using System.IO;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public class GrammarKindTests
{
    [Fact]
    public void SizeTellsTheTwoModelsApart()
    {
        Assert.Equal(GrammarKind.Qwen, GrammarModelService.KindOfSize(GrammarModelService.QwenModel.SizeBytes));
        Assert.Equal(GrammarKind.Wanxiang, GrammarModelService.KindOfSize(383_997_996));
    }

    [Fact]
    public void QwenUpdateComesFromTheCommitThatLastChangedTheFile()
    {
        var blob = new string('b', 40);
        var commit = new string('c', 40);
        var log = """[{"sha":"#","commit":{"committer":{"date":"2027-01-02T03:04:05Z"}}}]""".Replace("#", commit);
        var r = GrammarModelService.ParseQwen($$"""{"sha":"{{blob}}","size":21000000}""", log);
        Assert.Equal($"https://raw.githubusercontent.com/LufsX/rime/{commit}/qwen-zh-hans.gram", r.DownloadUrl);
        Assert.Equal((blob, 21000000L, "2027-01-02"), (r.Sha256, r.SizeBytes, r.UpdatedAt));
        // 文件换成了别的东西、挪走了：只说查不到，不去下
        Assert.Throws<InvalidOperationException>(() => GrammarModelService.ParseQwen($$"""{"sha":"{{blob}}","size":400000000}""", log));
        Assert.Throws<InvalidOperationException>(() => GrammarModelService.ParseQwen("[]", log));
        Assert.Throws<InvalidOperationException>(() => GrammarModelService.ParseQwen($$"""{"sha":"{{blob}}","size":21000000}""", "[]"));
    }

    [Fact]
    public void GitDigestMatchesGitHashObject()
    {
        var f = Path.GetTempFileName();
        try
        {
            File.WriteAllText(f, "hello\n");
            Assert.Equal("ce013625030ba8dba906f756967f9e9ca394464a", GrammarModelService.GitBlobSha(f));
        }
        finally { File.Delete(f); }
    }

    [Fact]
    public void KnownQwenVersionIsPinnedAndChecked()
    {
        var r = GrammarModelService.QwenModel;
        Assert.Matches("^https://raw\\.githubusercontent\\.com/LufsX/rime/[0-9a-f]{40}/qwen-zh-hans\\.gram$", r.DownloadUrl);
        Assert.Matches("^[0-9a-f]{64}$", r.Sha256!);
    }

    /// <summary>两个模型共用一个文件名：换模型不能动到会同步出去的方案配置</summary>
    [Fact]
    public void ModelChoiceAndContextStayOutOfTheSyncedConfig()
    {
        Assert.EndsWith("wanxiang-lts-zh-hans.gram", Paths.GrammarFile);
        Assert.DoesNotContain(SettingsSyncEngine.Scopes.SelectMany(s => s.Files), f => f == Path.GetFileName(ContextLua.FlagFile));
        Assert.Contains("require(\"ifb_context\")", LearnLua.ProcessorSource);
        Assert.Contains("ifb_context", ContextLua.Source);
    }
}
