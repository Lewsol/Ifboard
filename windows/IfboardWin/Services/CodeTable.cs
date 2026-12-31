using System.IO;
using System.Text;

namespace IfboardWin.Services;

internal static class CodeTable
{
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
        if (IfboardCore.Build(input.GetBuffer(), (nuint)input.Length, position, (nuint)position.Length, out var result) != 0)
            throw new InvalidDataException("无法生成词库码表");

        try
        {
            return (checked((int)result.Count), result.Copy());
        }
        finally
        {
            IfboardCore.Free(ref result);
        }
    }
}
