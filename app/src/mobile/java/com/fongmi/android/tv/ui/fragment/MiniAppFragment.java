package com.fongmi.android.tv.ui.fragment;

import android.app.Activity;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.FragmentMiniAppBinding;
import com.fongmi.android.tv.miniapp.MiniEngine;
import com.fongmi.android.tv.miniapp.MiniItem;
import com.fongmi.android.tv.miniapp.MiniRule;
import com.fongmi.android.tv.miniapp.MiniStore;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.ui.activity.VideoActivity;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.web.WebHomeInlineVodStore;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 小程序（海阔规则）手机版第一版：规则卡片列表、导入（本地文件/粘贴 JSON/订阅链接）、
 * 分类、搜索、详情选集，lazyRule 解析后走现有播放器。电视版不接入。
 * 成人过滤默认开启时，成人规则整卡隐藏、成人分类/内容条目过滤（复用 AdultFilter）。
 */
public class MiniAppFragment extends BaseFragment {

    private enum Mode {RULES, ITEMS, DETAIL}

    private FragmentMiniAppBinding binding;
    private final Adapter adapter = new Adapter();
    private OnBackPressedCallback backCallback;
    private Mode mode = Mode.RULES;
    private MiniRule currentRule;
    private MiniItem detailItem;
    private String currentClassValue = "";
    private String currentKeyword = "";
    private int page = 1;
    private boolean searching;
    private boolean loading;
    private boolean refreshingSubscription;
    private int generation;

    private final ActivityResultLauncher<String[]> fileLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), this::onFilePicked);

    public static MiniAppFragment newInstance() {
        return new MiniAppFragment();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = FragmentMiniAppBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        GridLayoutManager layout = new GridLayoutManager(requireContext(), 3);
        layout.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override
            public int getSpanSize(int position) {
                return adapter.spanSize(position);
            }
        });
        binding.recycler.setLayoutManager(layout);
        binding.recycler.setAdapter(adapter);
        backCallback = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                goBack();
            }
        };
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), backCallback);
        showRules();
        refreshSubscriptionIfStale();
    }

    @Override
    protected void initEvent() {
        binding.back.setOnClickListener(view -> goBack());
        binding.importRule.setOnClickListener(view -> showImportMenu());
        binding.update.setOnClickListener(view -> refreshSubscriptions(true));
        binding.loadMore.setOnClickListener(view -> loadPage(page + 1, true));
        binding.searchGo.setOnClickListener(view -> startSearch());
        binding.searchInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startSearch();
                return true;
            }
            return false;
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        if (binding == null) return;
        // 屏蔽开关可能在设置里被改过：当前规则若已应隐藏，立即退回列表；列表页则按新设置重刷。
        if (mode != Mode.RULES && currentRule != null && currentRule.isHidden()) {
            showRules();
            Notify.show("该小程序已被屏蔽成人内容隐藏");
        } else if (mode == Mode.RULES) {
            showRules();
        }
        refreshSubscriptionIfStale();
    }

    // ---------- 规则列表 ----------

    private void showRules() {
        mode = Mode.RULES;
        currentRule = null;
        detailItem = null;
        generation++;
        loading = false;
        binding.title.setText("小程序");
        binding.back.setVisibility(View.GONE);
        binding.searchRow.setVisibility(View.GONE);
        binding.chipsScroll.setVisibility(View.GONE);
        binding.loadMore.setVisibility(View.GONE);
        binding.update.setVisibility(MiniStore.hasSubscription() ? View.VISIBLE : View.GONE);
        if (backCallback != null) backCallback.setEnabled(false);
        List<MiniRule> visible = MiniStore.visible();
        int hidden = MiniStore.all().size() - visible.size();
        adapter.setRules(visible);
        if (visible.isEmpty()) {
            binding.status.setText(hidden > 0
                    ? "暂无可显示的小程序（" + hidden + " 个已被屏蔽成人内容隐藏）\n点右上角「＋ 导入」添加规则"
                    : "暂无小程序\n点右上角「＋ 导入」：选本地文件、粘贴 JSON 或填订阅链接");
        } else {
            binding.status.setText(hidden > 0
                    ? "共 " + visible.size() + " 个（" + hidden + " 个已被屏蔽成人内容隐藏）· 长按卡片可删除"
                    : "共 " + visible.size() + " 个 · 长按卡片可删除");
        }
    }

    private void openRule(MiniRule rule) {
        if (rule.isHidden()) {
            Notify.show("该小程序已被屏蔽成人内容隐藏");
            showRules();
            return;
        }
        currentRule = rule;
        currentClassValue = "";
        currentKeyword = "";
        searching = false;
        mode = Mode.ITEMS;
        binding.title.setText(rule.title);
        binding.back.setVisibility(View.VISIBLE);
        binding.searchRow.setVisibility(TextUtils.isEmpty(rule.searchFind) ? View.GONE : View.VISIBLE);
        binding.searchInput.setText("");
        if (backCallback != null) backCallback.setEnabled(true);
        buildChips(rule);
        loadPage(1, false);
    }

    private void buildChips(MiniRule rule) {
        binding.chips.removeAllViews();
        List<MiniRule.Category> categories = new ArrayList<>();
        for (MiniRule.Category category : rule.categories()) {
            // 成人分类名在屏蔽开启时不展示（规则本身可见时仍逐个过滤）。
            if (AdultFilter.isEnabled() && AdultFilter.matches(category.name())) continue;
            categories.add(category);
        }
        binding.chipsScroll.setVisibility(categories.isEmpty() ? View.GONE : View.VISIBLE);
        addChip("首页", "", categories);
        for (MiniRule.Category category : categories) addChip(category.name(), category.value(), categories);
    }

    private void addChip(String name, String value, List<MiniRule.Category> categories) {
        TextView chip = new TextView(requireContext());
        chip.setText(name);
        chip.setTextSize(14);
        chip.setPadding(dp(14), dp(6), dp(14), dp(6));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMarginEnd(dp(8));
        chip.setLayoutParams(params);
        chip.setOnClickListener(view -> {
            if (loading) return;
            currentClassValue = value;
            currentKeyword = "";
            searching = false;
            buildChips(currentRule);
            loadPage(1, false);
        });
        boolean selected = !searching && TextUtils.equals(currentClassValue, value);
        chip.setTextColor(selected ? Color.WHITE : textColor(android.R.attr.textColorPrimary));
        chip.setBackgroundColor(selected ? 0xFF6750A4 : 0x22000000);
        binding.chips.addView(chip);
    }

    // ---------- 内容加载 ----------

    private void startSearch() {
        if (currentRule == null || loading) return;
        String keyword = binding.searchInput.getText() == null ? "" : binding.searchInput.getText().toString().trim();
        if (keyword.isEmpty()) {
            Notify.show("请输入搜索关键词");
            return;
        }
        currentKeyword = keyword;
        searching = true;
        buildChips(currentRule);
        loadPage(1, false);
    }

    private void loadPage(int targetPage, boolean append) {
        if (currentRule == null || loading) return;
        if (currentRule.isHidden()) {
            showRules();
            return;
        }
        loading = true;
        page = targetPage;
        int gen = ++generation;
        MiniRule rule = currentRule;
        String classValue = currentClassValue;
        String keyword = currentKeyword;
        boolean search = searching;
        binding.status.setText(append ? "正在加载更多…" : "正在加载…");
        binding.loadMore.setVisibility(View.GONE);
        Task.execute(() -> {
            try {
                List<MiniItem> items = search
                        ? MiniEngine.search(rule, keyword, targetPage)
                        : MiniEngine.find(rule, classValue, targetPage);
                List<MiniItem> visible = filterItems(items);
                App.post(() -> {
                    if (gen != generation || binding == null) return;
                    loading = false;
                    mode = Mode.ITEMS;
                    if (append) adapter.appendItems(visible);
                    else adapter.setItems(visible);
                    binding.status.setText(visible.isEmpty() && !append
                            ? "没有内容（规则可能已失效，或内容已被屏蔽成人内容过滤）"
                            : "第 " + targetPage + " 页 · 共 " + adapter.itemCount() + " 条");
                    binding.loadMore.setVisibility(visible.isEmpty() ? View.GONE : View.VISIBLE);
                    if (append && visible.isEmpty()) Notify.show("没有更多了");
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (gen != generation || binding == null) return;
                    loading = false;
                    binding.status.setText(e.getMessage());
                    if (!append) adapter.setItems(new ArrayList<>());
                });
            }
        });
    }

    private List<MiniItem> filterItems(List<MiniItem> items) {
        List<MiniItem> visible = new ArrayList<>();
        for (MiniItem item : items) if (!item.isHidden()) visible.add(item);
        return visible;
    }

    private void openDetail(MiniItem item) {
        if (currentRule == null || loading) return;
        if (item.isHidden() || currentRule.isHidden()) {
            Notify.show("该内容已被屏蔽成人内容隐藏");
            return;
        }
        loading = true;
        int gen = ++generation;
        MiniRule rule = currentRule;
        binding.status.setText("正在加载详情…");
        Task.execute(() -> {
            try {
                List<MiniItem> items = filterItems(MiniEngine.detail(rule, item.url));
                App.post(() -> {
                    if (gen != generation || binding == null) return;
                    loading = false;
                    if (items.isEmpty()) {
                        binding.status.setText("详情为空（规则可能已失效，或内容已被屏蔽成人内容过滤）");
                        return;
                    }
                    mode = Mode.DETAIL;
                    detailItem = item;
                    binding.title.setText(item.title);
                    binding.searchRow.setVisibility(View.GONE);
                    binding.chipsScroll.setVisibility(View.GONE);
                    binding.loadMore.setVisibility(View.GONE);
                    binding.status.setText("点选集播放");
                    adapter.setItems(items);
                    binding.recycler.scrollToPosition(0);
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (gen != generation || binding == null) return;
                    loading = false;
                    binding.status.setText(e.getMessage());
                });
            }
        });
    }

    private void onItemClick(MiniItem item) {
        if (item.isToast()) {
            Notify.show(item.toastText());
            return;
        }
        if (item.isText() && !item.isEpisode()) return;
        if (mode == Mode.DETAIL) {
            if (item.isLazy() || item.isMedia()) play(item, episodeItems());
            return;
        }
        if (item.isLazy() || item.isMedia()) {
            play(item, List.of(item));
        } else if (item.isHttp()) {
            openDetail(item);
        } else if (!item.url.isEmpty() && !item.url.startsWith("hiker://")) {
            Notify.show("第一版暂不支持打开这类链接：" + item.url);
        }
    }

    /** 详情页选集列表（排除头部大卡的重复第一集）。 */
    private List<MiniItem> episodeItems() {
        List<MiniItem> episodes = new ArrayList<>();
        for (MiniItem item : adapter.items()) {
            if ((item.isLazy() || item.isMedia()) && item.colType.toLowerCase().startsWith("text_")) episodes.add(item);
        }
        if (!episodes.isEmpty()) return episodes;
        for (MiniItem item : adapter.items()) if (item.isLazy() || item.isMedia()) episodes.add(item);
        return episodes;
    }

    /**
     * 走现有播放器：把选集组装成 WebHomeInlineVodStore 的 Vod，
     * lazy 令牌在播放时由 resolver 回 MiniEngine 解析直链并带 headers。
     */
    private void play(MiniItem clicked, List<MiniItem> episodes) {
        if (currentRule == null || episodes.isEmpty()) return;
        if (currentRule.isHidden() || clicked.isHidden()) {
            Notify.show("该内容已被屏蔽成人内容隐藏");
            return;
        }
        String ruleId = currentRule.id;
        String seriesTitle = mode == Mode.DETAIL && detailItem != null ? detailItem.title : clicked.title;
        String pic = !TextUtils.isEmpty(clicked.img) ? clicked.img
                : detailItem != null ? detailItem.img : "";
        JsonObject payload = new JsonObject();
        payload.addProperty("vod_name", seriesTitle);
        payload.addProperty("vod_pic", pic);
        payload.addProperty("vod_play_from", "小程序");
        JsonObject headers = new JsonObject();
        if (!TextUtils.isEmpty(currentRule.ua)) headers.addProperty("User-Agent", currentRule.ua);
        payload.add("headers", headers);
        JsonArray array = new JsonArray();
        Set<String> usedNames = new HashSet<>();
        String mark = "";
        for (int i = 0; i < episodes.size(); i++) {
            MiniItem episode = episodes.get(i);
            String name = TextUtils.isEmpty(episode.title) ? "第" + (i + 1) + "集" : episode.title;
            if (!usedNames.add(name)) name = name + " (" + (i + 1) + ")";
            usedNames.add(name);
            if (episode == clicked) mark = name;
            JsonObject object = new JsonObject();
            object.addProperty("name", name);
            object.addProperty("url", episode.url);
            object.addProperty("resolve", true);
            array.add(object);
        }
        if (mark.isEmpty() && array.size() > 0) mark = array.get(0).getAsJsonObject().get("name").getAsString();
        payload.add("episodes", array);
        String vodId = WebHomeInlineVodStore.put(payload, episodePayload -> {
            MiniRule rule = MiniStore.find(ruleId);
            if (rule != null && rule.isHidden()) throw new IllegalStateException("该内容已被屏蔽成人内容隐藏");
            String url = episodePayload.has("url") ? episodePayload.get("url").getAsString() : "";
            JsonObject resolved = new JsonObject();
            if (url.startsWith(MiniEngine.LAZY_PREFIX)) {
                MiniEngine.PlayResult result = MiniEngine.resolveLazy(url);
                resolved.addProperty("url", result.url());
                JsonObject playHeaders = new JsonObject();
                for (Map.Entry<String, String> entry : result.headers().entrySet()) {
                    playHeaders.addProperty(entry.getKey(), entry.getValue());
                }
                resolved.add("headers", playHeaders);
            } else {
                resolved.addProperty("url", url);
            }
            return resolved;
        });
        Activity activity = getActivity();
        if (activity != null) {
            VideoActivity.start(activity, WebHomeInlineVodStore.KEY, vodId, seriesTitle, pic, mark);
        }
    }

    private void goBack() {
        if (mode == Mode.DETAIL && currentRule != null) {
            mode = Mode.ITEMS;
            detailItem = null;
            binding.title.setText(currentRule.title);
            binding.searchRow.setVisibility(TextUtils.isEmpty(currentRule.searchFind) ? View.GONE : View.VISIBLE);
            buildChips(currentRule);
            loadPage(1, false);
        } else if (mode == Mode.ITEMS) {
            showRules();
        }
    }

    // ---------- 导入 / 订阅 / 删除 ----------

    private void showImportMenu() {
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("导入小程序规则")
                .setItems(new CharSequence[]{"选择本地文件", "粘贴 JSON", "订阅链接（自动更新）"}, (dialog, which) -> {
                    if (which == 0) fileLauncher.launch(new String[]{"*/*"});
                    else if (which == 1) showPasteDialog();
                    else showSubscriptionDialog();
                })
                .show();
    }

    private void onFilePicked(Uri uri) {
        if (uri == null) return;
        android.content.Context appContext = requireContext().getApplicationContext();
        Task.execute(() -> {
            try {
                String text;
                try (InputStream input = appContext.getContentResolver().openInputStream(uri)) {
                    if (input == null) throw new IllegalStateException("无法读取所选文件");
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
                    text = output.toString(StandardCharsets.UTF_8.name());
                }
                int count = MiniStore.importRules(MiniStore.parse(text, MiniRule.SOURCE_LOCAL, ""));
                App.post(() -> {
                    Notify.show(importMessage(count));
                    if (mode == Mode.RULES) showRules();
                });
            } catch (Exception e) {
                App.post(() -> Notify.show("导入失败：" + e.getMessage()));
            }
        });
    }

    private void showPasteDialog() {
        EditText input = dialogInput("粘贴规则 JSON（单个或数组）", true);
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("粘贴 JSON 导入")
                .setView(input)
                .setPositiveButton("导入", (dialog, which) -> {
                    String text = input.getText() == null ? "" : input.getText().toString();
                    Task.execute(() -> {
                        try {
                            int count = MiniStore.importRules(MiniStore.parse(text, MiniRule.SOURCE_PASTE, ""));
                            App.post(() -> {
                                Notify.show(importMessage(count));
                                if (mode == Mode.RULES) showRules();
                            });
                        } catch (Exception e) {
                            App.post(() -> Notify.show("导入失败：" + e.getMessage()));
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showSubscriptionDialog() {
        EditText input = dialogInput("https://… 订阅链接（返回规则 JSON/数组）", false);
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("订阅链接导入")
                .setMessage("订阅链接会保存，打开小程序页时过期自动更新，也可手动点「更新订阅」。")
                .setView(input)
                .setPositiveButton("导入", (dialog, which) -> {
                    String url = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        Notify.show("请输入有效的订阅链接");
                        return;
                    }
                    Notify.show("正在拉取订阅…");
                    Task.execute(() -> {
                        try {
                            int count = MiniStore.importSubscription(url);
                            App.post(() -> {
                                Notify.show(importMessage(count));
                                if (mode == Mode.RULES) showRules();
                            });
                        } catch (Exception e) {
                            App.post(() -> Notify.show("订阅导入失败：" + e.getMessage()));
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private EditText dialogInput(String hint, boolean multiline) {
        EditText input = new EditText(requireContext());
        input.setHint(hint);
        input.setTextSize(14);
        if (multiline) {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            input.setMinLines(6);
            input.setGravity(Gravity.TOP);
        } else {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            input.setSingleLine(true);
        }
        int padding = dp(20);
        input.setPadding(padding, dp(12), padding, dp(12));
        return input;
    }

    /** 导入提示不报成人规则标题：屏蔽开启时只说有规则被隐藏。 */
    private String importMessage(int count) {
        int hidden = MiniStore.all().size() - MiniStore.visible().size();
        return hidden > 0
                ? "已导入 " + count + " 个规则，其中有规则被屏蔽成人内容隐藏"
                : "已导入 " + count + " 个规则";
    }

    private void refreshSubscriptionIfStale() {
        if (MiniStore.subscriptionStale()) refreshSubscriptions(false);
    }

    private void refreshSubscriptions(boolean manual) {
        if (!MiniStore.hasSubscription()) {
            if (manual) Notify.show("还没有订阅规则");
            return;
        }
        if (refreshingSubscription) return;
        refreshingSubscription = true;
        if (manual) Notify.show("正在更新订阅…");
        Task.execute(() -> {
            int refreshed = MiniStore.refreshSubscriptions();
            App.post(() -> {
                refreshingSubscription = false;
                if (binding == null) return;
                if (manual) Notify.show(refreshed > 0 ? "订阅已更新" : "订阅更新失败，已保留旧规则");
                if (mode == Mode.RULES) showRules();
            });
        });
    }

    private void confirmDelete(MiniRule rule) {
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("删除小程序")
                .setMessage("删除「" + rule.title + "」？订阅规则删除后不再自动更新。")
                .setPositiveButton("删除", (dialog, which) -> {
                    MiniStore.delete(rule.id);
                    showRules();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- 列表适配 ----------

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                requireContext().getResources().getDisplayMetrics());
    }

    private int textColor(int attr) {
        TypedArray array = requireContext().getTheme().obtainStyledAttributes(new int[]{attr});
        int color = array.getColor(0, Color.BLACK);
        array.recycle();
        return color;
    }

    private class Adapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        private List<MiniRule> rules = new ArrayList<>();
        private List<MiniItem> items = new ArrayList<>();

        void setRules(List<MiniRule> list) {
            rules = list;
            items = new ArrayList<>();
            notifyDataSetChanged();
        }

        void setItems(List<MiniItem> list) {
            items = list;
            rules = new ArrayList<>();
            notifyDataSetChanged();
        }

        void appendItems(List<MiniItem> list) {
            int start = items.size();
            items.addAll(list);
            notifyItemRangeInserted(start, list.size());
        }

        List<MiniItem> items() {
            return items;
        }

        int itemCount() {
            return items.size();
        }

        int spanSize(int position) {
            if (mode == Mode.RULES) return 3;
            if (position < 0 || position >= items.size()) return 3;
            MiniItem item = items.get(position);
            if (item.isEpisode() && item.colType.toLowerCase().startsWith("text_")) return 1;
            if (item.isText()) return 3;
            return 1;
        }

        @Override
        public int getItemCount() {
            return mode == Mode.RULES ? rules.size() : items.size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout root = new LinearLayout(parent.getContext());
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(6), dp(6), dp(6), dp(6));
            root.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerView.ViewHolder(root) {
            };
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            LinearLayout root = (LinearLayout) holder.itemView;
            root.removeAllViews();
            root.setOnClickListener(null);
            root.setOnLongClickListener(null);
            if (mode == Mode.RULES) bindRule(root, rules.get(position));
            else bindItem(root, items.get(position));
        }

        private void bindRule(LinearLayout root, MiniRule rule) {
            root.setBackgroundColor(0x14000000);
            TextView title = text(root, rule.title, 17, true);
            title.setMaxLines(2);
            text(root, rule.displayMeta(), 13, false);
            if (!TextUtils.isEmpty(rule.className)) {
                TextView classes = text(root, rule.className.replace("&", " · "), 12, false);
                classes.setMaxLines(2);
                classes.setEllipsize(TextUtils.TruncateAt.END);
            }
            root.setOnClickListener(view -> openRule(rule));
            root.setOnLongClickListener(view -> {
                confirmDelete(rule);
                return true;
            });
        }

        private void bindItem(LinearLayout root, MiniItem item) {
            if (item.isEpisode() && item.colType.toLowerCase().startsWith("text_")) {
                root.setBackgroundColor(0x14000000);
                TextView label = text(root, item.title, 14, false);
                label.setGravity(Gravity.CENTER);
                label.setPadding(dp(4), dp(10), dp(4), dp(10));
                root.setOnClickListener(view -> onItemClick(item));
                return;
            }
            if (item.isText() && !item.isEpisode()) {
                root.setBackgroundColor(Color.TRANSPARENT);
                TextView label = text(root, item.title, item.colType.equals("rich_text") ? 14 : 16,
                        !item.colType.equals("rich_text"));
                label.setLineSpacing(0, 1.2f);
                return;
            }
            root.setBackgroundColor(Color.TRANSPARENT);
            ImageView image = new ImageView(root.getContext());
            image.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            root.addView(image);
            ImgUtil.load(item.title, item.img, image);
            TextView title = text(root, item.title, 14, false);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            if (!TextUtils.isEmpty(item.desc)) {
                TextView desc = text(root, item.desc, 12, false);
                desc.setMaxLines(1);
                desc.setEllipsize(TextUtils.TruncateAt.END);
            }
            root.setOnClickListener(view -> onItemClick(item));
        }

        private TextView text(LinearLayout root, String value, int sizeSp, boolean bold) {
            TextView view = new TextView(root.getContext());
            view.setText(value == null ? "" : value);
            view.setTextSize(sizeSp);
            view.setTextColor(textColor(android.R.attr.textColorPrimary));
            if (bold) view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
            view.setPadding(dp(4), dp(2), dp(4), dp(2));
            root.addView(view);
            return view;
        }
    }
}
