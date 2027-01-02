using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using IfboardWin.Services;
using Row = IfboardWin.Services.CandidateOrder.Row;

namespace IfboardWin;

public partial class CandidateOrderWindow : Window
{
    private sealed record Item(Row Entry)
    {
        public string Detail => $"{RimeSchemaCatalog.Find(Entry.Schema)?.Name ?? Entry.Schema}  ·  {Entry.Code}" +
                                (Entry.Hidden ? "  ·  已隐藏" : "");
        public string Action => Entry.Hidden ? "恢复" : "取消固定";
        public string Handle => Entry.Hidden ? "" : "⋮⋮";
    }

    private static string FilePath => Path.Combine(Paths.RimeUserDir, CandidateOrder.FileName);
    private List<Item> _items = [];
    private Point _start;
    private Item? _drag;

    public CandidateOrderWindow()
    {
        InitializeComponent();
        Theme.WindowReveal.Attach(this);
        Search.TextChanged += (_, _) => Filter();
        Activated += (_, _) => Reload();
    }

    private void Reload(Row? from = null, Row? to = null)
    {
        try
        {
            var raw = File.Exists(FilePath) ? File.ReadAllText(FilePath) : "";
            if (from != null && CandidateOrder.Edit(raw, from, to, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()) is { } edited)
            {
                SettingsSyncEngine.WriteAtomically(FilePath, System.Text.Encoding.UTF8.GetBytes(edited), 0);
                raw = edited;
            }
            _items = CandidateOrder.Visible(CandidateOrder.Parse(raw)).Select(r => new Item(r)).ToList();
            Filter();
            if (to != null && _items.Find(i => i.Entry.Key == from?.Key) is { } item)
            {
                Records.SelectedItem = item;
                Records.ScrollIntoView(item);
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Empty.Text = "候选记录读写失败，请稍后重试";
            Empty.Visibility = Visibility.Visible;
            Records.ItemsSource = null;
        }
    }

    private void Filter()
    {
        var q = Search.Text.Trim();
        Records.ItemsSource = _items.Where(i => i.Detail.Contains(q, StringComparison.OrdinalIgnoreCase) ||
            i.Entry.Word.Contains(q, StringComparison.OrdinalIgnoreCase)).ToList();
        Empty.Text = q.Length > 0 ? "没有匹配的记录" : "还没有记录，打字时按 Ctrl+Shift+Home 固定首选";
        Empty.Visibility = Records.Items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void Reset(object sender, RoutedEventArgs e)
    {
        if (sender is Button { DataContext: Item item }) Reload(item.Entry);
    }

    private void Begin(object sender, MouseButtonEventArgs e)
    {
        _start = e.GetPosition(Records);
        _drag = (sender as TextBlock)?.DataContext as Item;
    }

    private void Move(object sender, MouseEventArgs e)
    {
        if (e.LeftButton != MouseButtonState.Pressed) _drag = null;
        if (_drag is not { Entry.Hidden: false } item) return;
        if (Math.Abs((e.GetPosition(Records) - _start).Y) < SystemParameters.MinimumVerticalDragDistance) return;
        _drag = null;
        DragDrop.DoDragDrop(Records, new DataObject(typeof(Item), item), DragDropEffects.Move);
    }

    private static bool CanMove(Item a, Item b) =>
        a != b && !a.Entry.Hidden && !b.Entry.Hidden && a.Entry.SameGroup(b.Entry);

    private void Over(object sender, DragEventArgs e)
    {
        e.Effects = DragDropEffects.None;
        if (e.Data.GetData(typeof(Item)) is Item a && (e.OriginalSource as FrameworkElement)?.DataContext is Item b && CanMove(a, b))
        {
            Records.SelectedItem = b;
            e.Effects = DragDropEffects.Move;
        }
        e.Handled = true;
    }

    private void Dropped(object sender, DragEventArgs e)
    {
        if (e.Data.GetData(typeof(Item)) is Item a && (e.OriginalSource as FrameworkElement)?.DataContext is Item b && CanMove(a, b))
            Reload(a.Entry, b.Entry);
    }

    private void Key(object sender, KeyEventArgs e)
    {
        if (Keyboard.Modifiers != ModifierKeys.Alt || Records.SelectedItem is not Item a) return;
        var key = e.SystemKey;
        if (key != System.Windows.Input.Key.Up && key != System.Windows.Input.Key.Down) return;
        e.Handled = true;
        var target = Records.SelectedIndex + (key == System.Windows.Input.Key.Up ? -1 : 1);
        if (target >= 0 && target < Records.Items.Count && Records.Items[target] is Item b && CanMove(a, b))
            Reload(a.Entry, b.Entry);
    }
}
