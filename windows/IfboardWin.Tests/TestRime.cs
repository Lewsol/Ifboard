using System.IO;
using IfboardWin.Services;
using Xunit;
using System.Runtime.InteropServices;

namespace IfboardWin.Tests;

// 同一程序集只能注册一次原生库解析器。所有 Rime 会话在同一个非并行测试集合内运行。
internal static class TestRime
{
    [StructLayout(LayoutKind.Sequential)]
    private struct Traits
    {
        public int DataSize;
        public IntPtr Shared, User, DistName, DistCode, DistVersion, App, Modules;
        public int MinLogLevel;
        public IntPtr LogDir, Prebuilt, Staging;
    }

    [DllImport("rime")] private static extern void RimeSetup(ref Traits t);
    [DllImport("rime")] private static extern void RimeInitialize(ref Traits t);
    [DllImport("rime")] private static extern void RimeFinalize();
    [DllImport("rime")] private static extern int RimeStartMaintenance(int full);
    [DllImport("rime")] internal static extern void RimeJoinMaintenanceThread();
    [DllImport("rime")] internal static extern int RimeSyncUserData();
    [DllImport("rime")] internal static extern UIntPtr RimeCreateSession();
    [DllImport("rime")] internal static extern int RimeDestroySession(UIntPtr s);
    [DllImport("rime")] internal static extern int RimeProcessKey(UIntPtr s, int key, int mask);
    [DllImport("rime")] internal static extern void RimeClearComposition(UIntPtr s);
    [DllImport("rime")] internal static extern int RimeSelectSchema(UIntPtr s, [MarshalAs(UnmanagedType.LPUTF8Str)] string id);
    [DllImport("rime")] internal static extern int RimeGetOption(UIntPtr s, [MarshalAs(UnmanagedType.LPUTF8Str)] string name);
    [DllImport("rime")] internal static extern void RimeSetOption(UIntPtr s, [MarshalAs(UnmanagedType.LPUTF8Str)] string name, int on);

    [StructLayout(LayoutKind.Sequential)]
    private struct Composition
    {
        public int Length, Cursor, Start, End;
        public IntPtr Preedit;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Menu
    {
        public int PageSize, Page, Last, Highlighted, Count;
        public IntPtr Candidates, SelectKeys;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Context
    {
        public int DataSize;
        public Composition Composition;
        public Menu Menu;
        public IntPtr Preview, Labels;
    }

    [DllImport("rime")] private static extern int RimeGetContext(UIntPtr s, ref Context ctx);
    [DllImport("rime")] private static extern int RimeFreeContext(ref Context ctx);

    internal static string[] Page(UIntPtr s)
    {
        var ctx = new Context { DataSize = Marshal.SizeOf<Context>() - sizeof(int) };
        Assert.NotEqual(0, RimeGetContext(s, ref ctx));
        try
        {
            return Enumerable.Range(0, ctx.Menu.Count).Select(i =>
                Marshal.PtrToStringUTF8(Marshal.ReadIntPtr(ctx.Menu.Candidates, 3 * i * IntPtr.Size))!).ToArray();
        }
        finally { RimeFreeContext(ref ctx); }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Commit
    {
        public int DataSize;
        public IntPtr Text;
    }

    [DllImport("rime")] private static extern int RimeGetCommit(UIntPtr s, ref Commit commit);
    [DllImport("rime")] private static extern int RimeFreeCommit(ref Commit commit);

    internal static string Committed(UIntPtr s)
    {
        var text = TakeCommit(s);
        Assert.NotEmpty(text);
        return text;
    }

    internal static string TakeCommit(UIntPtr s)
    {
        var commit = new Commit { DataSize = Marshal.SizeOf<Commit>() - sizeof(int) };
        if (RimeGetCommit(s, ref commit) == 0) return "";
        try { return Marshal.PtrToStringUTF8(commit.Text)!; }
        finally { RimeFreeCommit(ref commit); }
    }

    internal static void WriteScripts(string user, string? sentence = null)
    {
        var lua = Directory.CreateDirectory(Path.Combine(user, "lua")).FullName;
        void Write(string name, string src) => File.WriteAllText(Path.Combine(lua, name), src);
        Write(LearnLua.FileName, LearnLua.Source);
        Write(LearnLua.ProcessorFileName, LearnLua.ProcessorSource);
        Write(LearnLua.CandidatesFileName, LearnLua.CandidatesSource);
        Write(LearnLua.SegmentorFileName, LearnLua.SegmentorSource);
        Write(LearnLua.RankFileName, LearnLua.RankSource);
        Write(ContextLua.FileName, ContextLua.Source);
        Write(UserDictService.CodesLuaName, UserDictService.CodesLuaSource);
        Write(SelectAllLua.FileName, SelectAllLua.Source);
        Write(SelectAllLua.FilterFileName, SelectAllLua.FilterSource);
        Write(LearnLua.PinyinFileName, LearnLua.PinyinSource);
        Write(LearnLua.MixedFileName, LearnLua.MixedSource);
        Write(LearnLua.SentenceFileName, sentence ?? LearnLua.SentenceSource);
    }

    private static bool _ready;

    internal static string? EngineDir()
    {
        var dir = AppContext.BaseDirectory;
        while (dir != null && !File.Exists(Path.Combine(dir, "installer", "IfboardSetup.iss"))) dir = Path.GetDirectoryName(dir);
        var engine = dir == null ? null : Path.Combine(dir, "engine");
        return engine != null && File.Exists(Path.Combine(engine, "rime.dll")) ? engine : null;
    }

    internal sealed class Runtime : IDisposable
    {
        private readonly List<IntPtr> strings = [];
        private readonly string? temporary;

        public Runtime(string engine, string shared, string user, bool removeUser)
        {
            if (removeUser) temporary = user;
            if (!_ready) NativeLibrary.SetDllImportResolver(typeof(TestRime).Assembly,
                (n, _, _) => n == "rime" ? NativeLibrary.Load(Path.Combine(engine, "rime.dll")) : IntPtr.Zero);
            IntPtr U(string s) { var p = Marshal.StringToCoTaskMemUTF8(s); strings.Add(p); return p; }
            var t = new Traits
            {
                DataSize = Marshal.SizeOf<Traits>() - sizeof(int),
                Shared = U(shared), User = U(user), DistName = U("test"), DistCode = U("test"), DistVersion = U("1"),
                App = U("rime.ifbtest"), MinLogLevel = 3, LogDir = U(""),
            };
            if (!_ready) { RimeSetup(ref t); _ready = true; }
            RimeInitialize(ref t);
            RimeStartMaintenance(1);
            RimeJoinMaintenanceThread();
        }

        public void Dispose()
        {
            RimeFinalize();
            strings.ForEach(Marshal.FreeCoTaskMem);
            if (temporary != null) try { Directory.Delete(temporary, true); } catch (IOException) { }
        }
    }
}
