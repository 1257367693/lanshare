package com.lanshare.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;

/**
 * 安卓端的原生直传入口。
 *
 * 网页里的上传要经过 WebView 的 Blob 读取，GB 级文件在部分机型上会卡在 0%
 * 或者慢到不可用。这里直接用 ContentResolver 打开文件描述符随机定位读取，
 * 交给 {@link ChunkPusher} 并行分片 PUT，进度由 Java 侧统计。
 *
 * 暂停 / 继续 / 取消都转发给当前任务。
 */
final class NativeUpload {

    interface Cb extends ChunkPusher.Cb {
    }

    private static volatile ChunkPusher current;

    private NativeUpload() {
    }

    static void start(Context ctx, Uri uri, String base, String uploader, Cb cb) {
        ChunkPusher p = new ChunkPusher(new UriSource(ctx, uri), base, uploader, cb);
        current = p;
        p.start();
    }

    static void pause() {
        ChunkPusher p = current;
        if (p != null) p.pause();
    }

    static void resume() {
        ChunkPusher p = current;
        if (p != null) p.resume();
    }

    static boolean isPaused() {
        ChunkPusher p = current;
        return p != null && p.isPaused();
    }

    static void cancel() {
        ChunkPusher p = current;
        if (p != null) p.cancel();
    }

    /** content:// 文件：查名字与大小，每个 worker 各开一个只读句柄。 */
    private static final class UriSource implements ChunkPusher.Source {
        private final ContentResolver cr;
        private final Uri uri;
        private String name = "文件";
        private long size = -1;
        private boolean resolved = false;

        UriSource(Context ctx, Uri uri) {
            this.cr = ctx.getContentResolver();
            this.uri = uri;
        }

        /** 查询放在后台线程做（ChunkPusher 在自己的线程里读 name/size），不占 UI 线程。 */
        private synchronized void ensure() {
            if (resolved) return;
            resolved = true;
            Cursor c = null;
            try {
                c = cr.query(uri, null, null, null, null);
                if (c != null && c.moveToFirst()) {
                    int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int si = c.getColumnIndex(OpenableColumns.SIZE);
                    if (ni >= 0) {
                        String s = c.getString(ni);
                        if (s != null && !s.isEmpty()) name = s;
                    }
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.close();
            }
        }

        @Override
        public String name() {
            ensure();
            return name;
        }

        @Override
        public long size() {
            ensure();
            return size;
        }

        @Override
        public ChunkPusher.Handle open() throws IOException {
            final ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "r");
            if (pfd == null) throw new IOException("文件不可读");
            final FileInputStream in = new FileInputStream(pfd.getFileDescriptor());
            return new ChunkPusher.Handle() {
                @Override
                public FileChannel channel() {
                    return in.getChannel();
                }

                @Override
                public void close() throws IOException {
                    try {
                        in.close();
                    } finally {
                        pfd.close();   // 句柄必须还回去，否则反复上传会漏 fd
                    }
                }
            };
        }
    }
}
