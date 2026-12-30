package com.micloop.app;

import android.content.pm.PackageManager;

import java.lang.reflect.Method;

import rikka.shizuku.Shizuku;

/**
 * Shizuku 授权封装（dev.rikka.shizuku:api 13.1.5）。
 *
 * Shizuku 让 App 以 shell（uid 2000）身份执行命令，适合没法常驻 Root 的设备：
 *   - 守护进程的 uid 检查本来也接受 2000（见 MicServerMain）
 *   - 和 Root 一样通过 /data/local/tmp 的命令/状态文件通信
 *
 * 本类只做「有没有 / 能不能授权 / 起一个 shell 进程」三件事，
 * 具体走 Root 还是 Shizuku 由 MicController 决定。
 */
final class ShizukuBridge {

    interface PermissionListener {
        void onResult(int requestCode, boolean granted);
    }

    private static Shizuku.OnRequestPermissionResultListener listener;

    private ShizukuBridge() {
    }

    static boolean available() {
        try {
            return Shizuku.pingBinder() && !Shizuku.isPreV11();
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean granted() {
        try {
            return available() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    static void requestPermission(int requestCode) {
        try {
            Shizuku.requestPermission(requestCode);
        } catch (Throwable ignored) {
        }
    }

    static void setListener(final PermissionListener cb) {
        try {
            if (listener != null) {
                Shizuku.removeRequestPermissionResultListener(listener);
                listener = null;
            }
        } catch (Throwable ignored) {
        }
        if (cb == null) return;
        listener = new Shizuku.OnRequestPermissionResultListener() {
            @Override
            public void onRequestPermissionResult(int requestCode, int grantResult) {
                cb.onResult(requestCode, grantResult == PackageManager.PERMISSION_GRANTED);
            }
        };
        try {
            Shizuku.addRequestPermissionResultListener(listener);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 以 shell 身份执行一条命令，返回进程（stdout/stderr 已合并）。
     *
     * Shizuku 13.x 把 newProcess 标成了库内部方法（编译期 private），
     * 但运行时依然是同一个静态方法，这里用反射调用（社区通用做法）。
     */
    static Process exec(String cmd) throws Exception {
        if (!available()) throw new IllegalStateException("Shizuku 未运行");
        if (!granted()) throw new IllegalStateException("Shizuku 未授权");
        Method m = Shizuku.class.getDeclaredMethod(
                "newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        Object p = m.invoke(null, new String[]{"sh", "-c", cmd}, null, null);
        if (!(p instanceof Process)) throw new IllegalStateException("Shizuku newProcess 返回异常");
        return (Process) p;
    }
}
