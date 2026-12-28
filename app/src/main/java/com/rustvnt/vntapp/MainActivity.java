package com.rustvnt.vntapp;

import android.Manifest;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.graphics.Insets;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import com.google.zxing.BarcodeFormat;
import com.journeyapps.barcodescanner.BarcodeEncoder;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;
import com.vnt.ReloadPlan;
import com.vnt.VntApi;
import com.vnt.VntManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends AppCompatActivity {
    private static final String APP_RELEASES = "https://github.com/jjundot/VntApp/releases";
    private static final String UPDATE_METADATA_URL = APP_RELEASES + "/latest/download/android-update.json";

    private DrawerLayout drawer;
    private LinearLayout pageHost;
    private TextView title;
    private TextView status;
    private View sidebarDot;
    private TextView sidebarStatus;
    private final List<TextView> navViews = new ArrayList<>();
    private final List<Page> navPages = new ArrayList<>();
    private VntConfigStore store;
    private VntConfigStore.Profile pendingProfile;
    private VntConfigStore.Profile pendingReloadProfile;
    private VntConfigStore.Profile pendingQuickSwitchPrevious;
    private String pendingSubscriptionConfig;
    private Page page = Page.DASHBOARD;
    private boolean dark;
    private boolean stateReceiverRegistered;
    private boolean reloadReceiverRegistered;
    private final ExecutorService updateExecutor = Executors.newSingleThreadExecutor();

    private final ActivityResultLauncher<Intent> vpnPermission = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK) {
                    if (pendingReloadProfile != null) {
                        VntVpnService.reload(this, pendingReloadProfile);
                        clearPendingStart();
                    } else if (pendingProfile != null) {
                        VntVpnService.start(this, pendingProfile, pendingSubscriptionConfig);
                        clearPendingStart();
                    } else {
                        clearPendingStart();
                    }
                } else {
                    clearPendingStart();
                    toast("需要 VPN 权限才能创建 VNT 虚拟网卡");
                }
            });

    private final ActivityResultLauncher<String> notificationPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> requestLocalNetworkPermissionOnOpen());

    private final ActivityResultLauncher<String> localNetworkPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                NetworkDiagnostics.record("Local network permission granted=" + granted);
                if (granted) VntVpnService.localNetworkPermissionGranted();
                else toast("未授予局域网权限，仍可使用中继。");
                render();
            });

    private final ActivityResultLauncher<ScanOptions> qrScanner = registerForActivityResult(
            new ScanContract(), result -> {
                if (result.getContents() != null) handleNetworkQr(result.getContents());
            });

    private final ActivityResultLauncher<String> diagnosticDocument = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("text/plain"), uri -> {
                if (uri == null) return;
                String report = NetworkDiagnostics.export(VntVpnService.state(), currentVersion(), coreVersion());
                new Thread(() -> {
                    try (java.io.OutputStream output = getContentResolver().openOutputStream(uri)) {
                        if (output == null) throw new java.io.IOException("No document output stream");
                        output.write(report.getBytes(StandardCharsets.UTF_8));
                    } catch (Exception error) {
                        runOnUiThread(() -> toast("诊断日志保存失败"));
                        return;
                    }
                    runOnUiThread(() -> toast("已保存诊断日志"));
                }, "vnt-diagnostic-export").start();
            });

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            render(page != Page.ABOUT);
        }
    };

    private final BroadcastReceiver reloadReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            boolean ok = intent.getBooleanExtra("ok", false);
            if (!ok && pendingQuickSwitchPrevious != null) {
                store.save(pendingQuickSwitchPrevious);
            }
            pendingQuickSwitchPrevious = null;
            String message = intent.getStringExtra("message");
            if (message != null && !message.isBlank()) {
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            }
            render(page != Page.ABOUT);
        }
    };

    @Override protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Android 15+ enforces edge-to-edge for apps targeting recent SDKs. Older
        // versions should retain the platform's normal content fitting behavior.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        }
        store = new VntConfigStore(this);
        dark = getPreferences(MODE_PRIVATE).getBoolean("dark", false);
        AppCompatDelegate.setDefaultNightMode(dark ? AppCompatDelegate.MODE_NIGHT_YES : AppCompatDelegate.MODE_NIGHT_NO);
        buildShell();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
        } else {
            requestLocalNetworkPermissionOnOpen();
        }
    }

    private void requestLocalNetworkPermissionOnOpen() {
        if (!VntVpnService.needsLocalNetworkPermission(this)) return;
        var preferences = getPreferences(MODE_PRIVATE);
        if (preferences.getBoolean("local_network_permission_requested", false)) return;
        preferences.edit().putBoolean("local_network_permission_requested", true).apply();
        localNetworkPermission.launch(VntVpnService.LOCAL_NETWORK_PERMISSION);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!stateReceiverRegistered) {
            ContextCompat.registerReceiver(this, stateReceiver, new IntentFilter(VntVpnService.ACTION_STATE),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            stateReceiverRegistered = true;
        }
        if (!reloadReceiverRegistered) {
            ContextCompat.registerReceiver(this, reloadReceiver, new IntentFilter(VntVpnService.ACTION_RELOAD_RESULT),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            reloadReceiverRegistered = true;
        }
        VntVpnService.setUiVisible(true);
        render();
    }

    @Override protected void onStop() {
        VntVpnService.setUiVisible(false);
        if (stateReceiverRegistered) {
            unregisterReceiver(stateReceiver);
            stateReceiverRegistered = false;
        }
        if (reloadReceiverRegistered) {
            unregisterReceiver(reloadReceiver);
            reloadReceiverRegistered = false;
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        updateExecutor.shutdownNow();
        super.onDestroy();
    }

    private void buildShell() {
        drawer = new DrawerLayout(this);
        drawer.setBackgroundColor(bgHeader());
        drawer.setStatusBarBackgroundColor(bgHeader());

        LinearLayout main = column();
        main.setBackgroundColor(bgPage());
        drawer.addView(main, new DrawerLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout header = row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), 0, dp(10), 0);
        header.setBackgroundColor(bgHeader());
        main.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));

        Button menu = iconButton("☰");
        menu.setContentDescription("打开导航");
        menu.setOnClickListener(v -> drawer.openDrawer(GravityCompat.START));
        header.addView(menu, size(38, 38));

        LinearLayout heading = column();
        heading.setPadding(dp(4), 0, 0, 0);
        title = text("网络总览", 15, true, textStrong());
        heading.addView(title);
        header.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        status = chip("未运行", textMuted(), bgChip());
        header.addView(status);
        Button theme = iconButton(dark ? "☀" : "☾");
        theme.setTextSize(16);
        theme.setOnClickListener(v -> {
            dark = !dark;
            getPreferences(MODE_PRIVATE).edit().putBoolean("dark", dark).apply();
            AppCompatDelegate.setDefaultNightMode(dark ? AppCompatDelegate.MODE_NIGHT_YES : AppCompatDelegate.MODE_NIGHT_NO);
            recreate();
        });
        header.addView(theme, size(36, 36));

        View headerDivider = new View(this);
        headerDivider.setBackgroundColor(border());
        main.addView(headerDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        pageHost = column();
        pageHost.setPadding(dp(12), dp(10), dp(12), dp(20));
        scroll.addView(pageHost);
        main.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout navigation = column();
        navigation.setBackgroundColor(bgList());
        DrawerLayout.LayoutParams navParams = new DrawerLayout.LayoutParams(dp(248), ViewGroup.LayoutParams.MATCH_PARENT);
        navParams.gravity = GravityCompat.START;
        drawer.addView(navigation, navParams);
        buildNavigation(navigation);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            ViewCompat.setOnApplyWindowInsetsListener(drawer, (view, windowInsets) -> {
                Insets safeArea = windowInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                // Pad the two visible surfaces instead of DrawerLayout itself. Root
                // padding interferes with DrawerLayout's own child/inset placement on
                // some Android versions and OEM implementations.
                main.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
                navigation.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
                return WindowInsetsCompat.CONSUMED;
            });
        }

        setContentView(drawer);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            ViewCompat.requestApplyInsets(drawer);
        }
    }

    private void buildNavigation(LinearLayout navigation) {
        LinearLayout brand = row();
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.setBackgroundColor(bgHeader());
        brand.setPadding(dp(14), 0, dp(14), 0);
        ImageView logo = new ImageView(this);
        logo.setImageResource(com.rustvnt.vntapp.R.drawable.vnt_icon);
        logo.setContentDescription("VNT");
        brand.addView(logo, size(24, 24));
        TextView brandTitle = text("VNT // CONSOLE", 12, true, frost());
        brandTitle.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        brandTitle.setPadding(dp(10), 0, 0, 0);
        brand.addView(brandTitle);
        navigation.addView(brand, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));
        View brandDivider = new View(this);
        brandDivider.setBackgroundColor(border());
        navigation.addView(brandDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout statusCard = row();
        statusCard.setGravity(Gravity.CENTER_VERTICAL);
        statusCard.setPadding(dp(10), 0, dp(10), 0);
        statusCard.setBackground(round(bgCard(), 5, border(), 1));
        sidebarDot = new View(this);
        LinearLayout.LayoutParams dotParams = size(8, 8);
        dotParams.rightMargin = dp(8);
        statusCard.addView(sidebarDot, dotParams);
        LinearLayout statusTexts = column();
        statusTexts.addView(text("虚拟网络", 10, false, textMuted()));
        sidebarStatus = text("未运行", 12, true, textStrong());
        statusTexts.addView(sidebarStatus, top(1));
        statusCard.addView(statusTexts);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        statusParams.leftMargin = dp(10);
        statusParams.rightMargin = dp(10);
        statusParams.topMargin = dp(10);
        navigation.addView(statusCard, statusParams);

        navigation.addView(nav("▦", "网络总览", Page.DASHBOARD), navItemParams(dp(10)));
        navigation.addView(nav("♙", "在线设备", Page.PEERS), navItemParams(dp(3)));
        navigation.addView(nav("⇄", "路由表", Page.ROUTES), navItemParams(dp(3)));
        navigation.addView(nav("⚙", "组网配置", Page.CONFIG), navItemParams(dp(3)));
        navigation.addView(nav("ⓘ", "关于", Page.ABOUT), navItemParams(dp(3)));

        Space space = new Space(this);
        navigation.addView(space, new LinearLayout.LayoutParams(1, 0, 1));
        View footerDivider = new View(this);
        footerDivider.setBackgroundColor(border());
        navigation.addView(footerDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        LinearLayout footer = row();
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(14), dp(10), dp(14), dp(10));
        View coreDot = new View(this);
        coreDot.setBackground(round(sage(), 3, 0, 0));
        LinearLayout.LayoutParams coreDotParams = size(6, 6);
        coreDotParams.rightMargin = dp(7);
        footer.addView(coreDot, coreDotParams);
        footer.addView(text("Rust 核心就绪", 11, false, textMuted()), weighted());
        TextView verView = text(coreVersion(), 10, false, textMuted());
        verView.setTypeface(Typeface.MONOSPACE);
        footer.addView(verView);
        navigation.addView(footer);
    }

    private LinearLayout.LayoutParams navItemParams(int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        params.leftMargin = dp(10);
        params.rightMargin = dp(10);
        params.topMargin = topMargin;
        return params;
    }

    private View nav(String icon, String label, Page target) {
        TextView item = text(icon + "   " + label, 13, false, textBody());
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(10), 0, dp(8), 0);
        item.setOnClickListener(v -> {
            page = target;
            drawer.closeDrawer(GravityCompat.START);
            render();
        });
        navViews.add(item);
        navPages.add(target);
        return item;
    }

    private void updateSidebar(VntState current) {
        if (sidebarStatus != null) {
            sidebarStatus.setText(switch (current.status) {
                case RUNNING -> "运行中";
                case STARTING -> "正在启动";
                case STOPPING -> "正在停止";
                case ERROR -> "连接失败";
                default -> "未运行";
            });
        }
        if (sidebarDot != null) {
            int color = current.status == VntState.Status.RUNNING ? sage() :
                    current.status == VntState.Status.STARTING || current.status == VntState.Status.STOPPING ? ochre() :
                            current.status == VntState.Status.ERROR ? rose() : dotOff();
            sidebarDot.setBackground(round(color, 4, 0, 0));
        }
        for (int i = 0; i < navViews.size(); i++) {
            boolean active = navPages.get(i) == page;
            TextView item = navViews.get(i);
            item.setTextColor(active ? frost() : textBody());
            item.setTypeface(Typeface.create("sans", active ? Typeface.BOLD : Typeface.NORMAL));
            item.setBackground(active ? round(frostBg(), 5, frostBorder(), 1) : round(Color.TRANSPARENT, 5, 0, 0));
        }
    }

    private void render() { render(true); }

    private void render(boolean rebuildPage) {
        VntState current = VntVpnService.state();
        title.setText(page.title);
        String statusText = switch (current.status) {
            case RUNNING -> "● " + (current.ip == null || current.ip.isEmpty() ? "获取中" : current.ip);
            case STARTING -> "● 正在启动";
            case STOPPING -> "● 正在停止";
            case ERROR -> "● 连接失败";
            default -> "● 未运行";
        };
        status.setText(statusText);
        status.setTextColor(current.status == VntState.Status.RUNNING ? sage() :
                current.status == VntState.Status.ERROR ? rose() :
                        current.status == VntState.Status.STARTING || current.status == VntState.Status.STOPPING ? ochre() : textMuted());
        updateSidebar(current);
        if (!rebuildPage) return;
        pageHost.removeAllViews();
        switch (page) {
            case DASHBOARD -> dashboard(current);
            case PEERS -> peers(current);
            case ROUTES -> routes(current);
            case CONFIG -> configs(current);
            case ABOUT -> about();
        }
    }

    private void dashboard(VntState current) {
        List<VntConfigStore.Profile> profiles = store.all();
        int online = 0;
        for (VntApi.ClientInfo client : current.clients) if (client.online()) online++;
        LinearLayout stats = row();
        stats.addView(statCard("在线设备", String.valueOf(online)), weighted());
        int connected = 0;
        for (VntApi.ServerInfo server : current.servers) if (server.connected()) connected++;
        String serverText = current.status == VntState.Status.RUNNING ? connected + " / " + current.servers.size() : "-";
        stats.addView(statCard("服务器连接", serverText), weightedWithStart());
        pageHost.addView(stats);

        LinearLayout startCard = card();
        startCard.addView(text("启动组网", 13, true, textStrong()));
        if (profiles.isEmpty()) {
            startCard.addView(text("还没有任何配置，先创建一个组网配置吧。", 12, false, textMuted()), top(6));
            Button create = primary("去新建配置");
            create.setOnClickListener(v -> { page = Page.CONFIG; render(); });
            startCard.addView(create, top(10));
        } else if (current.status == VntState.Status.STOPPED || current.status == VntState.Status.ERROR) {
            LinearLayout startRow = row();
            startRow.setGravity(Gravity.CENTER_VERTICAL);
            Spinner profileSelect = new Spinner(this);
            String[] names = new String[profiles.size()];
            for (int i = 0; i < profiles.size(); i++) names[i] = profiles.get(i).name;
            profileSelect.setAdapter(spinnerAdapter(names));
            startRow.addView(spinnerBox(profileSelect), weighted());
            Button start = primary("启动");
            start.setOnClickListener(v -> {
                int index = profileSelect.getSelectedItemPosition();
                if (index < 0 || index >= profiles.size()) { toast("请先选择一个配置"); return; }
                requestVpn(profiles.get(index));
            });
            LinearLayout.LayoutParams startParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            startParams.leftMargin = dp(8);
            startRow.addView(start, startParams);
            startCard.addView(startRow, top(8));
        } else if (current.status == VntState.Status.RUNNING || current.status == VntState.Status.STARTING) {
            LinearLayout activeRow = row();
            activeRow.setGravity(Gravity.CENTER_VERTICAL);
            activeRow.addView(text(current.message, 12, false, textMuted()), weighted());
            Button stop = danger(current.status == VntState.Status.STARTING ? "取消" : "停止");
            stop.setOnClickListener(v -> confirmStop());
            LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            stopParams.leftMargin = dp(8);
            activeRow.addView(stop, stopParams);
            startCard.addView(activeRow, top(6));
        }
        pageHost.addView(startCard, top(10));

        sectionTitle("实例概览");
        if (current.status == VntState.Status.STOPPED) empty("暂无运行中的组网，请在上方选择配置启动");
        else instanceCard(current);
        if (current.status == VntState.Status.RUNNING) {
            if (VntVpnService.isTunActive()) {
                routeModeQuickCard(current);
            }
            networkDetail(current);
            serverList(current);
        }

        Button export = new Button(this, null, android.R.attr.borderlessButtonStyle);
        export.setText("导出诊断日志");
        export.setTextSize(12);
        export.setTextColor(textMuted());
        export.setMinimumHeight(dp(48));
        export.setOnClickListener(v -> new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("导出诊断日志")
                .setMessage("日志包含本机和对端 IP 地址及端口，可在保存后查看。")
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (dialog, which) ->
                        diagnosticDocument.launch("VNT-network-" + System.currentTimeMillis() + ".txt"))
                .show());
        LinearLayout.LayoutParams exportParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        exportParams.gravity = Gravity.END;
        pageHost.addView(export, exportParams);
    }

    private void networkDetail(VntState current) {
        VntConfigStore.Profile profile = current.profileId == null ? null : store.find(current.profileId);
        JSONObject config = profile == null ? new JSONObject() : profile.config();
        LinearLayout card = card();
        card.addView(text("网络详情", 16, true, textStrong()));
        VntApi.NetworkInfo network = current.network;
        detailRow(card, "虚拟 IP / 掩码", network == null ? current.ip == null ? "-" : current.ip
                : network.ip() + " / " + network.prefixLen());
        detailRow(card, "网关", network == null ? "-" : network.gateway());
        detailRow(card, "IPv4 路由模式", routeModeLabel(VntVpnService.activeRouteMode()));
        String defaultExit = VntConfigStore.Profile.extractDefaultGateway(config.optJSONArray("input"));
        detailRow(card, "默认出口网关", defaultExit.isEmpty()
                ? (config.optBoolean("auto_sync_subnet") ? "自动同步" : "-") : defaultExit);
        detailRow(card, "网络编号", config.optString("network_code", "-"));
        detailRow(card, "MTU", String.valueOf(config.optInt("mtu", 1380)));
        detailRow(card, "NAT 类型", current.nat == null ? "-" : current.nat.type());
        detailRow(card, "Public IPv6", current.nat == null || current.nat.ipv6() == null ? "-" : current.nat.ipv6());
        String udpStun = current.nat == null ? "" : current.nat.udpStunState();
        detailRow(card, "UDP STUN（IPv4）", switch (udpStun) {
            case "success" -> "成功";
            case "waiting" -> "等待响应";
            case "dns_failed" -> "失败 · 无法解析服务器";
            case "send_failed" -> "失败 · UDP 无法发送";
            case "timeout" -> "失败 · 响应超时";
            case "symmetric" -> "未探测 · 对称 NAT";
            case "disabled" -> "未探测 · P2P 已关闭";
            default -> "尚未探测";
        });
        detailRow(card, "UDP 公网映射", current.nat == null || current.nat.udpStunMapping().isEmpty()
                ? "-" : current.nat.udpStunMapping());
        detailRow(card, "局域网 IP / 掩码", current.localAddress == null
                ? "-" : current.localAddress.address() + " / " + current.localAddress.subnetMask());
        detailRow(card, "本机局域网 UDP 候选", current.primaryLanUdpCandidate());
        if (VntVpnService.needsLocalNetworkPermission(this)) {
            Button allowLan = ghost("允许局域网直连");
            allowLan.setOnClickListener(v ->
                    localNetworkPermission.launch(VntVpnService.LOCAL_NETWORK_PERMISSION));
            card.addView(allowLan, top(8));
        }
        detailRow(card, "隧道监听地址", current.tunnelListenAddresses.isEmpty()
                ? "-" : String.join("\n", current.tunnelListenAddresses));
        detailRow(card, "设备名称", config.optString("device_name", "-"));
        detailRow(card, "设备 ID", config.optString("device_id", "-"));
        LinearLayout features1 = row();
        features1.addView(featureChip("加密", !config.optString("password").isEmpty()), weighted());
        features1.addView(featureChip("压缩", config.optBoolean("compress")), weightedWithStart());
        card.addView(features1, top(12));
        LinearLayout features2 = row();
        features2.addView(featureChip("FEC 纠错", config.optBoolean("fec")), weighted());
        features2.addView(featureChip("QUIC 传输", config.optBoolean("rtx")), weightedWithStart());
        card.addView(features2, top(8));
        card.addView(text("Public IPv4s", 12, false, textMuted()), top(14));
        LinearLayout ips = row();
        List<String> publicIps = current.nat == null ? Collections.emptyList() : current.nat.publicIps();
        if (publicIps.isEmpty()) {
            ips.addView(text("无", 12, false, textMuted()));
        } else {
            for (String publicIp : publicIps) {
                TextView ipChip = text(publicIp, 11, false, textStrong());
                ipChip.setTypeface(Typeface.MONOSPACE);
                ipChip.setTextIsSelectable(true);
                ipChip.setPadding(dp(7), dp(3), dp(7), dp(3));
                ipChip.setBackground(round(bgChip(), 4, border(), 1));
                ips.addView(ipChip, end(6));
            }
        }
        card.addView(ips, top(6));
        pageHost.addView(card, top(10));
    }

    private void detailRow(LinearLayout card, String label, String value) {
        TextView labelView = text(label, 12, false, textMuted());
        labelView.setTextIsSelectable(true);
        TextView valueView = text(value, 12, false, textStrong());
        valueView.setTypeface(Typeface.MONOSPACE);
        valueView.setTextIsSelectable(true);
        LinearLayout row = row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        row.addView(labelView, weighted());
        valueView.setGravity(Gravity.END);
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2);
        row.addView(valueView, valueParams);
        card.addView(row);
        View divider = new View(this);
        divider.setBackgroundColor(borderSoft());
        card.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
    }

    private View featureChip(String label, boolean enabled) {
        LinearLayout item = row();
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(8), dp(6), dp(8), dp(6));
        item.setBackground(round(bgChip(), 4, borderSoft(), 1));
        View dot = new View(this);
        dot.setBackground(round(enabled ? sage() : dotOff(), 3, 0, 0));
        LinearLayout.LayoutParams dotParams = size(6, 6);
        dotParams.rightMargin = dp(6);
        item.addView(dot, dotParams);
        item.addView(text(label, 11.5f, false, textBody()));
        return item;
    }

    private void serverList(VntState current) {
        LinearLayout card = card();
        card.addView(text("服务器连接列表", 13, true, textStrong()));
        if (current.servers.isEmpty()) card.addView(text("暂无数据", 12, false, textMuted()), top(8));
        for (VntApi.ServerInfo server : current.servers) {
            LinearLayout rowLayout = row();
            rowLayout.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout info = column();
            TextView address = text(server.address(), 12, true, textStrong());
            address.setTypeface(Typeface.MONOSPACE);
            address.setTextIsSelectable(true);
            info.addView(address);
            String sub = "延迟 " + (server.rtt() == null ? "-" : server.rtt() + " ms")
                    + " · 版本 " + (server.version() == null ? "-" : server.version());
            info.addView(text(sub, 11, false, textMuted()), top(2));
            rowLayout.addView(info, weighted());
            int sColor = server.connected() ? sage() : rose();
            rowLayout.addView(chip(server.connected() ? "已连接" : "未连接", sColor, colorWithAlpha(sColor, 26)));
            card.addView(rowLayout, top(8));
        }
        pageHost.addView(card, top(10));
    }

    private void instanceCard(VntState current) {
        LinearLayout card = card();
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text(current.profileName == null ? "VNT" : current.profileName, 14, true, textStrong()), weighted());
        VntConfigStore.Profile activeProfile = current.status == VntState.Status.RUNNING && current.profileId != null
                ? store.find(current.profileId) : null;
        ReloadPlan reloadPlan = activeProfile == null ? null : VntVpnService.inspectReload(activeProfile);
        if (reloadPlan != null && reloadPlan.hasChanges()) {
            int badgeColor = reloadPlan.isReconnect() ? ochre() : frost();
            head.addView(chip(reloadBadgeText(reloadPlan), badgeColor, colorWithAlpha(badgeColor, 26)), end(6));
        }
        int color = current.status == VntState.Status.RUNNING ? sage() : current.status == VntState.Status.ERROR ? rose() : ochre();
        head.addView(chip(statusLabel(current.status), color, colorWithAlpha(color, 26)));
        card.addView(head);
        card.addView(labelValue("虚拟 IP", current.ip == null ? "-" : current.ip, frost()), top(8));
        int online = 0, direct = 0;
        for (VntApi.ClientInfo client : current.clients) {
            if (client.online()) online++;
            if (client.online() && client.direct()) direct++;
        }
        card.addView(text("在线 " + online + "  ·  直连 " + direct + "  ·  离线 " + (current.clients.size() - online), 11.5f, false, textMuted()), top(6));
        if (current.message != null && !current.message.isBlank()) {
            card.addView(text(current.message, 11.5f, false, textMuted()), top(6));
        }
        if (activeProfile != null) {
            LinearLayout actions = row();
            Button reload = reloadPlan != null && reloadPlan.hasChanges()
                    ? primary(reloadButtonText(reloadPlan))
                    : ghost("重载");
            reload.setOnClickListener(v -> requestReload(activeProfile, reloadPlan, true));
            actions.addView(reload, end(6));
            Button edit = ghost("编辑配置");
            edit.setOnClickListener(v -> editProfile(activeProfile));
            actions.addView(edit);
            card.addView(actions, top(10));
        }
        pageHost.addView(card, top(6));
    }

    private void routeModeQuickCard(VntState current) {
        VntConfigStore.Profile activeProfile = current.profileId == null ? null : store.find(current.profileId);
        if (activeProfile == null) return;
        RootRouteMode activeMode = VntVpnService.activeRouteMode();
        LinearLayout card = card();
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text("路由与分流模式", 13, true, textStrong()), weighted());
        head.addView(chip(routeModeLabel(activeMode), frost(), frostBg()));
        card.addView(head);
        card.addView(text(routeModeDescription(activeMode), 11.5f, false, textMuted()), top(5));

        LinearLayout row1 = row();
        row1.addView(routeModeButton(activeProfile, activeMode, RootRouteMode.MANUAL, "按入栈"), weighted());
        row1.addView(routeModeButton(activeProfile, activeMode, RootRouteMode.DIRECT, "默认直连"), weightedWithStart());
        row1.addView(routeModeButton(activeProfile, activeMode, RootRouteMode.LAN, "仅内网"), weightedWithStart());
        card.addView(row1, top(8));

        LinearLayout row2 = row();
        row2.addView(routeModeButton(activeProfile, activeMode, RootRouteMode.FULL, "全局"), weighted());
        row2.addView(routeModeButton(activeProfile, activeMode, RootRouteMode.SMART, "智能分流"), weightedWithStart());
        card.addView(row2, top(6));

        pageHost.addView(card, top(10));
    }

    private Button routeModeButton(VntConfigStore.Profile profile, RootRouteMode activeMode,
                                   RootRouteMode targetMode, String label) {
        boolean selected = activeMode == targetMode;
        Button button = selected ? primary(label) : ghost(label);
        button.setTextSize(12);
        button.setPadding(dp(6), dp(6), dp(6), dp(6));
        button.setEnabled(!selected);
        if (!selected) {
            button.setOnClickListener(v -> switchRouteModeHot(profile, targetMode));
        }
        return button;
    }

    private void switchRouteModeHot(VntConfigStore.Profile profile, RootRouteMode targetMode) {
        try {
            pendingQuickSwitchPrevious = profile;
            VntConfigStore.Profile updated = profile.withRootRouteMode(targetMode);
            store.save(updated);
            toast("正在切换至「" + routeModeLabel(targetMode) + "」…");
            VntVpnService.reload(this, updated);
        } catch (Exception error) {
            pendingQuickSwitchPrevious = null;
            toast("切换路由模式失败：" + rootMessage(error));
        }
    }

    private static String routeModeLabel(RootRouteMode mode) {
        if (mode == null) return "按入栈配置";
        return switch (mode) {
            case MANUAL -> "按入栈配置";
            case DIRECT -> "默认直连";
            case LAN -> "仅内网";
            case FULL -> "全局";
            case SMART -> "智能分流";
        };
    }

    private static String routeModeDescription(RootRouteMode mode) {
        if (mode == null) mode = RootRouteMode.MANUAL;
        return switch (mode) {
            case MANUAL -> "严格按入栈配置和同步子网写入 VPN 路由（点击下方可不断连热切换）。";
            case DIRECT -> "公网流量走本地直连，仅虚拟网段和内网子网经 VNT 隧道。";
            case LAN -> "仅虚拟网段与非默认内网子网走隧道，忽略远端 0.0.0.0/0 出口。";
            case FULL -> "除局域网与直连网段外全部 IPv4 流量走远端 VNT 网关，并屏蔽外部 IPv6 泄漏。";
            case SMART -> "中国大陆 IP 与国内域名走本地直连，海外流量与海外 DNS 经远端 VNT 网关（无需 root）。";
        };
    }

    private void peers(VntState current) {
        if (current.status != VntState.Status.RUNNING) { empty("请先启动一个组网实例"); return; }
        int online = 0;
        for (VntApi.ClientInfo client : current.clients) if (client.online()) online++;
        pageHost.addView(text("在线 " + online + "    总计 " + current.clients.size(), 12, false, textMuted()));
        if (PeerWarnings.hasUnreachableIkev2(current.allowIkev2, current.clients)) {
            LinearLayout warning = row();
            warning.setGravity(Gravity.TOP);
            warning.setPadding(dp(10), dp(9), dp(10), dp(9));
            warning.setBackground(round(ochreBg(), 5, ochreBorder(), 1));
            warning.addView(text("⚠", 14, true, ochre()));
            TextView warningText = text("检测到在线的 IKEv2 客户端，但当前实例未开启“允许 IKEv2 客户端（allow_ikev2）”，因此无法访问这些设备。请开启该选项并重启实例。",
                    11.5f, false, ochre());
            LinearLayout.LayoutParams warningTextParams = weighted();
            warningTextParams.leftMargin = dp(8);
            warning.addView(warningText, warningTextParams);
            pageHost.addView(warning, top(8));
        }
        if (current.clients.isEmpty()) { empty("当前网络中暂无其他设备"); return; }
        for (VntApi.ClientInfo client : current.clients) {
            LinearLayout card = card();
            LinearLayout head = row();
            head.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout identity = column();
            LinearLayout nameRow = row();
            nameRow.setGravity(Gravity.CENTER_VERTICAL);
            nameRow.addView(text(client.name().isEmpty() ? "未命名设备" : client.name(),
                    13.5f, true, textStrong()));
            TextView type = chip(client.clientType(), textMuted(), bgChip());
            LinearLayout.LayoutParams typeParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            typeParams.leftMargin = dp(6);
            nameRow.addView(type, typeParams);
            identity.addView(nameRow);
            TextView address = text(client.ip(), 12, true, frost());
            address.setTypeface(Typeface.MONOSPACE);
            address.setTextIsSelectable(true);
            identity.addView(address, top(2));
            head.addView(identity, weighted());
            head.addView(chip(client.online() ? "在线" : "离线", client.online() ? sage() : textMuted(),
                    client.online() ? sageBg() : bgChip()));
            card.addView(head);
            card.addView(labelValue("版本", client.version().isEmpty() ? "-" : client.version(), textBody()), top(6));
            int encryptionColor = client.keyEqual() == 1 ? sage()
                    : client.keyEqual() == 2 ? ochre()
                    : client.keyEqual() == 0 ? textMuted() : rose();
            card.addView(labelValue("加密状态", encryptionLabel(client.keyEqual()), encryptionColor), top(4));
            card.addView(connectionModeView(client), top(4));
            if (client.online()) {
                TextView details = text("查看详情 ›", 12, true, frost());
                details.setGravity(Gravity.END);
                card.addView(details, top(6));
                card.setOnClickListener(v -> showPeerDetails(client));
                card.setFocusable(true);
            }
            pageHost.addView(card, top(8));
        }
    }

    private void showPeerDetails(VntApi.ClientInfo client) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = column();
        content.setPadding(dp(20), dp(4), dp(20), dp(12));
        scroll.addView(content);
        detailRow(content, "虚拟 IP", client.ip());
        content.addView(connectionModeView(client), top(8));
        if (!client.directEndpoint().isEmpty()) {
            String protocol = client.routeProtocol();
            String prefix = protocol == null || protocol.isEmpty() ? "" : protocol.toLowerCase(Locale.ROOT) + "://";
            detailRow(content, "当前直连地址", prefix + client.directEndpoint());
        }
        detailRow(content, "延迟", client.rtt() == null ? "-" : client.rtt() + " ms");
        detailRow(content, "丢包率", client.loss() == null ? "-"
                : String.format(Locale.US, "%.1f%%", client.loss().rate()));
        VntApi.Traffic traffic = client.traffic();
        detailRow(content, "上传", traffic == null ? "-"
                : bytes(traffic.txBytes()) + "  ·  " + bytes(traffic.txBytesPerSecond()) + "/s");
        detailRow(content, "下载", traffic == null ? "-"
                : bytes(traffic.rxBytes()) + "  ·  " + bytes(traffic.rxBytesPerSecond()) + "/s");
        if ("VNT".equals(client.clientType())) {
            List<String> candidates = client.lanUdpCandidates();
            String candidate = candidates.isEmpty() ? "未收到候选" : candidates.get(0);
            if (candidates.contains(client.directEndpoint())) {
                candidate = client.directEndpoint();
            }
            detailRow(content, "对端局域网 UDP 候选", candidate);

            VntApi.LanProbe probe = client.lanProbe();
            String result = probe == null ? "暂无探测记录" : switch (probe.status()) {
                case "no_peer_lan_address" -> "未收到可用的对端局域网地址";
                case "ipv4_blocked_by_policy" -> "打洞规则未启用 IPv4";
                case "no_compatible_lan_transport" -> "缺少可用的局域网端口或套接字";
                case "udp_permission_denied" -> "系统拒绝发送局域网 UDP";
                case "probing" -> "正在探测";
                case "udp_sent" -> "UDP 已发出，等待确认";
                case "tcp_attempted" -> "已尝试 TCP，等待确认";
                case "unconfirmed" -> "本轮结束，未确认直连";
                case "no_probe_sent" -> "UDP 未能发出";
                case "confirmed" -> "局域网握手已确认";
                default -> probe.status();
            };
            detailRow(content, "局域网探测结果", probe == null || probe.endpoint().isEmpty()
                    ? result : result + " · " + probe.endpoint());
        }
        new AlertDialog.Builder(this)
                .setTitle(client.name().isEmpty() ? "设备详情" : client.name())
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show();
    }

    private void routes(VntState current) {
        if (current.status != VntState.Status.RUNNING) { empty("暂无运行中的组网实例"); return; }
        sectionTitle("路由表");
        if (current.routes.isEmpty()) { empty("暂未发现可用路由"); return; }
        Map<String, String> nameByIp = new HashMap<>();
        for (VntApi.ClientInfo client : current.clients) {
            if (client.ip() != null && client.name() != null) {
                String trimmed = client.name().trim();
                if (!trimmed.isEmpty()) nameByIp.put(client.ip(), trimmed);
            }
        }
        for (VntApi.RouteInfo group : current.routes) {
            LinearLayout card = card();
            String peerName = nameByIp.get(group.ip());
            TextView ipView;
            if (peerName != null && !peerName.isEmpty()) {
                String ipPart = "(" + group.ip() + ")";
                String full = peerName + " " + ipPart;
                SpannableString span = new SpannableString(full);
                int ipStart = peerName.length() + 1;
                span.setSpan(new ForegroundColorSpan(frost()), ipStart, full.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                span.setSpan(new TypefaceSpan("monospace"), ipStart, full.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ipView = text("", 13, true, textStrong());
                ipView.setText(span);
            } else {
                ipView = text(group.ip(), 13, true, frost());
                ipView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            }
            card.addView(ipView);
            if (group.routes().isEmpty()) card.addView(text("暂无路由", 12, false, textMuted()), top(6));
            for (VntApi.RouteDetail route : group.routes()) {
                LinearLayout heading = row();
                heading.addView(text(route.protocol().toUpperCase(Locale.ROOT), 12, true, textBody()), weighted());
                if (route.active()) {
                    heading.addView(chip("当前使用", sage(), colorWithAlpha(sage(), 26)));
                }
                card.addView(heading, top(8));
                card.addView(text(route.key(), 12, false, textBody()), top(2));
                card.addView(text("Metric " + route.metric() + "  ·  " + route.rtt() + " ms", 11, false, textMuted()), top(2));
            }
            pageHost.addView(card, top(8));
        }
    }

    private void configs(VntState current) {
        LinearLayout action = row();
        action.setGravity(Gravity.CENTER_VERTICAL);
        action.addView(text("配置文件", 14, true, textStrong()), weighted());
        ImageButton scan = imageButton(com.rustvnt.vntapp.R.drawable.ic_qr_code_scanner, "扫码加入网络");
        scan.setColorFilter(frost());
        scan.setOnClickListener(v -> scanNetworkQr());
        action.addView(scan, end(6));
        Button add = primary("＋ 新建");
        add.setOnClickListener(v -> editProfile(null));
        action.addView(add);
        pageHost.addView(action);
        List<VntConfigStore.Profile> profiles = store.all();
        if (profiles.isEmpty()) { empty("暂无配置，请新建一个组网配置"); return; }
        boolean sessionActive = isSessionActive(current.status);
        for (VntConfigStore.Profile profile : profiles) {
            JSONObject config = profile.config();
            LinearLayout card = card();
            LinearLayout head = row();
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(text(profile.name, 14, true, textStrong()), weighted());
            boolean activeProfile = sessionActive && profile.id.equals(current.profileId);
            ReloadPlan reloadPlan = activeProfile && current.status == VntState.Status.RUNNING
                    ? VntVpnService.inspectReload(profile) : null;
            if (profile.isSubscription()) {
                head.addView(chip("订阅", frost(), frostBg()), end(6));
            }
            if (reloadPlan != null && reloadPlan.hasChanges()) {
                int badgeColor = reloadPlan.isReconnect() ? ochre() : frost();
                head.addView(chip(reloadBadgeText(reloadPlan), badgeColor,
                        colorWithAlpha(badgeColor, 26)), end(6));
            }
            if (activeProfile) {
                int stateColor = current.status == VntState.Status.RUNNING ? sage() : ochre();
                head.addView(chip(statusLabel(current.status), stateColor,
                        colorWithAlpha(stateColor, 26)), end(6));
            }
            if (!profile.isSubscription()) {
                ImageButton qr = plainImageButton(com.rustvnt.vntapp.R.drawable.ic_qr_code,
                        "显示加入网络二维码");
                qr.setColorFilter(textMuted());
                qr.setOnClickListener(v -> showProfileQr(profile));
                head.addView(qr);
            }
            card.addView(head);
            if (profile.isSubscription()) {
                card.addView(labelValue("配置来源", "启动时从订阅服务器获取", frost()), top(6));
            } else {
                card.addView(labelValue("网络编号", config.optString("network_code", "-"), frost()), top(6));
                JSONArray servers = config.optJSONArray("server");
                card.addView(labelValue("服务器", servers == null ? "-" : servers.optString(0), textBody()), top(4));
            }
            LinearLayout buttons = row();
            Button connection;
            if (activeProfile) {
                connection = current.status == VntState.Status.STOPPING
                        ? ghost("停止中")
                        : danger(current.status == VntState.Status.STARTING ? "取消" : "停止");
                connection.setEnabled(current.status != VntState.Status.STOPPING);
                if (connection.isEnabled()) connection.setOnClickListener(v -> confirmStop());
            } else {
                connection = primary("启动");
                connection.setEnabled(!sessionActive);
                if (sessionActive) {
                    connection.setTextColor(textMuted());
                    connection.setBackground(round(bgInput(), 5, border(), 1));
                } else {
                    connection.setOnClickListener(v -> requestVpn(profile));
                }
            }
            buttons.addView(connection, end(6));
            if (activeProfile && current.status == VntState.Status.RUNNING) {
                Button reload = reloadPlan != null && reloadPlan.hasChanges()
                        ? primary(reloadButtonText(reloadPlan))
                        : ghost("重载");
                reload.setOnClickListener(v -> requestReload(profile, reloadPlan, true));
                buttons.addView(reload, end(6));
            }
            Button edit = ghost("编辑");
            edit.setOnClickListener(v -> editProfile(profile));
            buttons.addView(edit, end(6));
            Button delete = ghost("删除");
            delete.setEnabled(!activeProfile);
            delete.setTextColor(activeProfile ? textMuted() : rose());
            delete.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("删除配置")
                    .setMessage("确定要删除 “" + profile.name + "” 吗？")
                    .setNegativeButton("取消", null).setPositiveButton("删除", (d, w) -> { store.delete(profile.id); render(); }).show());
            buttons.addView(delete);
            card.addView(buttons, top(10));
            pageHost.addView(card, top(8));
        }
    }

    private void about() {
        String currentVersion = currentVersion();
        LinearLayout hero = card();
        ImageView logo = new ImageView(this);
        logo.setImageResource(com.rustvnt.vntapp.R.drawable.vnt_icon);
        logo.setContentDescription("VNT");
        hero.addView(logo, size(48, 48));
        hero.addView(text("VNT", 16, true, textStrong()), top(8));
        hero.addView(text("简单、高效的异地组网与内网穿透工具", 12, false, textMuted()), top(3));
        hero.addView(text("Android v" + currentVersion + " · Rust 核心 " + coreVersion(),
                11, false, textMuted()), top(6));
        pageHost.addView(hero);

        LinearLayout update = card();
        update.addView(text("版本更新", 13, true, textStrong()));
        update.addView(text("当前版本 v" + currentVersion, 12, false, textMuted()), top(5));
        Button checkUpdate = primary("检查更新");
        checkUpdate.setOnClickListener(v -> checkForUpdates(checkUpdate, currentVersion));
        update.addView(checkUpdate, top(8));
        pageHost.addView(update, top(10));

        LinearLayout source = card();
        source.addView(text("开源项目", 13, true, textStrong()));
        source.addView(text("项目代码、使用说明和问题反馈均托管在 GitHub", 12, false, textMuted()), top(5));
        TextView repositoryUrl = text("github.com/jjundot/vnt", 12, true, frost());
        repositoryUrl.setTextIsSelectable(true);
        repositoryUrl.setOnClickListener(v -> copyToClipboard(
                "VNT GitHub 地址", "https://github.com/jjundot/vnt"));
        source.addView(repositoryUrl, top(8));
        pageHost.addView(source, top(10));
    }

    private void copyToClipboard(String label, String value) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value));
        toast("GitHub 地址已复制");
    }

    private void checkForUpdates(Button button, String currentVersion) {
        button.setEnabled(false);
        button.setText("检查中…");
        updateExecutor.execute(() -> {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(UPDATE_METADATA_URL).openConnection();
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(10_000);
                connection.setUseCaches(false);
                connection.setRequestProperty("Cache-Control", "no-cache");
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("User-Agent", "VNT-Android");
                int statusCode = connection.getResponseCode();
                if (statusCode == HttpURLConnection.HTTP_NOT_FOUND) {
                    throw new IllegalStateException("最新发布尚未提供更新信息");
                }
                if (statusCode != HttpURLConnection.HTTP_OK) {
                    throw new IllegalStateException("GitHub 返回 HTTP " + statusCode);
                }

                StringBuilder response = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        connection.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buffer = new char[4096];
                    int count;
                    while ((count = reader.read(buffer)) != -1) response.append(buffer, 0, count);
                }

                JSONObject release = new JSONObject(response.toString());
                String tag = release.getString("tag");
                long latestCode = release.getLong("versionCode");
                if (!tag.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || latestCode <= 0) {
                    throw new IllegalStateException("最新版本信息无效");
                }
                long installedCode = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(
                        getPackageManager().getPackageInfo(getPackageName(), 0));
                runOnUiThread(() -> showUpdateResult(button, currentVersion, installedCode, tag, latestCode));
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    resetUpdateButton(button);
                    toast("检查更新失败：" + error.getMessage());
                });
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }

    private void showUpdateResult(Button button, String currentVersion, long installedCode,
                                  String tag, long latestCode) {
        if (isFinishing() || isDestroyed()) return;
        resetUpdateButton(button);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this);
        if (latestCode > installedCode) {
            String latestVersion = normalizeVersion(tag);
            dialog.setTitle("发现新版本 v" + latestVersion)
                    .setMessage("当前版本：v" + currentVersion + "（构建 " + installedCode + "）"
                            + "\n最新版本：v" + latestVersion + "（构建 " + latestCode + "）")
                    .setNegativeButton("稍后", null)
                    .setPositiveButton("前往下载", (ignored, which) -> openUrl(APP_RELEASES + "/tag/" + tag));
        } else {
            dialog.setTitle("已是最新版本")
                    .setMessage("当前版本：v" + currentVersion)
                    .setPositiveButton("确定", null);
        }
        dialog.show();
    }

    private void resetUpdateButton(Button button) {
        button.setEnabled(true);
        button.setText("检查更新");
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception error) {
            toast("无法打开下载页面");
        }
    }

    private String currentVersion() {
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return version == null || version.trim().isEmpty() ? "未知" : normalizeVersion(version);
        } catch (PackageManager.NameNotFoundException ignored) {
            return "未知";
        }
    }

    private String coreVersion() {
        String tag = getString(R.string.vnt_core_tag).trim();
        if (tag.isEmpty() || tag.equalsIgnoreCase("unknown")) return "未知";
        return tag.startsWith("v") || tag.startsWith("V") ? tag : "v" + tag;
    }

    private static String normalizeVersion(String version) {
        String normalized = version == null ? "" : version.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            return normalized.substring(1);
        }
        return normalized;
    }

    private void editProfile(VntConfigStore.Profile existing) {
        editProfile(existing, null);
    }

    private void editProfile(VntConfigStore.Profile existing, String initialSubscription) {
        JSONObject config = existing == null ? new JSONObject() : existing.config();
        LinearLayout form = column();
        form.setPadding(dp(14), dp(4), dp(14), dp(18));

        LinearLayout basic = section(form, "基础配置", true);
        EditText name = field(basic, "配置名称", existing == null ? "" : existing.name, false,
                "例如：我的组网", "只用于配置列表展示，不参与组网认证。格式：任意文本，可留空。");
        EditText code = field(basic, "网络编号 *", config.optString("network_code"), false,
                "例如：team-prod-net", "标识要加入的虚拟网络。连接同一服务器且网络编号相同的节点会进入同一个虚拟网络；所有需要互通的节点必须填写一致，它不是加密密码。");
        ListInput servers = new ListInput(basic, "服务器地址", "例如：quic://1.2.3.4:29872",
                "＋ 添加服务器", toList(config.optJSONArray("server")),
                "用于注册、发现对端和中继。固定虚拟 IP 时服务器只提供后台增强能力，可配置多个地址容错，也可完全省略；无服务器时至少配置一个可直连节点作为网络种子。支持主机:端口（默认 tcp://）、quic://、tcp://、wss://，以及 dynamic://域名或 dynamic://http(s)://接口地址。");
        ListInput peerAddresses = new ListInput(basic, "可直连节点地址", "例如：192.168.1.10:29873",
                "＋ 添加可直连节点", toList(config.optJSONArray("peer_address")),
                "预先告诉本机某个 VNT 节点可能直连的公网或局域网地址，可减少发现和打洞等待。支持 ip:端口、域名:端口、tcp://、udp://，以及 dynamic://域名或 dynamic://http(s)://接口地址；不带协议时同时尝试 TCP 和 UDP，端口必须是对端的隧道端口。");
        EditText ip = field(basic, "自定义虚拟 IP", config.optString("ip"), false,
                "例如：10.26.0.2/24", "设置固定的本机虚拟 IPv4 地址和组网前缀。无服务器或多服务器时必填；单服务器可留空由服务端分配。填写 IPv4 或 CIDR；纯 IPv4 默认 /24，不能填写网段地址或广播地址。");

        LinearLayout smartRouting = section(form, "路由与智能分流", true);
        SmartRoutingFields manualSmart = addSmartRoutingFields(smartRouting, config);

        LinearLayout connect = section(form, "连接与打洞", false);
        P2pPathFields p2pPaths = addP2pPathFields(connect, config);
        CheckBox clientRelay = toggle(connect, "作为客户端中继", "允许其他 VNT 设备经本机转发流量",
                "默认关闭。启用后可能消耗本机网络流量。", config.optBoolean("allow_client_relay"));
        ListInput turns = new ListInput(connect, "优先中转规则", "例如：10.26.0.0/24,10.26.0.2",
                "＋ 添加中转规则", toList(config.optJSONArray("turn")),
                "指定目标虚拟 IP 或网段优先经过哪个节点。格式：目标IP或CIDR,中转虚拟IP；填写网关 IP 时强制走服务器中继。");
        ListInput punchModels = new ListInput(connect, "P2P 打洞方式规则", "例如：10.26.1.0/24,IPv4Tcp,IPv4Udp",
                "＋ 添加打洞规则", toList(config.optJSONArray("punch_model")),
                "留空时优先探测 IPv6，UDP 先发，TCP 并行尝试。8 秒内未直连再限速尝试 IPv4，无 IPv6 时跳过等待。直连成功后停止打洞，断开后重新尝试。直连失败时可走中继。自定义规则按双方允许方式的交集生效，保存后重新连接。模式可为 IPv4Tcp、IPv4Udp、IPv6Tcp、IPv6Udp。");
        EditText tunnelPort = field(connect, "隧道端口（P2P 通信）",
                config.has("tunnel_port") ? String.valueOf(config.optInt("tunnel_port")) : "", false,
                "留空或 0 为自动分配", "固定监听端口便于路由器映射、防火墙放行和配置可直连地址。有效范围 0–65535。");
        tunnelPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        CheckBox noPunch = toggle(connect, "关闭 P2P 打洞", "关闭自动打洞；显式节点地址仍可直连",
                "适用于严格防火墙或希望固定链路的环境；未配置可直连地址时，普通节点间流量主要通过服务器中继。",
                config.optBoolean("no_punch"));

        LinearLayout network = section(form, "网络设置", false);
        EditText mtu = field(network, "MTU", String.valueOf(config.optInt("mtu", 1380)), false,
                "1380", "虚拟网卡单个 IP 包的最大长度。常用范围 1280–1500；遇到 VPN 叠加或分片问题时也不应低于 1280（P2P 栈 IPv6 MTU 下限）。");
        mtu.setInputType(InputType.TYPE_CLASS_NUMBER);
        CheckBox noTun = toggle(network, "无虚拟网卡", "不创建 Android VPN，仅使用端口映射等能力",
                "TUN 可直接访问虚拟 IP；无网卡模式无需 VPN 权限，但不能启用 IKEv2 客户端互通。",
                "no".equalsIgnoreCase(config.optString("device_mode", "tun").trim()));
        VpnDnsSettings savedDns = existing == null ? VpnDnsSettings.DEFAULT : existing.dns;
        CheckBox takeOverDns = toggle(network, "VPN 接管 DNS", "通过 VNT 解析系统域名，默认开启",
                "DNS 流量进入 VPN。公网或其他子网的 DNS 需有 VNT 子网出口；关闭后使用系统 DNS。无网卡模式不生效。",
                savedDns.enabled);
        EditText dnsServers = field(network, "自定义 DNS 服务器", savedDns.customServers, false,
                "留空使用 8.8.8.8、1.1.1.1",
                "仅支持 IPv4，多个地址用逗号、空格或换行分隔。填写后替换默认 DNS；需能从 VNT 网络访问。保存后下次连接生效。");
        dnsServers.setSingleLine(false);
        dnsServers.setEnabled(takeOverDns.isChecked());
        takeOverDns.setOnCheckedChangeListener((button, checked) -> dnsServers.setEnabled(checked));
        CheckBox advertiseWifiSubnet = toggle(network, "公布本机子网", "无 root：把所选本机网段并入出栈",
                "启动时把勾选的本机 IPv4 网段写入出栈，供其他节点访问。热点网段每次开启都可能变化，选择会同时记住接口类型。已排除本机 VPN（tun）。依赖 VNT 内置 NAT，不会把手机变成系统网关。未选过的旧配置默认公布热点，没有热点时公布 Wi‑Fi。",
                config.optBoolean("advertise_wifi_subnet"));
        List<WifiSubnet.LocalSubnet> detectedSubnets = new ArrayList<>(WifiSubnet.enumerate(this));
        final List<List<WifiSubnet.Selection>> chosenSubnets = new ArrayList<>();
        chosenSubnets.add(WifiSubnet.readSelections(config));
        TextView subnetSummary = text(WifiSubnet.summary(chosenSubnets.get(0), detectedSubnets), 11, false, textMuted());
        LinearLayout pickRow = row();
        pickRow.setGravity(Gravity.CENTER_VERTICAL);
        pickRow.setPadding(dp(12), dp(10), dp(12), dp(10));
        pickRow.setBackground(round(bgInput(), 9, border(), 1));
        pickRow.setClickable(true);
        LinearLayout pickTexts = column();
        pickTexts.addView(text("选择要公布的网段", 14, true, textStrong()));
        pickTexts.addView(subnetSummary, top(3));
        pickRow.addView(pickTexts, weighted());
        pickRow.addView(text("›", 20, false, textMuted()));
        pickRow.setOnClickListener(v -> showLocalSubnetDialog(detectedSubnets, chosenSubnets.get(0), next -> {
            chosenSubnets.set(0, next);
            detectedSubnets.clear();
            detectedSubnets.addAll(WifiSubnet.enumerate(this));
            subnetSummary.setText(WifiSubnet.summary(chosenSubnets.get(0), detectedSubnets));
        }));
        network.addView(pickRow, top(9));
        boolean rooted = RootAccess.isPresent();
        String rootHint = rooted
                ? "按源 IPv4 匹配热点设备规则。未匹配的设备沿用本机路由模式。"
                : "需要 root（Magisk/su）。当前设备未检测到 su，选项已置灰。本机智能分流/全局无需 root，请在上方「路由与智能分流」中设置。";
        CheckBox systemWifiGateway = toggle(network, "系统级 Wi‑Fi 子网接管", "需 root：热点流量跟随 VPN 路由",
                rootHint, rooted && config.optBoolean("system_wifi_gateway"), rooted);
        EditText lanPolicies = addLanPolicies(network, config, rooted);
        CheckBox kernelNat = addKernelNat(network, config, rooted);
        if (rooted) {
            systemWifiGateway.setOnCheckedChangeListener((button, checked) -> {
                if (checked) advertiseWifiSubnet.setChecked(true);
            });
        }

        LinearLayout transport = section(form, "传输优化", false);
        CheckBox rtx = toggle(transport, "QUIC 传输优化", "降低丢包，延迟可能有波动",
                "使用带重传能力的增强通道，适合文件传输和远程桌面。", config.optBoolean("rtx"));
        CheckBox fec = toggle(transport, "FEC 前向纠错", "消耗额外带宽换取稳定性",
                "适合实时音视频或游戏；带宽紧张时不建议开启。", config.optBoolean("fec"));
        CheckBox compress = toggle(transport, "LZ4 压缩", "减少可压缩流量的数据量",
                "文本、日志等流量收益较高；视频、压缩包和已加密流量收益较小。", config.optBoolean("compress"));
        CheckBox noBroadcast = toggle(transport, "关闭 IPv4 广播和组播", "减少广播和发现协议流量",
                "依赖局域网发现、组播服务或某些游戏联机时不要开启。", config.optBoolean("no_broadcast"));
        CheckBox allowIkev2 = toggle(transport, "允许 IKEv2 客户端", "信任服务端注入并固定中继 IKEv2 流量",
                "允许与 IKEv2/IPsec 客户端互通。此路径不使用 VNT 节点间密码的端到端加密，只应连接受信任的服务端。",
                config.optBoolean("allow_ikev2", false));
        notice(transport, "安全提示：IKEv2 流量不会使用 VNT 节点间 password 加密。", ochre());

        LinearLayout security = section(form, "安全配置", false);
        EditText password = field(security, "组网加密密码", config.optString("password"), true,
                "留空则不加密", "互通的 VNT 节点必须使用完全相同的密码。建议使用高强度随机密码。");
        String savedCertMode = config.optString("cert_mode", "skip");
        String savedFingerprint = "";
        if (savedCertMode.startsWith("finger:")) {
            savedFingerprint = savedCertMode.substring(7);
            savedCertMode = "finger";
        }
        fieldLabel(security, "服务端证书校验", "生产环境优先使用系统证书或固定 SHA-256 指纹；跳过验证无法确认服务器身份。");
        Spinner certMode = new Spinner(this);
        certMode.setAdapter(spinnerAdapter(new String[]{"跳过验证（默认）", "系统证书验证", "证书指纹验证"}));
        certMode.setSelection(savedCertMode.equals("standard") ? 1 : savedCertMode.equals("finger") ? 2 : 0);
        security.addView(spinnerBox(certMode), top(8));
        LinearLayout fingerprintLabel = fieldLabel(security, "证书指纹",
                "固定允许连接的服务器证书 SHA-256 指纹。格式：64 位十六进制，不含冒号；服务器更换证书后需要同步更新。");
        EditText fingerprint = input(savedFingerprint, false, "例如：3bdd8675606837cdf95d5e13445606315762315a78555f9da652940a25feaec1");
        security.addView(fingerprint, top(8));
        int fingerprintVisibility = certMode.getSelectedItemPosition() == 2 ? View.VISIBLE : View.GONE;
        fingerprintLabel.setVisibility(fingerprintVisibility);
        fingerprint.setVisibility(fingerprintVisibility);
        certMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                int visibility = position == 2 ? View.VISIBLE : View.GONE;
                fingerprintLabel.setVisibility(visibility);
                fingerprint.setVisibility(visibility);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        LinearLayout subnet = section(form, "子网路由（点对网）", false);
        ListInput inputRoutes = new ListInput(subnet, "自定义入栈网段", "例如：192.168.2.0/24,10.26.0.2",
                "＋ 添加入栈网段", VntConfigStore.Profile.extractCustomInputRoutes(config.optJSONArray("input")),
                "配置在访问端，仅填写具体子网（默认出口网关请在「路由与智能分流」中单独设置）。格式：目标 CIDR,出口节点虚拟 IP。");
        ListInput outputRoutes = new ListInput(subnet, "出栈允许网段", "例如：192.168.1.0/24",
                "＋ 添加出栈网段", toList(config.optJSONArray("output")),
                "配置在出口端，是点对网的授权边界。只开放确实需要访问的真实 IPv4 网段。");
        ListInput subnetMappings = new ListInput(subnet, "出栈网段映射", "例如：192.168.2.0/24,192.168.1.0/24",
                "＋ 添加网段映射", toList(config.optJSONArray("subnet_mapping")),
                "解决两端局域网网段冲突。格式：映射 CIDR,真实 CIDR；掩码必须相同，真实网段必须被 output 覆盖。");
        CheckBox autoSyncSubnet = toggle(subnet, "自动同步节点子网", "动态应用其他在线节点的出口网段",
                "随节点上下线自动更新 Android VPN 路由；本机手动 input 规则优先。", config.optBoolean("auto_sync_subnet"));

        LinearLayout portMap = section(form, "端口映射", false);
        ListInput portMappings = new ListInput(portMap, "映射规则",
                "例如：tcp://0.0.0.0:81-10.0.0.2-192.168.1.10:80", "＋ 添加映射规则",
                toList(config.optJSONArray("port_mapping")),
                "格式：协议://本地监听地址-出口虚拟IP-最终目标地址；协议为 tcp 或 udp。");
        CheckBox allowMapping = toggle(portMap, "允许作为映射出口", "允许其他设备使用本机作跳板",
                "只应在受信任的虚拟网络中开启。", config.optBoolean("allow_mapping"));

        LinearLayout deviceSection = section(form, "设备配置", false);
        EditText device = field(deviceSection, "设备名称", config.optString("device_name", Build.MODEL), false,
                "默认为手机型号", "其他节点和管理页面看到的名称，只用于识别设备。");
        EditText deviceId = field(deviceSection, "设备 ID", config.optString("device_id", store.deviceId()), false,
                "不同设备不能相同", "稳定的唯一标识，通常保持自动生成；不同设备不能共用同一 ID。");

        LinearLayout stun = section(form, "STUN 配置（高级）", false);
        ListInput udpStuns = new ListInput(stun, "UDP STUN 服务器", "例如：stun.l.google.com:19302",
                "＋ 添加 UDP STUN", toList(config.optJSONArray("udp_stun")),
                "用于 UDP NAT 探测和打洞。默认服务器不可达或使用自建服务时配置；留空使用内置列表。");
        ListInput tcpStuns = new ListInput(stun, "TCP STUN 服务器", "例如：stun.nextcloud.com:443",
                "＋ 添加 TCP STUN", toList(config.optJSONArray("tcp_stun")),
                "用于评估 TCP 映射并辅助直连；需选择明确支持 TCP 的 STUN 服务。");

        LinearLayout subscriptionForm = column();
        subscriptionForm.setPadding(dp(14), dp(4), dp(14), dp(18));
        LinearLayout subscriptionSection = section(subscriptionForm, "订阅配置", true);
        EditText subscriptionName = field(subscriptionSection, "配置名称",
                existing == null ? "" : existing.name, false, "例如：公司组网",
                "只用于配置列表展示，不参与组网认证。");
        String savedSubscription = initialSubscription != null ? initialSubscription
                : existing != null && existing.isSubscription() ? existing.subscription : "";
        EditText subscription = field(subscriptionSection, "订阅链接", savedSubscription, false,
                "vnt2://join/2/…",
                "由 VNTS 签发。启动时通过链接获取最新配置，并在可靠连接验证成功后接收实时更新；链接包含接入凭据，请像密码一样保管。");
        subscription.setSingleLine(false);
        subscription.setMinLines(4);
        Button testSubscription = ghost("测试");
        subscriptionSection.addView(testSubscription, top(10));
        TextView subscriptionPreview = text("", 12, false, textBody());
        subscriptionPreview.setTextIsSelectable(true);
        subscriptionPreview.setVisibility(View.GONE);
        subscriptionSection.addView(subscriptionPreview, top(10));
        LinearLayout subSmartRouting = section(subscriptionForm, "路由与智能分流", true);
        SmartRoutingFields subSmart = addSmartRoutingFields(subSmartRouting, config);
        LinearLayout subNetwork = section(subscriptionForm, "网络设置", false);
        CheckBox subGateway = toggle(subNetwork, "系统级 Wi‑Fi 子网接管", "需 root：热点流量跟随 VPN 路由",
                "跟随本机路由模式，可为不同源地址指定不同策略。订阅下发的规则优先生效。",
                rooted && config.optBoolean("system_wifi_gateway"), rooted);
        EditText subLanPolicies = addLanPolicies(subNetwork, config, rooted);
        CheckBox subKernelNat = addKernelNat(subNetwork, config, rooted);
        P2pPathFields subP2pPaths = addP2pPathFields(subNetwork, config);
        CheckBox clientRelaySub = toggle(subNetwork, "作为客户端中继", "允许其他 VNT 设备经本机转发流量",
                "默认关闭。启用后可能消耗本机网络流量。", config.optBoolean("allow_client_relay"));
        CheckBox takeOverDnsSub = toggle(subNetwork, "VPN 接管 DNS", "通过 VNT 解析系统域名，默认开启",
                "与手动配置共用本地 DNS 设置；关闭后使用系统 DNS。无网卡模式不生效。",
                savedDns.enabled);
        EditText dnsServersSub = field(subNetwork, "自定义 DNS 服务器", savedDns.customServers, false,
                "留空使用 8.8.8.8、1.1.1.1",
                "仅支持 IPv4；与手动配置页同步。");
        dnsServersSub.setSingleLine(false);
        dnsServersSub.setEnabled(takeOverDnsSub.isChecked());
        takeOverDnsSub.setOnCheckedChangeListener((button, checked) -> {
            dnsServersSub.setEnabled(checked);
            if (takeOverDns.isChecked() != checked) takeOverDns.setChecked(checked);
        });
        dnsServersSub.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (!dnsServers.getText().toString().equals(s.toString()))
                    dnsServers.setText(s);
            }
        });
        takeOverDns.setOnCheckedChangeListener((button, checked) -> {
            dnsServers.setEnabled(checked);
            if (takeOverDnsSub.isChecked() != checked) takeOverDnsSub.setChecked(checked);
        });
        dnsServers.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (!dnsServersSub.getText().toString().equals(s.toString()))
                    dnsServersSub.setText(s);
            }
        });
        notice(subNetwork, "订阅模式只在本机保存 DNS；本机子网公布请用手动配置。", frost());
        testSubscription.setOnClickListener(v -> {
            String value = subscription.getText().toString().trim();
            if (!value.startsWith("vnt2://join/2/")) { toast("订阅链接格式无效"); return; }
            testSubscription.setEnabled(false);
            testSubscription.setText("测试中…");
            updateExecutor.execute(() -> {
                try {
                    if (!VntManager.init()) throw new IllegalStateException("Rust 核心初始化失败");
                    JSONObject result = new JSONObject(VntManager.fetchSubscriptionConfig(value));
                    JSONObject remote = result.getJSONObject("config");
                    String preview = "测试成功 · revision " + result.getLong("revision") + "\n"
                            + "网络编号：" + result.optString("networkCode", "-") + "\n"
                            + "设备 ID：" + result.optString("deviceId", "-") + "\n\n"
                            + remote.toString(2);
                    runOnUiThread(() -> {
                        subscriptionPreview.setText(preview);
                        subscriptionPreview.setTextColor(sage());
                        subscriptionPreview.setVisibility(View.VISIBLE);
                    });
                } catch (Throwable error) {
                    runOnUiThread(() -> {
                        subscriptionPreview.setText(String.format(Locale.CHINA,
                                "测试失败：%s", rootMessage(error)));
                        subscriptionPreview.setTextColor(rose());
                        subscriptionPreview.setVisibility(View.VISIBLE);
                    });
                } finally {
                    runOnUiThread(() -> { testSubscription.setEnabled(true); testSubscription.setText("测试"); });
                }
            });
        });

        ScrollView manualScroll = new ScrollView(this);
        manualScroll.addView(form);
        ScrollView subscriptionScroll = new ScrollView(this);
        subscriptionScroll.addView(subscriptionForm);
        FrameLayout pages = new FrameLayout(this);
        pages.addView(manualScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pages.addView(subscriptionScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout root = column();
        LinearLayout tabs = row();
        tabs.setPadding(dp(14), dp(8), dp(14), dp(4));
        Button manualTab = ghost("手动配置");
        Button subscriptionTab = ghost("订阅配置");
        tabs.addView(manualTab, weighted());
        tabs.addView(subscriptionTab, weighted());
        root.addView(tabs);
        root.addView(pages, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        final boolean[] subscriptionMode = {
                initialSubscription != null || existing != null && existing.isSubscription()
        };
        Runnable showSelectedPage = () -> {
            manualScroll.setVisibility(subscriptionMode[0] ? View.GONE : View.VISIBLE);
            subscriptionScroll.setVisibility(subscriptionMode[0] ? View.VISIBLE : View.GONE);
            manualTab.setTextColor(subscriptionMode[0] ? textMuted() : frost());
            subscriptionTab.setTextColor(subscriptionMode[0] ? frost() : textMuted());
        };
        manualTab.setOnClickListener(v -> { subscriptionMode[0] = false; showSelectedPage.run(); });
        subscriptionTab.setOnClickListener(v -> { subscriptionMode[0] = true; showSelectedPage.run(); });
        showSelectedPage.run();
        boolean editingRunning = existing != null
                && VntVpnService.state().status == VntState.Status.RUNNING
                && existing.id.equals(VntVpnService.state().profileId);
        AlertDialog.Builder dialogBuilder = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "新建组网配置" : "编辑组网配置")
                .setView(root)
                .setNegativeButton("取消", null);
        if (editingRunning) {
            dialogBuilder.setNeutralButton("仅保存", null)
                    .setPositiveButton("保存并重载", null);
        } else {
            dialogBuilder.setPositiveButton("保存", null);
        }
        AlertDialog dialog = dialogBuilder.create();
        java.util.function.Consumer<Boolean> saveAction = andReload -> {
            try {
                VntConfigStore.Profile saved;
                if (subscriptionMode[0]) {
                    String rules = subLanPolicies.getText().toString();
                    if (!rules.isBlank()) VntManager.validateLanPolicies(rules, "");
                    VntConfigStore.Profile profile = VntConfigStore.Profile.createSubscription(
                            subscriptionName.getText().toString(), subscription.getText().toString(), existing);
                    RootRouteMode routeMode = RootRouteMode.values()[subSmart.mode().getSelectedItemPosition()];
                    saved = profile.withSmartRouting(routeMode,
                                    subSmart.defaultGateway().getText().toString(),
                                    subSmart.domesticDns().getText().toString(),
                                    subSmart.overseasDns().getText().toString(),
                                    subSmart.directRoute().getText().toString(),
                                    subSmart.directDomains().getText().toString(),
                                    subSmart.overseasDomains().getText().toString(),
                                    subSmart.geoipUrl().getText().toString())
                            .withHotspotRules(subGateway.isChecked(), subKernelNat.isChecked(), rules)
                            .withClientRelay(clientRelaySub.isChecked())
                            .withP2pPaths(subP2pPaths.transports(), subP2pPaths.modes()).withDns(new VpnDnsSettings(
                            takeOverDns.isChecked(), dnsServers.getText().toString()));
                } else {
                    int mtuValue = Integer.parseInt(mtu.getText().toString().trim());
                    int certPosition = certMode.getSelectedItemPosition();
                    String fingerprintValue = fingerprint.getText().toString().trim();
                    if (certPosition == 2 && !fingerprintValue.matches("(?i)[0-9a-f]{64}")) {
                        toast("证书指纹必须是 64 位十六进制 SHA-256 指纹");
                        return;
                    }
                    if (allowIkev2.isChecked() && noTun.isChecked()) {
                        toast("允许 IKEv2 客户端需要启用 TUN 虚拟网卡");
                        return;
                    }
                    RootRouteMode routeMode = RootRouteMode.values()[manualSmart.mode().getSelectedItemPosition()];
                    if (routeMode != RootRouteMode.MANUAL && noTun.isChecked()) {
                        toast("路由分流模式需要启用 TUN 虚拟网卡");
                        return;
                    }
                    String customInputJoined = inputRoutes.joined();
                    for (String line : customInputJoined.split("\\r?\\n")) {
                        if (VntConfigStore.Profile.isDefaultRouteEntry(line)) {
                            toast("默认出口 (0.0.0.0/0) 请在「路由与智能分流 → 默认出口网关」中设置，无需写入自定义入栈网段");
                            return;
                        }
                    }
                    String rules = lanPolicies.getText().toString();
                    if (!rules.isBlank()) VntManager.validateLanPolicies(rules, ip.getText().toString().trim());
                    String certValue = certPosition == 1 ? "standard" : certPosition == 2 ? "finger:" + fingerprintValue : "skip";
                    VntConfigStore.Profile profile = VntConfigStore.Profile.create(name.getText().toString(), servers.joined(),
                            code.getText().toString(), password.getText().toString(), deviceId.getText().toString(),
                            device.getText().toString(), ip.getText().toString(), mtuValue, compress.isChecked(), rtx.isChecked(),
                            fec.isChecked(), noPunch.isChecked(), noBroadcast.isChecked(), allowIkev2.isChecked(), noTun.isChecked(),
                            peerAddresses.joined(), turns.joined(), punchModels.joined(), outputRoutes.joined(), customInputJoined,
                            subnetMappings.joined(), autoSyncSubnet.isChecked(), advertiseWifiSubnet.isChecked(),
                            systemWifiGateway.isChecked(), certValue,
                            tunnelPort.getText().toString(), portMappings.joined(), allowMapping.isChecked(), udpStuns.joined(), tcpStuns.joined(),
                            chosenSubnets.get(0));
                    if (existing != null) profile = profile.withId(existing.id);
                    saved = profile.withSmartRouting(routeMode,
                                    manualSmart.defaultGateway().getText().toString(),
                                    manualSmart.domesticDns().getText().toString(),
                                    manualSmart.overseasDns().getText().toString(),
                                    manualSmart.directRoute().getText().toString(),
                                    manualSmart.directDomains().getText().toString(),
                                    manualSmart.overseasDomains().getText().toString(),
                                    manualSmart.geoipUrl().getText().toString())
                            .withHotspotRules(systemWifiGateway.isChecked(), kernelNat.isChecked(), rules)
                            .withClientRelay(clientRelay.isChecked())
                            .withP2pPaths(p2pPaths.transports(), p2pPaths.modes()).withDns(new VpnDnsSettings(
                            takeOverDns.isChecked(), dnsServers.getText().toString()));
                }
                store.save(saved);
                dialog.dismiss();
                if (andReload && editingRunning) {
                    requestReload(saved, null, false);
                } else {
                    render();
                }
            } catch (Exception error) { toast(error.getMessage() == null ? "配置内容无效" : error.getMessage()); }
        };
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> saveAction.accept(editingRunning));
            if (editingRunning) {
                Button neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
                if (neutral != null) neutral.setOnClickListener(v -> saveAction.accept(false));
            }
        });
        dialog.show();
        if (dialog.getWindow() != null) dialog.getWindow().setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private record SmartRoutingFields(
            Spinner mode,
            EditText defaultGateway,
            EditText domesticDns,
            EditText overseasDns,
            EditText directRoute,
            EditText directDomains,
            EditText overseasDomains,
            EditText geoipUrl) { }

    private SmartRoutingFields addSmartRoutingFields(LinearLayout form, JSONObject config) {
        Spinner spinner = new Spinner(this);
        spinner.setAdapter(spinnerAdapter(new String[] {
                "按入栈配置", "默认直连", "仅内网", "全局", "智能分流"
        }));
        RootRouteMode initialMode = RootRouteMode.parse(config.optString("android_root_route_mode"));
        spinner.setSelection(initialMode.ordinal());
        form.addView(text("IPv4 路由模式", 14, true, textStrong()), top(6));
        form.addView(spinnerBox(spinner), top(5));
        form.addView(text("无需 root，支持热重载切换。智能分流内置 GeoIP 与分流 DNS。",
                11, false, textMuted()), top(5));

        String initialGateway = VntConfigStore.Profile.extractDefaultGateway(config.optJSONArray("input"));
        LinearLayout gatewayBox = column();
        gatewayBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        gatewayBox.setBackground(round(frostBg(), 5, frostBorder(), 1));
        fieldLabel(gatewayBox, "默认出口网关（远端 VNT 节点 IP）",
                "全局和智能分流模式下的默认公网出口节点虚拟 IP（独立管理，不会出现在下方自定义入栈网段中）。请确保远端节点在 output 中放行了 0.0.0.0/0；留空时若开启「自动同步节点子网」将自动使用远端上报的默认出口。");
        LinearLayout gatewayRow = row();
        gatewayRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText defaultGateway = input(initialGateway, false, "例如：10.26.0.2（留空可自动同步）");
        gatewayRow.addView(defaultGateway, weighted());
        List<VntApi.ClientInfo> selectablePeers = selectableGatewayPeers();
        if (!selectablePeers.isEmpty()) {
            Button pick = ghost("选节点");
            pick.setTextSize(12);
            pick.setOnClickListener(v -> showGatewayPickerDialog(selectablePeers, defaultGateway));
            LinearLayout.LayoutParams pickParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pickParams.leftMargin = dp(8);
            gatewayRow.addView(pick, pickParams);
        }
        gatewayBox.addView(gatewayRow, top(6));
        gatewayBox.addView(text("独立管理，不会混入下方「自定义入栈网段」。请确保远端节点放行了 0.0.0.0/0。",
                11, false, textMuted()), top(5));
        form.addView(gatewayBox, top(10));

        Runnable updateGatewayVisibility = () -> {
            RootRouteMode selected = RootRouteMode.values()[spinner.getSelectedItemPosition()];
            boolean show = selected == RootRouteMode.SMART
                    || selected == RootRouteMode.FULL
                    || !defaultGateway.getText().toString().trim().isEmpty();
            gatewayBox.setVisibility(show ? View.VISIBLE : View.GONE);
        };
        updateGatewayVisibility.run();
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateGatewayVisibility.run();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        EditText domesticDns = field(form, "国内 DNS 服务器",
                String.join(", ", toList(config.optJSONArray("domestic_dns"))), false,
                "留空默认 223.5.5.5, 119.29.29.29",
                "智能分流模式下用于解析国内域名的上游 IPv4 DNS，多个用逗号或空格分隔。直接走本机物理网络，不经过 VNT 隧道。");
        EditText overseasDns = field(form, "海外 DNS 服务器",
                String.join(", ", toList(config.optJSONArray("overseas_dns"))), false,
                "留空默认 8.8.8.8, 1.1.1.1",
                "智能分流与全局模式下用于解析海外域名的上游 IPv4 DNS，多个用逗号或空格分隔。经 VNT 隧道由远端出口转发，防污染。");
        EditText directRoute = field(form, "直连网段（排除规则）",
                String.join("\n", toList(config.optJSONArray("direct_route"))), false,
                "每行一条 CIDR，如 100.64.0.0/10",
                "智能分流或全局模式下强制绕过 VPN 走本地直连的目标 IPv4 网段。");
        directRoute.setSingleLine(false);
        EditText directDomains = field(form, "强制直连域名",
                String.join("\n", toList(config.optJSONArray("direct_domains"))), false,
                "每行一条，如 example.cn 或 full:api.example.com",
                "智能分流模式下始终使用国内 DNS 解析的域名，支持子域名匹配与 full: 精确匹配。");
        directDomains.setSingleLine(false);
        EditText overseasDomains = field(form, "强制海外域名",
                String.join("\n", toList(config.optJSONArray("overseas_domains"))), false,
                "每行一条，如 openai.com 或 full:claude.ai",
                "智能分流模式下始终使用海外 DNS 解析并屏蔽 AAAA 的域名。");
        overseasDomains.setSingleLine(false);
        EditText geoipUrl = field(form, "GeoIP 规则地址（可选）",
                config.optString("geoip_url", ""), false,
                "留空使用内置 china_ip_list",
                "自定义中国大陆 IP CIDR 列表下载 URL；留空则使用内置规则。");

        return new SmartRoutingFields(spinner, defaultGateway, domesticDns, overseasDns, directRoute,
                directDomains, overseasDomains, geoipUrl);
    }

    private List<VntApi.ClientInfo> selectableGatewayPeers() {
        VntState current = VntVpnService.state();
        if (current.status != VntState.Status.RUNNING || current.clients.isEmpty()) return Collections.emptyList();
        List<VntApi.ClientInfo> peers = new ArrayList<>();
        for (VntApi.ClientInfo client : current.clients) {
            if (client.ip() == null || client.ip().isBlank()) continue;
            if (client.ip().equals(current.ip)) continue;
            peers.add(client);
        }
        return peers;
    }

    private void showGatewayPickerDialog(List<VntApi.ClientInfo> peers, EditText targetField) {
        String[] labels = new String[peers.size() + 1];
        labels[0] = "不指定（留空，使用自动同步出口）";
        for (int i = 0; i < peers.size(); i++) {
            VntApi.ClientInfo peer = peers.get(i);
            String title = peer.name().isEmpty() ? "未命名设备" : peer.name();
            String onlineTag = peer.online() ? "在线" : "离线";
            labels[i + 1] = title + " · " + peer.ip() + "（" + onlineTag + "）";
        }
        new AlertDialog.Builder(this)
                .setTitle("选择默认出口网关")
                .setItems(labels, (dialog, which) -> {
                    if (which == 0) targetField.setText("");
                    else targetField.setText(peers.get(which - 1).ip());
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private EditText addLanPolicies(LinearLayout form, JSONObject config, boolean rooted) {
        JSONArray rows = config.optJSONArray("lan_policies");
        List<String> saved = new ArrayList<>();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) saved.add(rows.optString(i));
        }
        EditText field = field(form, "子网设备规则", String.join("\n", saved), false,
                "192.168.43.10 full 10.26.0.2",
                "每行：源 IPv4、CIDR 或地址段 + direct、lan、smart、full 或 tunnel + 远端 VNT 网关。"
                        + "direct 可省略网关。需启用系统级热点接管。");
        field.setSingleLine(false);
        field.setEnabled(rooted);
        return field;
    }

    private CheckBox addKernelNat(LinearLayout form, JSONObject config, boolean rooted) {
        return toggle(form, "热点内核 NAT", "默认开启，需 root 热点接管，支持热重载",
                "热点设备经过 VNT 时使用手机的虚拟 IP。关闭后保留设备源地址，远端网关需要热点网段的回程路由。",
                config.optBoolean("android_kernel_nat", true), rooted);
    }

    private void showLocalSubnetDialog(List<WifiSubnet.LocalSubnet> detected,
                                        List<WifiSubnet.Selection> current,
                                        java.util.function.Consumer<List<WifiSubnet.Selection>> onConfirm) {
        List<WifiSubnet.LocalSubnet> rows = new ArrayList<>(detected);
        List<String> checked = new ArrayList<>(WifiSubnet.checkedNames(current, rows));
        LinearLayout list = column();
        TextView hint = text("勾选要并入出栈的网段。每行是类型、接口名和当前 CIDR。热点换网段后仍按接口类型匹配。",
                12, false, textMuted());
        hint.setPadding(dp(2), 0, dp(2), dp(8));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        LinearLayout body = column();
        body.setPadding(dp(18), dp(4), dp(18), dp(4));
        body.addView(hint);
        body.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(280)));
        Runnable rebuild = () -> {
            list.removeAllViews();
            if (rows.isEmpty()) {
                list.addView(text("未发现可用的本机 IPv4 网段（已排除 tun 和未启用的接口）。",
                        13, false, textMuted()));
                return;
            }
            for (WifiSubnet.LocalSubnet subnet : rows) {
                CheckBox box = new CheckBox(this);
                box.setText(subnet.rowLabel());
                box.setTextColor(textStrong());
                box.setTextSize(13);
                box.setChecked(checked.contains(subnet.name()));
                box.setOnCheckedChangeListener((button, on) -> {
                    if (on) {
                        if (!checked.contains(subnet.name())) checked.add(subnet.name());
                    } else {
                        checked.remove(subnet.name());
                    }
                });
                list.addView(box, top(2));
            }
        };
        rebuild.run();
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("选择要公布的网段")
                .setView(body)
                .setNegativeButton("取消", null)
                .setNeutralButton("刷新", null)
                .setPositiveButton("确定", null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                rows.clear();
                rows.addAll(WifiSubnet.enumerate(this));
                detected.clear();
                detected.addAll(rows);
                rebuild.run();
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                List<WifiSubnet.Selection> next = new ArrayList<>();
                for (WifiSubnet.LocalSubnet subnet : rows) {
                    if (checked.contains(subnet.name())) next.add(subnet.selection());
                }
                onConfirm.accept(next);
                dialog.dismiss();
            });
        });
        dialog.show();
    }

    private void scanNetworkQr() {
        ScanOptions options = new ScanOptions();
        options.setDesiredBarcodeFormats(ScanOptions.QR_CODE);
        options.setPrompt("扫描 VNT 加入网络二维码");
        options.setBeepEnabled(false);
        options.setCaptureActivity(PortraitCaptureActivity.class);
        options.setOrientationLocked(true);
        qrScanner.launch(options);
    }

    private void showProfileQr(VntConfigStore.Profile profile) {
        try {
            JSONObject config = profile.config();
            String networkCode = config.getString("network_code");
            JSONArray servers = config.getJSONArray("server");
            if (servers.length() == 0) {
                toast("无服务器配置不能生成加入网络二维码");
                return;
            }
            int mtu = config.optInt("mtu", 1380);
            String password = config.optString("password");
            JSONObject payload = new JSONObject()
                    .put("type", "vnt-network")
                    .put("version", 1)
                    .put("network_code", networkCode)
                    .put("server", servers)
                    .put("mtu", mtu)
                    .put("password", password);
            boolean allowIkev2 = config.optBoolean("allow_ikev2", false);
            if (allowIkev2) payload.put("allow_ikev2", true);
            Bitmap bitmap = new BarcodeEncoder().encodeBitmap(
                    payload.toString(), BarcodeFormat.QR_CODE, dp(320), dp(320));

            LinearLayout content = column();
            content.setPadding(dp(24), dp(8), dp(24), dp(16));
            ImageView image = new ImageView(this);
            image.setImageBitmap(bitmap);
            image.setContentDescription("VNT 加入网络二维码");
            image.setAdjustViewBounds(true);
            content.addView(image, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            content.addView(text("组网编号：" + networkCode, 13, false, textBody()), top(12));
            content.addView(text("服务器：" + joinJsonStrings(servers), 13, false, textBody()), top(6));
            content.addView(text("MTU：" + mtu, 13, false, textBody()), top(6));
            content.addView(text("加密密码：" + (password.isEmpty() ? "未设置" : "已包含"),
                    13, false, textBody()), top(6));
            content.addView(text("IKEv2 客户端：" + (allowIkev2 ? "允许" : "不允许"),
                    13, false, textBody()), top(6));
            content.addView(text("二维码包含组网凭据，请仅分享给可信设备。",
                    12, false, ochre()), top(10));

            new AlertDialog.Builder(this)
                    .setTitle("扫码加入网络")
                    .setView(content)
                    .setPositiveButton("关闭", null)
                    .show();
        } catch (Exception error) {
            toast(error.getMessage() == null ? "二维码生成失败" : error.getMessage());
        }
    }

    private static String joinJsonStrings(JSONArray values) throws Exception {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < values.length(); i++) result.add(values.getString(i));
        return String.join(", ", result);
    }

    private void handleNetworkQr(String raw) {
        try {
            if (raw != null && raw.trim().startsWith("vnt2://join/2/")) {
                confirmSubscriptionProfile(raw.trim());
                return;
            }
            JSONObject payload = new JSONObject(raw);
            if (!"vnt-network".equals(payload.getString("type")) || payload.getInt("version") != 1) {
                throw new IllegalArgumentException("不是受支持的 VNT 加入网络二维码");
            }
            String networkCode = payload.getString("network_code").trim();
            JSONArray serverArray = payload.getJSONArray("server");
            List<String> servers = new ArrayList<>();
            for (int i = 0; i < serverArray.length(); i++) {
                String server = serverArray.getString(i).trim();
                if (!server.isEmpty()) servers.add(server);
            }
            int mtu = payload.getInt("mtu");
            String password = payload.getString("password");
            boolean allowIkev2 = payload.optBoolean("allow_ikev2", false);
            if (networkCode.isEmpty()) throw new IllegalArgumentException("二维码中的组网编号为空");
            if (servers.isEmpty()) throw new IllegalArgumentException("二维码中的服务器地址为空");
            if (mtu < VntConfigStore.Profile.MIN_MTU || mtu > VntConfigStore.Profile.MAX_MTU) {
                throw new IllegalArgumentException("二维码中的 MTU 超出 "
                        + VntConfigStore.Profile.MIN_MTU + "-" + VntConfigStore.Profile.MAX_MTU + " 范围");
            }

            JoinNetwork network = new JoinNetwork(networkCode, servers, mtu, password, allowIkev2);
            String message = "组网编号：" + network.code() + "\n"
                    + "服务器：" + String.join(", ", network.servers()) + "\n"
                    + "MTU：" + network.mtu() + "\n"
                    + "加密密码：" + (network.password().isEmpty() ? "未设置" : "已包含") + "\n"
                    + "IKEv2 客户端：" + (network.allowIkev2() ? "允许" : "不允许");
            new AlertDialog.Builder(this)
                    .setTitle("加入网络")
                    .setMessage(message)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("添加配置", (dialog, which) -> addScannedProfile(network))
                    .show();
        } catch (Exception error) {
            toast(error.getMessage() == null ? "无法识别该二维码" : error.getMessage());
        }
    }

    private void confirmSubscriptionProfile(String link) {
        LinearLayout content = column();
        content.setPadding(dp(24), dp(8), dp(24), dp(16));
        EditText name = field(content, "配置名称", "", false, "例如：公司组网",
                "只用于配置列表展示，不参与组网认证。");
        fieldLabel(content, "订阅链接",
                "由 VNTS 签发。启动时通过链接获取最新配置，并在可靠连接验证成功后接收实时更新。");
        TextView linkText = text(link, 12, false, textBody());
        linkText.setTextIsSelectable(true);
        content.addView(linkText, top(8));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("添加订阅配置")
                .setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String profileName = name.getText().toString().trim();
            if (profileName.isEmpty()) {
                toast("请输入配置名称");
                return;
            }
            try {
                store.save(VntConfigStore.Profile.createSubscription(profileName, link, null));
                dialog.dismiss();
                page = Page.CONFIG;
                render();
                toast("已添加订阅配置");
            } catch (Exception error) {
                toast(error.getMessage() == null ? "添加配置失败" : error.getMessage());
            }
        }));
        dialog.show();
    }

    private void addScannedProfile(JoinNetwork network) {
        try {
            VntConfigStore.Profile profile = VntConfigStore.Profile.createFromQr(
                    network.code(), network.servers(), network.mtu(), network.password(),
                    network.allowIkev2(), store.deviceId());
            store.save(profile);
            page = Page.CONFIG;
            render();
            toast("已添加组网配置");
        } catch (Exception error) {
            toast(error.getMessage() == null ? "添加配置失败" : error.getMessage());
        }
    }

    private void requestVpn(VntConfigStore.Profile profile) {
        if (pendingProfile != null) {
            toast("正在准备配置，请稍候");
            return;
        }
        if (profile.isSubscription()) {
            pendingProfile = profile;
            updateExecutor.execute(() -> resolveSubscriptionStart(profile));
            return;
        }
        continueStart(profile, null,
                SubscriptionConfig.requiresVpn(profile.config().optString("device_mode", "tun")));
    }

    private void resolveSubscriptionStart(VntConfigStore.Profile profile) {
        try {
            if (!VntManager.init()) throw new IllegalStateException("Rust 核心初始化失败");
            JSONObject fetched = new JSONObject(VntManager.fetchSubscriptionConfig(profile.subscription));
            JSONObject remote = fetched.getJSONObject("config");
            boolean requiresVpn = SubscriptionConfig.requiresVpn(
                    remote.optString("device_mode", "tun"));
            runOnUiThread(() -> {
                if (pendingProfile == null || !pendingProfile.id.equals(profile.id)) return;
                continueStart(profile, fetched.toString(), requiresVpn);
            });
        } catch (Throwable error) {
            runOnUiThread(() -> {
                if (pendingProfile == null || !pendingProfile.id.equals(profile.id)) return;
                clearPendingStart();
                toast("获取订阅配置失败：" + rootMessage(error));
            });
        }
    }

    private void continueStart(VntConfigStore.Profile profile, String subscriptionConfig,
                               boolean requiresVpn) {
        if (!requiresVpn) {
            VntVpnService.start(this, profile, subscriptionConfig);
            clearPendingStart();
            return;
        }
        pendingProfile = profile;
        pendingSubscriptionConfig = subscriptionConfig;
        Intent prepare = VpnService.prepare(this);
        if (prepare == null) {
            VntVpnService.start(this, profile, subscriptionConfig);
            clearPendingStart();
        } else vpnPermission.launch(prepare);
    }

    private void clearPendingStart() {
        pendingProfile = null;
        pendingReloadProfile = null;
        pendingSubscriptionConfig = null;
    }

    private static String reloadBadgeText(ReloadPlan plan) {
        if (plan.isReconnect()) return "配置变更 · 需重连";
        if (plan.isDeviceRestart()) return "配置变更 · 重建网卡";
        return "配置变更 · 可热重载";
    }

    private static String reloadButtonText(ReloadPlan plan) {
        return plan.isReconnect() ? "应用重连" : "重载";
    }

    private void requestReload(VntConfigStore.Profile profile, @Nullable ReloadPlan plan,
                               boolean confirmReconnect) {
        if (confirmReconnect && plan != null && plan.isReconnect()) {
            List<String> fields = plan.getReconnectFields();
            String message = fields.isEmpty()
                    ? "检测到底层参数变化，重载将自动重建 “" + profile.name + "” 的连接。确定继续吗？"
                    : "检测到修改了 " + String.join("、", fields) + "，重载将自动在进程内重建 “"
                    + profile.name + "” 的连接。确定继续吗？";
            new AlertDialog.Builder(this)
                    .setTitle("重载并重建连接")
                    .setMessage(message)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("继续重载", (d, w) -> dispatchReload(profile))
                    .show();
            return;
        }
        dispatchReload(profile);
    }

    private void dispatchReload(VntConfigStore.Profile profile) {
        if (VntVpnService.reloadNeedsVpnPermission(profile)) {
            Intent prepare = VpnService.prepare(this);
            if (prepare != null) {
                pendingReloadProfile = profile;
                vpnPermission.launch(prepare);
                return;
            }
        }
        toast("正在重载配置…");
        VntVpnService.reload(this, profile);
    }

    private void confirmStop() {
        new AlertDialog.Builder(this).setTitle("停止组网").setMessage("确定要停止当前 VNT 虚拟网络吗？")
                .setNegativeButton("取消", null).setPositiveButton("停止", (d, w) -> VntVpnService.stop(this)).show();
    }

    private EditText field(LinearLayout form, String label, String value, boolean password, String hint, String help) {
        fieldLabel(form, label, help);
        EditText field = input(value, password, hint);
        form.addView(field, top(8));
        return field;
    }

    private LinearLayout fieldLabel(LinearLayout form, String label, String help) {
        LinearLayout labelRow = row();
        labelRow.setGravity(Gravity.CENTER_VERTICAL);
        labelRow.addView(text(label, 12, true, textBody()), weighted());
        labelRow.addView(configHelpButton(label, help), size(32, 32));
        form.addView(labelRow, top(12));
        return labelRow;
    }

    private EditText input(String value, boolean password, String hint) {
        EditText field = new EditText(this);
        field.setText(value);
        if (hint != null) field.setHint(hint);
        field.setTextSize(14);
        field.setTextColor(textStrong());
        field.setHintTextColor(textMuted());
        field.setSingleLine(true);
        if (password) field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setPadding(dp(10), dp(7), dp(10), dp(7));
        field.setBackground(round(bgInput(), 5, border(), 1));
        return field;
    }

    private LinearLayout section(LinearLayout form, String title, boolean expanded) {
        LinearLayout wrapper = column();
        wrapper.setBackground(round(bgCard(), 6, border(), 1));
        LinearLayout header = row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(10), dp(12), dp(10));
        header.addView(text(title, 13.5f, true, textStrong()), weighted());
        ImageView chevron = new ImageView(this);
        chevron.setImageResource(R.drawable.ic_chevron_down);
        chevron.setColorFilter(textMuted());
        chevron.setPadding(dp(5), dp(5), dp(5), dp(5));
        chevron.setRotation(expanded ? 180f : 0f);
        header.addView(chevron, size(28, 28));
        LinearLayout body = column();
        body.setPadding(dp(12), 0, dp(12), dp(12));
        body.setVisibility(expanded ? View.VISIBLE : View.GONE);
        header.setOnClickListener(v -> {
            boolean show = body.getVisibility() != View.VISIBLE;
            body.setVisibility(show ? View.VISIBLE : View.GONE);
            chevron.animate().rotation(show ? 180f : 0f).setDuration(180).start();
        });
        wrapper.addView(header);
        wrapper.addView(body);
        form.addView(wrapper, top(8));
        return body;
    }

    private void notice(LinearLayout form, String value, int color) {
        TextView notice = text(value, 11, false, color);
        notice.setPadding(dp(10), dp(7), dp(10), dp(7));
        notice.setBackground(round(colorWithAlpha(color, dark ? 34 : 24), 5, colorWithAlpha(color, 75), 1));
        form.addView(notice, top(8));
    }

    /** 与输入框同风格的下拉框适配器：文字配色与内边距跟随当前主题。 */
    private ArrayAdapter<String> spinnerAdapter(String[] items) {
        return new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                TextView view = (TextView) super.getView(position, convertView, parent);
                view.setTextSize(14);
                view.setTextColor(textStrong());
                view.setSingleLine(true);
                view.setGravity(Gravity.CENTER_VERTICAL);
                view.setPadding(dp(14), 0, dp(36), 0);
                view.setBackgroundColor(Color.TRANSPARENT);
                return view;
            }

            @Override public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView view = (TextView) super.getDropDownView(position, convertView, parent);
                view.setTextSize(14);
                view.setTextColor(textStrong());
                view.setSingleLine(true);
                view.setGravity(Gravity.CENTER_VERTICAL);
                view.setPadding(dp(14), dp(12), dp(14), dp(12));
                return view;
            }
        };
    }

    /** 圆角边框容器 + 右侧箭头，替代 Spinner 默认样式。 */
    private FrameLayout spinnerBox(Spinner spinner) {
        FrameLayout box = new FrameLayout(this);
        box.setBackground(round(bgInput(), 5, border(), 1));
        spinner.setBackgroundColor(Color.TRANSPARENT);
        spinner.setPopupBackgroundDrawable(round(bgCard(), 5, border(), 1));
        box.addView(spinner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        TextView arrow = text("▾", 13, false, textMuted());
        FrameLayout.LayoutParams arrowParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        arrowParams.rightMargin = dp(14);
        box.addView(arrow, arrowParams);
        return box;
    }

    private CheckBox toggle(LinearLayout form, String title, String description, String help, boolean checked) {
        return toggle(form, title, description, help, checked, true);
    }

    private CheckBox toggle(LinearLayout form, String title, String description, String help,
                            boolean checked, boolean enabled) {
        LinearLayout rowLayout = row();
        rowLayout.setGravity(Gravity.CENTER_VERTICAL);
        rowLayout.setPadding(dp(12), dp(10), dp(12), dp(10));
        rowLayout.setBackground(round(bgInput(), 9, border(), 1));
        rowLayout.setAlpha(enabled ? 1f : 0.45f);
        LinearLayout texts = column();
        texts.addView(text(title, 14, true, textStrong()));
        texts.addView(text(description, 11, false, textMuted()), top(3));
        rowLayout.addView(texts, weighted());
        rowLayout.addView(configHelpButton(title, help), size(32, 32));
        CheckBox box = new CheckBox(this);
        box.setChecked(enabled && checked);
        box.setEnabled(enabled);
        rowLayout.setEnabled(enabled);
        rowLayout.addView(box);
        form.addView(rowLayout, top(9));
        return box;
    }

    private ImageButton configHelpButton(String title, String help) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(R.drawable.ic_help_outline);
        button.setColorFilter(textMuted());
        button.setContentDescription(title + "帮助");
        button.setPadding(dp(7), dp(7), dp(7), dp(7));
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(title).setMessage(help).setPositiveButton("知道了", null).show());
        return button;
    }

    private static final String[] P2P_TRANSPORT_KEYS = {"tcp6", "udp6", "tcp4", "udp4"};
    private static final String[] P2P_MODE_KEYS = {"direct", "client_relay", "server_relay"};

    private record P2pPathFields(CheckBox[] transportBoxes, CheckBox[] modeBoxes) {
        JSONArray transports() { return selected(transportBoxes, P2P_TRANSPORT_KEYS); }
        JSONArray modes() { return selected(modeBoxes, P2P_MODE_KEYS); }

        private static JSONArray selected(CheckBox[] boxes, String[] keys) {
            JSONArray result = new JSONArray();
            for (int index = 0; index < boxes.length; index++) {
                if (boxes[index].isChecked()) result.put(keys[index]);
            }
            return result.length() == boxes.length ? null : result;
        }
    }

    private P2pPathFields addP2pPathFields(LinearLayout parent, JSONObject config) {
        CheckBox[] transports = addP2pOptions(parent, "允许的传输协议",
                config.optJSONArray("p2p_transports"), P2P_TRANSPORT_KEYS,
                new String[]{"TCP6", "UDP6", "TCP4", "UDP4"});
        CheckBox[] modes = addP2pOptions(parent, "允许的连接方式",
                config.optJSONArray("p2p_connection_modes"), P2P_MODE_KEYS,
                new String[]{"直连", "客户端中继", "服务器中继"});
        parent.addView(text("默认全选。取消某一组的全部选项会阻止组网数据传输。", 12, false, textBody()), top(6));
        return new P2pPathFields(transports, modes);
    }

    private CheckBox[] addP2pOptions(LinearLayout parent, String title, JSONArray values,
                                    String[] keys, String[] labels) {
        parent.addView(text(title, 14, true, textBody()), top(10));
        List<String> selected = toList(values);
        CheckBox[] boxes = new CheckBox[keys.length];
        for (int index = 0; index < keys.length; index++) {
            CheckBox box = new CheckBox(this);
            box.setText(labels[index]);
            box.setTextColor(textBody());
            box.setChecked(values == null || selected.contains(keys[index]));
            parent.addView(box);
            boxes[index] = box;
        }
        return boxes;
    }

    private static List<String> toList(JSONArray array) {
        List<String> values = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                String value = array.optString(i).trim();
                if (!value.isEmpty()) values.add(value);
            }
        }
        return values;
    }

    /** 动态列表输入：每行一个输入框，带删除按钮，底部有添加按钮，参照 vnt-web 的配置编辑器。 */
    private final class ListInput {
        private final String hint;
        private final LinearLayout rows;
        private final List<EditText> inputs = new ArrayList<>();

        ListInput(LinearLayout form, String label, String hint, String addLabel, List<String> initial, String help) {
            this.hint = hint;
            fieldLabel(form, label, help);
            rows = column();
            form.addView(rows);
            for (String value : initial) addRow(value);
            if (initial.isEmpty()) addRow("");
            Button add = ghost(addLabel);
            add.setOnClickListener(v -> addRow(""));
            form.addView(add, top(8));
        }

        private void addRow(String value) {
            LinearLayout rowLayout = row();
            rowLayout.setGravity(Gravity.CENTER_VERTICAL);
            EditText field = input(value, false, hint);
            LinearLayout.LayoutParams fieldParams = weighted();
            rowLayout.addView(field, fieldParams);
            Button remove = ghost("✕");
            remove.setTextColor(rose());
            remove.setOnClickListener(v -> {
                rows.removeView(rowLayout);
                inputs.remove(field);
            });
            LinearLayout.LayoutParams removeParams = new LinearLayout.LayoutParams(dp(44), dp(44));
            removeParams.leftMargin = dp(8);
            rowLayout.addView(remove, removeParams);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.topMargin = dp(8);
            rows.addView(rowLayout, rowParams);
            inputs.add(field);
        }

        String joined() {
            StringBuilder value = new StringBuilder();
            for (EditText field : inputs) {
                String item = field.getText().toString().trim();
                if (item.isEmpty()) continue;
                if (value.length() > 0) value.append('\n');
                value.append(item);
            }
            return value.toString();
        }
    }

    private void sectionTitle(String value) { pageHost.addView(text(value, 12.5f, true, textMuted()), top(12)); }

    private void empty(String value) {
        TextView empty = text(value, 12, false, textMuted());
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(14), dp(24), dp(14), dp(24));
        empty.setBackground(round(bgCard(), 6, border(), 1));
        pageHost.addView(empty, top(8));
    }

    private LinearLayout statCard(String label, String value) {
        LinearLayout card = card();
        card.setPadding(dp(11), dp(9), dp(11), dp(9));
        card.addView(text(label, 11, false, textMuted()));
        TextView num = text(value, 18, true, textStrong());
        num.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        card.addView(num, top(3));
        return card;
    }

    private LinearLayout card() {
        LinearLayout card = column();
        card.setPadding(dp(12), dp(11), dp(12), dp(11));
        card.setBackground(round(bgCard(), 6, border(), 1));
        card.setElevation(0);
        return card;
    }

    private TextView labelValue(String label, String value, int valueColor) {
        TextView text = text(label + ":  " + value, 12, false, textMuted());
        if (label.equals("虚拟 IP") || label.equals("网络编号")) text.setTextColor(valueColor);
        return text;
    }

    private Button primary(String value) { return styledButton(value, frostBg(), frost(), frostBorder()); }
    private Button danger(String value) { return styledButton(value, roseBg(), rose(), roseBorder()); }
    private Button ghost(String value) { return styledButton(value, bgCard(), textBody(), border()); }

    private Button styledButton(String value, int background, int foreground, int stroke) {
        Button button = new Button(this);
        button.setText(value);
        button.setTextSize(12);
        button.setTextColor(foreground);
        button.setAllCaps(false);
        button.setMinHeight(dp(34));
        button.setMinimumHeight(dp(34));
        button.setPadding(dp(11), 0, dp(11), 0);
        button.setBackground(round(background, 5, stroke, stroke == 0 ? 0 : 1));
        return button;
    }

    private Button iconButton(String value) {
        Button button = ghost(value);
        button.setTextSize(18);
        button.setPadding(0, 0, 0, 0);
        button.setBackgroundColor(Color.TRANSPARENT);
        return button;
    }

    private ImageButton imageButton(int drawable, String description) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(drawable);
        button.setContentDescription(description);
        button.setPadding(dp(7), dp(7), dp(7), dp(7));
        button.setMinimumWidth(dp(34));
        button.setMinimumHeight(dp(34));
        button.setBackground(round(bgCard(), 5, border(), 1));
        return button;
    }

    private ImageButton plainImageButton(int drawable, String description) {
        ImageButton button = imageButton(drawable, description);
        button.setBackgroundColor(Color.TRANSPARENT);
        return button;
    }

    private TextView chip(String value, int foreground, int background) {
        TextView chip = text(value, 10.5f, true, foreground);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(7), dp(3), dp(7), dp(3));
        int strokeColor = background == bgChip() ? border() : colorWithAlpha(foreground, dark ? 86 : 78);
        chip.setBackground(round(background, 4, strokeColor, 1));
        return chip;
    }

    private TextView text(String value, float size, boolean bold, int color) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setTypeface(Typeface.create("sans", bold ? Typeface.BOLD : Typeface.NORMAL));
        return text;
    }

    private LinearLayout row() { LinearLayout value = new LinearLayout(this); value.setOrientation(LinearLayout.HORIZONTAL); return value; }
    private LinearLayout column() { LinearLayout value = new LinearLayout(this); value.setOrientation(LinearLayout.VERTICAL); return value; }

    private GradientDrawable round(int fill, int radius, int stroke, int strokeWidth) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (strokeWidth > 0) drawable.setStroke(dp(strokeWidth), stroke);
        return drawable;
    }

    /* Balanced-contrast Nord / Tailscale-like Light & Dark palette */
    private int bgPage() { return dark ? Color.rgb(18, 22, 30) : Color.rgb(232, 237, 244); }
    private int bgHeader() { return dark ? Color.rgb(20, 25, 35) : Color.rgb(243, 246, 250); }
    private int bgList() { return dark ? Color.rgb(22, 27, 37) : Color.rgb(246, 248, 251); }
    private int bgCard() { return dark ? Color.rgb(26, 32, 44) : Color.WHITE; }
    private int bgInput() { return dark ? Color.rgb(35, 43, 57) : Color.rgb(239, 243, 248); }
    private int bgChip() { return dark ? Color.rgb(35, 43, 57) : Color.rgb(239, 243, 248); }
    private int border() { return dark ? Color.rgb(48, 59, 79) : Color.rgb(205, 215, 228); }
    private int borderSoft() { return dark ? Color.rgb(37, 46, 63) : Color.rgb(223, 230, 240); }
    private int textStrong() { return dark ? Color.rgb(232, 237, 244) : Color.rgb(26, 34, 50); }
    private int textBody() { return dark ? Color.rgb(203, 213, 227) : Color.rgb(56, 68, 87); }
    private int textMuted() { return dark ? Color.rgb(147, 161, 183) : Color.rgb(94, 107, 127); }
    private int dotOff() { return dark ? Color.rgb(97, 112, 135) : Color.rgb(159, 170, 188); }

    private int frost() { return dark ? Color.rgb(107, 158, 232) : Color.rgb(49, 103, 163); }
    private int frostBg() { return colorWithAlpha(frost(), dark ? 38 : 26); }
    private int frostBorder() { return colorWithAlpha(frost(), dark ? 98 : 82); }
    private int sage() { return dark ? Color.rgb(75, 196, 156) : Color.rgb(29, 141, 108); }
    private int sageBg() { return colorWithAlpha(sage(), dark ? 34 : 26); }
    private int ochre() { return dark ? Color.rgb(228, 178, 92) : Color.rgb(181, 121, 23); }
    private int ochreBg() { return colorWithAlpha(ochre(), dark ? 34 : 28); }
    private int ochreBorder() { return colorWithAlpha(ochre(), dark ? 90 : 82); }
    private int rose() { return dark ? Color.rgb(224, 117, 128) : Color.rgb(189, 70, 83); }
    private int roseBg() { return colorWithAlpha(rose(), dark ? 34 : 24); }
    private int roseBorder() { return colorWithAlpha(rose(), dark ? 94 : 80); }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private LinearLayout.LayoutParams size(int width, int height) { return new LinearLayout.LayoutParams(dp(width), dp(height)); }
    private LinearLayout.LayoutParams weighted() { return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1); }
    private LinearLayout.LayoutParams weightedWithStart() { LinearLayout.LayoutParams p = weighted(); p.leftMargin = dp(12); return p; }
    private LinearLayout.LayoutParams top(int top) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); p.topMargin = dp(top); return p; }
    private LinearLayout.LayoutParams end(int end) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT); p.rightMargin = dp(end); return p; }
    private static int colorWithAlpha(int color, int alpha) { return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)); }

    private static String statusLabel(VntState.Status status) {
        return switch (status) {
            case RUNNING -> "运行中";
            case STARTING -> "启动中";
            case STOPPING -> "停止中";
            case ERROR -> "连接失败";
            default -> "已停止";
        };
    }

    private static boolean isSessionActive(VntState.Status status) {
        return status == VntState.Status.STARTING || status == VntState.Status.RUNNING
                || status == VntState.Status.STOPPING;
    }

    private static String encryptionLabel(int state) {
        return switch (state) {
            case 1 -> "双方加密";
            case 2 -> "双方未加密";
            case 3 -> "本机加密，对端未加密";
            case 4 -> "本机未加密，对端加密";
            case 5 -> "密钥不一致";
            default -> "-";
        };
    }

    private static String connectionMode(VntApi.ClientInfo client) {
        if (!client.online()) return "-";
        if (client.routeMetric() == null) return "服务器中继";
        if (client.routeMetric() != 1) {
            String nextHop = client.relayNextHop();
            return nextHop.isEmpty() ? "客户端中继" : "客户端中继 (" + nextHop + ")";
        }
        String endpoint = client.directEndpoint();
        boolean ipv6 = endpoint.startsWith("[") && !endpoint.startsWith("[::ffff:");
        String protocol = client.routeProtocol();
        String suffix = protocol == null || protocol.isEmpty() ? "" : " " + protocol.toUpperCase(Locale.ROOT);
        return (ipv6 ? "P2P6" : "P2P") + suffix + " 直连";
    }

    private int connectionModeColor(VntApi.ClientInfo client) {
        if (!client.online()) return textMuted();
        Integer metric = client.routeMetric();
        if (metric == null) return ochre();
        return metric == 1 ? sage() : frost();
    }

    private TextView connectionModeView(VntApi.ClientInfo client) {
        String prefix = "连接模式:  ";
        SpannableString content = new SpannableString(prefix + connectionMode(client));
        content.setSpan(new ForegroundColorSpan(connectionModeColor(client)),
                prefix.length(), content.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView view = text("", 13, false, textMuted());
        view.setText(content);
        return view;
    }

    private static String bytes(long value) {
        if (value < 1024) return value + " B";
        if (value < 1024L * 1024) return String.format(Locale.US, "%.1f KB", value / 1024d);
        if (value < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", value / (1024d * 1024));
        return String.format(Locale.US, "%.1f GB", value / (1024d * 1024 * 1024));
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }

    private record JoinNetwork(String code, List<String> servers, int mtu, String password,
                               boolean allowIkev2) {}

    private enum Page {
        DASHBOARD("网络总览"), PEERS("在线设备"),
        ROUTES("路由表"), CONFIG("组网配置"), ABOUT("关于");
        final String title;
        Page(String title) { this.title = title; }
    }
}
