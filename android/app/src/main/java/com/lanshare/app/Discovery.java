package com.lanshare.app;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 通过 UDP 广播自动发现同一局域网内运行中的电脑端服务。
 *
 * 电脑端在 HTTP 端口上同时监听 UDP：收到 "LANSHARE-DISCOVER/1" 后
 * 回一段 JSON（含它自己判断出的、与请求方同网段的访问地址）。
 * 因此更换网络、IP 变化都不影响发现结果。
 */
final class Discovery {

    private static final String MAGIC = "LANSHARE-DISCOVER/1";
    private static final int PORT_MIN = 8080;
    private static final int PORT_MAX = 8090;

    private Discovery() {
    }

    /** 广播探测，返回可用地址（如 http://192.168.1.12:8080），失败返回 null。 */
    static String find(long timeoutMs) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);

            byte[] probe = MAGIC.getBytes(StandardCharsets.UTF_8);
            List<InetAddress> targets = broadcastTargets();

            long deadline = System.currentTimeMillis() + timeoutMs;
            long nextProbe = 0L;
            byte[] buf = new byte[4096];

            while (System.currentTimeMillis() < deadline) {
                long now = System.currentTimeMillis();
                if (now >= nextProbe) {
                    for (InetAddress addr : targets) {
                        for (int port = PORT_MIN; port <= PORT_MAX; port++) {
                            try {
                                socket.send(new DatagramPacket(probe, probe.length, addr, port));
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    nextProbe = now + 700;
                }

                long slice = Math.min(300L, deadline - System.currentTimeMillis());
                if (slice <= 0) break;
                socket.setSoTimeout((int) Math.max(slice, 50L));
                try {
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    socket.receive(resp);
                    String body = new String(resp.getData(), 0, resp.getLength(), StandardCharsets.UTF_8);
                    JSONObject o = new JSONObject(body);
                    if (!"lanshare".equals(o.optString("app"))) continue;
                    String url = o.optString("url", "");
                    if (url.startsWith("http://")) return url;
                } catch (SocketTimeoutException ignored) {
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (socket != null) socket.close();
        }
        return null;
    }

    /** 上次用过的地址是否仍然可用（同一网络下通常 1 秒内返回）。 */
    static boolean reachable(String url, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            conn = (HttpURLConnection) new URL(base + "/api/info").openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static List<InetAddress> broadcastTargets() {
        Set<InetAddress> out = new LinkedHashSet<>();
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getBroadcast() != null) out.add(ia.getBroadcast());
                }
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(out);
    }
}
