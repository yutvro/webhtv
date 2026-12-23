package com.fongmi.android.tv.ui.fragment;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
import com.fongmi.android.tv.miniapp.MiniCloud;
import com.fongmi.android.tv.miniapp.MiniEngine;
import com.fongmi.android.tv.miniapp.MiniImportExport;
import com.fongmi.android.tv.miniapp.MiniItem;
import com.fongmi.android.tv.miniapp.MiniRule;
import com.fongmi.android.tv.miniapp.MiniStore;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.ui.activity.VideoActivity;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.utils.FileUtil;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.web.WebHomeInlineVodStore;
import com.github.catvod.utils.Prefers;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 小程序（海阔规则）手机版：规则卡片（分组/搜索/列数/批量编辑）、导入
 * （文件 JSON·zip·hkzip / 粘贴 JSON / 链接 / 云口令 / 订阅管理）、导出
 * （JSON·zip·hkzip 文件 / 云口令·JSON 分享）、检查更新、编辑规则全字段、
 * 历史/收藏、分类与 sort/area/year 筛选、col_type 常用样式、详情选集播放。
 * 界面为本应用主题与简体中文；电视版不接入。
 *
 * <p>存储/云口令/导入导出直接调用 MiniStore / MiniCloud / MiniImportExport
 * 的实际 API（见 {@link Store}）；条目级历史/收藏无对应存储 API，仍存本页
 * Prefers，规则级收藏走 MiniStore.toggleFavorite。
 *
 * <p>成人过滤默认开启时：成人规则整卡隐藏、成人分类/筛选词/内容/历史/收藏
 * 条目一律过滤，导入/导出/剪贴板提示不泄露成人规则标题，不提供任何绕过入口。
 */
public class MiniAppFragment extends BaseFragment {

    private enum Mode {
        RULES,
        ITEMS,
        DETAIL,
        HISTORY,
        FAVORITES,
    }

    /** 网格总跨度：可被 1~6 列与 text_2~text_5 整除。 */
    // 背景随主程序壁纸玻璃（根透明透 CustomWallView）：卡/标签/搜索框不用不透明
    // colorSurface/secondaryContainer（深色主题近黑、盖住壁纸即纯黑底），改主题色
    // 半透明玻璃（混 primary 并压暗，透壁纸且白字可读）；选中态 primary + onPrimary。
    // 弹窗表单仍用主题 textColorPrimary/Secondary 成套，不走玻璃白字。
    private static final int GLASS_INK = Color.WHITE;
    private static final int GLASS_MUTED = 0xCCFFFFFF;
    private static final int GLASS_STROKE = 0x4DFFFFFF;

    /** 主题色玻璃：与 primary 混色带主题色相，压暗到白字可读，再半透明透壁纸。 */
    private static int glass(Context context, int color, int alpha) {
        int primary = ResUtil.colorPrimary(context);
        int r = (Color.red(color) * 55 + Color.red(primary) * 45) / 100;
        int g = (Color.green(color) * 55 + Color.green(primary) * 45) / 100;
        int b = (Color.blue(color) * 55 + Color.blue(primary) * 45) / 100;
        double luminance = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
        if (luminance > 0.42) {
            double scale = 0.42 / luminance;
            r = (int) (r * scale);
            g = (int) (g * scale);
            b = (int) (b * scale);
        }
        return Color.argb(alpha, r, g, b);
    }

    private static final int SPAN_TOTAL = 60;
    private static final String KEY_COLUMNS = "mini_ui_columns";
    private static final String KEY_GROUP = "mini_ui_group";
    private static final String KEY_CLIPBOARD_SEEN = "mini_ui_clipboard_seen";
    private static final Pattern YEAR_PATTERN = Pattern.compile("(19|20)\\d{2}");
    private static final String[] KNOWN_AREAS = {
        "大陆",
        "中国大陆",
        "香港",
        "中国香港",
        "台湾",
        "中国台湾",
        "美国",
        "日本",
        "韩国",
        "英国",
        "法国",
        "德国",
        "印度",
        "泰国",
        "新加坡",
        "加拿大",
        "澳大利亚",
        "其他",
    };

    private FragmentMiniAppBinding binding;
    private final Adapter adapter = new Adapter();
    private OnBackPressedCallback backCallback;
    private Mode mode = Mode.RULES;
    private MiniRule currentRule;
    private MiniItem detailItem;
    private String currentClassValue = "";
    private String currentKeyword = "";
    private String ruleKeyword = "";
    private String currentGroup = "";
    private int columns = 3;
    private int page = 1;
    private boolean searching;
    private boolean loading;
    private boolean refreshingSubscription;
    private boolean editing;
    private boolean filtersVisible = true;
    private int generation;
    private final Set<String> selectedIds = new LinkedHashSet<>();
    private final Map<String, String> filterValues = new LinkedHashMap<>();
    private List<MiniItem> rawItems = new ArrayList<>();
    private byte[] pendingExportBytes;
    private int pendingExportCount;

    private final ActivityResultLauncher<String[]> fileLauncher = registerForActivityResult(
        new ActivityResultContracts.OpenDocument(),
        this::onFilePicked
    );
    private final ActivityResultLauncher<String> exportLauncher = registerForActivityResult(
        new ActivityResultContracts.CreateDocument("application/octet-stream"),
        this::onExportTargetPicked
    );

    public static MiniAppFragment newInstance() {
        return new MiniAppFragment();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return (binding = FragmentMiniAppBinding.inflate(inflater, container, false));
    }

    @Override
    protected void initView() {
        // 背景随主程序系统壁纸：根透明透出 HomeActivity 的 CustomWallView，
        // 不再用 colorSurfaceVariant 不透明底盖住壁纸（顶栏同理见布局）。
        binding.getRoot().setBackgroundColor(Color.TRANSPARENT);
        binding.ruleSearchRow.setBackground(searchBackground());
        binding.searchRow.setBackground(searchBackground());
        columns = clampColumns(Prefers.getInt(KEY_COLUMNS, 3));
        currentGroup = Prefers.getString(KEY_GROUP, "");
        GridLayoutManager layout = new GridLayoutManager(requireContext(), SPAN_TOTAL);
        layout.setSpanSizeLookup(
            new GridLayoutManager.SpanSizeLookup() {
                @Override
                public int getSpanSize(int position) {
                    return adapter.spanSize(position);
                }
            }
        );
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
        binding.actionSearch.setOnClickListener(view -> onActionSearch());
        binding.actionFilter.setOnClickListener(view -> onActionFilter());
        binding.actionHistory.setOnClickListener(view -> showRecords(Mode.HISTORY));
        binding.actionFavorite.setOnClickListener(view -> onActionFavorite());
        binding.actionEdit.setOnClickListener(view -> onActionEdit());
        binding.actionMore.setOnClickListener(view -> showMoreMenu());
        binding.loadMore.setOnClickListener(view -> loadPage(page + 1, true));
        binding.searchGo.setOnClickListener(view -> startSearch());
        binding.searchInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startSearch();
                return true;
            }
            return false;
        });
        binding.ruleSearchClear.setOnClickListener(view -> {
            binding.ruleSearchInput.setText("");
            ruleKeyword = "";
            if (mode == Mode.RULES) showRules();
        });
        binding.ruleSearchInput.addTextChangedListener(
            new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                    ruleKeyword = s == null ? "" : s.toString().trim();
                    binding.ruleSearchClear.setVisibility(ruleKeyword.isEmpty() ? View.GONE : View.VISIBLE);
                    if (mode == Mode.RULES) refreshRuleList();
                }

                @Override
                public void afterTextChanged(Editable s) {}
            }
        );
        binding.batchAll.setOnClickListener(view -> selectAllVisible());
        binding.batchExport.setOnClickListener(view -> {
            if (selectedIds.isEmpty()) Notify.show(R.string.mini_batch_none);
            else showExportMenu(new ArrayList<>(selectedIds));
        });
        binding.batchDelete.setOnClickListener(view -> confirmBatchDelete());
        binding.batchDone.setOnClickListener(view -> setEditing(false));
        binding.importButton.setOnClickListener(view -> showImportMenu());
    }

    @Override
    public void onResume() {
        super.onResume();
        if (binding == null) return;
        // 屏蔽开关可能在设置里被改过：当前规则若已应隐藏，立即退回列表；列表/记录页按新设置重刷。
        if ((mode == Mode.ITEMS || mode == Mode.DETAIL) && currentRule != null && currentRule.isHidden()) {
            showRules();
            Notify.show(R.string.mini_hidden_rule);
        } else if (mode == Mode.RULES) {
            showRules();
        } else if (mode == Mode.HISTORY || mode == Mode.FAVORITES) {
            showRecords(mode);
        }
        refreshSubscriptionIfStale();
        checkClipboardCloudCode();
    }

    // ---------- 顶栏动作 ----------

    private void onActionSearch() {
        if (mode == Mode.RULES) {
            binding.ruleSearchInput.requestFocus();
        } else if (mode == Mode.ITEMS) {
            if (binding.searchRow.getVisibility() == View.VISIBLE) binding.searchInput.requestFocus();
            else Notify.show(R.string.mini_search_in_rule_hint);
        }
    }

    private void onActionFilter() {
        if (mode == Mode.RULES) {
            showColumnsDialog();
        } else if (mode == Mode.ITEMS) {
            filtersVisible = !filtersVisible;
            buildFilterRows();
        }
    }

    private void onActionFavorite() {
        if (mode == Mode.DETAIL && detailItem != null && currentRule != null) {
            toggleFavorite(currentRule, detailItem);
        } else {
            showRecords(Mode.FAVORITES);
        }
    }

    private void onActionEdit() {
        if (mode == Mode.RULES) {
            setEditing(!editing);
        } else if (currentRule != null && !currentRule.isHidden()) {
            showEditRuleDialog(currentRule, false);
        }
    }

    private void showMoreMenu() {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (mode == Mode.RULES) {
            labels.add(getString(R.string.mini_import_title));
            actions.add(this::showImportMenu);
            labels.add(getString(R.string.mini_export_title));
            actions.add(() ->
                showExportMenu(editing && !selectedIds.isEmpty() ? new ArrayList<>(selectedIds) : visibleRuleIds())
            );
            labels.add(getString(R.string.mini_check_update));
            actions.add(this::checkUpdates);
            labels.add(getString(R.string.mini_subscription_manage));
            actions.add(this::showSubscriptionManage);
            labels.add(getString(R.string.mini_new_rule));
            actions.add(() -> showEditRuleDialog(new MiniRule(), true));
            labels.add(getString(R.string.mini_new_group));
            actions.add(this::showNewGroupDialog);
            labels.add(getString(R.string.mini_columns));
            actions.add(this::showColumnsDialog);
        } else if (mode == Mode.HISTORY || mode == Mode.FAVORITES) {
            boolean history = mode == Mode.HISTORY;
            labels.add(getString(history ? R.string.mini_clear_history : R.string.mini_clear_favorites));
            actions.add(() -> confirmClearRecords(history));
        } else if (currentRule != null) {
            labels.add(getString(R.string.mini_edit_rule));
            actions.add(() -> showEditRuleDialog(currentRule, false));
            labels.add(getString(R.string.mini_move_to_group));
            actions.add(() -> showMoveToGroupDialog(currentRule));
            labels.add(getString(R.string.mini_export_title));
            actions.add(() -> showExportMenu(List.of(currentRule.id)));
            labels.add(getString(R.string.mini_check_update));
            actions.add(() -> checkUpdates(currentRule));
        }
        if (labels.isEmpty()) return;
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_more)
            .setItems(labels.toArray(new CharSequence[0]), (dialog, which) -> actions.get(which).run())
            .show();
    }

    private void updateChrome() {
        boolean rules = mode == Mode.RULES;
        boolean records = mode == Mode.HISTORY || mode == Mode.FAVORITES;
        binding.back.setVisibility(rules ? View.GONE : View.VISIBLE);
        binding.groupsScroll.setVisibility(rules ? View.VISIBLE : View.GONE);
        binding.ruleSearchRow.setVisibility(rules ? View.VISIBLE : View.GONE);
        binding.importButton.setVisibility(rules && !editing ? View.VISIBLE : View.GONE);
        if (rules || records || mode == Mode.DETAIL) {
            binding.searchRow.setVisibility(View.GONE);
            binding.chipsScroll.setVisibility(View.GONE);
            binding.filterRows.setVisibility(View.GONE);
            binding.loadMore.setVisibility(View.GONE);
        }
        binding.actionSearch.setVisibility(mode == Mode.ITEMS ? View.VISIBLE : View.GONE);
        binding.actionFilter.setVisibility(mode == Mode.ITEMS ? View.VISIBLE : View.GONE);
        binding.actionHistory.setVisibility(mode == Mode.HISTORY ? View.GONE : View.VISIBLE);
        binding.actionFavorite.setVisibility(View.VISIBLE);
        binding.actionEdit.setVisibility(records ? View.GONE : View.VISIBLE);
        binding.batchBar.setVisibility(rules && editing ? View.VISIBLE : View.GONE);
        if (backCallback != null) backCallback.setEnabled(!rules || editing);
        updateBatchCount();
    }

    // ---------- 规则列表 / 分组 / 列数 ----------

    private void showRules() {
        mode = Mode.RULES;
        currentRule = null;
        detailItem = null;
        generation++;
        loading = false;
        binding.title.setText(R.string.mini_title);
        buildGroupChips();
        updateChrome();
        refreshRuleList();
    }

    /** 当前分组 + 搜索词过滤后的可见规则（成人规则已由 MiniStore.visible 隐藏）。 */
    private List<MiniRule> filteredRules() {
        List<MiniRule> result = new ArrayList<>();
        Set<String> commonIds = "\uFFFCcommon".equals(currentGroup) ? commonRuleIds() : Collections.emptySet();
        for (MiniRule rule : MiniStore.visible()) {
            String ruleGroup = MiniStore.groupOf(rule).trim();
            if ("\uFFFCcommon".equals(currentGroup)) {
                if (!commonIds.contains(rule.id)) continue;
            } else if ("\uFFFCungrouped".equals(currentGroup)) {
                if (!ruleGroup.isEmpty()) continue;
            } else if (!currentGroup.isEmpty() && !currentGroup.equals(ruleGroup)) continue;
            if (!ruleKeyword.isEmpty()) {
                String haystack = (rule.title + " " + rule.author + " " + MiniStore.groupOf(rule)).toLowerCase(Locale.ROOT);
                if (!haystack.contains(ruleKeyword.toLowerCase(Locale.ROOT))) continue;
            }
            result.add(rule);
        }
        return result;
    }

    /** 常用 = 最近打开 + 收藏（去重，最多 6 个），只含当前可见规则。 */
    private Set<String> commonRuleIds() {
        Set<String> visibleIds = visibleRuleIdsAll();
        Set<String> ids = new LinkedHashSet<>();
        for (MiniRule rule : MiniStore.recentRules()) if (visibleIds.contains(rule.id)) ids.add(rule.id);
        for (MiniRule rule : MiniStore.favorites()) if (visibleIds.contains(rule.id)) ids.add(rule.id);
        Set<String> result = new LinkedHashSet<>();
        for (String id : ids) {
            if (result.size() >= 6) break;
            result.add(id);
        }
        return result;
    }

    /**
     * 分组简洁版分区：全部时先「常用」（最近+收藏，不与下方重复），
     * 再按用户分组顺序、规则自带分组、未分组排列；选了某分组只显示该组。
     */
    private Map<String, List<MiniRule>> ruleSections(List<MiniRule> visible) {
        Map<String, List<MiniRule>> sections = new LinkedHashMap<>();
        if (visible.isEmpty()) return sections;
        if ("\uFFFCcommon".equals(currentGroup)) {
            sections.put(getString(R.string.mini_common), visible);
            return sections;
        }
        List<MiniRule> rest = new ArrayList<>(visible);
        if (currentGroup.isEmpty()) {
            Set<String> commonIds = commonRuleIds();
            List<MiniRule> common = new ArrayList<>();
            for (MiniRule rule : visible) if (commonIds.contains(rule.id)) common.add(rule);
            // 按最近/收藏顺序排常用。
            List<String> commonOrder = new ArrayList<>(commonIds);
            common.sort(Comparator.comparingInt(rule -> commonOrder.indexOf(rule.id)));
            if (!common.isEmpty()) {
                sections.put(getString(R.string.mini_common), common);
                rest.removeAll(common);
            }
        }
        Map<String, List<MiniRule>> byGroup = new LinkedHashMap<>();
        for (MiniRule rule : rest) {
            String group = MiniStore.groupOf(rule).trim();
            String label = group.isEmpty() ? getString(R.string.mini_ungrouped) : group;
            byGroup.computeIfAbsent(label, key -> new ArrayList<>()).add(rule);
        }
        for (String group : Store.groups()) {
            List<MiniRule> list = byGroup.remove(group);
            if (list != null) sections.put(group, list);
        }
        String ungrouped = getString(R.string.mini_ungrouped);
        List<MiniRule> ungroupedList = byGroup.remove(ungrouped);
        sections.putAll(byGroup);
        if (ungroupedList != null) sections.put(ungrouped, ungroupedList);
        return sections;
    }

    private List<String> visibleRuleIds() {
        List<String> ids = new ArrayList<>();
        for (MiniRule rule : filteredRules()) ids.add(rule.id);
        return ids;
    }

    private void refreshRuleList() {
        if (binding == null || mode != Mode.RULES) return;
        List<MiniRule> visible = filteredRules();
        int hidden = MiniStore.all().size() - MiniStore.visible().size();
        selectedIds.retainAll(visibleRuleIdsAll());
        adapter.setRuleSections(ruleSections(visible));
        if (visible.isEmpty()) {
            if (!ruleKeyword.isEmpty() || !currentGroup.isEmpty()) {
                binding.status.setText(R.string.mini_no_match);
            } else if (hidden > 0) {
                binding.status.setText(getString(R.string.mini_rules_empty_hidden, hidden));
            } else {
                binding.status.setText(R.string.mini_rules_empty);
            }
        } else {
            String count =
                hidden > 0
                    ? getString(R.string.mini_rule_count_hidden, visible.size(), hidden)
                    : getString(R.string.mini_rule_total, visible.size());
            binding.status.setText(count);
        }
        updateBatchCount();
    }

    private Set<String> visibleRuleIdsAll() {
        Set<String> ids = new HashSet<>();
        for (MiniRule rule : MiniStore.visible()) ids.add(rule.id);
        return ids;
    }

    private void buildGroupChips() {
        binding.groups.removeAllViews();
        List<String> groups = Store.groups();
        // 当前分组已被删除时回到全部。
        if (
            !currentGroup.isEmpty() &&
            !"\uFFFCungrouped".equals(currentGroup) &&
            !"\uFFFCcommon".equals(currentGroup) &&
            !groups.contains(currentGroup)
        ) {
            currentGroup = "";
            Prefers.put(KEY_GROUP, "");
        }
        addGroupChip(getString(R.string.mini_all_groups), "", false);
        if (!commonRuleIds().isEmpty()) addGroupChip(getString(R.string.mini_common), "\uFFFCcommon", false);
        boolean hasUngrouped = false;
        for (MiniRule rule : MiniStore.visible()) {
            if (TextUtils.isEmpty(MiniStore.groupOf(rule))) {
                hasUngrouped = true;
                break;
            }
        }
        if (hasUngrouped && !groups.isEmpty()) addGroupChip(
            getString(R.string.mini_ungrouped),
            "\uFFFCungrouped",
            false
        );
        for (String group : groups) addGroupChip(group, group, true);
        TextView add = chipView(getString(R.string.mini_new_group), false);
        add.setOnClickListener(view -> showNewGroupDialog());
        binding.groups.addView(add);
    }

    private void addGroupChip(String label, String value, boolean deletable) {
        // 未分组用哨兵值区分「全部」；过滤时在 filteredRules 前先归一。
        TextView chip = chipView(label, TextUtils.equals(currentGroup, value));
        chip.setOnClickListener(view -> {
            currentGroup = value;
            Prefers.put(KEY_GROUP, currentGroup);
            buildGroupChips();
            refreshRuleList();
        });
        if (deletable) {
            chip.setOnLongClickListener(view -> {
                confirmDeleteGroup(value);
                return true;
            });
        }
        binding.groups.addView(chip);
    }

    private void showNewGroupDialog() {
        EditText input = dialogInput(getString(R.string.mini_group_name_hint), false);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_new_group)
            .setView(input)
            .setPositiveButton(R.string.mini_ok, (dialog, which) -> {
                String name = textOf(input);
                if (name.isEmpty()) {
                    Notify.show(R.string.mini_group_empty_name);
                    return;
                }
                if (AdultFilter.isEnabled() && AdultFilter.matches(name)) {
                    Notify.show(R.string.mini_hidden_item);
                    return;
                }
                if (Store.groups().contains(name)) {
                    Notify.show(R.string.mini_group_exists);
                    return;
                }
                Store.addGroup(name);
                currentGroup = name;
                Prefers.put(KEY_GROUP, name);
                Notify.show(R.string.mini_group_created);
                if (mode == Mode.RULES) showRules();
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void confirmDeleteGroup(String group) {
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_delete_group)
            .setMessage(getString(R.string.mini_delete_group_msg, group))
            .setPositiveButton(R.string.mini_delete, (dialog, which) -> {
                boolean removed = Store.removeGroup(group);
                if (group.equals(currentGroup)) {
                    currentGroup = "";
                    Prefers.put(KEY_GROUP, "");
                }
                Notify.show(removed ? R.string.mini_group_deleted : R.string.mini_group_intrinsic);
                if (mode == Mode.RULES) showRules();
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void showMoveToGroupDialog(MiniRule rule) {
        List<String> groups = new ArrayList<>(Store.groups());
        List<String> labels = new ArrayList<>();
        labels.add(getString(R.string.mini_ungrouped));
        labels.addAll(groups);
        labels.add(getString(R.string.mini_new_group));
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_move_to_group)
            .setItems(labels.toArray(new CharSequence[0]), (dialog, which) -> {
                if (which == labels.size() - 1) {
                    showNewGroupForRule(rule);
                } else {
                    Store.setRuleGroup(rule, which == 0 ? "" : groups.get(which - 1));
                    Notify.show(R.string.mini_rule_saved);
                    if (mode == Mode.RULES) showRules();
                }
            })
            .show();
    }

    private void showNewGroupForRule(MiniRule rule) {
        EditText input = dialogInput(getString(R.string.mini_group_name_hint), false);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_new_group)
            .setView(input)
            .setPositiveButton(R.string.mini_ok, (dialog, which) -> {
                String name = textOf(input);
                if (name.isEmpty()) {
                    Notify.show(R.string.mini_group_empty_name);
                    return;
                }
                Store.addGroup(name);
                Store.setRuleGroup(rule, name);
                if (mode == Mode.RULES) showRules();
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void showColumnsDialog() {
        CharSequence[] labels = new CharSequence[6];
        for (int i = 1; i <= 6; i++) labels[i - 1] = getString(R.string.mini_columns_value, i);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_columns)
            .setSingleChoiceItems(labels, columns - 1, (dialog, which) -> {
                columns = which + 1;
                Prefers.put(KEY_COLUMNS, columns);
                adapter.notifyDataSetChanged();
                dialog.dismiss();
            })
            .show();
    }

    private static int clampColumns(int value) {
        return Math.max(1, Math.min(6, value));
    }

    // ---------- 打开规则 / 分类 / 筛选 ----------

    private void openRule(MiniRule rule) {
        if (rule.isHidden()) {
            Notify.show(R.string.mini_hidden_rule);
            showRules();
            return;
        }
        currentRule = rule;
        detailItem = null;
        currentClassValue = "";
        currentKeyword = "";
        searching = false;
        filterValues.clear();
        filtersVisible = true;
        MiniStore.recordRuleOpened(rule.id);
        mode = Mode.ITEMS;
        binding.title.setText(rule.title);
        binding.searchInput.setText("");
        binding.searchRow.setVisibility(TextUtils.isEmpty(rule.searchFind) ? View.GONE : View.VISIBLE);
        updateChrome();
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
        addCategoryChip(getString(R.string.mini_home), "");
        for (MiniRule.Category category : categories) addCategoryChip(category.name(), category.value());
    }

    private void addCategoryChip(String name, String value) {
        TextView chip = chipView(name, !searching && TextUtils.equals(currentClassValue, value));
        chip.setOnClickListener(view -> {
            if (loading || currentRule == null) return;
            currentClassValue = value;
            currentKeyword = "";
            searching = false;
            buildChips(currentRule);
            loadPage(1, false);
        });
        binding.chips.addView(chip);
    }

    /**
     * sort/area/year 筛选 chips：优先读规则同名字段（& 或 , 分隔的候选值，
     * 未来 MiniRule 全字段），没有时从已加载条目的标题/简介推导年份与地区；
     * 排序提供默认/标题/年份。成人词候选在屏蔽开启时不展示。
     * 引擎若提供 find(rule,class,page,sort,area,year) 则服务端筛选，否则本地过滤当前列表。
     */
    private void buildFilterRows() {
        binding.filterRows.removeAllViews();
        if (mode != Mode.ITEMS || currentRule == null || !filtersVisible) {
            binding.filterRows.setVisibility(View.GONE);
            return;
        }
        Map<String, List<String>> options = filterOptions();
        boolean any = false;
        for (Map.Entry<String, List<String>> entry : options.entrySet()) {
            if (entry.getValue().size() < 2) continue;
            any = true;
            binding.filterRows.addView(filterRow(entry.getKey(), entry.getValue()));
        }
        binding.filterRows.setVisibility(any ? View.VISIBLE : View.GONE);
    }

    private Map<String, List<String>> filterOptions() {
        Map<String, List<String>> options = new LinkedHashMap<>();
        List<String> sorts = categoryNames(currentRule.sorts());
        options.put("sort", sorts.isEmpty() ? Arrays.asList("默认", "标题", "最新年份") : sorts);
        List<String> areas = categoryNames(currentRule.areas());
        if (areas.isEmpty()) {
            areas = new ArrayList<>();
            for (String area : KNOWN_AREAS) {
                for (MiniItem item : rawItems) {
                    if ((item.title + item.desc).contains(area)) {
                        areas.add(area);
                        break;
                    }
                }
            }
        }
        options.put("area", areas);
        List<String> years = categoryNames(currentRule.years());
        if (years.isEmpty()) {
            Set<String> found = new LinkedHashSet<>();
            for (MiniItem item : rawItems) {
                Matcher matcher = YEAR_PATTERN.matcher(item.title + " " + item.desc);
                while (matcher.find()) found.add(matcher.group());
            }
            years = new ArrayList<>(found);
            Collections.sort(years, Comparator.reverseOrder());
        }
        options.put("year", years);
        // 成人筛选词不展示。
        if (AdultFilter.isEnabled()) {
            for (List<String> values : options.values()) values.removeIf(AdultFilter::matches);
        }
        return options;
    }

    private List<String> categoryNames(List<MiniRule.Category> categories) {
        List<String> result = new ArrayList<>();
        for (MiniRule.Category category : categories) {
            if (!category.name().isEmpty() && !result.contains(category.name())) result.add(category.name());
        }
        return result;
    }

    private View filterRow(String key, List<String> values) {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = new TextView(requireContext());
        label.setText(
            "sort".equals(key) ? R.string.mini_sort : "area".equals(key) ? R.string.mini_area : R.string.mini_year
        );
        label.setTextSize(13);
        label.setTextColor(GLASS_MUTED);
        label.setSingleLine(true);
        label.setPadding(0, dp(4), dp(8), dp(4));
        row.addView(label);
        HorizontalScrollView scroll = new HorizontalScrollView(requireContext());
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(requireContext());
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        String selected = filterValues.getOrDefault(key, "");
        TextView all = chipView(getString(R.string.mini_filter_all), selected.isEmpty());
        all.setOnClickListener(view -> applyFilter(key, ""));
        chips.addView(all);
        for (String value : values) {
            if ("默认".equals(value)) continue;
            TextView chip = chipView(value, value.equals(selected));
            chip.setOnClickListener(view -> applyFilter(key, value));
            chips.addView(chip);
        }
        scroll.addView(chips);
        row.addView(scroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    private void applyFilter(String key, String value) {
        if (value.isEmpty()) filterValues.remove(key);
        else filterValues.put(key, value);
        buildFilterRows();
        if (Store.hasEngineFilter(currentRule, filterValues)) {
            loadPage(1, false);
        } else {
            adapter.setItems(applyLocalFilters(rawItems));
            binding.status.setText(filterSummary());
        }
    }

    private String filterSummary() {
        if (filterValues.isEmpty()) return getString(R.string.mini_page_status, page, adapter.itemCount());
        return (
            getString(R.string.mini_filter_applied, TextUtils.join(" · ", filterValues.values())) +
            " · " +
            getString(R.string.mini_page_status, page, adapter.itemCount())
        );
    }

    private List<MiniItem> applyLocalFilters(List<MiniItem> items) {
        List<MiniItem> result = new ArrayList<>();
        String area = filterValues.getOrDefault("area", "");
        String year = filterValues.getOrDefault("year", "");
        for (MiniItem item : items) {
            String text = item.title + " " + item.desc;
            if (!area.isEmpty() && !text.contains(area)) continue;
            if (!year.isEmpty() && !text.contains(year)) continue;
            result.add(item);
        }
        String sort = filterValues.getOrDefault("sort", "");
        if ("标题".equals(sort)) {
            result.sort(Comparator.comparing(item -> item.title == null ? "" : item.title));
        } else if ("最新年份".equals(sort)) {
            result.sort((a, b) -> Integer.compare(yearOf(b), yearOf(a)));
        }
        return result;
    }

    private int yearOf(MiniItem item) {
        Matcher matcher = YEAR_PATTERN.matcher(item.title + " " + item.desc);
        int year = 0;
        while (matcher.find()) year = Math.max(year, Integer.parseInt(matcher.group()));
        return year;
    }

    // ---------- 内容加载 / 详情 / 播放 ----------

    private void startSearch() {
        if (currentRule == null || loading) return;
        String keyword = textOf(binding.searchInput);
        if (keyword.isEmpty()) {
            Notify.show(R.string.mini_enter_keyword);
            return;
        }
        if (AdultFilter.isEnabled() && AdultFilter.matches(keyword)) {
            Notify.show(R.string.mini_hidden_item);
            return;
        }
        currentKeyword = keyword;
        searching = true;
        MiniStore.addSearchHistory(keyword);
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
        Map<String, String> filters = new LinkedHashMap<>(filterValues);
        binding.status.setText(append ? R.string.mini_loading_more : R.string.mini_loading);
        binding.loadMore.setVisibility(View.GONE);
        Task.execute(() -> {
            try {
                List<MiniItem> items;
                if (search) {
                    items = MiniEngine.search(rule, keyword, targetPage);
                } else if (Store.hasEngineFilter(rule, filters)) {
                    items = Store.engineFind(rule, classValue, targetPage, filters);
                } else {
                    items = MiniEngine.find(rule, classValue, targetPage);
                }
                List<MiniItem> visible = filterItems(items);
                App.post(() -> {
                    if (gen != generation || binding == null) return;
                    loading = false;
                    mode = Mode.ITEMS;
                    if (append) {
                        rawItems.addAll(visible);
                    } else {
                        rawItems = new ArrayList<>(visible);
                    }
                    if (append && filterValues.isEmpty()) adapter.appendItems(visible);
                    else adapter.setItems(applyLocalFilters(rawItems));
                    buildFilterRows();
                    binding.status.setText(
                        visible.isEmpty() && !append ? getString(R.string.mini_no_content) : filterSummary()
                    );
                    binding.loadMore.setVisibility(visible.isEmpty() ? View.GONE : View.VISIBLE);
                    if (append && visible.isEmpty()) Notify.show(R.string.mini_no_more);
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (gen != generation || binding == null) return;
                    loading = false;
                    binding.status.setText(e.getMessage());
                    if (!append) {
                        rawItems = new ArrayList<>();
                        adapter.setItems(new ArrayList<>());
                    }
                });
            }
        });
    }

    private List<MiniItem> filterItems(List<MiniItem> items) {
        List<MiniItem> visible = new ArrayList<>();
        if (items != null) for (MiniItem item : items) if (item != null && !item.isHidden()) visible.add(item);
        return visible;
    }

    private void openDetail(MiniItem item) {
        if (currentRule == null || loading) return;
        if (item.isHidden() || currentRule.isHidden()) {
            Notify.show(R.string.mini_hidden_item);
            return;
        }
        loading = true;
        int gen = ++generation;
        MiniRule rule = currentRule;
        binding.status.setText(R.string.mini_loading_detail);
        Task.execute(() -> {
            try {
                List<MiniItem> items = filterItems(MiniEngine.detail(rule, item.url));
                App.post(() -> {
                    if (gen != generation || binding == null) return;
                    loading = false;
                    if (items.isEmpty()) {
                        binding.status.setText(R.string.mini_detail_empty);
                        return;
                    }
                    mode = Mode.DETAIL;
                    detailItem = item;
                    rawItems = new ArrayList<>(items);
                    binding.title.setText(item.title);
                    updateChrome();
                    binding.status.setText(R.string.mini_pick_episode);
                    adapter.setItems(items);
                    binding.recycler.scrollToPosition(0);
                    Store.addHistory(rule, item);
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
            Notify.show(getString(R.string.mini_unsupported_link, item.url));
        }
    }

    private void onItemLongClick(MiniItem item) {
        if (currentRule == null || item.isText()) return;
        boolean favorite = Store.isFavorite(currentRule, item);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(item.title)
            .setItems(
                new CharSequence[] {
                    getString(R.string.mini_open),
                    getString(favorite ? R.string.mini_favorite_remove : R.string.mini_favorite_add),
                },
                (dialog, which) -> {
                    if (which == 0) onItemClick(item);
                    else toggleFavorite(currentRule, item);
                }
            )
            .show();
    }

    private void toggleFavorite(MiniRule rule, MiniItem item) {
        if (rule == null || item == null || rule.isHidden() || item.isHidden()) {
            Notify.show(R.string.mini_hidden_item);
            return;
        }
        boolean nowFavorite = Store.toggleFavorite(rule, item);
        Notify.show(nowFavorite ? R.string.mini_favorited : R.string.mini_unfavorited);
    }

    /** 详情页选集列表（排除头部大卡的重复第一集）。 */
    private List<MiniItem> episodeItems() {
        List<MiniItem> episodes = new ArrayList<>();
        for (MiniItem item : adapter.items()) {
            if ((item.isLazy() || item.isMedia()) && item.colType.toLowerCase(Locale.ROOT).startsWith("text_")) {
                episodes.add(item);
            }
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
            Notify.show(R.string.mini_hidden_item);
            return;
        }
        Store.addHistory(currentRule, detailItem != null ? detailItem : clicked);
        String ruleId = currentRule.id;
        String seriesTitle = mode == Mode.DETAIL && detailItem != null ? detailItem.title : clicked.title;
        String pic = !TextUtils.isEmpty(clicked.img) ? clicked.img : detailItem != null ? detailItem.img : "";
        JsonObject payload = new JsonObject();
        payload.addProperty("vod_name", seriesTitle);
        payload.addProperty("vod_pic", pic);
        payload.addProperty("vod_play_from", getString(R.string.mini_play_from));
        JsonObject headers = new JsonObject();
        if (!TextUtils.isEmpty(currentRule.ua)) headers.addProperty("User-Agent", currentRule.ua);
        payload.add("headers", headers);
        JsonArray array = new JsonArray();
        Set<String> usedNames = new HashSet<>();
        String mark = "";
        for (int i = 0; i < episodes.size(); i++) {
            MiniItem episode = episodes.get(i);
            String name = TextUtils.isEmpty(episode.title)
                ? getString(R.string.mini_episode_name, i + 1)
                : episode.title;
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
            if (rule != null && rule.isHidden()) throw new IllegalStateException(getString(R.string.mini_hidden_item));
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
        if (editing && mode == Mode.RULES) {
            setEditing(false);
        } else if (mode == Mode.DETAIL && currentRule != null) {
            mode = Mode.ITEMS;
            detailItem = null;
            binding.title.setText(currentRule.title);
            binding.searchRow.setVisibility(TextUtils.isEmpty(currentRule.searchFind) ? View.GONE : View.VISIBLE);
            updateChrome();
            buildChips(currentRule);
            loadPage(1, false);
        } else if (mode != Mode.RULES) {
            showRules();
        }
    }

    // ---------- 历史 / 收藏 ----------

    private void showRecords(Mode target) {
        mode = target;
        generation++;
        loading = false;
        boolean history = target == Mode.HISTORY;
        binding.title.setText(history ? R.string.mini_history : R.string.mini_favorites);
        updateChrome();
        List<Record> records = Store.records(history);
        // 成人过滤：规则已隐藏或条目本身成人时整条不展示。
        records.removeIf(record -> record.isHidden());
        adapter.setRecords(records);
        binding.status.setText(
            records.isEmpty()
                ? getString(history ? R.string.mini_history_empty : R.string.mini_favorites_empty)
                : getString(R.string.mini_rule_count, records.size())
        );
    }

    private void openRecord(Record record) {
        MiniRule rule = MiniStore.find(record.ruleId);
        if (rule == null) {
            Notify.show(R.string.mini_record_rule_missing);
            return;
        }
        if (rule.isHidden() || record.isHidden()) {
            Notify.show(R.string.mini_hidden_item);
            showRecords(mode);
            return;
        }
        if (record.ruleFavorite) {
            openRule(rule);
            return;
        }
        MiniItem item = record.toItem();
        currentRule = rule;
        detailItem = null;
        currentClassValue = "";
        currentKeyword = "";
        searching = false;
        filterValues.clear();
        mode = Mode.ITEMS;
        binding.title.setText(rule.title);
        binding.searchRow.setVisibility(TextUtils.isEmpty(rule.searchFind) ? View.GONE : View.VISIBLE);
        updateChrome();
        buildChips(rule);
        if (item.isLazy() || item.isMedia()) play(item, List.of(item));
        else openDetail(item);
    }

    private void onRecordLongClick(Record record) {
        boolean history = mode == Mode.HISTORY;
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(record.title)
            .setItems(
                new CharSequence[] { getString(R.string.mini_open), getString(R.string.mini_delete) },
                (dialog, which) -> {
                    if (which == 0) openRecord(record);
                    else confirmDeleteRecord(record, history);
                }
            )
            .show();
    }

    private void confirmDeleteRecord(Record record, boolean history) {
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_delete)
            .setMessage(R.string.mini_record_delete_msg)
            .setPositiveButton(R.string.mini_delete, (dialog, which) -> {
                Store.removeRecord(history, record);
                showRecords(mode);
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void confirmClearRecords(boolean history) {
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(history ? R.string.mini_clear_history : R.string.mini_clear_favorites)
            .setMessage(history ? R.string.mini_clear_history_msg : R.string.mini_clear_favorites_msg)
            .setPositiveButton(R.string.mini_clear, (dialog, which) -> {
                Store.clearRecords(history);
                showRecords(mode);
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    // ---------- 批量编辑 ----------

    private void setEditing(boolean value) {
        editing = value;
        if (!editing) selectedIds.clear();
        updateChrome();
        adapter.notifyDataSetChanged();
    }

    private void toggleSelected(MiniRule rule) {
        if (!selectedIds.remove(rule.id)) selectedIds.add(rule.id);
        updateBatchCount();
        adapter.notifyDataSetChanged();
    }

    private void selectAllVisible() {
        List<String> ids = visibleRuleIds();
        if (selectedIds.containsAll(ids) && !ids.isEmpty()) selectedIds.removeAll(ids);
        else selectedIds.addAll(ids);
        updateBatchCount();
        adapter.notifyDataSetChanged();
    }

    private void updateBatchCount() {
        if (binding != null) {
            binding.batchCount.setText(getString(R.string.mini_batch_selected, selectedIds.size()));
        }
    }

    private void confirmBatchDelete() {
        if (selectedIds.isEmpty()) {
            Notify.show(R.string.mini_batch_none);
            return;
        }
        int count = selectedIds.size();
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_delete_rule)
            .setMessage(getString(R.string.mini_batch_delete_msg, count))
            .setPositiveButton(R.string.mini_delete, (dialog, which) -> {
                int deleted = Store.deleteRules(new ArrayList<>(selectedIds));
                selectedIds.clear();
                editing = false;
                Notify.show(getString(R.string.mini_batch_deleted, deleted));
                showRules();
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void onRuleLongClick(MiniRule rule) {
        if (editing) {
            toggleSelected(rule);
            return;
        }
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(rule.title)
            .setItems(
                new CharSequence[] {
                    getString(R.string.mini_open),
                    getString(MiniStore.isFavorite(rule.id) ? R.string.mini_favorite_remove : R.string.mini_favorite_add),
                    getString(R.string.mini_edit_rule),
                    getString(R.string.mini_move_to_group),
                    getString(R.string.mini_export_title),
                    getString(R.string.mini_delete_rule),
                },
                (dialog, which) -> {
                    if (which == 0) openRule(rule);
                    else if (which == 1) {
                        boolean now = MiniStore.toggleFavorite(rule.id);
                        Notify.show(now ? R.string.mini_favorited : R.string.mini_unfavorited);
                    } else if (which == 2) showEditRuleDialog(rule, false);
                    else if (which == 3) showMoveToGroupDialog(rule);
                    else if (which == 4) showExportMenu(List.of(rule.id));
                    else confirmDelete(rule);
                }
            )
            .show();
    }

    private void confirmDelete(MiniRule rule) {
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_delete_rule)
            .setMessage(getString(R.string.mini_delete_rule_msg, rule.title))
            .setPositiveButton(R.string.mini_delete, (dialog, which) -> {
                MiniStore.delete(rule.id);
                showRules();
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    // ---------- 导入 ----------

    private void showImportMenu() {
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_import_title)
            .setItems(
                new CharSequence[] {
                    getString(R.string.mini_import_file),
                    getString(R.string.mini_import_paste),
                    getString(R.string.mini_import_link),
                    getString(R.string.mini_import_cloud),
                    getString(R.string.mini_import_subscription),
                    getString(R.string.mini_subscription_manage),
                },
                (dialog, which) -> {
                    if (which == 0) fileLauncher.launch(new String[] { "*/*" });
                    else if (which == 1) showPasteDialog();
                    else if (which == 2) showLinkDialog();
                    else if (which == 3) showCloudDialog("");
                    else if (which == 4) showSubscriptionDialog();
                    else showSubscriptionManage();
                }
            )
            .show();
    }

    private void onFilePicked(Uri uri) {
        if (uri == null) return;
        Context appContext = requireContext().getApplicationContext();
        Task.execute(() -> {
            try {
                byte[] bytes;
                try (InputStream input = appContext.getContentResolver().openInputStream(uri)) {
                    if (input == null) throw new IllegalStateException(getString(R.string.mini_read_failed));
                    bytes = readAll(input);
                }
                int count = Store.importBytes(bytes, uri.getLastPathSegment());
                App.post(() -> onImported(count));
            } catch (Exception e) {
                App.post(() -> Notify.show(getString(R.string.mini_import_failed, messageOf(e))));
            }
        });
    }

    private void onImported(int count) {
        Notify.show(importMessage(count));
        if (mode == Mode.RULES) showRules();
    }

    private void showPasteDialog() {
        EditText input = dialogInput(getString(R.string.mini_paste_hint), true);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_paste_title)
            .setView(input)
            .setPositiveButton(R.string.mini_import, (dialog, which) -> {
                String text = textOf(input);
                runImport(() -> Store.importText(text, MiniRule.SOURCE_PASTE));
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void showLinkDialog() {
        EditText input = dialogInput(getString(R.string.mini_link_hint), false);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_link_title)
            .setView(input)
            .setPositiveButton(R.string.mini_import, (dialog, which) -> {
                String url = textOf(input);
                if (!isHttp(url)) {
                    Notify.show(R.string.mini_invalid_url);
                    return;
                }
                Notify.show(R.string.mini_fetching);
                runImport(() -> Store.importFromUrl(url));
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void showCloudDialog(String preset) {
        EditText input = dialogInput(getString(R.string.mini_cloud_hint), true);
        if (!preset.isEmpty()) input.setText(preset);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_cloud_title)
            .setView(input)
            .setPositiveButton(R.string.mini_import, (dialog, which) -> importCloudCode(textOf(input)))
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void importCloudCode(String code) {
        if (code.isEmpty()) {
            Notify.show(R.string.mini_cloud_hint);
            return;
        }
        Notify.show(R.string.mini_fetching);
        runImport(() -> Store.importCloudCode(code));
    }

    private interface ImportTask {
        int run() throws Exception;
    }

    private void runImport(ImportTask task) {
        Task.execute(() -> {
            try {
                int count = task.run();
                App.post(() -> onImported(count));
            } catch (Exception e) {
                App.post(() -> Notify.show(getString(R.string.mini_import_failed, messageOf(e))));
            }
        });
    }

    private void showSubscriptionDialog() {
        EditText input = dialogInput(getString(R.string.mini_subscription_hint), false);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_subscription_title)
            .setMessage(R.string.mini_subscription_msg)
            .setView(input)
            .setPositiveButton(R.string.mini_import, (dialog, which) -> {
                String url = textOf(input);
                if (!isHttp(url)) {
                    Notify.show(R.string.mini_invalid_url);
                    return;
                }
                Notify.show(R.string.mini_fetching);
                runImport(() -> MiniStore.importSubscription(url));
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void showSubscriptionManage() {
        List<MiniStore.Subscription> subs = Store.subscriptions();
        if (subs.isEmpty()) {
            Notify.show(R.string.mini_subscription_empty);
            return;
        }
        List<String> labels = new ArrayList<>();
        for (MiniStore.Subscription sub : subs) {
            int count = 0;
            for (MiniRule rule : MiniStore.visible()) if (sub.url.equals(rule.sourceUrl)) count++;
            StringBuilder label = new StringBuilder();
            if (!TextUtils.isEmpty(sub.name)) label.append(sub.name).append("\n");
            label.append(sub.url).append("\n").append(getString(R.string.mini_rule_count, count));
            if (!sub.autoCheck) label.append(" · ").append(getString(R.string.mini_subscription_auto_off));
            if (!TextUtils.isEmpty(sub.lastError)) label.append("\n").append(sub.lastError);
            labels.add(label.toString());
        }
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_subscription_manage)
            .setItems(labels.toArray(new CharSequence[0]), (dialog, which) -> {
                MiniStore.Subscription sub = subs.get(which);
                new MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.mini_subscription_manage)
                    .setItems(
                        new CharSequence[] {
                            getString(R.string.mini_check_update),
                            getString(
                                sub.autoCheck
                                    ? R.string.mini_subscription_auto_disable
                                    : R.string.mini_subscription_auto_enable
                            ),
                            getString(R.string.mini_subscription_delete),
                        },
                        (inner, action) -> {
                            if (action == 0) checkUpdates();
                            else if (action == 1) {
                                MiniStore.setSubscriptionAutoCheck(sub.url, !sub.autoCheck);
                                showSubscriptionManage();
                            } else confirmDeleteSubscription(sub.url);
                        }
                    )
                    .show();
            })
            .setPositiveButton(R.string.mini_import_subscription, (dialog, which) -> showSubscriptionDialog())
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void confirmDeleteSubscription(String url) {
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_subscription_delete)
            .setMessage(getString(R.string.mini_subscription_delete_msg, url))
            .setPositiveButton(R.string.mini_delete, (dialog, which) -> {
                // 实际 API：删订阅登记并连带删其规则，否则刷新会把规则拉回来。
                MiniStore.removeSubscription(url, true);
                Notify.show(R.string.mini_subscription_deleted);
                if (mode == Mode.RULES) showRules();
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    /** 导入提示不报成人规则标题：屏蔽开启时只说有规则被隐藏。 */
    private String importMessage(int count) {
        int hidden = MiniStore.all().size() - MiniStore.visible().size();
        return hidden > 0 ? getString(R.string.mini_imported_hidden, count) : getString(R.string.mini_imported, count);
    }

    // ---------- 检查更新 / 订阅刷新 ----------

    private void checkUpdates() {
        checkUpdates(null);
    }

    private void checkUpdates(MiniRule rule) {
        Notify.show(R.string.mini_checking_update);
        Task.execute(() -> {
            String message;
            try {
                message = Store.checkUpdates(rule);
            } catch (Exception e) {
                message = messageOf(e);
            }
            String result = message;
            App.post(() -> {
                Notify.show(getString(R.string.mini_update_done, result));
                if (mode == Mode.RULES) showRules();
            });
        });
    }

    private void refreshSubscriptionIfStale() {
        if (!MiniStore.subscriptionStale() || refreshingSubscription) return;
        refreshingSubscription = true;
        Task.execute(() -> {
            // 自动刷新只刷到期且开启自动检查的订阅，不动已关自动检查的。
            MiniStore.refreshDueSubscriptions();
            App.post(() -> {
                refreshingSubscription = false;
                if (binding != null && mode == Mode.RULES) showRules();
            });
        });
    }

    // ---------- 导出 / 分享 ----------

    private void showExportMenu(List<String> ids) {
        // 只导出当前可见规则，成人规则在屏蔽开启时不进入导出内容。
        List<String> visibleIds = new ArrayList<>();
        for (String id : ids) {
            MiniRule rule = MiniStore.find(id);
            if (rule != null && !rule.isHidden()) visibleIds.add(id);
        }
        if (visibleIds.isEmpty()) {
            Notify.show(R.string.mini_export_none);
            return;
        }
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_export_title)
            .setItems(
                new CharSequence[] {
                    getString(R.string.mini_export_json_file),
                    getString(R.string.mini_export_zip_file),
                    getString(R.string.mini_export_hkzip_file),
                    getString(R.string.mini_export_cloud_share),
                    getString(R.string.mini_export_plain_share),
                    getString(R.string.mini_export_json_share),
                    getString(R.string.mini_export_zip_share),
                    getString(R.string.mini_export_hkzip_share),
                },
                (dialog, which) -> {
                    if (which == 0) exportToFile(visibleIds, "json");
                    else if (which == 1) exportToFile(visibleIds, "zip");
                    else if (which == 2) exportToFile(visibleIds, "hkzip");
                    else if (which == 3) exportCloudShare(visibleIds);
                    else if (which == 4) exportPlainShare(visibleIds);
                    else if (which == 5) exportJsonShare(visibleIds);
                    else exportShareFile(visibleIds, which == 6 ? "zip" : "hkzip");
                }
            )
            .show();
    }

    private void exportToFile(List<String> ids, String format) {
        Task.execute(() -> {
            try {
                byte[] bytes = Store.exportBytes(ids, format);
                App.post(() -> {
                    pendingExportBytes = bytes;
                    pendingExportCount = ids.size();
                    String name =
                        "mini-rules-" +
                        new SimpleDateFormat("yyyyMMddHHmm", Locale.ROOT).format(new Date()) +
                        "." +
                        format;
                    exportLauncher.launch(name);
                });
            } catch (Exception e) {
                App.post(() -> Notify.show(getString(R.string.mini_export_failed, messageOf(e))));
            }
        });
    }

    private void onExportTargetPicked(Uri uri) {
        if (uri == null || pendingExportBytes == null) return;
        byte[] bytes = pendingExportBytes;
        int count = pendingExportCount;
        pendingExportBytes = null;
        Context appContext = requireContext().getApplicationContext();
        Task.execute(() -> {
            try (OutputStream output = appContext.getContentResolver().openOutputStream(uri)) {
                if (output == null) throw new IllegalStateException(getString(R.string.mini_read_failed));
                output.write(bytes);
                App.post(() -> Notify.show(getString(R.string.mini_export_done, count)));
            } catch (Exception e) {
                App.post(() -> Notify.show(getString(R.string.mini_export_failed, messageOf(e))));
            }
        });
    }

    private void exportJsonShare(List<String> ids) {
        Task.execute(() -> {
            try {
                String json = Store.exportJson(ids);
                App.post(() -> shareText(json));
            } catch (Exception e) {
                App.post(() -> Notify.show(getString(R.string.mini_export_failed, messageOf(e))));
            }
        });
    }

    private void exportPlainShare(List<String> ids) {
        Task.execute(() -> {
            try {
                String code = Store.plainCode(ids);
                App.post(() -> {
                    copyToClipboard(code);
                    Prefers.put(KEY_CLIPBOARD_SEEN, Store.md5(code));
                    Notify.show(R.string.mini_cloud_copied);
                    shareText(code);
                });
            } catch (Exception e) {
                App.post(() -> Notify.show(getString(R.string.mini_export_failed, messageOf(e))));
            }
        });
    }

    /** 生成云口令：先选可上传通道，再填可选密码（仅部分通道生效），走 MiniImportExport.shareCloud。 */
    private void exportCloudShare(List<String> ids) {
        List<MiniCloud.Channel> channels = new ArrayList<>();
        for (MiniCloud.Channel channel : MiniCloud.channels()) if (channel.uploadable) channels.add(channel);
        List<String> labels = new ArrayList<>();
        for (MiniCloud.Channel channel : channels) labels.add(channel.label());
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mini_cloud_channel)
            .setItems(labels.toArray(new CharSequence[0]), (dialog, which) -> {
                MiniCloud.Channel channel = channels.get(which);
                EditText input = dialogInput(getString(R.string.mini_cloud_password_hint), false);
                new MaterialAlertDialogBuilder(requireContext())
                    .setTitle(channel.label())
                    .setView(input)
                    .setPositiveButton(R.string.mini_export_cloud_share, (inner, action) -> {
                        String password = textOf(input);
                        Notify.show(R.string.mini_fetching);
                        Task.execute(() -> {
                            try {
                                String code = Store.cloudCode(ids, channel.id, password);
                                App.post(() -> {
                                    copyToClipboard(code);
                                    Prefers.put(KEY_CLIPBOARD_SEEN, Store.md5(code));
                                    Notify.show(R.string.mini_cloud_copied);
                                    shareText(code);
                                });
                            } catch (Exception e) {
                                App.post(
                                    () -> Notify.show(getString(R.string.mini_export_failed, messageOf(e)))
                                );
                            }
                        });
                    })
                    .setNegativeButton(R.string.mini_cancel, null)
                    .show();
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private void shareText(String text) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.mini_share_title));
        intent.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(intent, getString(R.string.mini_share_title)));
    }

    private void exportShareFile(List<String> ids, String format) {
        Context appContext = requireContext().getApplicationContext();
        Task.execute(() -> {
            try {
                byte[] bytes = Store.exportBytes(ids, format);
                File dir = new File(appContext.getCacheDir(), "mini-export");
                if (!dir.exists()) dir.mkdirs();
                File file = new File(dir, "mini-rules." + format);
                try (FileOutputStream output = new FileOutputStream(file)) {
                    output.write(bytes);
                }
                App.post(() -> shareFile(file, "application/zip"));
            } catch (Exception e) {
                App.post(() -> Notify.show(getString(R.string.mini_export_failed, messageOf(e))));
            }
        });
    }

    /** 分享导出文件（zip/hkzip 经 FileProvider）。 */
    private void shareFile(File file, String mime) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType(mime);
        intent.putExtra(Intent.EXTRA_STREAM, FileUtil.getShareUri(file));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, getString(R.string.mini_share_title)));
    }

    private void copyToClipboard(String text) {
        ClipboardManager manager = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) manager.setPrimaryClip(ClipData.newPlainText(getString(R.string.mini_share_title), text));
    }

    // ---------- 剪贴板云口令检测 ----------

    private void checkClipboardCloudCode() {
        if (mode != Mode.RULES || !isResumed()) return;
        try {
            ClipboardManager manager = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager == null || !manager.hasPrimaryClip()) return;
            ClipData clip = manager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence value = clip.getItemAt(0).coerceToText(requireContext());
            String text = value == null ? "" : value.toString().trim();
            if (text.isEmpty() || text.length() > 8192) return;
            if (!Store.looksLikeCloudCode(text)) return;
            String seen = Store.md5(text);
            if (seen.equals(Prefers.getString(KEY_CLIPBOARD_SEEN, ""))) return;
            Prefers.put(KEY_CLIPBOARD_SEEN, seen);
            String preview = text.length() > 80 ? text.substring(0, 80) + "…" : text;
            if (AdultFilter.isEnabled() && AdultFilter.matches(preview)) preview = "…";
            new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.mini_clipboard_title)
                .setMessage(getString(R.string.mini_clipboard_msg, preview))
                .setPositiveButton(R.string.mini_clipboard_import, (dialog, which) -> importCloudCode(text))
                .setNegativeButton(R.string.mini_clipboard_ignore, null)
                .show();
        } catch (Exception ignored) {
            // 剪贴板不可读时静默跳过，不打扰用户。
        }
    }

    // ---------- 编辑规则（全字段表单） ----------

    /** 表单字段：key 为 MiniRule 字段名，label 简体中文，multiline 为长文本。 */
    private record FieldSpec(String key, String label, boolean multiline) {}

    private static final FieldSpec[] FIELD_SPECS = {
        new FieldSpec("title", "标题", false),
        new FieldSpec("author", "作者", false),
        new FieldSpec("version", "版本", false),
        new FieldSpec("type", "类型", false),
        new FieldSpec("group", "分组", false),
        new FieldSpec("icon", "图标 icon", true),
        new FieldSpec("url", "主页地址", true),
        new FieldSpec("colType", "列表样式 col_type", false),
        new FieldSpec("className", "分类名 class_name（& 分隔）", true),
        new FieldSpec("classUrl", "分类地址 class_url（& 分隔）", true),
        new FieldSpec("sortName", "排序名 sort_name（& 分隔）", true),
        new FieldSpec("sortUrl", "排序值 sort_url（& 分隔）", true),
        new FieldSpec("areaName", "地区名 area_name（& 分隔）", true),
        new FieldSpec("areaUrl", "地区值 area_url（& 分隔）", true),
        new FieldSpec("yearName", "年份名 year_name（& 分隔）", true),
        new FieldSpec("yearUrl", "年份值 year_url（& 分隔）", true),
        new FieldSpec("findRule", "首页规则 find_rule", true),
        new FieldSpec("searchUrl", "搜索地址 search_url", true),
        new FieldSpec("searchFind", "搜索规则 searchFind", true),
        new FieldSpec("detailFindRule", "详情规则 detail_find_rule", true),
        new FieldSpec("sdetailFindRule", "二级详情规则 sdetail_find_rule", true),
        new FieldSpec("detailColType", "详情样式 detail_col_type", false),
        new FieldSpec("sdetailColType", "二级详情样式 sdetail_col_type", false),
        new FieldSpec("preRule", "预处理规则 preRule", true),
        new FieldSpec("ua", "User-Agent", true),
        new FieldSpec("updateUrl", "更新地址 updateUrl", true),
    };

    private void showEditRuleDialog(MiniRule source, boolean creating) {
        if (!creating && source.isHidden()) {
            Notify.show(R.string.mini_hidden_rule);
            return;
        }
        LinearLayout form = new LinearLayout(requireContext());
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), dp(8));
        Map<String, EditText> inputs = new LinkedHashMap<>();
        for (FieldSpec spec : FIELD_SPECS) {
            String value = Store.ruleField(source, spec.key());
            // updateUrl 实际存扩展字段表，表单回填以 MiniStore.updateUrlOf 为准。
            if ("updateUrl".equals(spec.key()) && value.isEmpty()) value = MiniStore.updateUrlOf(source.id);
            inputs.put(spec.key(), addFormField(form, spec.label(), value, spec.multiline()));
        }
        if (!creating) {
            TextView meta = new TextView(requireContext());
            meta.setText(source.displayMeta());
            meta.setTextSize(12);
            meta.setTextColor(textColor(android.R.attr.textColorSecondary));
            meta.setPadding(0, dp(8), 0, 0);
            form.addView(meta);
        }
        ScrollView scroll = new ScrollView(requireContext());
        scroll.addView(form);
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(creating ? R.string.mini_new_rule : R.string.mini_edit_rule)
            .setView(scroll)
            .setPositiveButton(R.string.mini_save, (dialog, which) -> {
                MiniRule edited = Store.copyRule(source);
                for (Map.Entry<String, EditText> entry : inputs.entrySet()) {
                    Store.setRuleField(edited, entry.getKey(), textOf(entry.getValue()));
                }
                if (TextUtils.isEmpty(edited.title)) {
                    Notify.show(R.string.mini_rule_title_required);
                    return;
                }
                edited.updatedAt = System.currentTimeMillis();
                if (TextUtils.isEmpty(edited.id)) edited.id = Store.makeRuleId(edited);
                if (!Store.saveRule(edited)) {
                    Notify.show(R.string.mini_rule_save_failed);
                    return;
                }
                if (edited.isHidden()) Notify.show(R.string.mini_rule_saved_hidden);
                else Notify.show(R.string.mini_rule_saved);
                if (mode == Mode.RULES) showRules();
                else if (currentRule != null && edited.id.equals(currentRule.id)) {
                    currentRule = edited;
                    binding.title.setText(edited.title);
                    buildChips(edited);
                }
            })
            .setNegativeButton(R.string.mini_cancel, null)
            .show();
    }

    private EditText addFormField(LinearLayout form, String label, String value, boolean multiline) {
        TextView title = new TextView(requireContext());
        title.setText(label);
        title.setTextSize(13);
        title.setTextColor(textColor(android.R.attr.textColorSecondary));
        title.setPadding(0, dp(10), 0, 0);
        form.addView(title);
        EditText input = new EditText(requireContext());
        input.setText(value == null ? "" : value);
        input.setTextSize(14);
        input.setTextColor(textColor(android.R.attr.textColorPrimary));
        if (multiline) {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            input.setMinLines(2);
            input.setGravity(Gravity.TOP);
        } else {
            input.setSingleLine(true);
        }
        form.addView(input);
        return input;
    }

    // ---------- 通用小工具 ----------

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

    private String textOf(EditText input) {
        return input.getText() == null ? "" : input.getText().toString().trim();
    }

    private boolean isHttp(String url) {
        return url.startsWith("http://") || url.startsWith("https://");
    }

    private String messageOf(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static byte[] readAll(InputStream input) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        return output.toByteArray();
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            requireContext().getResources().getDisplayMetrics()
        );
    }

    private int textColor(int attr) {
        TypedArray array = requireContext()
            .getTheme()
            .obtainStyledAttributes(new int[] { attr });
        int color = array.getColor(0, ResUtil.colorOnSurface(requireContext()));
        array.recycle();
        return color;
    }

    private int accentColor() {
        TypedArray array = requireContext()
            .getTheme()
            .obtainStyledAttributes(new int[] { androidx.appcompat.R.attr.colorPrimary });
        int color = array.getColor(0, ResUtil.colorPrimary(requireContext()));
        array.recycle();
        return color;
    }

    /** 分组/分类小药丸：选中 primary/onPrimary，未选主题色玻璃 + 白字。 */
    private TextView chipView(String label, boolean selected) {
        TextView chip = new TextView(requireContext());
        chip.setText(label);
        chip.setTextSize(14);
        chip.setGravity(Gravity.CENTER);
        chip.setIncludeFontPadding(false);
        chip.setPadding(dp(16), dp(7), dp(16), dp(7));
        // 长分组/分类名不得单行冲出屏幕：宽度封顶到可视区内（预留筛选行行首标签与左右边距），
        // 先换行显示完整，超过两行才省略；横滚行里其余标签仍可滚动到达。
        int screenWidth = requireContext().getResources().getDisplayMetrics().widthPixels;
        chip.setMaxWidth(Math.max(dp(96), screenWidth - dp(80)));
        chip.setMaxLines(2);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        params.gravity = Gravity.CENTER_VERTICAL;
        params.setMarginEnd(dp(8));
        chip.setLayoutParams(params);
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(18));
        background.setColor(selected ? ResUtil.colorPrimary(requireContext())
                : glass(requireContext(), ResUtil.colorSecondaryContainer(requireContext()), 0x8C));
        if (!selected) background.setStroke(dp(1), GLASS_STROKE);
        chip.setBackground(background);
        chip.setTextColor(selected ? ResUtil.colorOnPrimary(requireContext()) : GLASS_INK);
        if (selected) chip.setTypeface(chip.getTypeface(), Typeface.BOLD);
        return chip;
    }

    private GradientDrawable cardBackground(Context context, boolean selected) {
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(18));
        background.setColor(selected ? glass(context, ResUtil.colorSecondaryContainer(context), 0xCC)
                : glass(context, ResUtil.colorSurface(context), 0x99));
        background.setStroke(dp(selected ? 2 : 1), selected ? ResUtil.colorPrimary(context) : GLASS_STROKE);
        return background;
    }

    /** 搜索框主题色玻璃（布局 bg_mini_search 仅作半透明白玻璃兜底，运行时以此为准）。 */
    private GradientDrawable searchBackground() {
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(28));
        background.setColor(glass(requireContext(), ResUtil.colorSurface(requireContext()), 0x99));
        background.setStroke(dp(1), GLASS_STROKE);
        return background;
    }

    // ---------- 历史/收藏记录模型 ----------

    /** 历史/收藏一条：条目级存 Prefers，规则级收藏由 MiniStore.favorites 归一到本模型。 */
    public static class Record {

        public String id = "";
        public String ruleId = "";
        public String ruleTitle = "";
        public String title = "";
        public String img = "";
        public String desc = "";
        public String url = "";
        public String colType = "";
        public long time;
        /** 规则级收藏（MiniStore.favorites），与条目级收藏区分打开/删除方式。 */
        public boolean ruleFavorite;

        public Record() {}

        Record(MiniRule rule, MiniItem item) {
            ruleId = rule.id;
            ruleTitle = rule.title;
            title = item.title;
            img = item.img;
            desc = item.desc;
            url = item.url;
            colType = item.colType;
            time = System.currentTimeMillis();
            id = Store.md5(ruleId + "|" + url);
        }

        MiniItem toItem() {
            MiniItem item = new MiniItem();
            item.title = title;
            item.img = img;
            item.desc = desc;
            item.url = url;
            item.colType = colType;
            return item;
        }

        boolean isHidden() {
            if (!AdultFilter.isEnabled()) return false;
            MiniRule rule = MiniStore.find(ruleId);
            if (rule != null && rule.isHidden()) return true;
            return toItem().isHidden() || AdultFilter.matches(ruleTitle);
        }
    }

    /**
     * 存储桥：直接调用 MiniStore / MiniCloud / MiniImportExport 的实际 API。
     * 条目级历史/收藏在存储层无对应 API（MiniStore 只有规则级收藏
     * toggleFavorite(String)、最近规则与搜索历史），故条目记录仍存 Prefers，
     * 收藏页合并展示规则级收藏。
     */
    private static final class Store {

        private static final String KEY_HISTORY = "mini_ui_history";
        private static final String KEY_FAVORITES = "mini_ui_favorites";
        private static final int RECORD_LIMIT = 200;

        private Store() {}

        // ----- 分组（MiniStore 自定义分组旁路表，展示分组走 groupOf） -----

        static List<String> groups() {
            List<String> result = new ArrayList<>();
            Set<String> visibleGroups = new HashSet<>();
            for (MiniRule rule : MiniStore.visible()) visibleGroups.add(MiniStore.groupOf(rule).trim());
            Set<String> anyGroups = new HashSet<>();
            for (MiniRule rule : MiniStore.all()) anyGroups.add(MiniStore.groupOf(rule).trim());
            for (String group : MiniStore.groups()) {
                String name = group == null ? "" : group.trim();
                if (name.isEmpty() || result.contains(name)) continue;
                // 只属于被隐藏规则的分组名不泄露；空的自定义分组（无规则）照常展示。
                if (AdultFilter.isEnabled() && !visibleGroups.contains(name) && anyGroups.contains(name)) continue;
                if (AdultFilter.isEnabled() && AdultFilter.matches(name)) continue;
                result.add(name);
            }
            return result;
        }

        static void addGroup(String name) {
            MiniStore.addGroup(name);
        }

        /** 返回分组是否已消失；规则自带分组删不掉（removeGroup 只删自定义分组），返回 false。 */
        static boolean removeGroup(String group) {
            MiniStore.removeGroup(group);
            return !groups().contains(group);
        }

        static void setRuleGroup(MiniRule rule, String group) {
            // 空分组移出自定义分组、回到规则自带分组（存储层语义）。
            MiniStore.setRuleGroup(rule.id, group);
        }

        // ----- 规则保存/批量删 -----

        static boolean saveRule(MiniRule rule) {
            // sort/area/year 是 sortName/areaName/yearName 的镜像，编辑后同步。
            rule.sort = rule.sortName;
            rule.area = rule.areaName;
            rule.year = rule.yearName;
            boolean saved = MiniStore.saveEdited(rule);
            // updateUrl 检查更新读扩展字段表，字段本身不算数，必须落表。
            if (saved) MiniStore.setUpdateUrl(rule.id, rule.updateUrl);
            return saved;
        }

        static int deleteRules(List<String> ids) {
            return MiniStore.deleteBatch(ids);
        }

        // ----- 历史/收藏（条目级 Prefers + 规则级收藏合并） -----

        static List<Record> records(boolean history) {
            List<Record> result = localRecords(history);
            if (!history) {
                for (MiniRule rule : MiniStore.favorites()) {
                    Record record = new Record();
                    record.id = "rule:" + rule.id;
                    record.ruleId = rule.id;
                    record.ruleTitle = rule.title;
                    record.title = rule.title;
                    record.img = rule.icon;
                    record.desc = rule.displayMeta();
                    record.ruleFavorite = true;
                    result.add(record);
                }
            }
            return result;
        }

        private static List<Record> localRecords(boolean history) {
            try {
                Type type = new TypeToken<List<Record>>() {}.getType();
                List<Record> list = App.gson().fromJson(
                    Prefers.getString(history ? KEY_HISTORY : KEY_FAVORITES, "[]"),
                    type
                );
                return list == null ? new ArrayList<>() : list;
            } catch (Exception e) {
                return new ArrayList<>();
            }
        }

        private static void saveLocalRecords(boolean history, List<Record> records) {
            if (records.size() > RECORD_LIMIT) records = records.subList(0, RECORD_LIMIT);
            Prefers.put(history ? KEY_HISTORY : KEY_FAVORITES, App.gson().toJson(records));
        }

        static void addHistory(MiniRule rule, MiniItem item) {
            if (rule == null || item == null) return;
            List<Record> records = localRecords(true);
            Record record = new Record(rule, item);
            records.removeIf(old -> old.id.equals(record.id));
            records.add(0, record);
            saveLocalRecords(true, records);
        }

        static boolean isFavorite(MiniRule rule, MiniItem item) {
            String id = md5(rule.id + "|" + item.url);
            for (Record record : localRecords(false)) if (record.id.equals(id)) return true;
            return false;
        }

        static boolean toggleFavorite(MiniRule rule, MiniItem item) {
            List<Record> records = localRecords(false);
            Record record = new Record(rule, item);
            boolean exists = records.removeIf(old -> old.id.equals(record.id));
            if (!exists) records.add(0, record);
            saveLocalRecords(false, records);
            return !exists;
        }

        static void removeRecord(boolean history, Record record) {
            if (!history && record.ruleFavorite) {
                if (MiniStore.isFavorite(record.ruleId)) MiniStore.toggleFavorite(record.ruleId);
                return;
            }
            List<Record> records = localRecords(history);
            records.removeIf(old -> old.id.equals(record.id));
            saveLocalRecords(history, records);
        }

        static void clearRecords(boolean history) {
            saveLocalRecords(history, new ArrayList<>());
            if (!history) {
                for (MiniRule rule : MiniStore.favorites()) MiniStore.toggleFavorite(rule.id);
            }
        }

        // ----- 订阅（MiniStore.Subscription 对象，含旧数据无登记的兜底列出） -----

        static List<MiniStore.Subscription> subscriptions() {
            List<MiniStore.Subscription> result = new ArrayList<>(MiniStore.subscriptions());
            Set<String> known = new HashSet<>();
            for (MiniStore.Subscription sub : result) known.add(sub.url);
            // 只列出至少有一条可见规则的旧订阅，避免成人订阅链接在屏蔽开启时露出。
            for (MiniRule rule : MiniStore.visible()) {
                if (
                    MiniRule.SOURCE_SUBSCRIPTION.equals(rule.source) &&
                    !TextUtils.isEmpty(rule.sourceUrl) &&
                    known.add(rule.sourceUrl)
                ) {
                    MiniStore.Subscription sub = new MiniStore.Subscription();
                    sub.url = rule.sourceUrl;
                    result.add(sub);
                }
            }
            return result;
        }

        // ----- 导入（MiniImportExport 统一入口 / zip / 链接 / 云口令） -----

        static int importText(String text, String source) throws Exception {
            String trimmed = text == null ? "" : text.trim();
            // 纯 JSON 保留来源标记；云口令/明文口令/链接/base64 走统一入口识别。
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                return MiniStore.importRules(MiniStore.parse(trimmed, source, ""));
            }
            return MiniImportExport.importAny(trimmed);
        }

        static int importBytes(byte[] bytes, String name) throws Exception {
            if (isZip(bytes)) return MiniImportExport.importZip(bytes);
            return importText(new String(bytes, StandardCharsets.UTF_8), MiniRule.SOURCE_LOCAL);
        }

        private static boolean isZip(byte[] bytes) {
            return (
                bytes != null &&
                bytes.length > 3 &&
                bytes[0] == 'P' &&
                bytes[1] == 'K' &&
                bytes[2] == 3 &&
                bytes[3] == 4
            );
        }

        static int importFromUrl(String url) throws Exception {
            return MiniImportExport.importFromLink(url);
        }

        static int importCloudCode(String code) throws Exception {
            return MiniImportExport.importAny(code);
        }

        static boolean looksLikeCloudCode(String text) {
            if (TextUtils.isEmpty(text)) return false;
            MiniCloud.Kind kind = MiniCloud.detect(text).kind;
            return (
                kind == MiniCloud.Kind.CLOUD_TOKEN ||
                kind == MiniCloud.Kind.PLAIN_RULE ||
                kind == MiniCloud.Kind.RULE_URL
            );
        }

        // ----- 导出（只导出可见规则，成人规则在屏蔽开启时不进入导出内容） -----

        private static List<MiniRule> exportableRules(List<String> ids) {
            List<MiniRule> rules = new ArrayList<>();
            for (String id : ids) {
                MiniRule rule = MiniStore.find(id);
                if (rule != null && !rule.isHidden()) rules.add(rule);
            }
            return rules;
        }

        static String exportJson(List<String> ids) {
            return MiniImportExport.exportJson(exportableRules(ids));
        }

        static byte[] exportBytes(List<String> ids, String format) throws Exception {
            if ("json".equals(format)) return exportJson(ids).getBytes(StandardCharsets.UTF_8);
            // zip 与 hkzip 内容一致（包内 rule.json），仅扩展名不同。
            return MiniImportExport.exportZip(exportableRules(ids));
        }

        static String cloudCode(List<String> ids, int channelId, String password) throws Exception {
            return MiniImportExport.shareCloud(exportableRules(ids), channelId, password);
        }

        static String plainCode(List<String> ids) {
            return MiniImportExport.sharePlain(exportableRules(ids));
        }

        // ----- 检查更新（订阅刷新 + 规则版本检查并应用） -----

        static String checkUpdates(MiniRule only) throws Exception {
            List<String> parts = new ArrayList<>();
            if (only == null && MiniStore.hasSubscription()) {
                int refreshed = MiniStore.refreshSubscriptions();
                parts.add(refreshed > 0 ? "订阅已刷新 " + refreshed + " 个" : "订阅刷新失败，已保留旧规则");
            }
            List<MiniStore.UpdateResult> results = only != null
                ? List.of(MiniStore.checkUpdate(only))
                : MiniStore.checkAllUpdates();
            int updated = 0;
            int skipped = 0;
            for (MiniStore.UpdateResult result : results) {
                if (result.hasUpdate && MiniStore.applyUpdate(result)) {
                    updated++;
                    parts.add(result.title + " 已更新到 v" + result.latestVersion);
                } else if (!result.hasUpdate) {
                    skipped++;
                }
            }
            if (updated == 0) {
                parts.add(
                    results.isEmpty()
                        ? "暂无可检查更新的规则"
                        : "规则已是最新（检查 " + results.size() + " 条" + (skipped > 0 ? "，" + skipped + " 条无新版本" : "") + "）"
                );
            }
            return TextUtils.join("；", parts);
        }

        // ----- 引擎筛选（规则自带 sort/area/year 候选才传引擎，推导候选走本地过滤） -----

        static boolean hasEngineFilter(MiniRule rule, Map<String, String> filters) {
            if (rule == null || filters == null || filters.isEmpty()) return false;
            return (
                (filters.containsKey("sort") && !rule.sorts().isEmpty()) ||
                (filters.containsKey("area") && !rule.areas().isEmpty()) ||
                (filters.containsKey("year") && !rule.years().isEmpty())
            );
        }

        static List<MiniItem> engineFind(
            MiniRule rule,
            String classValue,
            int page,
            Map<String, String> filters
        ) throws Exception {
            return MiniEngine.find(
                rule,
                classValue,
                page,
                rule.sorts().isEmpty() ? "" : filters.getOrDefault("sort", ""),
                rule.areas().isEmpty() ? "" : filters.getOrDefault("area", ""),
                rule.years().isEmpty() ? "" : filters.getOrDefault("year", "")
            );
        }

        // ----- 规则字段（显式访问，避免反射字段名被混淆改名） -----

        static String ruleField(MiniRule rule, String key) {
            if (rule == null) return "";
            String value = switch (key) {
                case "title" -> rule.title;
                case "author" -> rule.author;
                case "version" -> rule.version;
                case "type" -> rule.type;
                case "group" -> rule.group;
                case "icon" -> rule.icon;
                case "url" -> rule.url;
                case "colType" -> rule.colType;
                case "className" -> rule.className;
                case "classUrl" -> rule.classUrl;
                case "sortName" -> rule.sortName;
                case "sortUrl" -> rule.sortUrl;
                case "areaName" -> rule.areaName;
                case "areaUrl" -> rule.areaUrl;
                case "yearName" -> rule.yearName;
                case "yearUrl" -> rule.yearUrl;
                case "findRule" -> rule.findRule;
                case "searchUrl" -> rule.searchUrl;
                case "searchFind" -> rule.searchFind;
                case "detailFindRule" -> rule.detailFindRule;
                case "sdetailFindRule" -> rule.sdetailFindRule;
                case "detailColType" -> rule.detailColType;
                case "sdetailColType" -> rule.sdetailColType;
                case "preRule" -> rule.preRule;
                case "ua" -> rule.ua;
                case "updateUrl" -> rule.updateUrl;
                default -> "";
            };
            return value == null ? "" : value;
        }

        static void setRuleField(MiniRule rule, String key, String value) {
            switch (key) {
                case "title" -> rule.title = value;
                case "author" -> rule.author = value;
                case "version" -> rule.version = value;
                case "type" -> rule.type = value;
                case "group" -> rule.group = value;
                case "icon" -> rule.icon = value;
                case "url" -> rule.url = value;
                case "colType" -> rule.colType = value;
                case "className" -> rule.className = value;
                case "classUrl" -> rule.classUrl = value;
                case "sortName" -> rule.sortName = value;
                case "sortUrl" -> rule.sortUrl = value;
                case "areaName" -> rule.areaName = value;
                case "areaUrl" -> rule.areaUrl = value;
                case "yearName" -> rule.yearName = value;
                case "yearUrl" -> rule.yearUrl = value;
                case "findRule" -> rule.findRule = value;
                case "searchUrl" -> rule.searchUrl = value;
                case "searchFind" -> rule.searchFind = value;
                case "detailFindRule" -> rule.detailFindRule = value;
                case "sdetailFindRule" -> rule.sdetailFindRule = value;
                case "detailColType" -> rule.detailColType = value;
                case "sdetailColType" -> rule.sdetailColType = value;
                case "preRule" -> rule.preRule = value;
                case "ua" -> rule.ua = value;
                case "updateUrl" -> rule.updateUrl = value;
                default -> {}
            }
        }

        static MiniRule copyRule(MiniRule source) {
            MiniRule copy = new MiniRule();
            copy.id = source.id;
            copy.title = source.title;
            copy.author = source.author;
            copy.version = source.version;
            copy.type = source.type;
            copy.group = source.group;
            copy.icon = source.icon;
            copy.url = source.url;
            copy.colType = source.colType;
            copy.className = source.className;
            copy.classUrl = source.classUrl;
            copy.sortName = source.sortName;
            copy.sortUrl = source.sortUrl;
            copy.areaName = source.areaName;
            copy.areaUrl = source.areaUrl;
            copy.yearName = source.yearName;
            copy.yearUrl = source.yearUrl;
            copy.sort = source.sort;
            copy.area = source.area;
            copy.year = source.year;
            copy.findRule = source.findRule;
            copy.searchFind = source.searchFind;
            copy.searchUrl = source.searchUrl;
            copy.detailFindRule = source.detailFindRule;
            copy.sdetailFindRule = source.sdetailFindRule;
            copy.detailColType = source.detailColType;
            copy.sdetailColType = source.sdetailColType;
            copy.preRule = source.preRule;
            copy.ua = source.ua;
            copy.updateUrl = source.updateUrl;
            copy.source = source.source;
            copy.sourceUrl = source.sourceUrl;
            copy.updatedAt = source.updatedAt;
            return copy;
        }

        static String makeRuleId(MiniRule rule) {
            return "mini_" + md5(rule.title + "|" + rule.author);
        }

        static String md5(String text) {
            try {
                byte[] digest = MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8));
                StringBuilder builder = new StringBuilder();
                for (byte value : digest) builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
                return builder.toString();
            } catch (Exception e) {
                return String.valueOf(Math.abs(text.hashCode()));
            }
        }
    }

    // ---------- 列表适配（规则卡 / col_type 内容 / 历史收藏） ----------

    private class Adapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        private List<MiniRule> rules = new ArrayList<>();
        private List<RuleRow> ruleRows = new ArrayList<>();

        /** 分组行：header 非空为整行分区标题，否则为双列规则白卡。 */
        private class RuleRow {
            String header;
            int count;
            MiniRule rule;
            boolean first;
            boolean last;
        }
        private List<MiniItem> items = new ArrayList<>();
        private List<Record> records = new ArrayList<>();

        void setRuleSections(Map<String, List<MiniRule>> sections) {
            rules = new ArrayList<>();
            ruleRows = new ArrayList<>();
            for (Map.Entry<String, List<MiniRule>> entry : sections.entrySet()) {
                if (entry.getValue().isEmpty()) continue;
                RuleRow header = new RuleRow();
                header.header = entry.getKey();
                header.count = entry.getValue().size();
                ruleRows.add(header);
                List<MiniRule> list = entry.getValue();
                for (int i = 0; i < list.size(); i++) {
                    RuleRow row = new RuleRow();
                    row.rule = list.get(i);
                    row.first = i == 0;
                    row.last = i == list.size() - 1;
                    ruleRows.add(row);
                    rules.add(list.get(i));
                }
            }
            items = new ArrayList<>();
            records = new ArrayList<>();
            notifyDataSetChanged();
        }

        void setItems(List<MiniItem> list) {
            items = list;
            rules = new ArrayList<>();
            ruleRows = new ArrayList<>();
            records = new ArrayList<>();
            notifyDataSetChanged();
        }

        void appendItems(List<MiniItem> list) {
            int start = items.size();
            items.addAll(list);
            notifyItemRangeInserted(start, list.size());
        }

        void setRecords(List<Record> list) {
            records = list;
            rules = new ArrayList<>();
            ruleRows = new ArrayList<>();
            items = new ArrayList<>();
            notifyDataSetChanged();
        }

        List<MiniItem> items() {
            return items;
        }

        int itemCount() {
            return items.size();
        }

        int spanSize(int position) {
            if (mode == Mode.RULES) {
                if (position >= 0 && position < ruleRows.size() && ruleRows.get(position).header != null) {
                    return SPAN_TOTAL;
                }
                return SPAN_TOTAL / 2;
            }
            if (mode == Mode.HISTORY || mode == Mode.FAVORITES) {
                return SPAN_TOTAL / columns;
            }
            if (position < 0 || position >= items.size()) return SPAN_TOTAL;
            return itemSpan(items.get(position));
        }

        /**
         * col_type 跨度：text_2~text_5 选集按钮按后缀分列，movie/pic/card_pic
         * 后缀为每行个数，*_1 横图与文本整行，其余按用户列数。
         */
        private int itemSpan(MiniItem item) {
            String type = item.colType == null ? "" : item.colType.toLowerCase(Locale.ROOT);
            if (item.isText() && !item.isEpisode()) return SPAN_TOTAL;
            int suffix = typeSuffix(type);
            if (type.startsWith("text_") && suffix >= 2 && suffix <= 5) return SPAN_TOTAL / suffix;
            if (suffix == 1) return SPAN_TOTAL;
            if (
                suffix >= 2 &&
                suffix <= 6 &&
                (type.startsWith("movie") ||
                    type.startsWith("pic") ||
                    type.startsWith("card") ||
                    type.startsWith("icon") ||
                    type.startsWith("avatar"))
            ) {
                return SPAN_TOTAL / suffix;
            }
            if (type.contains("button")) return SPAN_TOTAL / 3;
            return SPAN_TOTAL / columns;
        }

        private int typeSuffix(String type) {
            int index = type.lastIndexOf('_');
            if (index < 0 || index == type.length() - 1) return 0;
            try {
                return Integer.parseInt(type.substring(index + 1));
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        @Override
        public int getItemCount() {
            if (mode == Mode.RULES) return ruleRows.size();
            if (mode == Mode.HISTORY || mode == Mode.FAVORITES) return records.size();
            return items.size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            FrameLayout root = new FrameLayout(parent.getContext());
            root.setLayoutParams(
                new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            );
            return new RecyclerView.ViewHolder(root) {};
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            FrameLayout root = (FrameLayout) holder.itemView;
            root.removeAllViews();
            root.setOnClickListener(null);
            root.setOnLongClickListener(null);
            root.setBackground(null);
            if (mode == Mode.RULES) bindRuleRow(root, ruleRows.get(position));
            else if (mode == Mode.HISTORY || mode == Mode.FAVORITES) bindRecord(root, records.get(position));
            else bindItem(root, items.get(position));
        }

        private LinearLayout column(FrameLayout root) {
            LinearLayout layout = new LinearLayout(root.getContext());
            layout.setOrientation(LinearLayout.VERTICAL);
            layout.setPadding(dp(6), dp(6), dp(6), dp(6));
            root.addView(
                layout,
                new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            );
            return layout;
        }

        private void bindRuleRow(FrameLayout root, RuleRow row) {
            if (row.header != null) {
                LinearLayout header = new LinearLayout(root.getContext());
                header.setOrientation(LinearLayout.HORIZONTAL);
                header.setGravity(Gravity.CENTER_VERTICAL);
                header.setPadding(dp(5), dp(16), dp(5), dp(8));
                root.addView(
                    header,
                    new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                );
                TextView title = new TextView(root.getContext());
                title.setText(row.header);
                title.setTextSize(16);
                title.setTypeface(title.getTypeface(), Typeface.BOLD);
                title.setTextColor(GLASS_INK);
                title.setSingleLine(true);
                title.setEllipsize(TextUtils.TruncateAt.END);
                header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                TextView count = new TextView(root.getContext());
                count.setText(getString(R.string.mini_group_count, row.count));
                count.setTextSize(13);
                count.setSingleLine(true);
                count.setTextColor(GLASS_MUTED);
                header.addView(count);
                return;
            }
            MiniRule rule = row.rule;
            boolean selected = editing && selectedIds.contains(rule.id);
            LinearLayout layout = new LinearLayout(root.getContext());
            layout.setOrientation(LinearLayout.VERTICAL);
            layout.setPadding(dp(14), dp(14), dp(14), dp(14));
            layout.setMinimumHeight(dp(128));
            layout.setBackground(cardBackground(root.getContext(), selected));
            FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            );
            cardParams.setMargins(dp(5), dp(5), dp(5), dp(5));
            root.addView(layout, cardParams);
            // 顶行：左上彩色圆形首字图标，右上浅紫分组/类型小标签（编辑时换勾选圈）
            LinearLayout top = new LinearLayout(root.getContext());
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            layout.addView(
                top,
                new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            );
            TextView icon = new TextView(root.getContext());
            icon.setText(firstLetter(rule.title));
            icon.setTextSize(18);
            icon.setTypeface(icon.getTypeface(), Typeface.BOLD);
            icon.setTextColor(Color.WHITE);
            icon.setGravity(Gravity.CENTER);
            GradientDrawable iconBg = new GradientDrawable();
            iconBg.setShape(GradientDrawable.OVAL);
            iconBg.setColor(iconColor(rule.title));
            icon.setBackground(iconBg);
            top.addView(icon, new LinearLayout.LayoutParams(dp(42), dp(42)));
            View spacer = new View(root.getContext());
            top.addView(spacer, new LinearLayout.LayoutParams(0, dp(1), 1));
            if (editing) {
                TextView check = new TextView(root.getContext());
                check.setText(selected ? "\u2713" : "");
                check.setTextSize(15);
                check.setTypeface(check.getTypeface(), Typeface.BOLD);
                check.setTextColor(ResUtil.colorOnPrimary(root.getContext()));
                check.setGravity(Gravity.CENTER);
                GradientDrawable checkBg = new GradientDrawable();
                checkBg.setShape(GradientDrawable.OVAL);
                checkBg.setColor(selected ? ResUtil.colorPrimary(root.getContext())
                        : glass(root.getContext(), ResUtil.colorSecondaryContainer(root.getContext()), 0x8C));
                if (!selected) checkBg.setStroke(dp(1), GLASS_STROKE);
                check.setBackground(checkBg);
                top.addView(check, new LinearLayout.LayoutParams(dp(26), dp(26)));
            } else {
                String group = MiniStore.groupOf(rule).trim();
                String type = rule.type == null ? "" : rule.type.trim();
                String tag = !group.isEmpty() ? group : type.length() <= 8 && !type.contains("://") ? type : "";
                if (!tag.isEmpty()) {
                    TextView pill = new TextView(root.getContext());
                    pill.setText(tag);
                    pill.setTextSize(11);
                    pill.setTextColor(GLASS_INK);
                    pill.setGravity(Gravity.CENTER);
                    pill.setIncludeFontPadding(false);
                    pill.setSingleLine(true);
                    pill.setEllipsize(TextUtils.TruncateAt.END);
                    // 64dp 只够三四个字、标签常被截断；放宽到 96dp，实际宽度仍被卡片行剩余空间封顶，不会偏出卡片。
                    pill.setMaxWidth(dp(96));
                    pill.setPadding(dp(9), dp(3), dp(9), dp(3));
                    GradientDrawable pillBg = new GradientDrawable();
                    pillBg.setCornerRadius(dp(12));
                    pillBg.setColor(glass(root.getContext(), ResUtil.colorSecondaryContainer(root.getContext()), 0x8C));
                    pillBg.setStroke(dp(1), GLASS_STROKE);
                    pill.setBackground(pillBg);
                    top.addView(pill);
                }
            }
            TextView title = new TextView(root.getContext());
            title.setText(rule.title);
            title.setTextSize(16);
            title.setTypeface(title.getTypeface(), Typeface.BOLD);
            title.setTextColor(GLASS_INK);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            );
            titleParams.topMargin = dp(12);
            layout.addView(title, titleParams);
            StringBuilder meta = new StringBuilder();
            if (!TextUtils.isEmpty(rule.author)) meta.append(rule.author.trim());
            if (!TextUtils.isEmpty(rule.version)) {
                if (meta.length() > 0) meta.append(" \u00B7 ");
                String version = rule.version.trim();
                meta.append(version.startsWith("v") || version.startsWith("V") ? version : "v" + version);
            }
            if (meta.length() == 0) meta.append(rule.displayMeta());
            TextView subtitle = new TextView(root.getContext());
            subtitle.setText(meta.toString());
            subtitle.setTextSize(12);
            subtitle.setTextColor(GLASS_MUTED);
            subtitle.setSingleLine(true);
            subtitle.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams subtitleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            );
            subtitleParams.topMargin = dp(4);
            layout.addView(subtitle, subtitleParams);
            root.setOnClickListener(view -> {
                if (editing) toggleSelected(rule);
                else openRule(rule);
            });
            root.setOnLongClickListener(view -> {
                onRuleLongClick(rule);
                return true;
            });
        }

        private String firstLetter(String title) {
            if (title == null) return "小";
            for (int i = 0; i < title.length(); i++) {
                char c = title.charAt(i);
                if (Character.isLetterOrDigit(c)) return String.valueOf(c);
            }
            return "小";
        }

        private int iconColor(String title) {
            int[] palette = {
                0xFF6A5ACD, 0xFFEC407A, 0xFFFB8C00, 0xFF2E9E6B,
                0xFF42A5F5, 0xFF00A8A8, 0xFFAB47BC, 0xFFF2B01E,
            };
            int hash = title == null ? 0 : Math.abs(title.hashCode());
            return palette[hash % palette.length];
        }

        private void bindRecord(FrameLayout root, Record record) {
            LinearLayout layout = column(root);
            layout.setBackground(cardBackground(root.getContext(), false));
            if (!TextUtils.isEmpty(record.img)) {
                ImageView image = imageView(layout, dp(110));
                ImgUtil.load(record.title, record.img, image);
            }
            TextView title = text(layout, record.title, 15, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            String meta = record.ruleTitle;
            if (record.time > 0) {
                String time = new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new Date(record.time));
                meta = TextUtils.isEmpty(meta) ? time : meta + " · " + time;
            }
            if (!meta.isEmpty()) text(layout, meta, 12, false);
            if (!TextUtils.isEmpty(record.desc)) {
                TextView desc = text(layout, record.desc, 12, false);
                desc.setMaxLines(1);
                desc.setEllipsize(TextUtils.TruncateAt.END);
            }
            root.setOnClickListener(view -> openRecord(record));
            root.setOnLongClickListener(view -> {
                onRecordLongClick(record);
                return true;
            });
        }

        private void bindItem(FrameLayout root, MiniItem item) {
            String type = item.colType == null ? "" : item.colType.toLowerCase(Locale.ROOT);
            // 选集按钮 text_2~text_5
            if (item.isEpisode() && type.startsWith("text_")) {
                LinearLayout layout = column(root);
                layout.setBackground(cardBackground(root.getContext(), false));
                TextView label = text(layout, item.title, 14, false);
                label.setGravity(Gravity.CENTER);
                label.setMaxLines(3);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setPadding(dp(4), dp(10), dp(4), dp(10));
                root.setOnClickListener(view -> onItemClick(item));
                return;
            }
            // 纯文本/富文本/分隔线
            if (item.isText() && !item.isEpisode()) {
                LinearLayout layout = column(root);
                if (type.startsWith("line")) {
                    View divider = new View(root.getContext());
                    divider.setBackgroundColor(GLASS_STROKE);
                    layout.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
                }
                if (!TextUtils.isEmpty(item.title)) {
                    boolean rich = type.equals("rich_text") || type.equals("long_text");
                    TextView label = text(layout, item.title, rich ? 14 : 16, !rich);
                    label.setLineSpacing(0, 1.2f);
                    if (type.contains("center")) label.setGravity(Gravity.CENTER);
                }
                if (!TextUtils.isEmpty(item.desc)) text(layout, item.desc, 13, false);
                return;
            }
            // 按钮类 flex_button / scroll_button / input
            if (type.contains("button")) {
                LinearLayout layout = column(root);
                TextView label = text(layout, item.title, 14, false);
                label.setGravity(Gravity.CENTER);
                label.setMaxLines(3);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setPadding(dp(8), dp(8), dp(8), dp(8));
                label.setBackground(cardBackground(root.getContext(), false));
                root.setOnClickListener(view -> onItemClick(item));
                root.setOnLongClickListener(view -> {
                    onItemLongClick(item);
                    return true;
                });
                return;
            }
            int suffix = typeSuffix(type);
            // *_1 横图列表：左图右文整行
            if (suffix == 1 && !TextUtils.isEmpty(item.img)) {
                LinearLayout row = new LinearLayout(root.getContext());
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(dp(6), dp(6), dp(6), dp(6));
                root.addView(
                    row,
                    new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                );
                ImageView image = new ImageView(root.getContext());
                image.setLayoutParams(new LinearLayout.LayoutParams(dp(128), dp(80)));
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                row.addView(image);
                ImgUtil.load(item.title, item.img, image);
                LinearLayout texts = new LinearLayout(root.getContext());
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(dp(10), 0, 0, 0);
                row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                TextView title = text(texts, item.title, 16, true);
                title.setMaxLines(2);
                title.setEllipsize(TextUtils.TruncateAt.END);
                if (!TextUtils.isEmpty(item.desc)) {
                    TextView desc = text(texts, item.desc, 13, false);
                    desc.setMaxLines(2);
                    desc.setEllipsize(TextUtils.TruncateAt.END);
                }
                root.setOnClickListener(view -> onItemClick(item));
                root.setOnLongClickListener(view -> {
                    onItemLongClick(item);
                    return true;
                });
                return;
            }
            // 头像/图标类：方形图居中
            boolean avatar = type.startsWith("avatar") || type.startsWith("icon");
            LinearLayout layout = column(root);
            if (!TextUtils.isEmpty(item.img)) {
                int span = itemSpan(item);
                int height = avatar ? dp(72) : span >= 30 ? dp(180) : span >= 20 ? dp(150) : dp(120);
                FrameLayout imageWrap = new FrameLayout(root.getContext());
                imageWrap.setLayoutParams(
                    new LinearLayout.LayoutParams(avatar ? dp(72) : ViewGroup.LayoutParams.MATCH_PARENT, height)
                );
                if (avatar) {
                    ((LinearLayout.LayoutParams) imageWrap.getLayoutParams()).gravity = Gravity.CENTER_HORIZONTAL;
                }
                ImageView image = new ImageView(root.getContext());
                image.setLayoutParams(
                    new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                );
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                imageWrap.addView(image);
                ImgUtil.load(item.title, item.img, image);
                // 短简介作角标（更新至/评分等），长简介放标题下。
                if (!TextUtils.isEmpty(item.desc) && item.desc.length() <= 8 && !avatar) {
                    TextView badge = new TextView(root.getContext());
                    badge.setText(item.desc);
                    badge.setTextSize(11);
                    badge.setSingleLine(true);
                    badge.setEllipsize(TextUtils.TruncateAt.END);
                    badge.setTextColor(Color.WHITE);
                    badge.setPadding(dp(6), dp(2), dp(6), dp(2));
                    GradientDrawable badgeBg = new GradientDrawable();
                    badgeBg.setCornerRadius(dp(4));
                    badgeBg.setColor(glass(root.getContext(), ResUtil.colorPrimary(root.getContext()), 0x99));
                    badge.setBackground(badgeBg);
                    FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    badgeParams.gravity = Gravity.BOTTOM | Gravity.END;
                    badgeParams.setMargins(0, 0, dp(4), dp(4));
                    imageWrap.addView(badge, badgeParams);
                }
                layout.addView(imageWrap);
            }
            TextView title = text(layout, item.title, 14, false);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            if (avatar) title.setGravity(Gravity.CENTER);
            if (!TextUtils.isEmpty(item.desc) && item.desc.length() > 8) {
                TextView desc = text(layout, item.desc, 12, false);
                desc.setMaxLines(1);
                desc.setEllipsize(TextUtils.TruncateAt.END);
            }
            root.setOnClickListener(view -> onItemClick(item));
            root.setOnLongClickListener(view -> {
                onItemLongClick(item);
                return true;
            });
        }

        private void addCheckBadge(FrameLayout root, boolean selected) {
            TextView badge = new TextView(root.getContext());
            badge.setText(selected ? "✓" : "");
            badge.setTextSize(14);
            badge.setTextColor(ResUtil.colorOnPrimary(root.getContext()));
            badge.setGravity(Gravity.CENTER);
            GradientDrawable background = new GradientDrawable();
            background.setShape(GradientDrawable.OVAL);
            background.setColor(selected ? ResUtil.colorPrimary(root.getContext())
                    : glass(root.getContext(), ResUtil.colorSurface(root.getContext()), 0x99));
            if (!selected) background.setStroke(dp(1), GLASS_STROKE);
            badge.setBackground(background);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(dp(24), dp(24));
            params.gravity = Gravity.TOP | Gravity.END;
            params.setMargins(0, dp(10), dp(10), 0);
            root.addView(badge, params);
        }

        private ImageView imageView(LinearLayout layout, int height) {
            ImageView image = new ImageView(layout.getContext());
            image.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height));
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            layout.addView(image);
            return image;
        }

        private TextView text(LinearLayout root, String value, int sizeSp, boolean bold) {
            TextView view = new TextView(root.getContext());
            view.setText(value == null ? "" : value);
            view.setTextSize(sizeSp);
            view.setTextColor(bold ? GLASS_INK : GLASS_MUTED);
            if (bold) view.setTypeface(view.getTypeface(), Typeface.BOLD);
            view.setPadding(dp(4), dp(2), dp(4), dp(2));
            // 满宽而非 wrap_content：否则 Gravity.CENTER 只在文字自身宽度内生效，
            // 选集/按钮/头像标题会贴左偏出去，长标题的换行/省略也不按格子宽度算。
            root.addView(
                view,
                new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            );
            return view;
        }
    }
}
