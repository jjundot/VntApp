package com.rustvnt.vntapp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.OsConstants;
import android.util.Log;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import com.vnt.ChangeApplyResult;
import com.vnt.NetworkResult;
import com.vnt.ReloadPlan;
import com.vnt.ReloadReport;
import com.vnt.RuntimeChange;
import com.vnt.RuntimeEvent;
import com.vnt.VntApi;
import com.vnt.VntManager;
import com.vnt.VntNetwork;
import org.json.JSONArray;
import org.json.JSONObject;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public final class VntVpnService extends VpnService {
    static final String ACTION_STATE = "com.rustvnt.vntapp.STATE";
    static final String ACTION_RELOAD_RESULT = "com.rustvnt.vntapp.RELOAD_RESULT";
    private static final String ACTION_START = "com.rustvnt.vntapp.START";
    private static final String ACTION_STOP = "com.rustvnt.vntapp.STOP";
    private static final String ACTION_RELOAD = "com.rustvnt.vntapp.RELOAD";
    private static final String CHANNEL_ID = "vnt_connection";
    private static final int NOTIFICATION_ID = 1207;
    private static final String ACTIVE_PREFS = "vnt_active_connection";
    private static final long SUBSCRIPTION_FETCH_RETRY_MS = 5_000L;
    private static final int DEFAULT_MTU = 1380;
    /** Rust 核心 P2P 栈的 IPv6 MTU 下限（vnt-core MIN_MTU） */
    private static final int MIN_MTU = 1280;

    private static volatile VntState state = VntState.stopped();
    private static volatile boolean uiVisible;
    private static volatile WeakReference<VntVpnService> instance = new WeakReference<>(null);
    private ScheduledExecutorService worker;
    private ScheduledFuture<?> refreshTask;
    private volatile VntNetwork network;
    private volatile VntApi api;
    private final Handler networkEvents = new Handler(Looper.getMainLooper());
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback networkCallback;
    private Network underlay;
    private int underlayTransports;
    private Set<String> underlayAddresses = Collections.emptySet();
    private ConnectivityManager.NetworkCallback wifiCallback;
    private final Map<Network, Set<String>> wifiAddresses = new HashMap<>();
    private boolean invalidateUnderlayPaths;
    private final Runnable refreshUnderlay = () -> {
        VntApi target = api;
        boolean invalidate = invalidateUnderlayPaths;
        Set<String> addresses = wifiAddresses.get(underlay);
        if (addresses == null || addresses.isEmpty()) {
            addresses = new HashSet<>();
            for (Set<String> link : wifiAddresses.values()) addresses.addAll(link);
        }
        String wifiIpv4 = String.join("\n", new java.util.TreeSet<>(addresses));
        invalidateUnderlayPaths = false;
        if (target == null || worker == null || worker.isShutdown()) return;
        try {
            worker.execute(() -> {
                if (api != target) return;
                NetworkDiagnostics.record("JNI underlay refresh invalidate=" + invalidate
                        + " WiFi IPv4=" + wifiIpv4.replace('\n', ' '));
                try {
                    target.notifyUnderlayChanged(invalidate, wifiIpv4);
                } catch (RuntimeException | LinkageError error) {
                    NetworkDiagnostics.record("JNI underlay refresh failed: " + error.getClass().getSimpleName());
                    Log.w("VNT", "Native underlay refresh failed", error);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The service stopped between the check and submission.
        }
    };
    /** 当前 VPN 接口使用的 CIDR；快照未携带固定 IP 时沿用（监听线程内使用） */
    private volatile String establishedCidr;
    /** 是否持有 TUN 设备（无网卡模式下运行期变更不走接口重建） */
    private volatile boolean tunActive;
    private long runtimeGeneration;
    private String activeProfileName;
    private volatile VpnDnsSettings activeDns = VpnDnsSettings.DEFAULT;
    private String activeConfigJson;
    private boolean activeAllowIkev2;
    private boolean hotspotKernelNat = true;
    private String activeIp;
    private int activePrefixLen;
    private String activeVirtualIpv6;
    private int activeVirtualIpv6PrefixLen = 96;
    private volatile RootRouteMode rootRouteMode = RootRouteMode.MANUAL;
    private RootIpv6Guard ipv6Guard;
    private volatile RootRoutePlan rootRoutePlan;
    private RootRoutePlan vpnRoutePlan;
    private volatile String vpnRequest = "none";
    private volatile String coreRoutes = "unknown";
    private RootAccess.Session advancedGateway;
    private GatewayPlan installedGateway;
    private List<String> rootLocalSubnets = List.of();
    /** 系统级热点接管：表 201 与当前 VpnRouteSet 保持一致。 */
    private volatile boolean systemGatewayEnabled;
    private volatile List<String> gatewayTunCidrs = Collections.emptyList();
    private String gatewayFingerprint;
    private ScheduledFuture<?> gatewayWatch;
    private boolean tetherWatcherRegistered;
    private final BroadcastReceiver tetherWatcher = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (worker == null || worker.isShutdown()) return;
            worker.execute(() -> {
                try {
                    installSystemGateway();
                } catch (Exception error) {
                    handleRuntimeLoopExit(rootMessage(error));
                }
            });
        }
    };
    private final Map<String, VntApi.Traffic> trafficSamples = new HashMap<>();
    private long trafficSampleTime;
    private volatile boolean cancellationRequested;
    private String activeProfileId;
    private String activeSubscription;
    private String activeSubscriptionRemoteJson;
    private String subscriptionInstanceId;
    private volatile boolean runtimeExitReported;
    private volatile PendingReloadContext pendingReloadContext;

    private record PendingReloadContext(
            String profileId,
            String profileName,
            String rawJson,
            String resolvedConfigJson,
            VpnDnsSettings dns,
            RootRouteMode rootRouteMode,
            boolean systemGatewayEnabled,
            boolean hotspotKernelNat,
            boolean allowIkev2,
            List<String> rootLocalSubnets) { }

    private record ResolvedConfig(
            String json,
            RootRouteMode rootRouteMode,
            boolean systemGatewayEnabled,
            boolean hotspotKernelNat,
            boolean allowIkev2,
            boolean requiresTun,
            List<String> localSubnets) { }

    static final String LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK";

    static boolean needsLocalNetworkPermission(Context context) {
        return Build.VERSION.SDK_INT >= 37
                && context.getApplicationInfo().targetSdkVersion >= 37
                && ContextCompat.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    static void localNetworkPermissionGranted() {
        VntVpnService service = instance.get();
        if (service != null) service.networkEvents.post(() -> service.scheduleUnderlayRefresh(false));
    }

    static VntState state() { return state; }

    static void setUiVisible(boolean visible) {
        uiVisible = visible;
        VntVpnService service = instance.get();
        if (service == null || service.worker == null || service.worker.isShutdown()) return;
        try {
            service.worker.execute(() -> {
                if (visible) {
                    service.refresh();
                    service.startRefreshing();
                } else {
                    service.stopRefreshing();
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    static void start(Context context, VntConfigStore.Profile profile) {
        start(context, profile, null);
    }

    static void start(Context context, VntConfigStore.Profile profile,
                      String prefetchedSubscriptionConfig) {
        Intent intent = new Intent(context, VntVpnService.class)
                .setAction(ACTION_START)
                .putExtra("id", profile.id)
                .putExtra("name", profile.name)
                .putExtra("json", profile.json)
                .putExtra("subscription", profile.subscription)
                .putExtra("vpn_dns_enabled", profile.dns.enabled)
                .putExtra("vpn_dns_servers", profile.dns.customServers)
                .putExtra("prefetched_subscription_config", prefetchedSubscriptionConfig);
        ContextCompat.startForegroundService(context, intent);
    }

    static void stop(Context context) {
        context.startService(new Intent(context, VntVpnService.class).setAction(ACTION_STOP));
    }

    static void reload(Context context, VntConfigStore.Profile profile) {
        Intent intent = new Intent(context, VntVpnService.class)
                .setAction(ACTION_RELOAD)
                .putExtra("id", profile.id)
                .putExtra("name", profile.name)
                .putExtra("json", profile.json)
                .putExtra("subscription", profile.subscription)
                .putExtra("vpn_dns_enabled", profile.dns.enabled)
                .putExtra("vpn_dns_servers", profile.dns.customServers);
        ContextCompat.startForegroundService(context, intent);
    }

    /** 预判将指定配置应用到当前运行中实例的影响级别（不阻塞于 nextEvent）。 */
    static ReloadPlan inspectReload(VntConfigStore.Profile profile) {
        VntVpnService service = instance.get();
        if (service == null || profile == null || state.status != VntState.Status.RUNNING) return null;
        VntNetwork current = service.network;
        if (current == null || !profile.id.equals(service.activeProfileId)) return null;
        return service.inspectReloadInternal(current, profile);
    }

    /** 判断重载是否因从无网卡切换到 TUN 模式而需要先申请 VPN 权限。 */
    static boolean reloadNeedsVpnPermission(VntConfigStore.Profile profile) {
        VntVpnService service = instance.get();
        if (service == null || profile == null || service.tunActive) return false;
        if (profile.isSubscription()) return true;
        return !"no".equalsIgnoreCase(profile.config().optString("device_mode", "tun").trim());
    }

    static RootRouteMode activeRouteMode() {
        VntVpnService service = instance.get();
        return service == null ? RootRouteMode.MANUAL : service.rootRouteMode;
    }

    static boolean isTunActive() {
        VntVpnService service = instance.get();
        return service != null && service.tunActive;
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = new WeakReference<>(this);
        createNotificationChannel();
        worker = Executors.newSingleThreadScheduledExecutor();
        NetworkDiagnostics.record("Android API=" + Build.VERSION.SDK_INT
                + " target SDK=" + getApplicationInfo().targetSdkVersion
                + " local network permission required=" + needsLocalNetworkPermission(this));
        watchUnderlay();
    }

    private void watchUnderlay() {
        connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity == null) return;
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                networkEvents.post(() -> {
                    if (networkCallback != this || network.equals(underlay)) return;
                    boolean replaced = underlay != null;
                    underlay = network;
                    underlayTransports = 0;
                    underlayAddresses = Collections.emptySet();
                    scheduleUnderlayRefresh(replaced);
                });
            }

            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                int transports = (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? 1 : 0)
                        | (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? 2 : 0);
                networkEvents.post(() -> {
                    if (networkCallback != this || !network.equals(underlay)
                            || transports == underlayTransports) return;
                    boolean changed = underlayTransports != 0;
                    underlayTransports = transports;
                    scheduleUnderlayRefresh(changed);
                });
            }

            @Override public void onLinkPropertiesChanged(Network network, LinkProperties link) {
                Set<String> addresses = new HashSet<>();
                for (LinkAddress address : link.getLinkAddresses()) {
                    String value = address.getAddress().getHostAddress() + "/" + address.getPrefixLength();
                    addresses.add(value);
                }
                networkEvents.post(() -> {
                    if (networkCallback != this || !network.equals(underlay)
                            || addresses.equals(underlayAddresses)) return;
                    boolean lostAddress = !addresses.containsAll(underlayAddresses);
                    underlayAddresses = addresses;
                    scheduleUnderlayRefresh(lostAddress);
                });
            }

            @Override public void onLost(Network network) {
                networkEvents.post(() -> {
                    if (networkCallback != this || !network.equals(underlay)) return;
                    underlay = null;
                    underlayAddresses = Collections.emptySet();
                    scheduleUnderlayRefresh(true);
                });
            }
        };
        watchPhysicalWifi();
        networkCallback = callback;
        try {
            // The default callback detects handovers. Physical Wi-Fi candidates
            // come from the separate NOT_VPN callback.
            connectivity.registerDefaultNetworkCallback(callback);
        } catch (RuntimeException error) {
            networkCallback = null;
            Log.w("VntVpnService", "Unable to watch the underlying network", error);
        }
    }

    private static Set<String> wifiIpv4(LinkProperties link) {
        Set<String> addresses = new HashSet<>();
        for (LinkAddress address : link.getLinkAddresses()) {
            if (address.getAddress() instanceof java.net.Inet4Address) {
                addresses.add(address.getAddress().getHostAddress() + "/" + address.getPrefixLength());
            }
        }
        return addresses;
    }

    @SuppressWarnings("deprecation") // One startup snapshot; callbacks track subsequent changes.
    private void watchPhysicalWifi() {
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onLinkPropertiesChanged(Network network, LinkProperties link) {
                Set<String> addresses = wifiIpv4(link);
                networkEvents.post(() -> {
                    if (wifiCallback != this) return;
                    Set<String> previous = wifiAddresses.put(network, addresses);
                    if (!addresses.equals(previous)) {
                        scheduleUnderlayRefresh(previous != null && !addresses.containsAll(previous));
                    }
                });
            }

            @Override public void onLost(Network network) {
                networkEvents.post(() -> {
                    if (wifiCallback == this && wifiAddresses.remove(network) != null) {
                        scheduleUnderlayRefresh(true);
                    }
                });
            }
        };
        wifiCallback = callback;
        try {
            connectivity.registerNetworkCallback(request, callback);
        } catch (RuntimeException error) {
            wifiCallback = null;
            NetworkDiagnostics.record("Physical WiFi callback registration failed: " + error.getClass().getSimpleName());
            Log.w("VntVpnService", "Unable to watch physical Wi-Fi", error);
            return;
        }
        try {
            for (Network network : connectivity.getAllNetworks()) {
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
                LinkProperties link = connectivity.getLinkProperties(network);
                if (link != null) wifiAddresses.put(network, wifiIpv4(link));
            }
            NetworkDiagnostics.record("Physical WiFi startup networks=" + wifiAddresses.size());
            scheduleUnderlayRefresh(false);
        } catch (RuntimeException error) {
            NetworkDiagnostics.record("Physical WiFi snapshot failed: " + error.getClass().getSimpleName());
        }
    }

    private void scheduleUnderlayRefresh(boolean invalidatePaths) {
        invalidateUnderlayPaths |= invalidatePaths;
        networkEvents.removeCallbacks(refreshUnderlay);
        networkEvents.postDelayed(refreshUnderlay, 350);
    }

    private void stopWatchingUnderlay() {
        ConnectivityManager.NetworkCallback callback = networkCallback;
        networkCallback = null;
        ConnectivityManager.NetworkCallback wifi = wifiCallback;
        wifiCallback = null;
        wifiAddresses.clear();
        networkEvents.removeCallbacksAndMessages(null);
        if (wifi != null) connectivity.unregisterNetworkCallback(wifi);
        if (callback != null) {
            connectivity.unregisterNetworkCallback(callback);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (intent == null) {
            SharedPreferences active = getSharedPreferences(ACTIVE_PREFS, MODE_PRIVATE);
            String json = active.getString("json", null);
            if (json != null && network == null) {
                String id = active.getString("id", "");
                String name = active.getString("name", "VNT");
                String subscription = active.getString("subscription", "");
                String instanceId = active.getString("subscription_instance_id", "");
                startForeground(NOTIFICATION_ID, notification("正在恢复虚拟网络…", false));
                VpnDnsSettings dns = new VpnDnsSettings(active.getBoolean("vpn_dns_enabled", true),
                        active.getString("vpn_dns_servers", ""));
                worker.execute(() -> connect(id, name, json, subscription, instanceId, null, dns));
            }
            return START_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            cancellationRequested = true;
            publish(new VntState(VntState.Status.STOPPING, state.profileId, state.profileName,
                    state.ip, "正在停止，请稍候…", state.allowIkev2,
                    null, null, null, null, null));
            worker.execute(this::shutdown);
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            String id = intent.getStringExtra("id");
            String name = intent.getStringExtra("name");
            String json = intent.getStringExtra("json");
            String subscription = intent.getStringExtra("subscription");
            String prefetchedSubscriptionConfig = intent.getStringExtra(
                    "prefetched_subscription_config");
            String instanceId = subscription == null || subscription.isBlank()
                    ? "" : SubscriptionConfig.newInstanceId();
            VpnDnsSettings dns = new VpnDnsSettings(intent.getBooleanExtra("vpn_dns_enabled", true),
                    intent.getStringExtra("vpn_dns_servers"));
            cancellationRequested = false;
            getSharedPreferences(ACTIVE_PREFS, MODE_PRIVATE).edit()
                    .putString("id", id).putString("name", name).putString("json", json)
                    .putString("subscription", subscription == null ? "" : subscription)
                    .putString("subscription_instance_id", instanceId)
                    .putBoolean("vpn_dns_enabled", dns.enabled)
                    .putString("vpn_dns_servers", dns.customServers).apply();
            startForeground(NOTIFICATION_ID, notification("正在建立虚拟网络…", false));
            worker.execute(() -> connect(id, name, json, subscription, instanceId,
                    prefetchedSubscriptionConfig, dns));
        }
        if (ACTION_RELOAD.equals(action)) {
            String id = intent.getStringExtra("id");
            String name = intent.getStringExtra("name");
            String json = intent.getStringExtra("json");
            String subscription = intent.getStringExtra("subscription");
            VpnDnsSettings dns = new VpnDnsSettings(intent.getBooleanExtra("vpn_dns_enabled", true),
                    intent.getStringExtra("vpn_dns_servers"));
            worker.execute(() -> performReload(id, name, json, subscription, dns));
        }
        return START_STICKY;
    }

    private void connect(String id, String name, String json, String subscription,
                         String instanceId, String prefetchedSubscriptionConfig, VpnDnsSettings dns) {
        cleanupNative();
        activeDns = dns;
        activeProfileId = id;
        activeProfileName = name;
        activeSubscription = subscription == null || subscription.isBlank() ? null : subscription;
        subscriptionInstanceId = activeSubscription == null ? null
                : instanceId == null || instanceId.isBlank() ? SubscriptionConfig.newInstanceId() : instanceId;
        publish(new VntState(VntState.Status.STARTING, id, name, null,
                "正在连接服务器并注册网络…", activeAllowIkev2,
                null, null, null, null, null));
        try {
            activeDns.servers();
            if (!VntManager.init()) throw new IllegalStateException("Rust 核心初始化失败");
            if (activeSubscription != null) {
                // 预取只用于尽早暴露服务端策略与设备模式；正式启动时 native 会
                // 重新等待服务端首份信封并按快照合并本地设置
                String fetchedJson = fetchSubscriptionConfigWithRetry(
                        id, name, prefetchedSubscriptionConfig);
                JSONObject fetched = new JSONObject(fetchedJson);
                JSONObject remote = fetched.getJSONObject("config");
                // 新核心把托管身份放在响应顶层，信封配置未必包含 network_code
                if (remote.optString("network_code").trim().isEmpty()) {
                    remote.put("network_code", fetched.optString("networkCode"));
                }
                activeSubscriptionRemoteJson = remote.toString();
                json = mergeSubscriptionLocal(remote, json, activeSubscription, subscriptionInstanceId);
            } else {
                activeSubscriptionRemoteJson = null;
            }
            startResolvedInstance(id, name, json);
        } catch (Throwable error) {
            if (cancellationRequested) { shutdown(); return; }
            cleanupNative();
            clearActiveConnection();
            String message = rootMessage(error);
            publish(new VntState(VntState.Status.ERROR, id, name, null,
                    "连接失败：" + message, activeAllowIkev2,
                    null, null, null, null, null));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    /** Retries only the remote subscription fetch; malformed fetched data remains a final error. */
    private String fetchSubscriptionConfigWithRetry(String id, String name,
                                                    String prefetchedSubscriptionConfig)
            throws InterruptedException {
        if (prefetchedSubscriptionConfig != null && !prefetchedSubscriptionConfig.isBlank()) {
            return prefetchedSubscriptionConfig;
        }
        return SubscriptionFetchRetry.fetch(
                () -> VntManager.fetchSubscriptionConfig(activeSubscription),
                () -> cancellationRequested,
                delayMs -> {
                    long deadline = SystemClock.elapsedRealtime() + delayMs;
                    while (!cancellationRequested && SystemClock.elapsedRealtime() < deadline) {
                        SystemClock.sleep(Math.min(1_000L,
                                deadline - SystemClock.elapsedRealtime()));
                    }
                },
                (attempt, error) -> {
                    String detail = rootMessage(error);
                    String message = "获取订阅配置失败（第 " + attempt + " 次）：" + detail
                            + "；5 秒后重试";
                    publish(new VntState(VntState.Status.STARTING, id, name, null, message,
                            activeAllowIkev2, null, null, null, null, null));
                    startForeground(NOTIFICATION_ID, notification(message, false));
                },
                SUBSCRIPTION_FETCH_RETRY_MS);
    }

    private static String mergeSubscriptionLocal(JSONObject remote, String localJson,
                                                 String subscription, String instanceId) throws Exception {
        JSONObject local = new JSONObject(localJson == null || localJson.isBlank() ? "{}" : localJson);
        JSONObject resolved = SubscriptionConfig.runtime(remote, subscription, instanceId)
                .put("allow_client_relay", local.optBoolean("allow_client_relay"))
                .put("android_root_route_mode", local.optString("android_root_route_mode"))
                .put("android_kernel_nat", local.optBoolean("android_kernel_nat", true))
                .put("system_wifi_gateway", local.optBoolean("system_wifi_gateway"));
        for (String key : new String[]{"p2p_transports", "p2p_connection_modes"}) {
            if (!remote.has(key) && local.has(key)) resolved.put(key, local.getJSONArray(key));
        }
        if (!remote.has("lan_policies") && local.has("lan_policies")) {
            resolved.put("lan_policies", local.getJSONArray("lan_policies"));
        }
        for (String listKey : new String[] {
                "input", "domestic_dns", "overseas_dns", "direct_route", "direct_domains", "overseas_domains"
        }) {
            if (!remote.has(listKey) && local.has(listKey)) {
                resolved.put(listKey, local.getJSONArray(listKey));
            }
        }
        if (!remote.has("geoip_url") && !local.optString("geoip_url", "").trim().isEmpty()) {
            resolved.put("geoip_url", local.optString("geoip_url").trim());
        }
        return resolved.toString();
    }

    private ResolvedConfig resolveConfig(String rawJson, String subscription, VpnDnsSettings dns,
                                         boolean enforceRoot) throws Exception {
        String baseJson = rawJson;
        if (subscription != null && !subscription.isBlank()) {
            if (activeSubscriptionRemoteJson == null || activeSubscriptionRemoteJson.isBlank()) {
                throw new IllegalStateException("缺少当前订阅配置基底");
            }
            baseJson = mergeSubscriptionLocal(new JSONObject(activeSubscriptionRemoteJson),
                    rawJson, subscription, subscriptionInstanceId);
        }
        JSONObject config = new JSONObject(baseJson);
        boolean systemGateway = config.optBoolean("system_wifi_gateway", false);
        boolean advertise = config.optBoolean("advertise_wifi_subnet", false) || systemGateway;
        List<WifiSubnet.LocalSubnet> present = WifiSubnet.enumerate(this);
        WifiSubnet.Resolution resolution = WifiSubnet.resolve(
                WifiSubnet.readSelections(config), present, advertise);
        for (String skipped : resolution.skipped()) {
            Log.i("VNT", "跳过未出现的本机网段: " + skipped);
        }
        if (systemGateway) {
            if (enforceRoot && !RootAccess.canExecute()) {
                throw new IllegalStateException(
                        "系统级 Wi‑Fi 子网接管需要 root。请授予 su 权限，或改用「公布本机子网」。");
            }
            if (resolution.matched().isEmpty()) {
                Log.i("VNT", "系统级接管：热点接口尚未出现，等热点开启后再安装策略路由");
            }
            config.put("no_nat", true);
            advertise = true;
        } else {
            config.remove("no_nat");
        }
        if (advertise && !resolution.matched().isEmpty()) {
            List<WifiSubnet.Cidr> cidrs = new ArrayList<>();
            for (WifiSubnet.LocalSubnet subnet : resolution.matched()) cidrs.add(subnet.cidr());
            List<String> merged = WifiSubnet.mergeIntoOutput(
                    arrayStrings(config.optJSONArray("output")), cidrs);
            JSONArray output = new JSONArray();
            for (String value : merged) output.put(value);
            config.put("output", output);
        }
        RootRouteMode parsedRootMode = RootRouteMode.parse(config.optString("android_root_route_mode"));
        boolean parsedKernelNat = config.optBoolean("android_kernel_nat", true);
        if ((parsedRootMode == RootRouteMode.SMART || parsedRootMode == RootRouteMode.FULL)
                && VntConfigStore.Profile.extractDefaultGateway(config.optJSONArray("input")).isEmpty()) {
            // Automatically pull the remote 0.0.0.0/0 exit gateway in the background when
            // Smart/Full mode is active without an explicit manual default route.
            config.put("auto_sync_subnet", true);
        }
        if (parsedRootMode != RootRouteMode.MANUAL && dns.enabled
                && !dns.customServers.isEmpty() && !config.has("overseas_dns")) {
            config.put("overseas_dns", new JSONArray(dns.servers()));
        }
        boolean allowIkev2 = config.optBoolean("allow_ikev2", false);
        boolean requiresTun = !"no".equalsIgnoreCase(config.optString("device_mode", "tun").trim());
        List<String> localSubnets = new ArrayList<>();
        if (parsedRootMode != RootRouteMode.MANUAL || systemGateway) {
            for (WifiSubnet.LocalSubnet subnet : present) {
                localSubnets.add(subnet.cidr().value());
            }
        }
        return new ResolvedConfig(config.toString(), parsedRootMode, systemGateway,
                parsedKernelNat, allowIkev2, requiresTun, List.copyOf(localSubnets));
    }

    private void startResolvedInstance(String id, String name, String json) throws Exception {
        ResolvedConfig resolved = resolveConfig(json, null, activeDns, true);
        systemGatewayEnabled = resolved.systemGatewayEnabled();
        if (!systemGatewayEnabled) {
            SystemWifiGateway.disableQuietly();
        }
        rootRouteMode = resolved.rootRouteMode();
        hotspotKernelNat = resolved.hotspotKernelNat();
        json = resolved.json();
        JSONObject config = new JSONObject(json);
        activeConfigJson = json;
        activeAllowIkev2 = resolved.allowIkev2();
        long generation = ++runtimeGeneration;
        VntNetwork created = VntManager.createNetwork(json);
        if (created == null) throw new IllegalStateException("Rust 核心无法创建网络实例");
        network = created;
        // createNetwork 时底层已在后台连接服务器并注册：网络已配置则立即返回，
        // 否则等待注册结果返回网段信息
        NetworkResult registered = created.getNetwork();
        if (cancellationRequested) throw new IllegalStateException("启动已取消");
        activeIp = registered.getIp();
        activePrefixLen = registered.getPrefixLen();
        activeVirtualIpv6 = registered.getVirtualIpv6();
        activeVirtualIpv6PrefixLen = registered.getVirtualIpv6PrefixLen();
        establishedCidr = registered.toCidr();

        if (!created.isNoTun()) {
            if (rootRouteMode != RootRouteMode.MANUAL || systemGatewayEnabled) {
                rootLocalSubnets = resolved.localSubnets();
                // Non-root Split DNS and userspace CN direct bypass live entirely inside Core
                // and do not depend on the TUN fd existing yet. Arm them BEFORE establishVpn()
                // so Android's immediate network validation probes to 198.18.0.2:53 are answered
                // without a startup race.
                rootRoutePlan = loadRootPlan(created, false, !systemGatewayEnabled);
                if (systemGatewayEnabled) {
                    ipv6Guard = RootIpv6Guard.start();
                }
            }
            ParcelFileDescriptor established = establishVpn(name, config, registered, rootRoutePlan);
            if (established == null) throw new IllegalStateException("Android 未能建立 VPN 接口");
            int tunFd = established.detachFd();
            created.startTun(tunFd);
            tunActive = true;
            if (rootRoutePlan != null) {
                if (systemGatewayEnabled) {
                    applyRootPlan(created);
                } else {
                    installSystemGateway();
                }
            }
            captureVpn("cold-start");
            if (systemGatewayEnabled || ipv6Guard != null) {
                startGatewayWatch();
            }
        } else if (rootRouteMode != RootRouteMode.MANUAL) {
            throw new IllegalStateException("路由分流模式需要启用 TUN 虚拟网卡");
        } else if (systemGatewayEnabled) {
            Log.w("VNT", "无虚拟网卡模式不能把热点流量送入 VNT");
        }

        api = created.getApi();
        networkEvents.post(() -> scheduleUnderlayRefresh(false));
        startRuntimeListener(created, generation);
        VntState running = readState(id, name, activeIp);
        publish(running);
        startForeground(NOTIFICATION_ID, notification("已连接 · " + activeIp, true));
        startRefreshing();
    }

    private ReloadPlan inspectReloadInternal(VntNetwork current, VntConfigStore.Profile profile) {
        try {
            String nextSub = profile.isSubscription() ? profile.subscription : null;
            if (!Objects.equals(activeSubscription, nextSub)) {
                return ReloadPlan.of(ReloadPlan.Impact.RECONNECT,
                        List.of("subscription"), List.of("instance"));
            }
            ResolvedConfig resolved = resolveConfig(profile.json, nextSub, profile.dns, false);
            if (tunActive != resolved.requiresTun()) {
                return ReloadPlan.of(ReloadPlan.Impact.RECONNECT,
                        List.of("device_mode"), List.of("instance"));
            }
            ReloadPlan corePlan = current.inspectReload(resolved.json());
            if (corePlan.isReconnect()) return corePlan;

            boolean dnsChanged = tunActive && !Objects.equals(profile.dns, activeDns);
            boolean routeModeChanged = tunActive && resolved.rootRouteMode() != rootRouteMode;
            boolean gatewayChanged = resolved.systemGatewayEnabled() != systemGatewayEnabled;
            boolean kernelNatChanged = (resolved.systemGatewayEnabled() || systemGatewayEnabled)
                    && resolved.hotspotKernelNat() != hotspotKernelNat;
            boolean nameChanged = !Objects.equals(profile.name, activeProfileName);

            List<String> categories = new ArrayList<>(corePlan.getChangedCategories());
            if (dnsChanged && !categories.contains("dns")) categories.add("dns");
            if ((routeModeChanged || gatewayChanged || kernelNatChanged) && !categories.contains("routes")) {
                categories.add("routes");
            }
            if (nameChanged && !categories.contains("device")) categories.add("device");

            if (corePlan.isDeviceRestart() || dnsChanged || routeModeChanged
                    || (tunActive && gatewayChanged)) {
                return ReloadPlan.of(ReloadPlan.Impact.DEVICE_RESTART, List.of(), categories);
            }
            if (corePlan.isHot() || kernelNatChanged || nameChanged) {
                return ReloadPlan.of(ReloadPlan.Impact.HOT, List.of(), categories);
            }
            return ReloadPlan.of(ReloadPlan.Impact.NONE, List.of(), List.of());
        } catch (Throwable error) {
            Log.w("VNT", "预判热重载影响失败: " + rootMessage(error));
            return null;
        }
    }

    private void performReload(String id, String name, String rawJson, String subscription,
                               VpnDnsSettings nextDns) {
        VntNetwork currentNetwork = network;
        if (state.status != VntState.Status.RUNNING || currentNetwork == null
                || id == null || !id.equals(activeProfileId)) {
            publishReloadResult(false, "error", "当前没有运行中的匹配实例");
            return;
        }
        String nextSub = subscription == null || subscription.isBlank() ? null : subscription;
        try {
            nextDns.servers();
            boolean subChanged = !Objects.equals(activeSubscription, nextSub);
            if (subChanged) {
                String instanceId = nextSub == null ? "" : SubscriptionConfig.newInstanceId();
                saveActivePrefs(id, name, rawJson, nextSub, instanceId, nextDns);
                connect(id, name, rawJson, nextSub, instanceId, null, nextDns);
                if (state.status == VntState.Status.RUNNING) {
                    publishReloadResult(true, "instance_rebuilt", "已按新订阅链接重新建立连接");
                } else {
                    publishReloadResult(false, "error", state.message);
                }
                return;
            }
            ResolvedConfig resolved = resolveConfig(rawJson, nextSub, nextDns, true);
            if (resolved.rootRouteMode() != RootRouteMode.MANUAL && !resolved.requiresTun()) {
                throw new IllegalStateException("路由分流模式需要启用 TUN 虚拟网卡");
            }
            if (needsFullRestartForReload(resolved)) {
                String instanceId = nextSub == null ? ""
                        : subscriptionInstanceId == null || subscriptionInstanceId.isBlank()
                        ? SubscriptionConfig.newInstanceId() : subscriptionInstanceId;
                saveActivePrefs(id, name, rawJson, nextSub, instanceId, nextDns);
                connect(id, name, rawJson, nextSub, instanceId, null, nextDns);
                if (state.status == VntState.Status.RUNNING) {
                    publishReloadResult(true, "instance_rebuilt", "已重新建立连接");
                } else {
                    publishReloadResult(false, "error", state.message);
                }
                return;
            }

            boolean dnsChanged = tunActive && !Objects.equals(nextDns, activeDns);
            boolean routeModeChanged = tunActive && resolved.rootRouteMode() != rootRouteMode;
            boolean gatewayChanged = resolved.systemGatewayEnabled() != systemGatewayEnabled;
            boolean forceVpnRebuild = dnsChanged || routeModeChanged || (tunActive && gatewayChanged);
            boolean androidHotOnly = !Objects.equals(name, activeProfileName)
                    || resolved.hotspotKernelNat() != hotspotKernelNat;

            if (routeModeChanged) captureVpn("before-switch-to-" + resolved.rootRouteMode());
            pendingReloadContext = new PendingReloadContext(
                    id, name, rawJson, resolved.json(), nextDns,
                    resolved.rootRouteMode(), resolved.systemGatewayEnabled(),
                    resolved.hotspotKernelNat(), resolved.allowIkev2(),
                    resolved.localSubnets());
            ReloadReport report;
            try {
                report = currentNetwork.reload(resolved.json(), forceVpnRebuild);
            } finally {
                pendingReloadContext = null;
            }
            saveActivePrefs(id, name, rawJson, nextSub,
                    subscriptionInstanceId == null ? "" : subscriptionInstanceId, nextDns);
            if (report.getMode() == ReloadReport.Mode.NO_CHANGE && androidHotOnly) {
                activeProfileName = name;
                activeDns = nextDns;
                hotspotKernelNat = resolved.hotspotKernelNat();
                activeConfigJson = resolved.json();
                activeAllowIkev2 = resolved.allowIkev2();
                if (rootRoutePlan != null) {
                    applyRootPlan(currentNetwork);
                }
                publish(readState(activeProfileId, activeProfileName, activeIp));
                startForeground(NOTIFICATION_ID, notification("已连接 · " + activeIp, true));
                publishReloadResult(true, "hot_reloaded", "热重载成功（未中断连接）：已更新本机配置");
                return;
            }
            publishReloadResult(true, report.getMode().name().toLowerCase(java.util.Locale.ROOT),
                    report.getMessage());
        } catch (Throwable error) {
            pendingReloadContext = null;
            publishReloadResult(false, "error", "重载失败：" + rootMessage(error));
        }
    }

    private boolean needsFullRestartForReload(ResolvedConfig resolved) throws Exception {
        if (tunActive != resolved.requiresTun()) return true;
        if (activeSubscription == null && activeConfigJson != null && !activeConfigJson.isBlank()) {
            JSONObject current = new JSONObject(activeConfigJson);
            JSONObject target = new JSONObject(resolved.json());
            boolean identityChanged = !current.optString("network_code")
                    .equals(target.optString("network_code"))
                    || !current.optString("device_id").equals(target.optString("device_id"));
            if (identityChanged && target.optString("ip").trim().isEmpty()) {
                // 动态 IP 场景下修改网络编号或设备 ID 可能分配到新的虚拟 IP，走完整重连更稳妥
                return true;
            }
        }
        return false;
    }

    private void saveActivePrefs(String id, String name, String rawJson, String subscription,
                                 String instanceId, VpnDnsSettings dns) {
        getSharedPreferences(ACTIVE_PREFS, MODE_PRIVATE).edit()
                .putString("id", id).putString("name", name).putString("json", rawJson)
                .putString("subscription", subscription == null ? "" : subscription)
                .putString("subscription_instance_id", instanceId == null ? "" : instanceId)
                .putBoolean("vpn_dns_enabled", dns.enabled)
                .putString("vpn_dns_servers", dns.customServers).apply();
    }

    private void publishReloadResult(boolean ok, String mode, String message) {
        Intent intent = new Intent(ACTION_RELOAD_RESULT)
                .setPackage(getPackageName())
                .putExtra("ok", ok)
                .putExtra("mode", mode)
                .putExtra("message", message == null ? "" : message);
        sendBroadcast(intent);
    }

    /**
     * 变更循环监听线程：Java 拥有这个阻塞监听，Rust 从不回调 Java。与 PC 端
     * cli/web 主循环一致，由 native 侧 RuntimeChangeManager 驱动：订阅连接
     * 与组网实例分离，运行期变更（含重建组网实例）都由管理器内部完成。
     */
    private void startRuntimeListener(VntNetwork expectedNetwork, long generation) {
        Thread listener = new Thread(
                () -> runRuntimeChangeLoop(expectedNetwork, generation), "vnt-runtime-listener");
        listener.setDaemon(true);
        listener.start();
    }

    private void runRuntimeChangeLoop(VntNetwork expectedNetwork, long generation) {
        try {
            while (!cancellationRequested && network == expectedNetwork
                    && generation == runtimeGeneration) {
                RuntimeEvent event = expectedNetwork.nextEvent();
                if (event.isInstanceStopped()) {
                    handleRuntimeLoopExit("组网实例已停止");
                    return;
                }
                RuntimeChange change = event.getChange();
                if (change == null) continue;
                Log.i("VNT", "运行期变更: " + change);
                if (!applyRuntimeChange(expectedNetwork, change)) return;
                Log.i("VNT", "运行期变更已应用");
            }
        } catch (Throwable error) {
            if (!cancellationRequested && network == expectedNetwork) {
                Log.w("VNT", "运行期变更循环失败: " + rootMessage(error));
                handleRuntimeLoopExit(rootMessage(error));
            }
        }
    }

    /**
     * 按快照自带标志应用一次运行期变更：需要新接口时先建立再携带 fd 应用，
     * 否则原地应用。返回 false 表示变更循环应结束（已按意外退出处理）。
     */
    private boolean applyRuntimeChange(VntNetwork expectedNetwork, RuntimeChange change) {
        boolean isReload = change.isReload();
        PendingReloadContext reloadCtx = isReload ? pendingReloadContext : null;
        boolean interfaceReplaced = false;
        try {
            if (expectedNetwork != network) return false;
            // 低于核心 MTU 下限的快照会被 native 拒绝：先本地拦截，避免白白重建接口
            Integer snapshotMtu = change.getMtu();
            if (snapshotMtu != null && snapshotMtu < MIN_MTU) {
                String message = "快照 MTU " + snapshotMtu + " 低于下限 " + MIN_MTU;
                if (isReload) {
                    expectedNetwork.abortPendingReload(message);
                    return true;
                }
                handleRuntimeLoopExit(message);
                return false;
            }
            String effectiveName = reloadCtx != null ? reloadCtx.profileName() : activeProfileName;
            String effectiveConfigJson = reloadCtx != null ? reloadCtx.resolvedConfigJson() : activeConfigJson;
            VpnDnsSettings effectiveDns = reloadCtx != null ? reloadCtx.dns() : activeDns;
            RootRouteMode effectiveRootMode = reloadCtx != null ? reloadCtx.rootRouteMode() : rootRouteMode;
            boolean effectiveSystemGateway = reloadCtx != null ? reloadCtx.systemGatewayEnabled() : systemGatewayEnabled;
            boolean effectiveKernelNat = reloadCtx != null ? reloadCtx.hotspotKernelNat() : hotspotKernelNat;
            List<String> effectiveLocalSubnets = reloadCtx != null ? reloadCtx.rootLocalSubnets() : rootLocalSubnets;

            RootRoutePlan before = rootRoutePlan;
            boolean previousSystemGateway = systemGatewayEnabled;
            boolean nextNeedsRootPlan = tunActive && (effectiveRootMode != RootRouteMode.MANUAL || effectiveSystemGateway);
            RootRoutePlan pending = nextNeedsRootPlan
                    ? RootRoutePlan.load(expectedNetwork, effectiveRootMode, effectiveSystemGateway,
                    effectiveLocalSubnets, true, false, effectiveKernelNat)
                    : null;
            boolean routePlanChanged = (before == null) != (pending == null)
                    || (pending != null && (vpnRoutePlan == null
                    || !pending.vpn().equals(vpnRoutePlan.vpn())
                    || !pending.overseasDns().equals(vpnRoutePlan.overseasDns())
                    || !Objects.equals(pending.tunDnsIp(), vpnRoutePlan.tunDnsIp())
                    || pending.blockIpv6() != vpnRoutePlan.blockIpv6()));
            boolean needsInterface = tunActive
                    && (change.isVpnRebuild() || change.isInstanceRebuild() || routePlanChanged);
            String nextCoreRoutes = VpnDiagnostics.summarize(change.getRoutes());
            NetworkDiagnostics.record("VPN change from=" + rootRouteMode + " to=" + effectiveRootMode
                    + " reload=" + isReload + " needsInterface=" + needsInterface
                    + " routePlanChanged=" + routePlanChanged + " coreRoutes=" + nextCoreRoutes);
            if (needsInterface) {
                // Arm or clear non-root Core DNS/direct-bypass handlers BEFORE establishVpnForChange()
                // so the new VPN interface never hits a stale handler or startup validation race.
                if (!effectiveSystemGateway) {
                    if (nextNeedsRootPlan) {
                        pending = RootRoutePlan.load(expectedNetwork, effectiveRootMode, false,
                                effectiveLocalSubnets, true, true, effectiveKernelNat);
                    } else if (before != null || previousSystemGateway) {
                        try {
                            RootRoutePlan.load(expectedNetwork, RootRouteMode.MANUAL, false,
                                    List.of(), false, true, hotspotKernelNat);
                        } catch (Exception error) {
                            Log.w("VNT", "预清理分流状态失败", error);
                        }
                    }
                }
                String cidr = change.getIp() != null ? change.getIp() : establishedCidr;
                int mtu = change.getMtu() != null ? change.getMtu() : configuredMtu(effectiveConfigJson);
                ParcelFileDescriptor replacement = establishVpnForChange(
                        effectiveName, effectiveConfigJson, effectiveDns, effectiveRootMode,
                        cidr, mtu, change.getRoutes(), pending);
                if (replacement == null) throw new IllegalStateException("Android 未能重建 VPN 接口");
                interfaceReplaced = true;
                int fd = replacement.detachFd();
                ChangeApplyResult result = expectedNetwork.applyRuntimeChange(fd);
                if (result.isApplied()) {
                    establishedCidr = cidr;
                    coreRoutes = nextCoreRoutes;
                    commitReloadContext(reloadCtx);
                    commitRuntimeChangeApplied(expectedNetwork, cidr, nextNeedsRootPlan,
                            before != null || previousSystemGateway);
                    return true;
                }
                if (isReload && result.isFailed()) {
                    handleRuntimeLoopExit(result.getError());
                    return false;
                }
                handleRuntimeLoopExit("携带新接口后仍未应用：" + result);
                return false;
            }
            ChangeApplyResult result = expectedNetwork.applyRuntimeChange();
            if (result.isApplied()) {
                coreRoutes = nextCoreRoutes;
                commitReloadContext(reloadCtx);
                applyRootPlanTransition(expectedNetwork, nextNeedsRootPlan,
                        before != null || previousSystemGateway);
                captureVpn("runtime-no-fd");
                refreshRuntimeApi();
                publishRuntimeState();
                return true;
            }
            if (isReload && result.isFailed()) {
                if (!result.isInstanceAlive()) {
                    handleRuntimeLoopExit(result.getError());
                    return false;
                }
                return true;
            }
            if (tunActive && (result.isNeedFd() || result.isRebuild())) {
                // 未按 nextEvent 的标志重建接口：按快照参数补一次，携带 fd 应用
                String cidr = change.getIp() != null ? change.getIp() : establishedCidr;
                int mtu = change.getMtu() != null ? change.getMtu() : configuredMtu(effectiveConfigJson);
                ParcelFileDescriptor replacement = establishVpnForChange(
                        effectiveName, effectiveConfigJson, effectiveDns, effectiveRootMode,
                        cidr, mtu, change.getRoutes(), pending);
                if (replacement == null) throw new IllegalStateException("Android 未能重建 VPN 接口");
                interfaceReplaced = true;
                int fd = replacement.detachFd();
                ChangeApplyResult retry = expectedNetwork.applyRuntimeChange(fd);
                if (retry.isApplied()) {
                    establishedCidr = cidr;
                    coreRoutes = nextCoreRoutes;
                    commitReloadContext(reloadCtx);
                    commitRuntimeChangeApplied(expectedNetwork, cidr, nextNeedsRootPlan,
                            before != null || previousSystemGateway);
                    return true;
                }
                if (isReload && retry.isFailed()) {
                    handleRuntimeLoopExit(retry.getError());
                    return false;
                }
                handleRuntimeLoopExit("携带新接口后仍未应用：" + retry);
                return false;
            }
            handleRuntimeLoopExit("运行期变更未能应用：" + result);
            return false;
        } catch (Throwable error) {
            if (isReload && !interfaceReplaced) {
                expectedNetwork.abortPendingReload(rootMessage(error));
                return true;
            }
            handleRuntimeLoopExit(rootMessage(error));
            return false;
        }
    }

    private void commitReloadContext(PendingReloadContext reloadCtx) {
        if (reloadCtx == null) return;
        activeProfileName = reloadCtx.profileName();
        activeConfigJson = reloadCtx.resolvedConfigJson();
        activeDns = reloadCtx.dns();
        rootRouteMode = reloadCtx.rootRouteMode();
        systemGatewayEnabled = reloadCtx.systemGatewayEnabled();
        hotspotKernelNat = reloadCtx.hotspotKernelNat();
        activeAllowIkev2 = reloadCtx.allowIkev2();
        rootLocalSubnets = reloadCtx.rootLocalSubnets();
    }

    private void applyRootPlanTransition(VntNetwork expectedNetwork, boolean nextNeedsRootPlan,
                                         boolean hadRootState) throws Exception {
        if (nextNeedsRootPlan) {
            if (systemGatewayEnabled) {
                if (ipv6Guard == null) {
                    ipv6Guard = RootIpv6Guard.start();
                }
            } else {
                stopGatewayWatch();
                closeAdvancedGateway();
                SystemWifiGateway.disableQuietly();
                if (ipv6Guard != null) {
                    ipv6Guard.close();
                    ipv6Guard = null;
                }
            }
            applyRootPlan(expectedNetwork);
            if (systemGatewayEnabled || ipv6Guard != null) {
                startGatewayWatch();
            }
        } else if (hadRootState) {
            stopGatewayWatch();
            closeAdvancedGateway();
            SystemWifiGateway.disableQuietly();
            try {
                RootRoutePlan.load(expectedNetwork, RootRouteMode.MANUAL, false,
                        List.of(), false, true, hotspotKernelNat);
                NetworkDiagnostics.record("Core reset to MANUAL completed");
            } catch (Exception error) {
                NetworkDiagnostics.record("Core reset to MANUAL failed: " + error.getClass().getSimpleName());
                Log.w("VNT", "重置分流状态失败", error);
            }
            if (ipv6Guard != null) {
                ipv6Guard.close();
                ipv6Guard = null;
            }
            rootRoutePlan = null;
            vpnRoutePlan = null;
        }
    }

    /** 接口/实例重建后刷新对外状态：虚拟 IP、查询接口、通知。 */
    private void commitRuntimeChangeApplied(VntNetwork expectedNetwork, String cidr,
                                            boolean nextNeedsRootPlan, boolean hadRootState)
            throws Exception {
        if (cidr != null && !cidr.isBlank()) {
            String[] parts = cidr.split("/", 2);
            activeIp = parts[0];
            if (parts.length == 2) {
                try {
                    activePrefixLen = Integer.parseInt(parts[1]);
                } catch (NumberFormatException ignored) { }
            }
        }
        applyRootPlanTransition(expectedNetwork, nextNeedsRootPlan, hadRootState);
        captureVpn("runtime-new-fd");
        refreshRuntimeApi();
        publishRuntimeState();
    }

    /** 实例可能被内部重建，重新取查询接口（对应 cli 的 ipc.publish）。 */
    private void refreshRuntimeApi() {
        VntNetwork current = network;
        if (current == null) return;
        try {
            api = current.getApi();
            networkEvents.post(() -> scheduleUnderlayRefresh(false));
        } catch (Throwable error) {
            Log.w("VNT", "刷新查询接口失败: " + rootMessage(error));
        }
    }

    private void publishRuntimeState() {
        try {
            worker.execute(() -> {
                if (cancellationRequested) return;
                try {
                    publish(readState(activeProfileId, activeProfileName, activeIp));
                    startForeground(NOTIFICATION_ID, notification("已连接 · " + activeIp, true));
                } catch (Throwable error) {
                    Log.w("VNT", "刷新运行期变更后的状态失败: " + rootMessage(error));
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    /** 变更循环意外结束（实例自行停止或应用失败）：报告错误并停止服务。 */
    private void handleRuntimeLoopExit(String reason) {
        if (runtimeExitReported) return;
        runtimeExitReported = true;
        if (cancellationRequested) return;
        try {
            worker.execute(() -> {
                if (cancellationRequested) return;
                String profileId = activeProfileId;
                String profileName = activeProfileName;
                cleanupNative();
                clearActiveConnection();
                publish(new VntState(VntState.Status.ERROR, profileId, profileName, null,
                        "连接已中断：" + reason, false, null, null, null, null, null));
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private void refresh() {
        VntState current = state;
        if (!uiVisible || current.status != VntState.Status.RUNNING || api == null) return;
        try { publish(readState(current.profileId, current.profileName, current.ip)); }
        catch (Throwable ignored) { }
    }

    private ParcelFileDescriptor establishVpn(String name, JSONObject config, NetworkResult registered,
                                               RootRoutePlan plan)
            throws Exception {
        String ip = registered.getIp();
        int prefixLen = registered.getPrefixLen();
        Builder builder = new Builder()
                .setSession(sessionName(name, config))
                .setMtu(clampMtu(config.optInt("mtu", DEFAULT_MTU)))
                .addAddress(ip, prefixLen);
        builder.addDisallowedApplication(getPackageName());
        // 出栈网段只交给 Rust 核心公布/NAT，不写入 Android VpnService 路由表
        List<String> inbound = registered.hasRouteSnapshot() ? registered.getRoutes()
                : arrayStrings(config.optJSONArray("input"));
        List<VpnRouteSet.Route> vpnRoutes = plan == null ? rootRouteMode.routes(ip, prefixLen, inbound)
                : VpnRouteSet.rebuild(ip, prefixLen, plan.vpn());
        coreRoutes = VpnDiagnostics.summarize(inbound);
        rememberTunRoutes(vpnRoutes);
        boolean blockIpv6 = shouldBlockIpv6(plan, systemGatewayEnabled);
        configureBuilderPlatform(builder, blockIpv6);
        int excluded = applyVpnRoutes(builder, vpnRoutes, plan, rootRouteMode);
        List<String> requestedDns = configureDns(builder, ip, plan, rootRouteMode, activeDns);
        ParcelFileDescriptor established = builder.establish();
        if (established != null) {
            setUnderlyingNetworks(null);
            vpnRoutePlan = plan;
            vpnRequest = "source=cold mode=" + rootRouteMode + " ip=" + ip + "/" + prefixLen
                    + " mtu=" + clampMtu(config.optInt("mtu", DEFAULT_MTU)) + " blockIPv6=" + blockIpv6
                    + " excludedPrefixes=" + excluded + " DNS=" + requestedDns;
        }
        return established;
    }

    /** 按运行期快照参数重建 VPN 接口（完整入站路由以快照为准）。 */
    private ParcelFileDescriptor establishVpnForChange(String profileName, String configJson,
                                                        VpnDnsSettings dns, RootRouteMode routeMode,
                                                        String cidr, int mtu, List<String> routes,
                                                        RootRoutePlan plan)
            throws Exception {
        String[] parts = cidr.split("/", 2);
        String ip = parts[0];
        int prefixLen = parts.length == 2 ? Integer.parseInt(parts[1]) : 24;
        JSONObject config = configJson == null || configJson.isBlank()
                ? new JSONObject() : new JSONObject(configJson);
        Builder builder = new Builder()
                .setSession(sessionName(profileName, config))
                .setMtu(clampMtu(mtu))
                .addAddress(ip, prefixLen);
        builder.addDisallowedApplication(getPackageName());
        List<VpnRouteSet.Route> vpnRoutes = plan == null ? routeMode.routes(ip, prefixLen, routes)
                : VpnRouteSet.rebuild(ip, prefixLen, plan.vpn());
        rememberTunRoutes(vpnRoutes);
        boolean blockIpv6 = shouldBlockIpv6(plan, config.optBoolean("system_wifi_gateway", false));
        configureBuilderPlatform(builder, blockIpv6);
        int excluded = applyVpnRoutes(builder, vpnRoutes, plan, routeMode);
        List<String> requestedDns = configureDns(builder, ip, plan, routeMode, dns);
        ParcelFileDescriptor established = builder.establish();
        if (established != null) {
            setUnderlyingNetworks(null);
            vpnRoutePlan = plan;
            vpnRequest = "source=runtime mode=" + routeMode + " ip=" + ip + "/" + prefixLen
                    + " mtu=" + clampMtu(mtu) + " blockIPv6=" + blockIpv6
                    + " excludedPrefixes=" + excluded + " DNS=" + requestedDns;
        }
        return established;
    }

    private static boolean shouldBlockIpv6(RootRoutePlan plan, boolean hotspot) {
        return plan != null && plan.blockIpv6() && !hotspot;
    }

    private static void configureBuilderPlatform(Builder builder, boolean blockIpv6) {
        builder.allowFamily(OsConstants.AF_INET);
        if (!blockIpv6) {
            builder.allowFamily(OsConstants.AF_INET6);
        }
        builder.allowBypass();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false);
        }
    }

    /**
     * On Android 13+ (API 33+), default-gateway tunnel modes (Smart/Full) install a `0.0.0.0/0`
     * default route plus lightweight native `excludeRoute` (`RTN_THROW`) prefixes for private/local
     * ranges so `LinkProperties` keeps a valid IPv4 default route without Binder bloat.
     * Direct/LAN/Manual modes only add explicit tunnel routes so they never hijack `0.0.0.0/0`
     * or leave the default VPN network without DNS servers.
     */
    private static int applyVpnRoutes(Builder builder, List<VpnRouteSet.Route> vpnRoutes,
                                       RootRoutePlan plan, RootRouteMode routeMode) {
        if (plan != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && (routeMode == RootRouteMode.SMART || routeMode == RootRouteMode.FULL)) {
            addRoute(builder, "0.0.0.0", 0);
            List<VpnRouteSet.Route> exclusions = VpnRouteSet.androidExcludeRoutes(vpnRoutes);
            for (VpnRouteSet.Route excluded : exclusions) {
                excludeRoute(builder, excluded.address(), excluded.prefix());
            }
            return exclusions.size();
        }
        for (VpnRouteSet.Route route : vpnRoutes) {
            addRoute(builder, route.address(), route.prefix());
        }
        return 0;
    }

    /** Applied on initial establishment and every route/subscription driven rebuild. */
    private List<String> configureDns(Builder builder, String ip, RootRoutePlan plan,
                              RootRouteMode routeMode, VpnDnsSettings dns) {
        if (plan != null && plan.tunDnsIp() != null && !plan.tunDnsIp().isBlank()) {
            // The resolver lives inside Core. Keep its host route explicit even
            // when managed routing uses a default route and excluded prefixes.
            builder.addRoute(plan.tunDnsIp(), 32);
            builder.addDnsServer(plan.tunDnsIp());
            return List.of(plan.tunDnsIp());
        }
        if (routeMode == RootRouteMode.DIRECT || routeMode == RootRouteMode.LAN) return List.of();
        if (routeMode == RootRouteMode.SMART) {
            builder.addDnsServer(ip);
            return List.of(ip);
        }
        if (routeMode == RootRouteMode.FULL && plan != null) {
            for (String resolver : plan.overseasDns()) {
                builder.addRoute(resolver, 32);
                builder.addDnsServer(resolver);
            }
            return plan.overseasDns();
        }
        List<String> requested = new ArrayList<>();
        tunnelDns(routeMode, dns).apply(new VpnDnsSettings.Sink() {
            @Override public void addDnsServer(String server) { builder.addDnsServer(server); requested.add(server); }
            // Both TCP and UDP follow the same host route through the native TUN.
            @Override public void addRoute(String address, int prefix) { builder.addRoute(address, prefix); }
        });
        return requested;
    }

    private VpnDnsSettings tunnelDns() {
        return tunnelDns(rootRouteMode, activeDns);
    }

    private static VpnDnsSettings tunnelDns(RootRouteMode routeMode, VpnDnsSettings dns) {
        return routeMode == RootRouteMode.FULL && !dns.enabled
                ? VpnDnsSettings.DEFAULT : dns;
    }

    private RootRoutePlan loadRootPlan(VntNetwork current, boolean pending, boolean startDns)
            throws Exception {
        return RootRoutePlan.load(current, rootRouteMode, systemGatewayEnabled,
                rootLocalSubnets, pending, startDns, hotspotKernelNat);
    }

    private void applyRootPlan(VntNetwork current) throws Exception {
        rootRoutePlan = loadRootPlan(current, false, true);
        installSystemGateway();
    }

    /** VPN 接口会话名：配置的 tun_name 优先，否则 "VNT · 配置名"。 */
    private static String sessionName(String name, JSONObject config) {
        String session = config == null ? "" : config.optString("tun_name", "").trim();
        if (session.isEmpty()) session = "VNT · " + (name == null || name.isBlank() ? "VNT" : name);
        return session;
    }

    private static int configuredMtu(String configJson) {
        try {
            if (configJson != null && !configJson.isBlank()) {
                return new JSONObject(configJson).optInt("mtu", DEFAULT_MTU);
            }
        } catch (Exception ignored) { }
        return DEFAULT_MTU;
    }

    private static int clampMtu(int mtu) { return Math.max(MIN_MTU, Math.min(9000, mtu)); }

    private void startRefreshing() {
        if (!uiVisible || api == null || state.status != VntState.Status.RUNNING) return;
        if (refreshTask == null || refreshTask.isCancelled() || refreshTask.isDone()) {
            refreshTask = worker.scheduleWithFixedDelay(this::refresh, 3, 3, TimeUnit.SECONDS);
        }
    }

    private void stopRefreshing() {
        if (refreshTask != null) {
            refreshTask.cancel(false);
            refreshTask = null;
        }
        resetTrafficSamples();
    }

    private VntState readState(String id, String name, String ip) throws Exception {
        List<VntApi.ClientInfo> clients = withTrafficSpeeds(api.getClientList());
        List<VntApi.ServerInfo> servers = api.getServerList();
        List<VntApi.RouteInfo> routes = api.getRouteTable();
        VntApi.NatInfo nat = api.getNatInfo();
        VntApi.NetworkInfo network = api.getNetwork();
        List<String> tunnelListenAddresses = api.getTunnelListenAddresses();
        return new VntState(VntState.Status.RUNNING, id, name, ip,
                "", activeAllowIkev2, clients, servers, routes, nat, network, tunnelListenAddresses,
                activeLocalAddress());
    }

    private VntState.LocalAddress activeLocalAddress() {
        if (connectivity == null) return null;
        // The app is excluded from its own VPN, so its default network is the physical underlay.
        Network active = connectivity.getActiveNetwork();
        if (active == null) return null;
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(active);
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null;
        LinkProperties link = connectivity.getLinkProperties(active);
        if (link == null) return null;
        VntState.LocalAddress ipv6 = null;
        for (LinkAddress linkAddress : link.getLinkAddresses()) {
            java.net.InetAddress address = linkAddress.getAddress();
            if (address instanceof java.net.Inet4Address) {
                return new VntState.LocalAddress(address.getHostAddress(), linkAddress.getPrefixLength(), true);
            }
            if (ipv6 == null && !address.isLinkLocalAddress() && !address.isLoopbackAddress()) {
                ipv6 = new VntState.LocalAddress(address.getHostAddress(), linkAddress.getPrefixLength(), false);
            }
        }
        return ipv6;
    }

    private synchronized List<VntApi.ClientInfo> withTrafficSpeeds(List<VntApi.ClientInfo> clients) {
        long now = SystemClock.elapsedRealtime();
        long elapsed = trafficSampleTime == 0 ? 0 : now - trafficSampleTime;
        Map<String, VntApi.Traffic> nextSamples = new HashMap<>();
        List<VntApi.ClientInfo> result = new ArrayList<>(clients.size());
        for (VntApi.ClientInfo client : clients) {
            VntApi.Traffic traffic = client.traffic();
            VntApi.Traffic measured = null;
            if (traffic != null) {
                VntApi.Traffic previous = trafficSamples.get(client.ip());
                long txSpeed = previous == null || elapsed <= 0 ? 0 : bytesPerSecond(
                        traffic.txBytes(), previous.txBytes(), elapsed);
                long rxSpeed = previous == null || elapsed <= 0 ? 0 : bytesPerSecond(
                        traffic.rxBytes(), previous.rxBytes(), elapsed);
                measured = new VntApi.Traffic(
                        traffic.txBytes(), traffic.rxBytes(), txSpeed, rxSpeed);
                nextSamples.put(client.ip(), measured);
            }
            result.add(new VntApi.ClientInfo(
                    client.ip(), client.name(), client.version(), client.clientType(), client.online(), client.direct(),
                    client.routeProtocol(), client.routeMetric(), client.rtt(), client.keyEqual(),
                    client.loss(), measured, client.directEndpoint(), client.lanUdpCandidates(), client.lanProbe(),
                    client.relayNextHop()));
        }
        trafficSamples.clear();
        trafficSamples.putAll(nextSamples);
        trafficSampleTime = now;
        return result;
    }

    private static long bytesPerSecond(long current, long previous, long elapsedMillis) {
        long difference = Math.max(0, current - previous);
        return Math.round(difference * 1000d / elapsedMillis);
    }

    private synchronized void resetTrafficSamples() {
        trafficSamples.clear();
        trafficSampleTime = 0;
    }

    private void rememberTunRoutes(List<VpnRouteSet.Route> routes) {
        List<String> cidrs = new ArrayList<>();
        for (VpnRouteSet.Route route : routes) cidrs.add(route.cidr());
        gatewayTunCidrs = cidrs;
    }

    /**
     * tun 起来之后才知道接口名。表 201 只复制 VpnRouteSet；没有 0.0.0.0/0 就不加 default。
     * 热点网段从热点接口走，避免把局域网自己吸进隧道。
     */
    private synchronized void installSystemGateway() throws Exception {
        RootRoutePlan plan = rootRoutePlan;
        boolean advanced = plan != null && (systemGatewayEnabled || plan.needsSystemRules());
        if ((!systemGatewayEnabled && !advanced) || !tunActive) return;
        try {
            String tun = WifiSubnet.findOwnTun(activeIp);
            if (tun == null) {
                if (rootRouteMode != RootRouteMode.MANUAL) {
                    throw new IllegalStateException("系统级接管：未找到虚拟网卡 tun");
                }
                Log.w("VNT", "系统级接管：未找到虚拟网卡 tun");
                return;
            }
            int tunIndex = interfaceIndex(tun);
            JSONObject config = activeConfigJson == null || activeConfigJson.isBlank()
                    ? new JSONObject() : new JSONObject(activeConfigJson);
            List<WifiSubnet.LocalSubnet> hotspots = new ArrayList<>();
            if (systemGatewayEnabled) {
                for (WifiSubnet.LocalSubnet subnet : WifiSubnet.resolve(
                        WifiSubnet.readSelections(config), WifiSubnet.enumerate(this), true).matched()) {
                    if (subnet.kind() == WifiSubnet.Kind.HOTSPOT) hotspots.add(subnet);
                }
            }
            if (advanced) {
                List<Integer> hotspotIndices = new ArrayList<>(hotspots.size());
                for (WifiSubnet.LocalSubnet subnet : hotspots) {
                    hotspotIndices.add(interfaceIndex(subnet.name()));
                }
                GatewayPlan next = new GatewayPlan(tun, tunIndex, activeIp, List.copyOf(hotspots),
                        List.copyOf(hotspotIndices), plan);
                if (next.equals(installedGateway)) {
                    if (advancedGateway == null || !advancedGateway.isAlive()) {
                        throw new IllegalStateException("Android 分流规则进程已退出");
                    }
                    return;
                }
                closeAdvancedGateway();
                SystemWifiGateway.disableQuietly();
                gatewayFingerprint = null;
                String manualDns = rootRouteMode == RootRouteMode.MANUAL
                        ? SystemWifiGateway.coveredDns(tunnelDns().servers(), gatewayTunCidrs) : null;
                advancedGateway = RootIpv4Routes.install(tun, activeIp, hotspots, plan, rootRouteMode,
                        hotspotKernelNat, manualDns);
                installedGateway = next;
                return;
            }
            closeAdvancedGateway();
            List<String> tunCidrs = gatewayTunCidrs;
            String dns = null;
            try {
                if (rootRouteMode != RootRouteMode.DIRECT && rootRouteMode != RootRouteMode.LAN) {
                    List<String> servers = plan != null && rootRouteMode == RootRouteMode.FULL
                            ? plan.overseasDns() : tunnelDns().servers();
                    dns = SystemWifiGateway.coveredDns(servers, tunCidrs);
                }
            } catch (RuntimeException error) {
                Log.w("VNT", "热点 DNS 未改写：" + error.getMessage());
            }
            String fingerprint = tun + "#" + tunIndex + "\n" + tunCidrs + "\n" + hotspots + "\n" + dns;
            if (fingerprint.equals(gatewayFingerprint)) return;
            if (dns == null && activeDns.enabled && !hotspots.isEmpty()) {
                Log.i("VNT", "热点 DNS 未改写：VPN DNS 不在表 201 的路由里，仍由系统共享解析");
            }
            if (hotspots.isEmpty()) {
                Log.i("VNT", "系统级接管：当前没有热点接口，清除策略路由");
                SystemWifiGateway.disableQuietly();
                gatewayFingerprint = fingerprint;
                return;
            }
            SystemWifiGateway.apply(tun, hotspots, tunCidrs, dns);
            gatewayFingerprint = fingerprint;
        } catch (Exception error) {
            if (advanced || rootRouteMode != RootRouteMode.MANUAL) throw error;
            Log.w("VNT", "安装热点策略路由失败: " + error.getMessage());
        }
    }

    private static int interfaceIndex(String name) throws java.net.SocketException {
        java.net.NetworkInterface iface = java.net.NetworkInterface.getByName(name);
        return iface == null ? -1 : iface.getIndex();
    }

    private record GatewayPlan(String tun, int tunIndex, String ip, List<WifiSubnet.LocalSubnet> hotspots,
                               List<Integer> hotspotIndices, RootRoutePlan routes) {}

    private synchronized void closeAdvancedGateway() throws Exception {
        if (advancedGateway == null) return;
        RootAccess.Session previous = advancedGateway;
        advancedGateway = null;
        installedGateway = null;
        previous.close();
    }

    private void startGatewayWatch() {
        if (!tetherWatcherRegistered) {
            IntentFilter filter = new IntentFilter("android.net.conn.TETHER_STATE_CHANGED");
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(tetherWatcher, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(tetherWatcher, filter);
            }
            tetherWatcherRegistered = true;
        }
        if (gatewayWatch == null || gatewayWatch.isCancelled() || gatewayWatch.isDone()) {
            gatewayWatch = worker.scheduleWithFixedDelay(() -> {
                try {
                    if (ipv6Guard != null && !ipv6Guard.isAlive()) {
                        handleRuntimeLoopExit("IPv6 拦截进程已退出");
                        return;
                    }
                    installSystemGateway();
                } catch (Exception error) {
                    handleRuntimeLoopExit(rootMessage(error));
                }
            }, 3, 3, TimeUnit.SECONDS);
        }
    }

    private void stopGatewayWatch() {
        if (gatewayWatch != null) {
            gatewayWatch.cancel(false);
            gatewayWatch = null;
        }
        if (tetherWatcherRegistered) {
            try {
                unregisterReceiver(tetherWatcher);
            } catch (RuntimeException ignored) {
            }
            tetherWatcherRegistered = false;
        }
        gatewayFingerprint = null;
    }

    private void shutdown() {
        cleanupNative();
        clearActiveConnection();
        publish(VntState.stopped());
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void captureVpn(String phase) {
        RootRoutePlan plan = rootRoutePlan;
        String details = "hotspot=" + systemGatewayEnabled + " TUN=" + tunActive
                + "\nBuilder " + vpnRequest + "\nVPN prefixes " + VpnDiagnostics.summarize(gatewayTunCidrs)
                + "\nCore routes " + coreRoutes
                + "\nCore plan " + (plan == null ? "none" : "splitDns=" + plan.splitDns()
                + " tunDns=" + plan.tunDnsIp() + " dnsPort=" + plan.dnsPort()
                + " overseasDns=" + plan.overseasDns() + " blockIPv6=" + plan.blockIpv6());
        VpnDiagnostics.capture(this, phase, rootRouteMode, details);
    }

    private void cleanupNative() {
        if (tunActive) captureVpn("stop-requested");
        stopGatewayWatch();
        systemGatewayEnabled = false;
        gatewayFingerprint = null;
        gatewayTunCidrs = Collections.emptyList();
        try {
            closeAdvancedGateway();
        } catch (Exception error) {
            Log.w("VNT", "清除 Android 分流规则失败", error);
        }
        SystemWifiGateway.disableQuietly();
        stopCurrentInstance();
        if (ipv6Guard != null) {
            ipv6Guard.close();
            ipv6Guard = null;
        }
        rootRouteMode = RootRouteMode.MANUAL;
        rootRoutePlan = null;
        vpnRoutePlan = null;
        rootLocalSubnets = List.of();
        try { VntManager.destroy(); } catch (Throwable ignored) { }
        activeProfileId = null;
        activeProfileName = null;
        activeDns = VpnDnsSettings.DEFAULT;
        activeConfigJson = null;
        activeAllowIkev2 = false;
        activeSubscription = null;
        activeSubscriptionRemoteJson = null;
        subscriptionInstanceId = null;
        pendingReloadContext = null;
        runtimeExitReported = false;
    }

    private void stopCurrentInstance() {
        stopRefreshing();
        api = null;
        establishedCidr = null;
        tunActive = false;
        if (network != null) {
            try { network.stop(); } catch (Throwable ignored) { }
            network = null;
        }
        activeIp = null;
        activePrefixLen = 0;
        activeVirtualIpv6 = null;
        activeVirtualIpv6PrefixLen = 96;
    }

    private void publish(VntState next) {
        NetworkDiagnostics.observe(next);
        state = next;
        sendBroadcast(new Intent(ACTION_STATE).setPackage(getPackageName()));
    }

    private void clearActiveConnection() {
        getSharedPreferences(ACTIVE_PREFS, MODE_PRIVATE).edit().clear().apply();
    }

    private Notification notification(String text, boolean connected) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pendingOpen = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pendingStop = PendingIntent.getService(this, 1,
                new Intent(this, VntVpnService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_vnt)
                .setColor(0xFF3167A3)
                .setContentTitle(connected ? "VNT 虚拟网络已连接" : "VNT 正在启动")
                .setContentText(text)
                .setContentIntent(pendingOpen)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(0, "停止", pendingStop)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "VNT 连接状态",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("保持 VNT 虚拟网络在后台运行");
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    private static void addRoute(Builder builder, String address, int prefix) {
        if (prefix < 0 || prefix > 32) throw new IllegalArgumentException("无效路由前缀：" + prefix);
        builder.addRoute(address, prefix);
    }

    private static void excludeRoute(Builder builder, String address, int prefix) {
        if (prefix < 0 || prefix > 32) throw new IllegalArgumentException("无效排除路由前缀：" + prefix);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        try {
            InetAddress inetAddress = InetAddress.getByAddress(VpnRouteSet.ipv4Bytes(address));
            if (inetAddress.isLoopbackAddress()) return;
            builder.excludeRoute(new IpPrefix(inetAddress, prefix));
        } catch (UnknownHostException error) {
            throw new IllegalArgumentException("无效排除路由地址：" + address, error);
        }
    }

    private static List<String> arrayStrings(JSONArray array) {
        if (array == null) return Collections.emptyList();
        List<String> result = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i).trim();
            if (!value.isEmpty()) result.add(value);
        }
        return result;
    }

    private static String rootMessage(Throwable error) {
        Throwable cursor = error;
        while (cursor.getCause() != null) cursor = cursor.getCause();
        String message = cursor.getMessage();
        return message == null || message.isBlank() ? cursor.getClass().getSimpleName() : message;
    }

    @Override public void onRevoke() { shutdown(); }

    @Override public void onDestroy() {
        stopWatchingUnderlay();
        cleanupNative();
        if (instance.get() == this) instance.clear();
        if (worker != null) worker.shutdownNow();
        super.onDestroy();
    }
}
