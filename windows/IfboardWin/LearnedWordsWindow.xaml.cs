using System.Collections.ObjectModel;
using System.Windows;
using System.Windows.Controls;
using IfboardWin.Services;

namespace IfboardWin;

/// <summary>
/// 清除词频后允许重新学习。屏蔽和恢复只改共享屏蔽表，中英文都保留原有词频。
/// </summary>
public partial class LearnedWordsWindow : Window
{
    private sealed class WordRow
    {
        public required string Word { get; init; }
        public required int Count { get; init; }
        public bool Forgotten { get; init; }
        public string Detail => $"用过 {Count} 次";
        public Visibility LearnedVisibility => Forgotten ? Visibility.Collapsed : Visibility.Visible;
        public Visibility RestoreVisibility => Forgotten ? Visibility.Visible : Visibility.Collapsed;
    }

    private enum Refresh { Cached, IfStale, Force }

    private readonly ObservableCollection<WordRow> _visible = new();
    private List<WordRow> _all = new();
    private bool _isChinese = true;
    private bool _isForgotten;
    private bool _saving;
    private int _loadSeq;

    public LearnedWordsWindow()
    {
        InitializeComponent();
        Theme.WindowReveal.Attach(this);
        WordList.ItemsSource = _visible;
        Loaded += (_, _) => SwitchTab(chinese: true);
    }

    private void LangTab_Checked(object sender, RoutedEventArgs e)
    {
        if (!IsLoaded) return;
        SwitchTab(chinese: TabChineseRadio.IsChecked == true, forgotten: TabForgottenRadio.IsChecked == true);
    }

    private void SwitchTab(bool chinese, bool forgotten = false)
    {
        _isChinese = chinese;
        _isForgotten = forgotten;
        TabHintText.Text = forgotten
            ? "屏蔽的词不会主动推荐。恢复后，原来学到的写法和次数仍可使用。"
            : chinese
            ? "清除学习记录后，词会回到原来的排序，以后能重新学。选「不再推荐」可以屏蔽这个词。"
            : "英文词打过两次就能补全。清除后可以重新学。屏蔽会暂停学习和推荐。";
        _all = [];
        ApplyFilter();
        _ = ReloadAsync(Refresh.IfStale);
    }

    private async Task ReloadAsync(Refresh refresh)
    {
        try { await LoadAsync(refresh); }
        catch (Exception ex)
        {
            ApplyFilter();
            if (IsLoaded) MessageBox.Show(this, $"读取词库失败：{ex.Message}", "学到的词", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private async Task LoadAsync(Refresh refresh)
    {
        var seq = ++_loadSeq;
        var zh = _isChinese;
        var forgotten = _isForgotten;
        CountText.Text = "正在读取…";
        EmptyHint.Visibility = Visibility.Collapsed;

        if (forgotten)
        {
            var words = await Task.Run(() => LearnedWordsService.ReadBlocked(Paths.RimeUserDir)
                .OrderBy(w => w, StringComparer.CurrentCultureIgnoreCase)
                .Select(w => new WordRow { Word = w, Count = 0, Forgotten = true }).ToList());
            if (seq != _loadSeq || !_isForgotten) return;
            _all = words;
            ApplyFilter();
            return;
        }

        var syncRoot = IfboardSync.GetSyncRoot();
        var deviceId = IfboardSync.ResolveDeviceId(syncRoot);
        var ownDir = ChineseUserDictService.OwnDir(syncRoot, deviceId);

        var loaded = await Task.Run(() => LoadRows(zh, syncRoot, ownDir));
        if (seq != _loadSeq || zh != _isChinese || _isForgotten) return;
        _all = loaded;
        ApplyFilter();

        if (refresh == Refresh.Force || refresh == Refresh.IfStale &&
            await Task.Run(() => ChineseUserDictService.IsStale(Paths.RimeUserDir, ownDir, english: !zh)))
        {
            if (seq != _loadSeq) return;
            CountText.Text = "正在整理最近打的词…";
            await App.OperationGate.WaitAsync();
            try
            {
                if (seq != _loadSeq || !IsLoaded) return;
                if (await RimeProcessService.SyncAsync() != 0 && refresh == Refresh.Force)
                    throw new InvalidOperationException("未能导出最近打的词，请稍后再试。");
            }
            catch when (refresh != Refresh.Force)
            {
                // 自动整理失败时保留已有列表，手动刷新时再提示。
            }
            finally
            {
                App.OperationGate.Release();
            }

            if (seq != _loadSeq) return;
            ownDir = ChineseUserDictService.OwnDir(syncRoot);
            loaded = await Task.Run(() => LoadRows(zh, syncRoot, ownDir));
            if (seq != _loadSeq) return;
            _all = loaded;
            ApplyFilter();
        }
    }

    private static List<WordRow> LoadRows(bool chinese, string syncRoot, string ownDir)
    {
        if (chinese)
        {
            var blocked = LearnedWordsService.ReadBlocked(Paths.RimeUserDir);
            return ChineseUserDictService.List(ownDir)
                .Where(w => !blocked.Contains(w.Text))
                .Select(w => new WordRow { Word = w.Text, Count = w.Count })
                .ToList();
        }

        return LearnedWordsService.ListLearned(Paths.RimeUserDir, syncRoot)
            .Select(w => new WordRow { Word = w.Word, Count = w.Count })
            .ToList();
    }

    private void ApplyFilter()
    {
        var query = FilterBox.Text?.Trim() ?? "";
        _visible.Clear();
        foreach (var item in _all)
        {
            if (query.Length > 0 && !item.Word.Contains(query, StringComparison.OrdinalIgnoreCase))
                continue;
            _visible.Add(item);
        }

        var canClear = !_isChinese && !_isForgotten && _all.Count > 0;
        ClearAllBtn.Visibility = canClear ? Visibility.Visible : Visibility.Collapsed;
        ClearAllBtn.IsEnabled = canClear && !_saving;
        CountText.Text = _all.Count == 0
            ? "共 0 个词"
            : (query.Length > 0 ? $"显示 {_visible.Count} / {_all.Count} 个" : _isForgotten ? $"共 {_all.Count} 个词" : $"共 {_all.Count} 个词，常用的在前");

        if (_visible.Count == 0)
        {
            EmptyHint.Text = _all.Count > 0
                ? "没有找到匹配的词"
                : _isForgotten
                    ? "还没有屏蔽的词\n在中文或英文页选「不再推荐」即可屏蔽"
                : (_isChinese
                    ? "还没有中文词\n打几句话再回来看看"
                    : "还没有英文词\n常打的新词（如 Ifboard）会自动记在这里");
            EmptyHint.Visibility = Visibility.Visible;
        }
        else
        {
            EmptyHint.Visibility = Visibility.Collapsed;
        }
    }

    private void FilterBox_TextChanged(object sender, TextChangedEventArgs e) => ApplyFilter();

    private void Refresh_Click(object sender, RoutedEventArgs e) => _ = ReloadAsync(Refresh.Force);

    private async Task SaveAsync(Func<Task> action)
    {
        if (_saving) return;
        _saving = true;
        ++_loadSeq;
        WordList.IsEnabled = RefreshBtn.IsEnabled = ClearAllBtn.IsEnabled = false;
        CountText.Text = "正在更新…";
        try
        {
            // 和轻量同步共用锁，避免刚收到的其他设备改动被本次写回覆盖。
            await App.OperationGate.WaitAsync();
            try { await action(); }
            finally { App.OperationGate.Release(); }
        }
        catch (Exception ex)
        {
            if (IsLoaded) MessageBox.Show(this, $"更新失败：{ex.Message}", "学到的词", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        finally
        {
            _saving = false;
            WordList.IsEnabled = RefreshBtn.IsEnabled = true;
            if (IsLoaded) await ReloadAsync(Refresh.Cached);
        }
    }

    private async void ClearWord_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string word }) return;
        var zh = _isChinese;
        await SaveAsync(async () =>
        {
            if (zh)
            {
                var root = IfboardSync.GetSyncRoot();
                if (!await ChineseUserDictService.DeleteAsync(root, IfboardSync.ResolveDeviceId(root), word))
                    throw new InvalidOperationException($"没能清除「{word}」的学习记录，请稍后再试。");
            }
            else
                await Task.Run(() => LearnedWordsService.ClearWords(Paths.RimeUserDir, [word]));
        });
    }

    private async void BlockWord_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string word }) return;
        await SaveAsync(() => Task.Run(() => LearnedWordsService.BlockWords(Paths.RimeUserDir, [word])));
    }

    private async void RestoreWord_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string word }) return;
        await SaveAsync(() => Task.Run(() => LearnedWordsService.UnblockWord(Paths.RimeUserDir, word)));
    }

    private async void ClearAll_Click(object sender, RoutedEventArgs e)
    {
        if (_isChinese || _isForgotten || _all.Count == 0 || _saving) return;
        var words = _all.Select(w => w.Word).ToArray();
        var res = MessageBox.Show(this,
            $"清除这 {words.Length} 个英文词的学习记录吗？\n\n同步后其他设备也会清除这些记录。以后还能重新学习。中文词和屏蔽表不受影响。",
            "清除英文学习记录", MessageBoxButton.YesNo, MessageBoxImage.Warning);
        if (res == MessageBoxResult.Yes)
            await SaveAsync(() => Task.Run(() => LearnedWordsService.ClearWords(Paths.RimeUserDir, words)));
    }
}
