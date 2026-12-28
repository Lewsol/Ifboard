using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace IfboardWin;

/// <summary>导入皮肤时，包里带了这台电脑没有的字体：问一声要不要一起装。默认不装</summary>
public sealed class SkinFontWindow : Window
{
    private readonly CheckBox _install;

    public static bool Ask(Window owner, string missing, string packed, double megabytes)
    {
        var w = new SkinFontWindow(missing, packed, megabytes) { Owner = owner };
        w.ShowDialog();
        return w.DialogResult == true && w._install.IsChecked == true;
    }

    internal SkinFontWindow(string missing, string packed, double megabytes)
    {
        Title = "皮肤用到的字体";
        SizeToContent = SizeToContent.WidthAndHeight;
        ResizeMode = ResizeMode.NoResize;
        Theme.WindowReveal.Attach(this);
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        Background = (Brush)FindResource("WpCanvasBrush");
        Foreground = (Brush)FindResource("WpTextBrush");
        FontFamily = (FontFamily)FindResource("WpUiFont");

        var panel = new StackPanel { Margin = new Thickness(24, 20, 24, 20), MaxWidth = 460 };
        TextBlock Add(string text, string brush)
        {
            var t = new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 12), Foreground = (Brush)FindResource(brush) };
            panel.Children.Add(t);
            return t;
        }
        Add($"这个皮肤用的字体，这台电脑上没有：{missing}。不装也能用，会换成微软雅黑。", "WpTextSecondaryBrush");
        _install = new CheckBox
        {
            Content = new TextBlock { Text = $"把包里的字体也装上（{packed}，共 {megabytes:0.#} MB）", TextWrapping = TextWrapping.Wrap, MaxWidth = 400 },
            Foreground = Foreground,
            Margin = new Thickness(0, 0, 0, 12)
        };
        panel.Children.Add(_install);
        Add("只装给当前 Windows 用户。字体是皮肤作者放进包里的，能不能用、能用在哪里，以字体自己的授权为准。", "WpMutedBrush");
        var ok = new Button { Content = "继续", IsDefault = true, HorizontalAlignment = HorizontalAlignment.Right, Style = (Style)FindResource("BrandButtonStyle") };
        ok.Click += (_, _) => DialogResult = true;
        panel.Children.Add(ok);
        Content = panel;
    }
}
