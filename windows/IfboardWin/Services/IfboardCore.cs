using System.Runtime.InteropServices;

namespace IfboardWin.Services;

internal static class IfboardCore
{
    private const string Library = "ifboard_core.dll";

    [StructLayout(LayoutKind.Sequential)]
    internal struct Buffer
    {
        public IntPtr Data;
        public nuint Length;
        public nuint Count;

        public readonly byte[] Copy()
        {
            var bytes = new byte[checked((int)Length)];
            if (bytes.Length != 0) Marshal.Copy(Data, bytes, 0, bytes.Length);
            return bytes;
        }

        public readonly string Text() => Length == 0 ? "" : Marshal.PtrToStringUTF8(Data, checked((int)Length))!;
    }

    [StructLayout(LayoutKind.Sequential)]
    internal struct Session
    {
        public uint Lines, Header, Words, Codes, Bad;
    }

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_codes_build")]
    internal static extern int Build([In] byte[] input, nuint length, [In] byte[] place, nuint placeLength, out Buffer result);

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_buffer_free")]
    internal static extern void Free(ref Buffer result);

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_dict_new")]
    internal static extern int NewDictionary([In] byte[] table, nuint length, out IntPtr dict);

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_dict_free")]
    internal static extern void FreeDictionary(IntPtr dict);

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_dict_convert")]
    internal static extern int ConvertDictionary(UserDictText dict, ref Session state, [In] byte[] input,
        nuint length, out Buffer words, out Buffer codes);

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_pins_merge")]
    internal static extern int MergePins([In] byte[] input, nuint length, long nowMs, out Buffer result);

    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory)]
    [DllImport(Library, CallingConvention = CallingConvention.Cdecl, EntryPoint = "ifb_pins_digest")]
    internal static extern int PinsDigest([In] byte[] input, nuint length, out Buffer result);
}
