package com.hippo.webtran;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * NsdManager 注册本机服务（_hippowebtran._tcp），TXT name=昵称。
 * 同时缓存浏览到的其他设备：ip → {name, port}。
 * 全部用命名内部类：R8 8.2 对匿名类有 NPE bug。
 */
public class NsdRegister {

    public static class Device {
        public String name, ip;
        public int port;
        public Device(String n, String i, int p) { name = n; ip = i; port = p; }
    }

    public static final Map<String, Device> devices = new ConcurrentHashMap<>();

    public static void register(Context ctx) {
        NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        NsdServiceInfo si = new NsdServiceInfo();
        si.setServiceName(Net.myName);
        si.setServiceType("_hippowebtran._tcp.");
        si.setPort(ReceiverServer.PORT);
        try {
            si.setAttribute("name", Net.myName);
        } catch (Exception ignored) { }
        nsd.registerService(si, NsdManager.PROTOCOL_DNS_SD, new RegCb());

        nsd.discoverServices("_hippowebtran._tcp.", NsdManager.PROTOCOL_DNS_SD, new DiscoCb(nsd));
    }

    static class RegCb implements NsdManager.RegistrationListener {
        @Override public void onServiceRegistered(NsdServiceInfo i) { }
        @Override public void onRegistrationFailed(NsdServiceInfo i, int c) { }
        @Override public void onServiceUnregistered(NsdServiceInfo i) { }
        @Override public void onUnregistrationFailed(NsdServiceInfo i, int c) { }
    }

    static class DiscoCb implements NsdManager.DiscoveryListener {
        private final NsdManager nsd;
        DiscoCb(NsdManager n) { nsd = n; }

        @Override public void onStartDiscoveryFailed(String t, int c) { }
        @Override public void onStopDiscoveryFailed(String t, int c) { }
        @Override public void onDiscoveryStarted(String t) { }
        @Override public void onDiscoveryStopped(String t) { }
        @Override public void onServiceLost(NsdServiceInfo info) { }

        @Override
        public void onServiceFound(NsdServiceInfo info) {
            nsd.resolveService(info, new ResolveCb());
        }
    }

    static class ResolveCb implements NsdManager.ResolveListener {
        @Override public void onResolveFailed(NsdServiceInfo i, int c) { }
        @Override
        public void onServiceResolved(NsdServiceInfo i) {
            String ip = i.getHost() != null ? i.getHost().getHostAddress() : null;
            String name = i.getServiceName();
            String txt = i.getAttributes() != null && i.getAttributes().get("name") != null
                    ? new String(i.getAttributes().get("name")) : name;
            if (ip != null) devices.put(ip, new Device(txt, ip, i.getPort()));
        }
    }
}
