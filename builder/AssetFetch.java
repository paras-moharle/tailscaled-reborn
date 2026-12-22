package com.paras.tailbridge;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import javax.net.ssl.HttpsURLConnection;

/** Installer-only HTTPS transport. No Activity, account, environment proxy or shell inputs. */
public final class AssetFetch {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException();
        URL url = new URL(args[0]);
        for (int redirects = 0; redirects <= 4; redirects++) {
            String host = url.getHost();
            if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null ||
                    (url.getPort() != -1 && url.getPort() != 443) ||
                    !(host.equals("github.com") || host.equals("release-assets.githubusercontent.com")
                        || host.equals("objects.githubusercontent.com"))) throw new SecurityException();
            HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
            try {
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(20000);
                conn.setInstanceFollowRedirects(false);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    url = new URL(url, conn.getHeaderField("Location"));
                    continue;
                }
                if (code != 200) throw new java.io.IOException();
                try (InputStream in = conn.getInputStream();
                     OutputStream out = Files.newOutputStream(Paths.get(args[1]), StandardOpenOption.CREATE_NEW)) {
                    byte[] buffer = new byte[32768];
                    long total = 0;
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        total += n;
                        if (total > 48L * 1024 * 1024) throw new java.io.IOException();
                        out.write(buffer, 0, n);
                    }
                }
                return;
            } finally {
                conn.disconnect();
            }
        }
        throw new java.io.IOException();
    }
}
