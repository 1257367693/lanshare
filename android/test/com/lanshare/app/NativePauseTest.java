package com.lanshare.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 原生直传（{@link ChunkPusher}）的端到端测试，跑在桌面 JVM + 真实 LanServer 上。
 *
 * 覆盖：中途暂停后完全不再写盘、继续后能把剩下的传完且 md5 一致、暂停时取消能清干净。
 *
 * 用法：java -cp <classes> com.lanshare.app.NativePauseTest <storeDir> <sizeMB>
 */
public class NativePauseTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        File store = new File(args[0]);
        int sizeMb = args.length > 1 ? Integer.parseInt(args[1]) : 120;
        deleteTree(store);
        if (!store.mkdirs() && !store.isDirectory()) throw new IOException("无法创建目录 " + store);

        LanServer server = new LanServer(store, new LanServer.Source() {
            @Override
            public InputStream open(String path) {
                return null;
            }
        });
        server.start();
        final String base = "http://127.0.0.1:" + server.getPort();
        System.out.println("服务端 " + base + "  数据目录 " + store.getAbsolutePath());
        System.out.flush();

        // 看门狗：真卡死时能留下痕迹，而不是被外层 timeout 静默干掉
        Thread dog = new Thread(() -> {
            try {
                Thread.sleep(120000);
            } catch (InterruptedException e) {
                return;
            }
            System.out.println("TIMEOUT 超过 120 秒未结束");
            System.out.flush();
            Runtime.getRuntime().halt(3);
        }, "watchdog");
        dog.setDaemon(true);
        dog.start();

        try {
            File src = new File(store.getParentFile(), "src_" + System.nanoTime() + ".bin");
            makeFile(src, sizeMb);
            String wantMd5 = md5(src);
            System.out.printf("测试文件 %s  %.1f MB  md5=%s%n%n", src.getName(), src.length() / 1048576.0, wantMd5);
            System.out.flush();
            try {
                testPauseResume(base, store, src, wantMd5);
                testCancelWhilePaused(base, store, src);
            } finally {
                src.delete();
            }
            System.out.printf("%n结果：%d 通过 / %d 失败%n", pass, fail);
            System.out.flush();
        } catch (Exception e) {
            fail++;
            System.out.println("  ✗ 测试异常中断：" + e);
            e.printStackTrace(System.out);
            System.out.flush();
        } finally {
            server.stop();
        }
        System.exit(fail == 0 ? 0 : 1);
    }

    /* ---------------- 用例 ---------------- */

    private static void testPauseResume(String base, File store, File src, String wantMd5) throws Exception {
        System.out.println("[1] 传一半 → 暂停 → 继续 → 完成");
        Rec cb = new Rec();
        ChunkPusher p = new ChunkPusher(new FileSource(src), base, "测试机", cb);
        long t0 = System.currentTimeMillis();
        p.start();

        boolean reached = waitUntil(() -> p.done() > src.length() / 6, 20000);
        check(reached, "传过 1/6 才开始暂停", "done=" + p.done());
        p.pause();
        Thread.sleep(400);                       // 等在途分片被掐断、worker 停稳

        long d1 = p.done();
        long s1 = partSize(store);
        Thread.sleep(800);
        long d2 = p.done();
        long s2 = partSize(store);

        check(p.isPaused(), "状态为暂停");
        check(d1 == d2, "暂停后进度冻结", d1 + " → " + d2);
        check(s1 == s2, "暂停后服务端不再收到数据（.part 不再增长）", s1 + " → " + s2);
        check(!cb.doneFired, "暂停时不会误判完成");
        System.out.printf("   暂停点 %.1f MB / %.1f MB%n", d2 / 1048576.0, src.length() / 1048576.0);

        p.resume();
        boolean ok = cb.doneLatch.await(120, TimeUnit.SECONDS);
        check(ok, "继续后能传完");
        check(cb.err == null, "无错误", cb.err == null ? "" : cb.err);
        check(p.done() == src.length(), "进度到 100%", p.done() + "/" + src.length());
        check(!cb.progressWentBackwardsTooMuch, "进度没有明显回退");

        String gotMd5 = downloadMd5(base, idOfLatest(base));
        check(wantMd5.equals(gotMd5), "md5 与服务端文件逐字节一致", gotMd5);
        System.out.printf("   用时 %.1f 秒%n%n", (System.currentTimeMillis() - t0) / 1000.0);
    }

    private static void testCancelWhilePaused(String base, File store, File src) throws Exception {
        System.out.println("[2] 暂停后取消 → 服务端不留残片");
        int before = countFiles(base);
        Rec cb = new Rec();
        ChunkPusher p = new ChunkPusher(new FileSource(src), base, "测试机", cb);
        p.start();

        boolean reached = waitUntil(() -> p.done() > src.length() / 6, 20000);
        check(reached, "传过 1/6 后暂停");
        p.pause();
        Thread.sleep(300);
        p.cancel();
        Thread.sleep(1200);                      // 等收尾的 abort 请求

        check(!cb.doneFired, "取消后没有报完成");
        check(partSize(store) == -1, "服务端 .part 已删除", String.valueOf(partSize(store)));
        check(countFiles(base) == before, "共享列表没有多出文件", before + " → " + countFiles(base));
        System.out.println();
    }

    /* ---------------- 工具 ---------------- */

    private static final class Rec implements ChunkPusher.Cb {
        final CountDownLatch doneLatch = new CountDownLatch(1);
        volatile boolean doneFired = false;
        volatile String err = null;
        volatile long maxDone = 0;
        volatile boolean progressWentBackwardsTooMuch = false;
        private long last = 0;

        @Override
        public void onMeta(String name, long size) {
        }

        @Override
        public void onProgress(long done, long total, double bps) {
            if (done < last - total / 10) progressWentBackwardsTooMuch = true;
            if (done > last) last = done;
            if (done > maxDone) maxDone = done;
        }

        @Override
        public void onDone() {
            doneFired = true;
            doneLatch.countDown();
        }

        @Override
        public void onError(String msg) {
            err = msg;
            doneLatch.countDown();
        }
    }

    private static final class FileSource implements ChunkPusher.Source {
        private final File f;

        FileSource(File f) {
            this.f = f;
        }

        @Override
        public String name() {
            return f.getName();
        }

        @Override
        public long size() {
            return f.length();
        }

        @Override
        public ChunkPusher.Handle open() throws IOException {
            final FileInputStream in = new FileInputStream(f);
            return new ChunkPusher.Handle() {
                @Override
                public FileChannel channel() {
                    return in.getChannel();
                }

                @Override
                public void close() throws IOException {
                    in.close();
                }
            };
        }
    }

    private static boolean waitUntil(Cond c, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (c.ok()) return true;
            Thread.sleep(5);
        }
        return false;
    }

    private interface Cond {
        boolean ok();
    }

    private static long partSize(File store) {
        File[] fs = store.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.getName().endsWith(".part")) return f.length();
            }
        }
        return -1;
    }

    private static int countFiles(String base) throws IOException {
        String s = httpGet(base + "/api/files");
        int n = 0;
        Matcher m = Pattern.compile("\"id\"\\s*:\\s*\"").matcher(s);
        while (m.find()) n++;
        return n;
    }

    private static String idOfLatest(String base) throws IOException {
        String s = httpGet(base + "/api/files");
        Matcher m = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-f]+)\"").matcher(s);
        String id = null;
        while (m.find()) id = m.group(1);
        return id;
    }

    private static String downloadMd5(String base, String id) throws Exception {
        InputStream in = new java.net.URL(base + "/dl/" + id).openStream();
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] b = new byte[65536];
        int n;
        try {
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static String httpGet(String url) throws IOException {
        InputStream in = new java.net.URL(url).openStream();
        StringBuilder sb = new StringBuilder();
        byte[] b = new byte[8192];
        int n;
        try {
            while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8"));
        } finally {
            in.close();
        }
        return sb.toString();
    }

    private static String md5(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        FileInputStream in = new FileInputStream(f);
        byte[] b = new byte[65536];
        int n;
        try {
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static void makeFile(File f, int mb) throws IOException {
        Random r = new Random(42);
        byte[] buf = new byte[1 << 20];
        FileOutputStream out = new FileOutputStream(f);
        try {
            for (int i = 0; i < mb; i++) {
                r.nextBytes(buf);
                out.write(buf);
            }
        } finally {
            out.close();
        }
    }

    private static void check(boolean cond, String label) {
        check(cond, label, "");
    }

    private static void check(boolean cond, String label, String extra) {
        if (cond) {
            pass++;
            System.out.println("  ✓ " + label);
        } else {
            fail++;
            System.out.println("  ✗ " + label + (extra.isEmpty() ? "" : "  → " + extra));
        }
    }

    private static void deleteTree(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c);
        f.delete();
    }
}
