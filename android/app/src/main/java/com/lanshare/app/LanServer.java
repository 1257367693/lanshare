package com.lanshare.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 内置传输服务端（纯 Java，无 Android 依赖，可与桌面端 server.py 互换）。
 *
 * 这样安卓设备可以直接当主机：另一台手机/电脑连上它的地址即可互传，
 * 不需要中间有一台电脑。
 */
public class LanServer {

    /** 静态资源来源：安卓端读 APK assets，桌面端读本地目录。 */
    public interface Source {
        InputStream open(String path) throws IOException;
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int BUF = 1 << 20;
    private static final int MIN_CHUNK = 2 << 20;
    private static final int MAX_CHUNK = 24 << 20;
    private static final int CHUNKS_PER_FILE = 16;
    private static final int MAX_CHUNK_BODY = 32 << 20;
    static final String DISCOVER_MAGIC = "LANSHARE-DISCOVER";
    private static final String INDEX = "_index.lines";

    // ---------------------------------------------------------------- 数据结构

    static final class Entry {
        String id;
        String name;
        String stored;
        long size;
        long time;
        String uploader;
        String mime;

        String toJson() {
            return Json.obj("id", id, "name", name, "size", size, "time", time,
                    "uploader", uploader, "mime", mime);
        }

        String toLine() {
            return toJson();
        }
    }

    static final class Pending {
        String name;
        long size;
        int chunk;
        int total;
        File part;
        String uploader;
        final boolean[] received;
        final AtomicInteger count = new AtomicInteger();

        Pending(int total) {
            this.received = new boolean[Math.max(total, 0)];
        }
    }

    private static final class Sse {
        final OutputStream out;
        final String device;
        final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<String>(256);

        Sse(OutputStream out, String device) {
            this.out = out;
            this.device = device;
        }
    }

    private static final class Req {
        String method;
        String path;
        String query;
        final Map<String, String> headers = new HashMap<String, String>();
        InputStream in;
        Socket socket;
        boolean keepAlive = true;
        long contentLength;
    }

    // ---------------------------------------------------------------- 字段

    private final File root;
    private final Source source;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Map<String, Entry> files = Collections.synchronizedMap(new LinkedHashMap<String, Entry>());
    private final Map<String, Pending> pending = new ConcurrentHashMap<String, Pending>();
    private final List<Sse> clients = new CopyOnWriteArrayList<Sse>();
    private final long started = System.currentTimeMillis();

    private ServerSocket tcp;
    private DatagramSocket udp;
    private volatile boolean running;
    private volatile List<String> urls = new ArrayList<String>();
    private int port;

    public LanServer(File storageRoot, Source source) {
        this.root = storageRoot;
        this.source = source;
        this.root.mkdirs();
        load();
        sweep();
    }

    // ---------------------------------------------------------------- 生命周期

    public synchronized void start() throws IOException {
        if (running) return;
        IOException last = null;
        for (int p = 8080; p < 8095; p++) {
            try {
                tcp = new ServerSocket();
                tcp.setReuseAddress(true);
                tcp.bind(new InetSocketAddress(p), 128);
                port = p;
                break;
            } catch (IOException e) {
                last = e;
            }
        }
        if (tcp == null) throw last != null ? last : new IOException("无法绑定端口");

        running = true;
        refreshUrls(true);

        pool.execute(new Runnable() {
            public void run() {
                acceptLoop();
            }
        });
        pool.execute(new Runnable() {
            public void run() {
                discoveryLoop();
            }
        });
        pool.execute(new Runnable() {
            public void run() {
                netWatcher();
            }
        });
    }

    public synchronized void stop() {
        running = false;
        try {
            if (tcp != null) tcp.close();
        } catch (IOException ignored) {
        }
        if (udp != null) udp.close();
        tcp = null;
        udp = null;
        pool.shutdownNow();
    }

    public int getPort() {
        return port;
    }

    public List<String> getUrls() {
        return new ArrayList<String>(urls);
    }

    public String getPrimaryUrl() {
        List<String> u = urls;
        return u.isEmpty() ? "http://127.0.0.1:" + port : u.get(0);
    }

    public int fileCount() {
        return files.size();
    }

    // ---------------------------------------------------------------- 网络侦测

    static List<String> localIps() {
        List<String> out = new ArrayList<String>();
        try {
            List<NetworkInterface> nics = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nic : nics) {
                if (!nic.isUp() || nic.isLoopback()) continue;
                for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip.startsWith("198.18.") || ip.startsWith("169.254.")) continue;
                    if (!out.contains(ip)) out.add(ip);
                }
            }
        } catch (Exception ignored) {
        }
        final String primary = primaryIp();
        if (primary != null && !out.contains(primary)) out.add(0, primary);
        Collections.sort(out, new Comparator<String>() {
            public int compare(String a, String b) {
                int ra = a.equals(primary) ? 0 : (a.startsWith("192.168.") ? 1 : (a.startsWith("10.") ? 2 : 3));
                int rb = b.equals(primary) ? 0 : (b.startsWith("192.168.") ? 1 : (b.startsWith("10.") ? 2 : 3));
                return ra != rb ? ra - rb : a.compareTo(b);
            }
        });
        return out;
    }

    private static String primaryIp() {
        for (String target : new String[]{"223.5.5.5", "8.8.8.8", "114.114.114.114"}) {
            DatagramSocket s = null;
            try {
                s = new DatagramSocket();
                s.connect(InetAddress.getByName(target), 80);
                InetAddress a = s.getLocalAddress();
                if (a instanceof Inet4Address && usable(a.getHostAddress())) {
                    return a.getHostAddress();
                }
            } catch (Exception ignored) {
            } finally {
                if (s != null) s.close();
            }
        }
        return null;
    }

    /** 排除回环、链路本地与虚拟网卡（198.18.x 常见于代理/VPN 软件）。 */
    private static boolean usable(String ip) {
        return ip != null && !ip.startsWith("127.") && !ip.startsWith("169.254.") && !ip.startsWith("198.18.");
    }

    private void refreshUrls(boolean first) {
        List<String> next = new ArrayList<String>();
        for (String ip : localIps()) next.add("http://" + ip + ":" + port);
        boolean changed = !next.equals(urls);
        urls = next;
        if (changed && !first) {
            broadcast(Json.obj("type", "net", "urls", Json.raw(Json.arr(next.toArray(new String[0])))));
        }
    }

    private void netWatcher() {
        while (running) {
            try {
                refreshUrls(false);
            } catch (Exception ignored) {
            }
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** 回应 UDP 广播探测，APP 端据此自动发现主机，无需扫码或手输地址。 */
    private void discoveryLoop() {
        try {
            udp = new DatagramSocket(null);
            udp.setReuseAddress(true);
            udp.bind(new InetSocketAddress(port));
            udp.setBroadcast(true);
        } catch (Exception e) {
            return;
        }
        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                udp.setSoTimeout(1000);
                udp.receive(pkt);
                String text = new String(pkt.getData(), 0, pkt.getLength(), UTF8);
                if (!text.startsWith(DISCOVER_MAGIC)) continue;

                String localIp = "";
                DatagramSocket probe = null;
                try {
                    probe = new DatagramSocket();
                    probe.connect(pkt.getAddress(), pkt.getPort());
                    InetAddress a = probe.getLocalAddress();
                    if (a != null && !a.isLoopbackAddress()) localIp = a.getHostAddress();
                } catch (Exception ignored) {
                } finally {
                    if (probe != null) probe.close();
                }
                if (localIp.isEmpty() && !urls.isEmpty()) {
                    localIp = urls.get(0).replace("http://", "").split(":")[0];
                }
                String payload = Json.obj(
                        "app", "lanshare",
                        "name", deviceName(),
                        "port", port,
                        "ip", localIp,
                        "url", localIp.isEmpty() ? "" : "http://" + localIp + ":" + port,
                        "urls", Json.raw(Json.arr(urls.toArray(new String[0]))));
                byte[] out = payload.getBytes(UTF8);
                udp.send(new DatagramPacket(out, out.length, pkt.getAddress(), pkt.getPort()));
            } catch (Exception ignored) {
            }
        }
    }

    private static String deviceName() {
        String n = System.getProperty("lanshare.name");
        if (n != null && n.length() > 0) return n;
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "Android";
        }
    }

    // ---------------------------------------------------------------- 索引

    private void load() {
        File f = new File(root, INDEX);
        if (!f.isFile()) return;
        try {
            byte[] raw = readAll(new FileInputStream(f));
            for (String line : new String(raw, UTF8).split("\n")) {
                line = line.trim();
                if (line.startsWith("{")) {
                    Map<String, String> m = Json.parse(line);
                    Entry e = new Entry();
                    e.id = m.get("id");
                    e.name = m.get("name");
                    e.stored = m.get("id") + "__" + m.get("name");
                    if (m.get("stored") != null) e.stored = m.get("stored");
                    e.size = parseLong(m.get("size"));
                    e.time = parseLong(m.get("time"));
                    e.uploader = m.get("uploader");
                    e.mime = m.get("mime");
                    if (e.id == null || e.name == null) continue;
                    File data = new File(root, e.stored);
                    if (data.isFile()) files.put(e.id, e);
                }
            }
        } catch (Exception ignored) {
        }
        if (files.isEmpty()) {
            File[] all = root.listFiles();
            if (all != null) {
                for (File f2 : all) {
                    String n = f2.getName();
                    if (!f2.isFile() || n.startsWith("_")) continue;
                    int idx = n.indexOf("__");
                    if (idx <= 0) continue;
                    Entry e = new Entry();
                    e.id = n.substring(0, idx);
                    e.name = n.substring(idx + 2);
                    e.stored = n;
                    e.size = f2.length();
                    e.time = f2.lastModified() / 1000L;
                    e.uploader = "";
                    e.mime = mimeOf(e.name);
                    files.put(e.id, e);
                }
            }
        }
    }

    private void persist() {
        StringBuilder sb = new StringBuilder();
        synchronized (files) {
            for (Entry e : files.values()) sb.append(e.toLine()).append('\n');
        }
        File tmp = new File(root, INDEX + ".tmp");
        try {
            FileOutputStream fo = new FileOutputStream(tmp);
            fo.write(sb.toString().getBytes(UTF8));
            fo.close();
            File dst = new File(root, INDEX);
            if (!tmp.renameTo(dst)) {
                byte[] data = readAll(new FileInputStream(tmp));
                FileOutputStream d = new FileOutputStream(dst);
                d.write(data);
                d.close();
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private void sweep() {
        File[] all = root.listFiles();
        if (all == null) return;
        long cutoff = System.currentTimeMillis() - 12L * 3600 * 1000;
        for (File f : all) {
            if (f.getName().endsWith(".part") && f.lastModified() < cutoff) {
                f.delete();
            }
        }
    }

    // ---------------------------------------------------------------- 广播

    private void broadcast(String json) {
        for (Sse c : clients) {
            if (!c.queue.offer(json)) {
                c.queue.poll();
                c.queue.offer(json);
            }
        }
    }

    private String presenceEvent() {
        List<String> names = new ArrayList<String>();
        for (Sse c : clients) {
            if (c.device != null && c.device.length() > 0 && !names.contains(c.device)) names.add(c.device);
        }
        return Json.obj("type", "presence", "devices", Json.raw(Json.arr(names.toArray(new String[0]))));
    }

    // ---------------------------------------------------------------- 连接处理

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = tcp.accept();
                pool.execute(new Runnable() {
                    public void run() {
                        serve(s);
                    }
                });
            } catch (IOException e) {
                if (!running) return;
            }
        }
    }

    private void serve(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
            while (running) {
                String line = readLine(in);
                if (line == null) break;
                if (line.isEmpty()) continue;
                String[] parts = line.split(" ");
                if (parts.length < 2) break;

                Req r = new Req();
                r.method = parts[0].toUpperCase(Locale.US);
                String target = parts[1];
                String hl;
                while ((hl = readLine(in)) != null && !hl.isEmpty()) {
                    int i = hl.indexOf(':');
                    if (i > 0) r.headers.put(hl.substring(0, i).trim().toLowerCase(Locale.US), hl.substring(i + 1).trim());
                }
                int qi = target.indexOf('?');
                if (qi >= 0) {
                    r.path = target.substring(0, qi);
                    r.query = target.substring(qi + 1);
                } else {
                    r.path = target;
                    r.query = "";
                }
                try {
                    r.path = URLDecoder.decode(r.path, "UTF-8");
                } catch (Exception ignored) {
                }
                String cl = r.headers.get("content-length");
                r.contentLength = cl == null ? 0 : parseLong(cl);
                r.in = in;
                r.socket = socket;
                String conn = r.headers.get("connection");
                r.keepAlive = conn == null || !"close".equalsIgnoreCase(conn);

                if (!dispatch(r, out)) break;
                out.flush();
                drain(r);
                if (!r.keepAlive) break;
            }
        } catch (Exception ignored) {
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** @return false 表示需要关闭连接（SSE 或出错） */
    private boolean dispatch(Req r, OutputStream out) throws IOException {
        String p = r.path;
        if ("GET".equals(r.method) || "HEAD".equals(r.method)) {
            boolean head = "HEAD".equals(r.method);
            if ("/api/files".equals(p)) {
                sendJson(out, 200, Json.obj("files", Json.raw(listingJson())), head);
                return true;
            }
            if ("/api/info".equals(p)) {
                List<String> u = urls;
                sendJson(out, 200, Json.obj(
                        "urls", Json.raw(Json.arr(u.toArray(new String[0]))),
                        "primary", getPrimaryUrl(),
                        "port", port,
                        "uptime", (System.currentTimeMillis() - started) / 1000,
                        "count", files.size()), head);
                return true;
            }
            if ("/api/qr".equals(p)) {
                String target = param(r.query, "u");
                if (target == null || !target.matches("^https?://[A-Za-z0-9\\-._~:/%?#\\[\\]@!$&'()*+,;=]+$") || target.length() > 100) {
                    sendJson(out, 400, Json.obj("error", "地址参数不合法"), head);
                    return true;
                }
                try {
                    byte[] svg = Qr.toSvg(target, 6, 3).getBytes(UTF8);
                    sendBytes(out, 200, "image/svg+xml; charset=utf-8", svg, head);
                } catch (IllegalArgumentException e) {
                    sendJson(out, 400, Json.obj("error", e.getMessage()), head);
                }
                return true;
            }
            if ("/api/events".equals(p)) {
                serveSse(r, out);
                return false;
            }
            if (p.startsWith("/dl/")) {
                serveDownload(r, out, URLDecoder.decode(p.substring(4), "UTF-8"), head);
                return true;
            }
            serveStatic(r, out, head);
            return true;
        }
        if ("POST".equals(r.method)) {
            if ("/api/upload/init".equals(p)) {
                uploadInit(r, out);
                return true;
            }
            if (p.matches("^/api/upload/[0-9a-f]+/complete$")) {
                uploadComplete(r, out, p.split("/")[3]);
                return true;
            }
            if (p.matches("^/api/upload/[0-9a-f]+/abort$")) {
                String id = p.split("/")[3];
                Pending pd = pending.remove(id);
                if (pd != null && pd.part != null) pd.part.delete();
                sendJson(out, 200, Json.obj("ok", true), false);
                return true;
            }
            if (p.matches("^/api/upload/[0-9a-f]+/touch$")) {
                // 客户端暂停时按分钟续期；本机服务端会话不会过期，回 ok 即可
                Pending pd = pending.get(p.split("/")[3]);
                if (pd == null) {
                    sendJson(out, 404, Json.obj("error", "上传会话不存在"), false);
                } else {
                    sendJson(out, 200, Json.obj("ok", true), false);
                }
                return true;
            }
            if ("/api/clear".equals(p)) {
                List<String> ids;
                synchronized (files) {
                    ids = new ArrayList<String>(files.keySet());
                }
                for (String id : ids) deleteOne(id);
                sendJson(out, 200, Json.obj("ok", true, "removed", ids.size()), false);
                return true;
            }
        }
        if ("PUT".equals(r.method) && p.matches("^/api/upload/[0-9a-f]+/\\d+$")) {
            String[] seg = p.split("/");
            uploadChunk(r, out, seg[3], Integer.parseInt(seg[4]));
            return true;
        }
        if ("DELETE".equals(r.method) && p.matches("^/api/files/[0-9a-f]+$")) {
            boolean ok = deleteOne(p.substring("/api/files/".length()));
            sendJson(out, ok ? 200 : 404, ok ? Json.obj("ok", true) : Json.obj("error", "文件不存在"), false);
            return true;
        }
        sendJson(out, 404, Json.obj("error", "not found"), false);
        return true;
    }

    // ---------------------------------------------------------------- 具体接口

    private String listingJson() {
        List<Entry> items;
        synchronized (files) {
            items = new ArrayList<Entry>(files.values());
        }
        Collections.sort(items, new Comparator<Entry>() {
            public int compare(Entry a, Entry b) {
                return Long.compare(b.time, a.time);
            }
        });
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) b.append(',');
            b.append(items.get(i).toJson());
        }
        return b.append(']').toString();
    }

    private void uploadInit(Req r, OutputStream out) throws IOException {
        Map<String, String> body = Json.parse(new String(readBody(r), UTF8));
        long size = parseLong(body.get("size"));
        if (size < 0) {
            sendJson(out, 400, Json.obj("error", "size 非法"), false);
            return;
        }
        String name = safeName(body.get("name") == null ? "未命名文件" : body.get("name"));
        String uploader = safeName(body.get("uploader") == null ? "未知设备" : body.get("uploader"));
        if (uploader.length() > 40) uploader = uploader.substring(0, 40);

        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        int chunk = size > 0 ? (int) Math.min(MAX_CHUNK, Math.max(MIN_CHUNK, (size + CHUNKS_PER_FILE - 1) / CHUNKS_PER_FILE)) : MIN_CHUNK;
        int total = size > 0 ? (int) ((size + chunk - 1) / chunk) : 0;

        File part = new File(root, id + ".part");
        RandomAccessFile raf = new RandomAccessFile(part, "rw");
        raf.setLength(size);
        raf.close();

        Pending pd = new Pending(total);
        pd.name = name;
        pd.size = size;
        pd.chunk = chunk;
        pd.total = total;
        pd.part = part;
        pd.uploader = uploader;
        pending.put(id, pd);

        sendJson(out, 200, Json.obj("id", id, "chunkSize", chunk, "total", total, "size", size), false);
    }

    private void uploadChunk(Req r, OutputStream out, String id, int idx) throws IOException {
        Pending pd = pending.get(id);
        if (pd == null) {
            sendJson(out, 404, Json.obj("error", "上传会话不存在或已过期"), false);
            return;
        }
        long length = r.contentLength;
        if (length < 0 || length > MAX_CHUNK_BODY) {
            r.keepAlive = false;
            sendJson(out, 400, Json.obj("error", "分片大小非法"), false);
            return;
        }
        if (idx >= pd.total) {
            sendJson(out, 400, Json.obj("error", "分片索引越界"), false);
            return;
        }
        long offset = (long) idx * pd.chunk;
        long expect = Math.min(pd.chunk, pd.size - offset);
        if (length != expect) {
            r.keepAlive = false;
            sendJson(out, 400, Json.obj("error", "分片长度不符: 期望 " + expect + " 收到 " + length), false);
            return;
        }

        RandomAccessFile raf = new RandomAccessFile(pd.part, "rw");
        try {
            raf.seek(offset);
            byte[] buf = new byte[BUF];
            long remaining = length;
            while (remaining > 0) {
                int n = r.in.read(buf, 0, (int) Math.min(BUF, remaining));
                if (n < 0) throw new IOException("请求体不完整");
                raf.write(buf, 0, n);
                remaining -= n;
            }
            r.contentLength = 0;
        } finally {
            raf.close();
        }

        if (!pd.received[idx]) {
            pd.received[idx] = true;
            pd.count.incrementAndGet();
        }
        sendJson(out, 200, Json.obj("ok", true, "index", idx, "received", pd.count.get(), "total", pd.total), false);
    }

    private void uploadComplete(Req r, OutputStream out, String id) throws IOException {
        readBody(r);
        Pending pd = pending.get(id);
        if (pd == null) {
            sendJson(out, 404, Json.obj("error", "上传会话不存在"), false);
            return;
        }
        if (pd.count.get() < pd.total) {
            sendJson(out, 409, Json.obj("error", "分片未传完", "count", pd.total - pd.count.get()), false);
            return;
        }
        String display = uniqueName(pd.name);
        String stored = id + "__" + display;
        File dst = new File(root, stored);
        if (!pd.part.renameTo(dst)) {
            sendJson(out, 500, Json.obj("error", "写入磁盘失败"), false);
            return;
        }
        Entry e = new Entry();
        e.id = id;
        e.name = display;
        e.stored = stored;
        e.size = pd.size;
        e.time = System.currentTimeMillis() / 1000L;
        e.uploader = pd.uploader;
        e.mime = mimeOf(display);
        files.put(id, e);
        pending.remove(id);
        persist();

        broadcast(Json.obj("type", "added", "file", Json.raw(e.toJson())));
        sendJson(out, 200, Json.obj("ok", true, "file", Json.raw(e.toJson())), false);
    }

    private boolean deleteOne(String id) {
        Entry e = files.remove(id);
        if (e == null) return false;
        new File(root, e.stored).delete();
        persist();
        broadcast(Json.obj("type", "deleted", "id", id));
        return true;
    }

    private void serveDownload(Req r, OutputStream out, String id, boolean head) throws IOException {
        Entry e = files.get(id);
        if (e == null) {
            sendJson(out, 404, Json.obj("error", "文件不存在或已被删除"), head);
            return;
        }
        File f = new File(root, e.stored);
        if (!f.isFile()) {
            sendJson(out, 404, Json.obj("error", "文件已丢失"), head);
            return;
        }
        long size = f.length();
        long start = 0, end = size - 1;
        boolean partial = false;
        String rng = r.headers.get("range");
        if (rng != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(rng.trim());
            if (m.find() && size > 0) {
                String a = m.group(1), b = m.group(2);
                if (a.isEmpty() && b.isEmpty()) {
                    // 全文件
                } else if (a.isEmpty()) {
                    start = Math.max(0, size - Long.parseLong(b));
                } else {
                    start = Long.parseLong(a);
                    end = b.isEmpty() ? size - 1 : Long.parseLong(b);
                    if (start >= size) {
                        send416(out, size, head);
                        return;
                    }
                    end = Math.min(end, size - 1);
                }
                partial = start != 0 || end != size - 1;
            } else if (size > 0) {
                send416(out, size, head);
                return;
            }
        }
        long length = size == 0 ? 0 : end - start + 1;

        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n");
        h.append("Content-Type: ").append(e.mime == null ? "application/octet-stream" : e.mime).append("\r\n");
        h.append("Content-Length: ").append(length).append("\r\n");
        h.append("Accept-Ranges: bytes\r\n");
        if (partial) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n");
        String disp = param(r.query, "dl") != null ? "attachment" : "inline";
        h.append("Content-Disposition: ").append(disp)
                .append("; filename*=UTF-8''").append(encodeRfc5987(e.name)).append("\r\n");
        h.append("Cache-Control: private, max-age=0\r\n");
        h.append("Connection: ").append(r.keepAlive ? "keep-alive" : "close").append("\r\n\r\n");
        out.write(h.toString().getBytes(UTF8));

        if (head || length == 0) return;
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            raf.seek(start);
            byte[] buf = new byte[BUF];
            long remaining = length;
            while (remaining > 0 && running) {
                int n = raf.read(buf, 0, (int) Math.min(BUF, remaining));
                if (n < 0) break;
                out.write(buf, 0, n);
                remaining -= n;
            }
        } finally {
            raf.close();
        }
    }

    private void send416(OutputStream out, long size, boolean head) throws IOException {
        String s = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + size
                + "\r\nContent-Length: 0\r\n\r\n";
        out.write(s.getBytes(UTF8));
    }

    private void serveSse(Req r, OutputStream out) throws IOException {
        String device = param(r.query, "device");
        if (device == null) device = "";
        if (device.length() > 40) device = device.substring(0, 40);

        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: text/event-stream; charset=utf-8\r\n");
        h.append("Cache-Control: no-cache, no-transform\r\n");
        h.append("Connection: keep-alive\r\n\r\n");
        out.write(h.toString().getBytes(UTF8));
        out.write("retry: 2000\n\n".getBytes(UTF8));
        out.write(("data: " + presenceEvent() + "\n\n").getBytes(UTF8));
        out.flush();

        Sse c = new Sse(out, device);
        clients.add(c);
        broadcast(presenceEvent());
        try {
            while (running) {
                String ev = c.queue.poll(15, TimeUnit.SECONDS);
                if (ev == null) {
                    out.write(": ping\n\n".getBytes(UTF8));
                } else {
                    out.write(("data: " + ev + "\n\n").getBytes(UTF8));
                }
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            clients.remove(c);
            broadcast(presenceEvent());
        }
    }

    private void serveStatic(Req r, OutputStream out, boolean head) throws IOException {
        String p = r.path;
        if (p.equals("/") || p.isEmpty()) p = "/index.html";
        String rel = p.startsWith("/") ? p.substring(1) : p;
        if (rel.contains("..") || rel.contains("\\")) {
            sendJson(out, 400, Json.obj("error", "bad path"), head);
            return;
        }
        byte[] data;
        InputStream is = null;
        try {
            is = source.open(rel);
            if (is == null) {
                sendJson(out, 404, Json.obj("error", "not found"), head);
                return;
            }
            data = readAll(is);
        } catch (IOException e) {
            sendJson(out, 404, Json.obj("error", "not found"), head);
            return;
        } finally {
            if (is != null) try { is.close(); } catch (IOException ignored) { }
        }
        sendBytes(out, 200, contentType(rel), data, head);
    }

    // ---------------------------------------------------------------- HTTP 工具

    private void sendJson(OutputStream out, int code, String json, boolean head) throws IOException {
        byte[] body = json.getBytes(UTF8);
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        h.append("Content-Type: application/json; charset=utf-8\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Cache-Control: no-store\r\n\r\n");
        out.write(h.toString().getBytes(UTF8));
        if (!head) out.write(body);
    }

    private void sendBytes(OutputStream out, int code, String type, byte[] body, boolean head) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Cache-Control: no-cache\r\n\r\n");
        out.write(h.toString().getBytes(UTF8));
        if (!head) out.write(body);
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 409: return "Conflict";
            case 416: return "Range Not Satisfiable";
            case 500: return "Internal Server Error";
            default: return "OK";
        }
    }

    private byte[] readBody(Req r) throws IOException {
        int n = (int) Math.min(r.contentLength, MAX_CHUNK_BODY);
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int k = r.in.read(buf, off, n - off);
            if (k < 0) break;
            off += k;
        }
        r.contentLength = 0;
        return buf;
    }

    private void drain(Req r) {
        try {
            long n = r.contentLength;
            byte[] buf = new byte[64 * 1024];
            while (n > 0) {
                int k = r.in.read(buf, 0, (int) Math.min(buf.length, n));
                if (k < 0) break;
                n -= k;
            }
            r.contentLength = 0;
        } catch (IOException ignored) {
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), UTF8);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }

    private static String param(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            String k = i >= 0 ? kv.substring(0, i) : kv;
            if (!k.equals(key)) continue;
            String v = i >= 0 ? kv.substring(i + 1) : "";
            try {
                return URLDecoder.decode(v, "UTF-8");
            } catch (Exception e) {
                return v;
            }
        }
        return null;
    }

    private static long parseLong(String s) {
        if (s == null) return 0;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String encodeRfc5987(String s) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(UTF8)) {
            int c = x & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                b.append((char) c);
            } else {
                b.append('%').append(String.format("%02X", c));
            }
        }
        return b.toString();
    }

    private static String safeName(String s) {
        if (s == null) s = "未命名文件";
        s = s.replace('\\', '_').replace('/', '_').replace('\n', ' ').replace('\r', ' ').trim();
        if (s.isEmpty()) s = "未命名文件";
        if (s.length() > 120) {
            int dot = s.lastIndexOf('.');
            String ext = dot > 0 && s.length() - dot <= 12 ? s.substring(dot) : "";
            s = s.substring(0, 120 - ext.length()) + ext;
        }
        return s;
    }

    private String uniqueName(String name) {
        synchronized (files) {
            List<String> used = new ArrayList<String>();
            for (Entry e : files.values()) used.add(e.name);
            if (!used.contains(name)) return name;
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String ext = dot > 0 ? name.substring(dot) : "";
            for (int i = 1; i < 500; i++) {
                String cand = stem + " (" + i + ")" + ext;
                if (!used.contains(cand)) return cand;
            }
            return stem + "-" + UUID.randomUUID().toString().substring(0, 4) + ext;
        }
    }

    private static String contentType(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (p.endsWith(".json")) return "application/json; charset=utf-8";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    private static String mimeOf(String name) {
        String p = name.toLowerCase(Locale.US);
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".mp4")) return "video/mp4";
        if (p.endsWith(".mov")) return "video/quicktime";
        if (p.endsWith(".mp3")) return "audio/mpeg";
        if (p.endsWith(".pdf")) return "application/pdf";
        if (p.endsWith(".txt")) return "text/plain";
        if (p.endsWith(".zip")) return "application/zip";
        if (p.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "application/octet-stream";
    }
}
