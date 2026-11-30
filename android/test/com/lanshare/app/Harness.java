package com.lanshare.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/** 桌面端联调入口：用真实 JDK 跑内置服务端，和手机上的逻辑完全一致。 */
public class Harness {
    public static void main(String[] args) throws Exception {
        final File web = new File(args[0]);
        File store = new File(args[1]);
        System.setProperty("lanshare.name", "TEST-HOST");
        LanServer server = new LanServer(store, new LanServer.Source() {
            public InputStream open(String path) throws IOException {
                File f = new File(web, path);
                return f.isFile() ? new FileInputStream(f) : null;
            }
        });
        server.start();
        System.out.println("PORT=" + server.getPort());
        System.out.println("URL=" + server.getPrimaryUrl());
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }
}
