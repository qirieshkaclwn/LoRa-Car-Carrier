/* GitHub Releases self-updater for LoRa Car, GPL-2.0. */
package com.radio.codec2talkie.app;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Checks, downloads, verifies, and launches APK updates from GitHub Releases. */
public final class AppUpdater {
    public static final String VERSION_JSON_URL =
            "https://github.com/qirieshkaclwn/LoRa-Car-Carrier/releases/latest/download/version.json";
    private static final int TIMEOUT_MS = 12_000;
    private static final int MAX_REDIRECTS = 6;
    private static final int MAX_APK_BYTES = 80 * 1024 * 1024;
    private static final Pattern NUMBER_FIELD = Pattern.compile("\"%s\"\\s*:\\s*(\\d+)");
    private static final Pattern STRING_FIELD = Pattern.compile("\"%s\"\\s*:\\s*\"([^\"]*)\"");

    public static final class ReleaseInfo {
        public final int versionCode;
        public final String versionName;
        public final String apkUrl;
        public final String apkSha256;
        public final String commit;
        public final String firmwareUrl;
        public final String firmwareSha256;

        public ReleaseInfo(int versionCode, String versionName, String apkUrl,
                           String apkSha256, String commit) {
            this(versionCode, versionName, apkUrl, apkSha256, commit, "", "");
        }

        public ReleaseInfo(int versionCode, String versionName, String apkUrl,
                           String apkSha256, String commit,
                           String firmwareUrl, String firmwareSha256) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.apkSha256 = apkSha256;
            this.commit = commit;
            this.firmwareUrl = firmwareUrl;
            this.firmwareSha256 = firmwareSha256;
        }
    }

    private AppUpdater() {}

    public static ReleaseInfo fetchLatest() throws IOException {
        HttpURLConnection conn = openFollowingRedirects(VERSION_JSON_URL);
        try {
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + conn.getResponseCode());
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (out.size() + n > 64 * 1024) throw new IOException("Manifest too large");
                    out.write(buf, 0, n);
                }
                return parseReleaseJson(new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            conn.disconnect();
        }
    }

    static ReleaseInfo parseReleaseJson(String json) throws IOException {
        if (json == null || json.isEmpty()) throw new IOException("Empty release manifest");
        String codeRaw = matchField(NUMBER_FIELD, "versionCode", json);
        String versionName = matchField(STRING_FIELD, "versionName", json);
        String apkUrl = matchField(STRING_FIELD, "apkUrl", json);
        String apkSha256 = matchField(STRING_FIELD, "apkSha256", json);
        String commit = matchField(STRING_FIELD, "commit", json);
        String firmwareUrl = matchField(STRING_FIELD, "firmwareUrl", json);
        String firmwareSha256 = matchField(STRING_FIELD, "firmwareSha256", json);
        if (codeRaw == null || versionName == null || apkUrl == null) {
            throw new IOException("Invalid release manifest");
        }
        int code;
        try {
            code = Integer.parseInt(codeRaw);
        } catch (NumberFormatException error) {
            throw new IOException("Invalid versionCode", error);
        }
        if (!apkUrl.startsWith("https://")) {
            throw new IOException("Insecure APK URL");
        }
        if (firmwareUrl != null && !firmwareUrl.isEmpty() && !firmwareUrl.startsWith("https://")) {
            throw new IOException("Insecure firmware URL");
        }
        return new ReleaseInfo(code, versionName, apkUrl,
                apkSha256 == null ? "" : apkSha256.toLowerCase(Locale.US),
                commit == null ? "" : commit,
                firmwareUrl == null ? "" : firmwareUrl,
                firmwareSha256 == null ? "" : firmwareSha256.toLowerCase(Locale.US));
    }

    public static File downloadAndVerify(Context context, ReleaseInfo info) throws IOException {
        return downloadAndVerifyUrl(context, info.apkUrl, info.apkSha256, "update.apk", MAX_APK_BYTES);
    }

    public static File downloadAndVerifyFirmware(Context context, ReleaseInfo info) throws IOException {
        if (info.firmwareUrl == null || info.firmwareUrl.isEmpty()) {
            throw new IOException("Firmware URL missing in release manifest");
        }
        return downloadAndVerifyUrl(context, info.firmwareUrl, info.firmwareSha256,
                "firmware.bin", OtaProtocol.MAX_FIRMWARE_BYTES);
    }

    private static File downloadAndVerifyUrl(Context context, String url, String expectedSha256,
                                             String fileName, int maxBytes) throws IOException {
        if (expectedSha256 == null || !expectedSha256.matches("[0-9a-fA-F]{64}")) {
            throw new IOException("В манифесте нет корректной суммы SHA-256 для " + fileName);
        }
        File dir = new File(context.getCacheDir(), "updates");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create update dir");
        File part = new File(dir, fileName + ".part");
        File target = new File(dir, fileName);
        if (part.exists()) part.delete();

        HttpURLConnection conn = openFollowingRedirects(url);
        try {
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + conn.getResponseCode());
            }
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    total += n;
                    if (total > maxBytes) throw new IOException("Download too large");
                    sha256.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            String actualHash = toHex(sha256.digest());
            if (total == 0 || !actualHash.equalsIgnoreCase(expectedSha256)) {
                throw new IOException("Checksum mismatch");
            }
            if (target.exists()) target.delete();
            if (!part.renameTo(target)) throw new IOException("Cannot stage downloaded file");
            return target;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException(impossible);
        } finally {
            conn.disconnect();
            if (part.exists()) part.delete();
        }
    }

    public static boolean canInstallPackages(Context context) {
        return Build.VERSION.SDK_INT < 26 || context.getPackageManager().canRequestPackageInstalls();
    }

    public static Intent installPermissionIntent(Context context) {
        return new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    public static Intent installIntent(Context context, File apkFile) {
        Uri uri = FileProvider.getUriForFile(context,
                context.getPackageName() + ".fileprovider", apkFile);
        return new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    private static HttpURLConnection openFollowingRedirects(String initialUrl) throws IOException {
        String current = initialUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/octet-stream,application/json");
            conn.setRequestProperty("User-Agent", "LoRaCar-Android");
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String next = conn.getHeaderField("Location");
                conn.disconnect();
                if (next == null || !next.startsWith("https://")) {
                    throw new IOException("Invalid redirect");
                }
                current = next;
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static String matchField(Pattern template, String key, String json) {
        Matcher matcher = Pattern.compile(String.format(Locale.US, template.pattern(), key)).matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }
}
