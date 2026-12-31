using System.IO;
using System.Runtime.InteropServices;
using System.Text;

namespace IfboardWin.Services;

internal static class CodeTable
{
    private const string Library = "ifboard_core.dll";

    [StructLayout(LayoutKind.Sequential)]
    private struct IfbCodes
    {
        public IntPtr Data;
        public nuint Length;
        public nuint Count;
    }

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_codes_build")]
    private static extern int Build([In] byte[] input, nuint length, [In] byte[] place, nuint placeLength, out IfbCodes result);

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_buffer_free")]
    private static extern void Free(ref IfbCodes result);

    internal static (int Count, byte[] Bytes) FromFiles(IEnumerable<string> files, string place)
    {
        using var input = new MemoryStream();
        using (var writer = new StreamWriter(input, new UTF8Encoding(false), leaveOpen: true) { NewLine = "\n" })
        {
            foreach (var line in files.SelectMany(File.ReadLines))
                writer.WriteLine(line);
        }

        return Generate(input, place);
    }

    internal static (int Count, byte[] Bytes) Generate(MemoryStream input, string place)
    {
        var position = Encoding.UTF8.GetBytes(place);
        if (Build(input.GetBuffer(), (nuint)input.Length, position, (nuint)position.Length, out var result) != 0)
            throw new InvalidDataException("无法生成词库码表");

        try
        {
            var bytes = new byte[checked((int)result.Length)];
            if (bytes.Length != 0)
                Marshal.Copy(result.Data, bytes, 0, bytes.Length);

            return (checked((int)result.Count), bytes);
        }
        finally
        {
            Free(ref result);
        }
    }
}
