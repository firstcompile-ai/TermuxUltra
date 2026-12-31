package com.termux.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.system.Os;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileOutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Keeps $PREFIX/etc/resolv.conf synchronized with Android's active ConnectivityManager DNS servers
 * (plus reliable public fallbacks) so Go/cgo CLI binaries never stall on Android's missing /etc/resolv.conf.
 * Also ensures $PREFIX/etc/hosts exists and validates $PREFIX/etc/tls/cert.pem.
 */
final class TermuxNetworkHelper {

    private static final String LOG_TAG = "TermuxNetworkHelper";
    private static boolean sCallbackRegistered = false;

    private static final String[] FALLBACK_DNS = new String[] {
        "8.8.8.8",
        "1.1.1.1",
        "8.8.4.4",
        "1.0.0.1"
    };

    private TermuxNetworkHelper() {}

    static synchronized void registerNetworkCallback(Context context) {
        if (sCallbackRegistered || context == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            final Context appContext = context.getApplicationContext();
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;

            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    syncResolvConf(appContext);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    syncResolvConfFromLinkProperties(linkProperties);
                }
            };

            NetworkRequest req = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
            cm.registerNetworkCallback(req, cb);
            sCallbackRegistered = true;
            Logger.logDebug(LOG_TAG, "Registered ConnectivityManager DNS sync callback");
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "Could not register network callback: " + e.getMessage());
        }
    }

    static void syncResolvConf(Context context) {
        LinkProperties lp = null;
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network active = cm.getActiveNetwork();
                    if (active != null) {
                        lp = cm.getLinkProperties(active);
                    }
                }
            } catch (Exception e) {
                Logger.logWarn(LOG_TAG, "Failed to query active network DNS: " + e.getMessage());
            }
        }
        syncResolvConfFromLinkProperties(lp);
    }

    static void syncResolvConfFromLinkProperties(LinkProperties lp) {
        try {
            File etcDir = new File(TermuxConstants.TERMUX_ETC_PREFIX_DIR_PATH);
            if (!etcDir.exists() && !etcDir.mkdirs()) {
                return;
            }

            List<String> ipv4Dns = new ArrayList<>();
            List<String> ipv6Dns = new ArrayList<>();
            if (lp != null) {
                for (InetAddress addr : lp.getDnsServers()) {
                    if (addr == null || addr.isLoopbackAddress() || addr.isAnyLocalAddress()) continue;
                    String host = addr.getHostAddress();
                    if (host == null || host.isEmpty()) continue;
                    // Strip IPv6 zone suffix (e.g. %wlan0) if present
                    int zoneIdx = host.indexOf('%');
                    if (zoneIdx > 0) host = host.substring(0, zoneIdx);
                    if (addr instanceof Inet4Address) {
                        ipv4Dns.add(host);
                    } else if (addr instanceof Inet6Address) {
                        ipv6Dns.add(host);
                    }
                }
            }

            Set<String> servers = new LinkedHashSet<>();
            // Prioritize IPv4 nameservers first to prevent mobile NAT IPv6 DNS stalls
            servers.addAll(ipv4Dns);
            for (String fb : FALLBACK_DNS) {
                servers.add(fb);
            }
            // Keep up to 2 IPv6 DNS entries at the end if active
            int v6Count = 0;
            for (String v6 : ipv6Dns) {
                if (v6Count >= 2) break;
                servers.add(v6);
                v6Count++;
            }

            StringBuilder sb = new StringBuilder();
            sb.append("# Managed by Termux Ultra (synced from Android ConnectivityManager)\n");
            sb.append("options timeout:2 attempts:2\n");
            for (String ns : servers) {
                sb.append("nameserver ").append(ns).append('\n');
            }

            File resolvFile = new File(etcDir, "resolv.conf");
            File tmpFile = new File(etcDir, ".resolv.conf.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(tmpFile.getAbsolutePath(), 0644);
            if (!tmpFile.renameTo(resolvFile)) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                try (FileOutputStream fos = new FileOutputStream(resolvFile)) {
                    fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                }
                //noinspection OctalInteger
                Os.chmod(resolvFile.getAbsolutePath(), 0644);
            }

            // Ensure valid etc/hosts exists for proot bind-mount
            File hostsFile = new File(etcDir, "hosts");
            if (!hostsFile.exists()) {
                try (FileOutputStream fos = new FileOutputStream(hostsFile)) {
                    fos.write("127.0.0.1 localhost\n::1 ip6-localhost\n".getBytes(StandardCharsets.UTF_8));
                }
                //noinspection OctalInteger
                Os.chmod(hostsFile.getAbsolutePath(), 0644);
            }

            // Ensure cert.pem warning is logged if missing
            File certFile = new File(etcDir, "tls/cert.pem");
            if (!certFile.isFile() || certFile.length() == 0) {
                Logger.logWarn(LOG_TAG, "TLS CA bundle missing or empty at " + certFile.getAbsolutePath());
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to sync resolv.conf: " + e.getMessage());
        }
    }
}
