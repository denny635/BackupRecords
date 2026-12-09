package com.tool.myclonetool;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds an installed application (base APK + split APKs), rewrites the package
 * name of every APK and installs the generated set in one PackageInstaller
 * session.
 */
final class CloneManager {

    interface Logger {
        void log(String message);
    }

    static final class Result {
        final String newPackage;
        final List<File> apks;

        Result(String newPackage, List<File> apks) {
            this.newPackage = newPackage;
            this.apks = apks;
        }
    }

    private CloneManager() {
    }

    static Result cloneAndInstall(Context context, String sourcePackage, Logger logger)
            throws Exception {
        PackageManager pm = context.getPackageManager();

        ApplicationInfo info;
        try {
            info = pm.getApplicationInfo(sourcePackage, 0);
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalArgumentException("设备上没有安装 " + sourcePackage, e);
        }

        List<File> sourceApks = new ArrayList<>();
        if (info.sourceDir != null) {
            sourceApks.add(new File(info.sourceDir));
        }
        if (info.splitSourceDirs != null) {
            for (String path : info.splitSourceDirs) {
                if (path != null) {
                    sourceApks.add(new File(path));
                }
            }
        }
        if (sourceApks.isEmpty()) {
            throw new IllegalStateException("没有找到 APK 文件");
        }

        logger.log("找到 " + sourceApks.size() + " 个 APK：base + "
                + (sourceApks.size() - 1) + " 个 split");
        for (File apk : sourceApks) {
            logger.log("  " + apk.getName() + "  (" + apk.length() + " bytes)");
        }

        String newPackage = randomPackage(pm);
        logger.log("生成新包名：" + newPackage);

        cleanOldOutputs(context);
        File outDir = new File(context.getCacheDir(), "rename_" + newPackage);
        deleteRecursive(outDir);
        if (!outDir.mkdirs()) {
            throw new IOException("无法创建输出目录 " + outDir);
        }

        List<File> patched = new ArrayList<>();
        for (int i = 0; i < sourceApks.size(); i++) {
            File src = sourceApks.get(i);
            String outName = i == 0 ? "base.apk" : "split_" + (i - 1) + ".apk";
            File dst = new File(outDir, outName);

            logger.log("[" + (i + 1) + "/" + sourceApks.size() + "] 修改 "
                    + src.getName() + " ...");
            ApkRenamer.Result result = ApkRenamer.rename(
                    context, src, dst, sourcePackage, newPackage);
            for (String change : result.changes) {
                logger.log("    " + change);
            }
            patched.add(dst);
        }

        logger.log("所有 APK 已修改并重新签名，准备安装。");
        install(context, newPackage, patched, logger);
        return new Result(newPackage, patched);
    }

    private static String randomPackage(PackageManager pm) {
        SecureRandom random = new SecureRandom();
        String letters = "abcdefghijklmnopqrstuvwxyz";
        String tail = "abcdefghijklmnopqrstuvwxyz0123456789";

        for (int attempt = 0; attempt < 100; attempt++) {
            StringBuilder sb = new StringBuilder("com.");
            sb.append(letters.charAt(random.nextInt(letters.length())));
            for (int i = 0; i < 10; i++) {
                sb.append(tail.charAt(random.nextInt(tail.length())));
            }
            String candidate = sb.toString();
            try {
                pm.getPackageInfo(candidate, 0);
            } catch (PackageManager.NameNotFoundException e) {
                return candidate;
            }
        }
        throw new IllegalStateException("无法生成未占用的随机包名");
    }

    private static void install(Context context, String newPackage,
                                List<File> apks, Logger logger) throws Exception {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(newPackage);

        long totalSize = 0;
        for (File apk : apks) {
            totalSize += apk.length();
        }
        params.setSize(totalSize);

        int sessionId = installer.createSession(params);
        logger.log("创建安装会话：" + sessionId);

        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            for (File apk : apks) {
                logger.log("写入会话：" + apk.getName()
                        + " (" + apk.length() + " bytes)");
                try (InputStream in = new FileInputStream(apk);
                     OutputStream out = session.openWrite(apk.getName(), 0, apk.length())) {
                    copy(in, out);
                    session.fsync(out);
                }
            }

            Intent callback = new Intent(context, InstallResultReceiver.class);
            callback.setAction(InstallResultReceiver.ACTION_INSTALL_COMMIT);
            callback.putExtra(InstallResultReceiver.EXTRA_NEW_PACKAGE, newPackage);

            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                pendingFlags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pendingIntent = PendingIntent.getBroadcast(
                    context, sessionId, callback, pendingFlags);

            session.commit(pendingIntent.getIntentSender());
        }

        logger.log("安装会话已提交，请在系统弹窗中确认安装。");
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[1 << 16];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
        }
        out.flush();
    }

    private static void cleanOldOutputs(Context context) {
        File[] old = context.getCacheDir().listFiles(
                (dir, name) -> name.startsWith("rename_"));
        if (old != null) {
            for (File file : old) {
                deleteRecursive(file);
            }
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursive(child);
            }
        }
        file.delete();
    }
}
