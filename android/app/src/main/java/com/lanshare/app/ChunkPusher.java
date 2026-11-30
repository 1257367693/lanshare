package com.lanshare.app;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 原生分片上传的调度核心（纯 Java，不依赖 Android，可在桌面 JVM 上跑）。
 *
 * 为什么单独一个类：安卓端的「大文件直传」要绕开 WebView 的 Blob 读取，
 * 自己读文件、自己分片 PUT。这段逻辑（并行、暂停、续传、取消、收尾）是
 * 最容易出错的部分，抽出来之后可以用真实服务端做端到端测试。
 */
final class ChunkPusher {

    /** 分片数据来源：安卓是 ContentResolver，桌面测试是普通文件。 */
    interface Source {
        String name();

        long size();

        /** 每个 worker 各自开一个，用完必须 close（安卓侧要顺带释放文件描述符）。 */
        Handle open() throws IOException;
    }

    interface Handle extends Closeable {
        FileChannel channel();
    }

    interface Cb {
        void onMeta(String name, long size);

        void onProgress(long done, long total, double bytesPerSec);

        void onDone();

        void onError(String msg);
    }

    private static final int RUN = 0;
    private static final int PAUSED = 1;
    private static final int CANCEL = 2;

    private static final int WORKERS = 3;
    private static final int BUF = 256 * 1024;

    private final Source src;
    private final String base;
    private final String uploader;
    private final Cb cb;

    private volatile int mode = RUN;
    /**
     * 暂停代次。被 disconnect() 打断的写操作不一定立刻返回——可能在「继续」之后
     * 才抛 Socket closed。用代次判断这次失败是不是暂停造成的，避免被当成真错误。
     */
    private volatile int pauseGen = 0;
    private final Object gate = new Object();
    /** 在途连接：暂停/取消时统一 disconnect，才能立刻掐断流量。 */
    private final Set<HttpURLConnection> live =
            Collections.newSetFromMap(new ConcurrentHashMap<HttpURLConnection, Boolean>());
    private final AtomicLong sent = new AtomicLong();
    private final AtomicReference<Exception> fail = new AtomicReference<Exception>();
    /** 被打断的分片已经算过的字节数：重发时不重复计数，进度也不会往回跳。 */
    private final Map<Integer, Long> counted = new ConcurrentHashMap<Integer, Long>();

    private volatile long size;
    private volatile int chunk;
    private volatile int total;
    private volatile String id = "";

    ChunkPusher(Source src, String base, String uploader, Cb cb) {
        this.src = src;
        this.base = base;
        this.uploader = uploader;
        this.cb = cb;
    }

    void start() {
        new Thread(this::loop, "chunk-pusher").start();
    }

    void pause() {
        if (mode == RUN) {
            pauseGen++;              // 先记代次，再掐连接：迟到的 Socket closed 也能认出来
            mode = PAUSED;
            dropConnections();
        }
    }

    void resume() {
        synchronized (gate) {
            if (mode == PAUSED) mode = RUN;
            gate.notifyAll();
        }
    }

    boolean isPaused() {
        return mode == PAUSED;
    }

    void cancel() {
        mode = CANCEL;
        dropConnections();
        synchronized (gate) {
            gate.notifyAll();
        }
    }

    /** 已传字节（暂停瞬间可能因在途分片作废而略微回退，有上限保护）。 */
    long done() {
        long d = sent.get();
        return size > 0 ? Math.min(d, size) : Math.max(d, 0);
    }

    private void dropConnections() {
        for (HttpURLConnection c : live) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
        live.clear();
    }

    private void loop() {
        try {
            run();
        } catch (Exception e) {
            if (mode != CANCEL) cb.onError(readable(e));
        }
    }

    private static String readable(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
        return m;
    }

    /** 暂停打断当前分片时的信号：整片重发即可，不算失败。 */
    private static final class Interrupted extends Exception {
        Interrupted() {
            super("paused");
        }
    }

    private void run() throws Exception {
        String name = src.name();
        long sz = src.size();
        if (sz <= 0) throw new IOException("无法读取文件大小，请换一个文件试试");
        size = sz;
        cb.onMeta(name, sz);

        // 建立上传会话
        byte[] initBody = Json.obj("name", name, "size", sz, "uploader", uploader).getBytes("UTF-8");
        Map<String, String> init = Json.parse(request(base + "/api/upload/init", "POST", initBody, null));
        String fid = init.get("id");
        if (fid == null || fid.isEmpty()) throw new IOException("服务端未返回会话 id");
        id = fid;
        int ck = Integer.parseInt(init.get("chunkSize"));
        int tt = Integer.parseInt(init.get("total"));
        chunk = ck;
        total = tt;

        final long fsize = sz;
        final ConcurrentLinkedQueue<Integer> todo = new ConcurrentLinkedQueue<Integer>();
        for (int i = 0; i < tt; i++) todo.offer(i);

        Runnable worker = () -> {
            Handle h = null;
            try {
                h = src.open();
                FileChannel ch = h.channel();
                byte[] buf = new byte[BUF];
                for (; ; ) {
                    if (mode == CANCEL || fail.get() != null) return;
                    awaitGate();
                    if (mode == CANCEL || fail.get() != null) return;

                    Integer idx = todo.poll();
                    if (idx == null) return;
                    int i = idx;
                    long off = (long) i * ck;
                    int len = (int) Math.min(ck, fsize - off);
                    Long prev = counted.get(i);
                    final long[] cov = {prev == null ? 0L : prev};
                    try {
                        push(ch, i, off, len, buf, cov);
                        counted.remove(i);
                    } catch (Interrupted e) {
                        // 暂停打断：这一片放回队列，恢复后整片重发（已算过的字节不再计数）
                        counted.put(i, cov[0]);
                        todo.offer(i);
                    }
                }
            } catch (Exception e) {
                if (mode != CANCEL) fail.compareAndSet(null, e);
            } finally {
                if (h != null) {
                    try {
                        h.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        };

        Thread ticker = new Thread(() -> {
            long last = 0;
            long lastAt = System.nanoTime();
            while (mode != CANCEL && fail.get() == null && sent.get() < fsize) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
                long now = System.nanoTime();
                long d = Math.min(sent.get(), fsize);
                double bps = (d - last) / Math.max(0.001, (now - lastAt) / 1e9);
                last = d;
                lastAt = now;
                cb.onProgress(d, fsize, mode == PAUSED ? 0 : bps);
            }
        }, "chunk-ticker");
        ticker.setDaemon(true);
        ticker.start();

        Thread[] ts = new Thread[Math.min(WORKERS, tt)];
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(worker, "chunk-worker-" + i);
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        ticker.interrupt();

        if (mode == CANCEL) {
            abort();
            throw new IOException("已取消");
        }
        Exception e = fail.get();
        if (e != null) {
            abort();          // 让服务端把这半截会话连同 .part 一起清掉
            throw e;
        }

        cb.onProgress(fsize, fsize, 0);
        request(base + "/api/upload/" + id + "/complete", "POST", "{}".getBytes("UTF-8"), null);
        cb.onDone();
    }

    private void abort() {
        try {
            request(base + "/api/upload/" + id + "/abort", "POST", new byte[0], null);
        } catch (Exception ignored) {
        }
    }

    /** 暂停时停在闸门，取消时直接抛出以便收尾。 */
    private void awaitGate() throws IOException {
        synchronized (gate) {
            while (mode == PAUSED) {
                try {
                    gate.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("已取消");
                }
            }
        }
        if (mode == CANCEL) throw new IOException("已取消");
    }

    /**
     * 送一个分片。正常返回即成功；被暂停/取消打断时抛 {@link Interrupted}，
     * 已写出的字节从 sent 扣回，重发时不会重复计数。
     */
    /**
     * 送一个分片。正常返回即成功；被暂停/取消打断时抛 {@link Interrupted}。
     *
     * cov[0] 是「这一片已经被算进进度的字节数」：重发时从它开始算增量，
     * 所以暂停、重试都不会让进度条往回跳，也不会重复计数。
     */
    private void push(FileChannel ch, int index, long off, int len, byte[] buf, long[] cov)
            throws IOException, Interrupted {
        ch.position(off);
        final int gen = pauseGen;
        long pushed = 0;
        long countedUpTo = cov[0];
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(base + "/api/upload/" + id + "/" + index).openConnection();
            live.add(conn);
            conn.setRequestMethod("PUT");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(len);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(180000);
            conn.setRequestProperty("Content-Type", "application/octet-stream");

            OutputStream os = conn.getOutputStream();
            try {
                java.io.InputStream in = new ChannelInput(ch);
                int left = len;
                while (left > 0) {
                    if (mode != RUN || pauseGen != gen) throw new Interrupted();
                    int n = in.read(buf, 0, Math.min(BUF, left));
                    if (n <= 0) throw new IOException("读取文件中断");
                    os.write(buf, 0, n);
                    left -= n;
                    pushed += n;
                    if (pushed > countedUpTo) {
                        sent.addAndGet(pushed - countedUpTo);
                        countedUpTo = pushed;
                        cov[0] = countedUpTo;
                    }
                }
                os.flush();
            } finally {
                try {
                    os.close();
                } catch (IOException ignored) {
                }
            }

            int code = conn.getResponseCode();
            if (code / 100 != 2) throw new IOException("分片 " + index + " 上传失败（HTTP " + code + "）");
        } catch (Interrupted e) {
            throw e;
        } catch (IOException e) {
            // 暂停期间被打断的写，异常可能迟到；代次变了就说明是暂停造成的
            if (mode != RUN || pauseGen != gen) throw new Interrupted();
            throw e;
        } finally {
            if (conn != null) {
                live.remove(conn);
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 把 FileChannel 包成 InputStream：位置由 push() 自己 seek，这里顺序读即可。 */
    private static final class ChannelInput extends InputStream {
        private final FileChannel ch;

        ChannelInput(FileChannel ch) {
            this.ch = ch;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return ch.read(java.nio.ByteBuffer.wrap(b, off, len));
        }
    }

    private static String request(String url, String method, byte[] body, String contentType) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        if (body != null && body.length > 0) {
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            conn.setRequestProperty("Content-Type",
                    contentType == null ? "application/json" : contentType);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(body);
            } finally {
                os.close();
            }
        }
        int code = conn.getResponseCode();
        InputStream in = code / 100 == 2 ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            byte[] b = new byte[4096];
            int n;
            try {
                while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8"));
            } finally {
                in.close();
            }
        }
        conn.disconnect();
        if (code / 100 != 2) {
            String msg = sb.length() > 0 ? sb.toString() : ("HTTP " + code);
            throw new IOException(msg.length() > 120 ? msg.substring(0, 120) : msg);
        }
        return sb.toString();
    }
}
