using System.IO;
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
    [DllImport("rime")] private static extern void RimeJoinMaintenanceThread();
    [DllImport("rime")] internal static extern UIntPtr RimeCreateSession();
    [DllImport("rime")] internal static extern int RimeDestroySession(UIntPtr s);
    [DllImport("rime")] internal static extern int RimeProcessKey(UIntPtr s, int key, int mask);
    [DllImport("rime")] internal static extern void RimeClearComposition(UIntPtr s);
    [DllImport("rime")] internal static extern int RimeSelectSchema(UIntPtr s, [MarshalAs(UnmanagedType.LPUTF8Str)] string id);
    [DllImport("rime")] internal static extern int RimeGetOption(UIntPtr s, [MarshalAs(UnmanagedType.LPUTF8Str)] string name);
    [DllImport("rime")] internal static extern void RimeSetOption(UIntPtr s, [MarshalAs(UnmanagedType.LPUTF8Str)] string name, int on);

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
