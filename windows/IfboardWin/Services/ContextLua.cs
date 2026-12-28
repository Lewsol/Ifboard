using System.IO;
using System.Reflection;
using System.Text;

namespace IfboardWin.Services;

/// <summary>
/// 「参考刚打的字」（和安卓共用 ifboard/data/lua/ifb_context.lua，由 ifb_learn_processor 调用）。
/// 开关就是用户目录里有没有那个标记文件：不写进方案配置，不会跟着设置同步到没装模型的电脑。
/// </summary>
internal static class ContextLua
{
    public const string FileName = "ifb_context.lua";

    public static string FlagFile => Path.Combine(Paths.RimeUserDir, "ifb_context");

    public static bool Enabled => File.Exists(FlagFile);

    public static void Set(bool on)
    {
        if (on) File.WriteAllText(FlagFile, "0", new UTF8Encoding(false));
        else if (File.Exists(FlagFile)) File.Delete(FlagFile);
    }

    private static string? _source;
    public static string Source
    {
        get
        {
            if (_source != null) return _source;
            using var s = Assembly.GetExecutingAssembly().GetManifestResourceStream("IfboardWin.Lua." + FileName)
                          ?? throw new FileNotFoundException("缺少嵌入的 Lua 资源", FileName);
            using var r = new StreamReader(s, new UTF8Encoding(false));
            return _source = r.ReadToEnd().Replace("\r\n", "\n");
        }
    }
}
