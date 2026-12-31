package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/** LAN detection helpers: exchange private IPv4 addresses during pairing and compare /24 subnets. */
public final class LanUtil {
    private LanUtil() {}

    public static List<String> localIPv4() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    if (!a.isSiteLocalAddress() && !a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip != null && !out.contains(ip)) out.add(ip);
                }
            }
        } catch (Exception e) { }
        return out;
    }

    public static boolean overlaps(Collection<String> a, Collection<String> b) {
        if (a == null || b == null) return false;
        for (String x : a) for (String y : b) if (sameSubnet24(x, y)) return true;
        return false;
    }

    public static boolean sameSubnet24(String x, String y) {
        if (x == null || y == null) return false;
        String[] p = x.split("\\.");
        String[] q = y.split("\\.");
        if (p.length != 4 || q.length != 4) return false;
        return p[0].equals(q[0]) && p[1].equals(q[1]) && p[2].equals(q[2]);
    }

    public static JsonArray toJson(Collection<String> ips) {
        JsonArray arr = new JsonArray();
        if (ips != null) for (String ip : ips) arr.add(ip);
        return arr;
    }

    public static List<String> fromJson(JsonArray arr) {
        if (arr == null) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (JsonElement e : arr) { try { if (e != null && e.isJsonPrimitive()) out.add(e.getAsString()); } catch (Exception ex) { } }
        return out;
    }
}